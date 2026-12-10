package com.menorah.pelisjuanita

import android.content.Context
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

class PelisJuanitaProvider internal constructor(
    private val appContext: Context? = null,
    private val sessionStore: PelisJuanitaSessionStore =
        appContext?.let { AndroidPelisJuanitaSessionStore(it) } ?: InMemoryPelisJuanitaSessionStore(),
    private val appApi: PelisJuanitaAppApi? = null,
) : MainAPI() {

    override var mainUrl = PelisJuanitaMarkup.MAIN_URL
    override var name = "PelisJuanita"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val getMainPageTimeoutMs: Long? = 60_000L
    override val searchTimeoutMs: Long? = 30_000L
    override val quickSearchTimeoutMs: Long? = 25_000L
    override val loadTimeoutMs: Long? = 45_000L
    override val loadLinksTimeoutMs: Long? = 60_000L

    override val mainPage = mainPageOf(
        "pelis:estrenos:" to "Películas Estrenos",
        "pelis:ultimas-agregadas:" to "Últimas Películas",
        "pelis:populares:" to "Películas Populares",
        "series:ultimos-episodios:" to "Últimos Episodios",
        "series:estrenos:" to "Series Estrenos",
        "series:ultimas-agregadas:" to "Últimas Series",
        "series:populares:" to "Series Populares",
        "pelis:genero:acci%C3%B3n" to "Acción",
        "pelis:genero:animaci%C3%B3n" to "Animación",
        "pelis:genero:anime" to "Anime (Películas)",
        "series:genero:anime" to "Anime (Series)",
        "series:genero:dorama" to "Doramas",
        "pelis:genero:aventura" to "Aventura",
        "pelis:genero:ficci%C3%B3n" to "Ciencia Ficción",
        "pelis:genero:comedia" to "Comedia",
        "pelis:genero:crimen" to "Crimen",
        "pelis:genero:drama" to "Drama",
        "pelis:genero:fantas%C3%ADa" to "Fantasía",
        "pelis:genero:suspense" to "Suspenso",
        "pelis:genero:terror" to "Terror",
        "pelis:audio:latino" to "Audio Latino",
        "pelis:audio:espa%C3%B1ol" to "Audio Español",
        "pelis:audio:subtitulado" to "Subtituladas",
        "series:plataforma:netflix" to "Netflix (Series)",
        "series:plataforma:hbo-max" to "HBO+ (Series)",
        "series:plataforma:disney-plus" to "Disney+ (Series)",
        "series:plataforma:amazon-video" to "Prime Video (Series)",
    )

    private data class CachedText(val text: String, val storedAtMs: Long)
    private companion object {
        /** El catálogo público cambia poco: cachearlo más tiempo evita la cadena de 429. */
        const val PUBLIC_CATALOG_TTL_MS = 240_000L
    }

    private data class CachedSearchPage(val page: PelisJuanitaSearchResultPage, val storedAtMs: Long)

    private val htmlCache = ConcurrentHashMap<String, CachedText>()
    private val publicCatalogCache = ConcurrentHashMap<Int, CachedSearchPage>()

    /**
     * Episodios ya descargados por serie y temporada. El backend limita la ráfaga y una serie
     * de 38 temporadas no cabe en una sola carga: con esta caché las siguientes aperturas
     * completan las temporadas que faltaban sin volver a pedir las que ya estaban.
     */
    private val seasonEpisodesCache =
        ConcurrentHashMap<String, ConcurrentHashMap<Int, List<com.fasterxml.jackson.databind.JsonNode>>>()

    /** Series ya localizadas por página: sin esto cada fila filtrada repetía 4 sondeos. */
    private val publicSeriesCache = ConcurrentHashMap<Int, Pair<Long, List<PelisJuanitaSearchRecord>>>()
    private val publicCatalogMutex = Mutex()
    private val movieIdCache = ConcurrentHashMap<String, Long>()
    private val seriesIdCache = ConcurrentHashMap<String, Long>()
    private val siteGate = Semaphore(4)
    private val seasonGate = Semaphore(4)

    /** Tope para pedir los episodios de todas las temporadas de una serie. */
    private val SERIES_EPISODES_BUDGET_MS = 22_000L

    /** Margen para reintentar de una en una las temporadas que la ráfaga dejó con 429. */
    private val SERIES_RETRY_BUDGET_MS = 8_000L

    private val linkGate = Semaphore(4)

    @Volatile
    internal var testWebResponse: ((android.webkit.WebResourceRequest) -> android.webkit.WebResourceResponse?)? = null

    init {
        PelisJuanitaAppContextHolder.register(appContext)
    }

    fun clearCaches() {
        htmlCache.clear()
        publicCatalogCache.clear()
        movieIdCache.clear()
        seriesIdCache.clear()
    }

    // ------------------------------------------------------------ filtro de adultos

    /** Slugs marcados como adultos (la API lo informa en el detalle con `es_adulto=1`). */
    private val adultSlugCache = ConcurrentHashMap<String, Boolean>()

    /** `true` si el título debe mostrarse según la preferencia «contenido para adultos». */
    private fun includeInCatalog(slug: String): Boolean {
        val ctx = appContext ?: return true
        if (PelisJuanitaPreferences.showAdult(ctx)) return true
        return adultSlugCache[slug] != true
    }

    private fun includeInCatalogUrl(url: String): Boolean {
        val slug = PelisJuanitaMarkup.parseTargetUrl(url)?.slug ?: return true
        return includeInCatalog(slug)
    }

    /** Aprende del detalle si el título es adulto (la API de la app expone `es_adulto`). */
    private fun rememberAdultFlag(slug: String, detail: com.fasterxml.jackson.databind.JsonNode?) {
        if (detail == null || adultSlugCache.containsKey(slug)) return
        val raw = detail.get("es_adulto")?.asText("").orEmpty().trim()
        if (raw.isEmpty()) return
        adultSlugCache[slug] = raw == "1" || raw.equals("true", true)
    }

    // ------------------------------------------------------------ App API (pj_token)

    private fun appApiOrNull(): PelisJuanitaAppApi? = appApi?.takeIf { it.isEnabled() }

    /** Último error del canal de la app, para no culpar al captcha cuando fue otra cosa. */
    @Volatile
    private var lastAppApiError: String? = null

    private suspend fun <T> withAppApi(block: suspend (PelisJuanitaAppApi) -> T?): T? {
        val api = appApiOrNull() ?: return null
        return try {
            block(api)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // El canal de la app es opcional: si falla se usa el flujo web. Se deja traza para
            // poder diagnosticar desde Ajustes > Diagnóstico y desde `adb logcat`.
            android.util.Log.w("PelisJuanita", "canal app: ${t.message}")
            PelisJuanitaVidsrcDiag.log("canal app falló: ${t.message}")
            lastAppApiError = t.message
            null
        }
    }

    /**
     * Mensaje de error del flujo web: si el canal de la app falló por otra razón (429, red),
     * se dice cuál fue en vez de pedirle al usuario una verificación que no hace falta.
     */
    private fun verificationMessage(): String {
        val apiError = lastAppApiError
        return if (apiError.isNullOrBlank()) {
            PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE
        } else {
            "No se pudo cargar desde la API ($apiError) y el sitio web pide verificación. " +
                "Reintenta en unos segundos."
        }
    }

    private fun toSearchResponse(item: PelisJuanitaAppCatalogItem): SearchResponse {
        val url = if (item.kind == PelisJuanitaItemKind.Series) {
            "${PelisJuanitaMarkup.MAIN_URL}/series/ver-serie/${item.slug}"
        } else {
            "${PelisJuanitaMarkup.MAIN_URL}/movies/pelicula/${item.slug}"
        }
        val tvType = if (item.kind == PelisJuanitaItemKind.Series) TvType.TvSeries else TvType.Movie
        return if (tvType == TvType.TvSeries) {
            newTvSeriesSearchResponse(item.title, url, TvType.TvSeries) {
                this.posterUrl = item.posterUrl
                this.year = item.year
                this.score = Score.from10(item.rating)
            }
        } else {
            newMovieSearchResponse(item.title, url, TvType.Movie) {
                this.posterUrl = item.posterUrl
                this.year = item.year
                this.score = Score.from10(item.rating)
            }
        }
    }

    /**
     * Plan de una fila del home: qué parámetros entiende el backend para esa sección.
     * `filtered = true` significa que la fila es temática (género, audio, plataforma, populares,
     * estrenos): si la API y la web fallan NO se debe rellenar con el catálogo genérico, porque
     * mostraría títulos que no corresponden (era el fallo de las filas «siempre iguales»).
     */
    private data class HomeSectionPlan(
        val apiParams: Map<String, String>,
        val series: Boolean,
        val filtered: Boolean,
        val genreToken: String? = null,
    )

    /**
     * Valores aceptados por el backend, verificados en vivo:
     * `movies.php?genero=accion|animacion|anime|aventura|ciencia ficcion|comedia|crimen|drama|
     * fantasia|suspense|terror` (4 256 películas en acción frente a 5 171 del catálogo total) y
     * `series.php?genero=accion|anime|dorama`; `orden=recientes|estrenos|populares` en ambos.
     */
    private fun normalizeFilterValue(raw: String): String {
        val decoded = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        val plain = java.text.Normalizer.normalize(decoded, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
        return plain.trim().lowercase().replace(Regex("\\s+"), " ")
    }

    private fun homeSectionPlan(sectionData: String): HomeSectionPlan? {
        val parts = sectionData.split(':', limit = 3)
        val kind = parts.getOrNull(0).orEmpty()
        val tipo = parts.getOrNull(1).orEmpty()
        val rawParam = parts.getOrNull(2).orEmpty()
        val param = normalizeFilterValue(rawParam)
        val series = kind == "series"
        return when (tipo) {
            "genero" -> if (param.isBlank()) null else HomeSectionPlan(
                apiParams = mapOf("genero" to param),
                series = series,
                filtered = true,
                genreToken = param,
            )
            "audio" -> if (param.isBlank()) null else HomeSectionPlan(
                apiParams = mapOf("audio" to param),
                series = series,
                filtered = true,
            )
            // Verificado en vivo: `netflix`, `hbo max`, `disney plus` y `amazon video` sí filtran
            // (2 134 / 727 / 778 / 2 390 series); `prime video` devuelve 0.
            "plataforma" -> if (param.isBlank()) null else HomeSectionPlan(
                apiParams = mapOf("plataforma" to param.replace('-', ' ')),
                series = true,
                filtered = true,
            )
            "populares" -> HomeSectionPlan(mapOf("orden" to "populares"), series, filtered = true)
            "estrenos" -> HomeSectionPlan(mapOf("orden" to "estrenos"), series, filtered = true)
            "ultimas-agregadas" -> HomeSectionPlan(mapOf("orden" to "recientes"), series, filtered = false)
            // `series.php?orden=ultimos-episodios` devuelve otra página que `orden=recientes`
            // (6 395 frente a 1 852 registros), así que la fila no repite «Últimas Series».
            "ultimos-episodios" ->
                HomeSectionPlan(mapOf("orden" to "ultimos-episodios"), true, filtered = false)
            else -> null
        }
    }

    /** Mapea las secciones del home a los filtros de la API de la app (endpoints /tv/app). */
    private suspend fun fetchAppCatalogSection(plan: HomeSectionPlan, page: Int): PelisJuanitaAppCatalogPage? =
        withAppApi { api ->
            if (plan.series) {
                api.fetchSeriesCatalogBy(plan.apiParams, page)
            } else {
                api.fetchMoviesCatalogBy(plan.apiParams, page)
            }
        }

    private data class FetchedSitePage(
        val code: Int,
        val finalUrl: String,
        val text: String,
        val gated: Boolean,
    )

    private suspend fun fetchSite(
        url: String,
        referer: String = "$mainUrl/",
        postForm: Map<String, String>? = null,
        isAjax: Boolean = false,
        useCache: Boolean = true,
    ): FetchedSitePage {
        val cacheKey = if (postForm == null) url else "$url#${postForm.entries.joinToString("&")}"
        if (useCache) {
            val cached = htmlCache[cacheKey]
            if (cached != null && System.currentTimeMillis() - cached.storedAtMs < 90_000L) {
                return FetchedSitePage(200, url, cached.text, gated = false)
            }
        }

        val session = sessionStore.read()
        if (!session.hasPhpSession()) {
            return FetchedSitePage(302, "$mainUrl/inicio.php", "", gated = true)
        }

        val headers = PelisJuanitaSessionHelper.buildRequestHeaders(
            session,
            referer = referer,
            isAjax = isAjax,
            includeCookieHeader = false,
        )
        val cookies = session.cookieMap()
        return siteGate.withPermit {
            var code = 0
            var finalUrl = url
            var body = ""
            var error: Throwable? = null
            val activeTestResponse = testWebResponse

            if (activeTestResponse == null) {
                try {
                    val res = if (postForm != null) {
                        app.post(url, headers = headers, cookies = cookies, data = postForm, timeout = 18L)
                    } else {
                        app.get(url, headers = headers, cookies = cookies, timeout = 18L)
                    }
                    code = res.code
                    finalUrl = res.url
                    body = res.text
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    error = t
                }
            } else {
                code = 403
            }

            val webCtx = appContext
            if (webCtx != null &&
                PelisJuanitaSessionHelper.shouldTryWebTransport(code, finalUrl, body, error)
            ) {
                val webRes = runCatching {
                    val ua = session.userAgent.takeIf { it.isNotBlank() }
                    if (postForm != null) {
                        PelisJuanitaWebTransport.post(
                            webCtx,
                            url,
                            referer,
                            postForm,
                            userAgent = ua,
                            seedCookieHeader = session.cookieHeader,
                            testResponse = activeTestResponse,
                        )
                    } else {
                        PelisJuanitaWebTransport.get(
                            webCtx,
                            url,
                            referer,
                            userAgent = ua,
                            seedCookieHeader = session.cookieHeader,
                            testResponse = activeTestResponse,
                        )
                    }
                }.getOrNull()
                if (webRes != null) {
                    code = webRes.code
                    finalUrl = webRes.url
                    body = webRes.text
                    if (activeTestResponse == null &&
                        webRes.cookieHeader.isNotBlank() &&
                        code in 200..299 &&
                        !PelisJuanitaSessionHelper.looksLikeVerificationGate(code, finalUrl, body) &&
                        !PelisJuanitaSessionHelper.looksLikeCloudflareChallenge(code, body)
                    ) {
                        val mergedCookies = PelisJuanitaSessionHelper.mergeCookieHeaders(
                            session.cookieHeader,
                            webRes.cookieHeader,
                        )
                        if (mergedCookies != session.cookieHeader) {
                            sessionStore.save(session.copy(cookieHeader = mergedCookies))
                        }
                    }
                }
            }

            val gated = PelisJuanitaSessionHelper.looksLikeVerificationGate(code, finalUrl, body)
            if (gated) {
                htmlCache.clear()
                return@withPermit FetchedSitePage(code, finalUrl, body, gated = true)
            }

            if (code in 200..299 && body.isNotBlank() && useCache) {
                htmlCache[cacheKey] = CachedText(body, System.currentTimeMillis())
            }
            FetchedSitePage(code, finalUrl, body, gated = false)
        }
    }

    private suspend fun fetchPublicJson(url: String): String? {
        val headers = mapOf(
            "user-agent" to PelisJuanitaSessionHelper.DEFAULT_USER_AGENT,
            "Accept" to "application/json, text/plain, */*",
            "Accept-Language" to "es-MX,es;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/",
        )
        return runCatching {
            val res = app.get(url, headers = headers, timeout = 15L)
            if (res.isSuccessful) res.text else null
        }.getOrNull()
    }

    private fun cachePublicRecords(items: List<PelisJuanitaSearchRecord>) {
        for (rec in items) {
            if (rec.id <= 0L) continue
            if (rec.kind == PelisJuanitaItemKind.Series) {
                seriesIdCache.putIfAbsent(rec.slug, rec.id)
            } else {
                movieIdCache.putIfAbsent(rec.slug, rec.id)
            }
        }
    }

    private suspend fun fetchPublicCatalogPage(page: Int): PelisJuanitaSearchResultPage? {
        val safePage = page.coerceAtLeast(1)
        publicCatalogCache[safePage]?.let { cached ->
            if (System.currentTimeMillis() - cached.storedAtMs < PUBLIC_CATALOG_TTL_MS) return cached.page
        }
        return publicCatalogMutex.withLock {
            publicCatalogCache[safePage]?.let { cached ->
                if (System.currentTimeMillis() - cached.storedAtMs < PUBLIC_CATALOG_TTL_MS) {
                    return@withLock cached.page
                }
            }
            val raw = fetchPublicJson(PelisJuanitaMarkup.buildSearchApiUrl("%", safePage)) ?: return@withLock null
            val parsed = PelisJuanitaMarkup.parseSearchJson(raw) ?: return@withLock null
            cachePublicRecords(parsed.items)
            publicCatalogCache[safePage] = CachedSearchPage(parsed, System.currentTimeMillis())
            parsed
        }
    }

    private suspend fun lookupPublicRecord(slug: String, exactOnly: Boolean = false): PelisJuanitaSearchRecord? {
        val words = slug.split('-').map { it.trim() }.filter { it.isNotEmpty() }
        val fullQuery = words.joinToString(" ").ifEmpty { slug }
        val queries = buildList {
            add(fullQuery)
            val longest = words.filter { it.length >= 4 }.maxByOrNull { it.length }
            if (longest != null && !longest.equals(fullQuery, ignoreCase = true)) {
                add(longest)
            }
            val first = words.firstOrNull()
            if (first != null && !first.equals(fullQuery, ignoreCase = true) && !first.equals(longest, ignoreCase = true)) {
                add(first)
            }
        }
        var firstAny: PelisJuanitaSearchRecord? = null
        for (q in queries) {
            val raw = fetchPublicJson(PelisJuanitaMarkup.buildSearchApiUrl(q, 1)) ?: continue
            val parsed = PelisJuanitaMarkup.parseSearchJson(raw) ?: continue
            cachePublicRecords(parsed.items)
            val exact = parsed.items.firstOrNull { it.slug.equals(slug, ignoreCase = true) }
            if (exact != null) return exact
            if (!exactOnly && firstAny == null && q == fullQuery) {
                firstAny = parsed.items.firstOrNull()
            }
        }
        return if (exactOnly) null else firstAny
    }

    private fun toSearchResponse(card: PelisJuanitaCatalogCard): SearchResponse {
        val tvType = when (card.kind) {
            PelisJuanitaItemKind.Movie -> TvType.Movie
            PelisJuanitaItemKind.Series, PelisJuanitaItemKind.Episode -> TvType.TvSeries
        }
        return if (tvType == TvType.TvSeries) {
            newTvSeriesSearchResponse(card.title, card.url, TvType.TvSeries) {
                this.posterUrl = card.posterUrl
                this.year = card.year
                this.score = Score.from10(card.rating)
            }
        } else {
            newMovieSearchResponse(card.title, card.url, TvType.Movie) {
                this.posterUrl = card.posterUrl
                this.year = card.year
                this.score = Score.from10(card.rating)
            }
        }
    }

    private fun toSearchResponse(rec: PelisJuanitaSearchRecord): SearchResponse {
        return if (rec.kind == PelisJuanitaItemKind.Series) {
            newTvSeriesSearchResponse(rec.title, rec.url, TvType.TvSeries) {
                this.posterUrl = rec.posterUrl
                this.year = rec.year
                this.score = Score.from10(rec.rating)
            }
        } else {
            newMovieSearchResponse(rec.title, rec.url, TvType.Movie) {
                this.posterUrl = rec.posterUrl
                this.year = rec.year
                this.score = Score.from10(rec.rating)
            }
        }
    }

    /** Fila vacía: mejor una sección sin resultados que un error de carga en la portada. */
    private fun emptyHomePage(request: MainPageRequest): HomePageResponse =
        newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = emptyList(),
                isHorizontalImages = request.horizontalImages,
            ),
            hasNext = false,
        )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        // Una fila vacía casi siempre es un 429 pasajero del backend: se reintenta una vez
        // en vez de dejar el hueco en la portada.
        val first = loadHomePage(page, request)
        if (first != null && first.items.any { it.list.isNotEmpty() }) return first
        if (page != 1) return first
        // Tres intentos con espera creciente: el 429 del backend suele durar unos segundos.
        var best = first
        for (waitMs in listOf(1_500L, 4_000L)) {
            delay(waitMs)
            val attempt = loadHomePage(page, request)
            if (attempt != null && attempt.items.any { it.list.isNotEmpty() }) return attempt
            if (attempt != null && best == null) best = attempt
        }
        return best
    }

    private suspend fun loadHomePage(page: Int, request: MainPageRequest): HomePageResponse? {
        val plan = homeSectionPlan(request.data)

        // 1) API de la app con pj_token (sin verificación humana)
        val appPage = plan?.let { fetchAppCatalogSection(it, page) }
        if (appPage != null && appPage.items.isNotEmpty()) {
            return newHomePageResponse(
                list = HomePageList(
                    name = request.name,
                    list = appPage.items.filter { includeInCatalog(it.slug) }.map(::toSearchResponse),
                    isHorizontalImages = request.horizontalImages,
                ),
                hasNext = appPage.hasNext,
            )
        }

        val req = PelisJuanitaMarkup.buildCatalogRequest(request.data, page)
        val referer = if (req.isMovies) "$mainUrl/movies/" else "$mainUrl/series/"
        val fetched = fetchSite(
            url = req.url,
            referer = referer,
            postForm = req.postForm,
            isAjax = true,
            useCache = true,
        )
        if (!fetched.gated && fetched.code in 200..299 && fetched.text.isNotBlank()) {
            val parsed = PelisJuanitaMarkup.parseCatalogHtml(
                fetched.text,
                currentPage = page,
                isRecentEpisodes = req.isRecentEpisodes,
            )
            if (parsed.items.isNotEmpty()) {
                return newHomePageResponse(
                    list = HomePageList(
                        name = request.name,
                        list = parsed.items.filter { includeInCatalogUrl(it.url) }.map(::toSearchResponse),
                        isHorizontalImages = request.horizontalImages,
                    ),
                    hasNext = parsed.hasNext,
                )
            }
        }

        // Respaldo público (/tv/app/buscar.php). Solo vale para las filas generales: en las
        // temáticas el catálogo público no respeta el filtro pedido (serían «los mismos títulos
        // de siempre»), así que se descartan los que no coincidan con el género y se oculta la
        // fila si no queda nada.
        // Sin catálogo público (red, 429, gate) se devuelve la fila vacía en vez de null:
        // null hacía que CloudStream mostrara un error de carga en esa sección.
        val publicPage = fetchPublicCatalogPage(page) ?: return emptyHomePage(request)
        val wantSeries = !req.isMovies
        val base = if (wantSeries) {
            fetchPublicSeriesItems(page, publicPage)
        } else {
            val movies = publicPage.items.filter { it.kind == PelisJuanitaItemKind.Movie }
            movies.ifEmpty { publicPage.items }
        }
        val matchesPlan: (PelisJuanitaSearchRecord) -> Boolean = { record ->
            when {
                plan == null || !plan.filtered -> true
                plan.genreToken == null -> false
                else -> record.genres.any { normalizeFilterValue(it).contains(plan.genreToken) }
            }
        }
        val filtered = base.filter(matchesPlan)
        if (filtered.isEmpty() && plan?.filtered == true) return emptyHomePage(request)

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = filtered.filter { includeInCatalogUrl(it.url) }.map(::toSearchResponse),
                isHorizontalImages = request.horizontalImages,
            ),
            hasNext = if (wantSeries) filtered.isNotEmpty() else publicPage.hasNext,
        )
    }

    private suspend fun fetchPublicSeriesItems(
        requestedPage: Int,
        firstPage: PelisJuanitaSearchResultPage,
    ): List<PelisJuanitaSearchRecord> {
        publicSeriesCache[requestedPage]?.let { (storedAt, cached) ->
            if (System.currentTimeMillis() - storedAt < PUBLIC_CATALOG_TTL_MS) return cached
        }
        val resolved = resolvePublicSeriesItems(
            requestedPage = requestedPage,
            direct = firstPage.items.filter { it.kind == PelisJuanitaItemKind.Series },
            total = firstPage.totalPages,
        )
        if (resolved.isNotEmpty()) {
            publicSeriesCache[requestedPage] = System.currentTimeMillis() to resolved
        }
        return resolved
    }

    private suspend fun resolvePublicSeriesItems(
        requestedPage: Int,
        direct: List<PelisJuanitaSearchRecord>,
        total: Int,
    ): List<PelisJuanitaSearchRecord> {
        if (direct.isNotEmpty()) return direct
        if (total <= 1) return emptyList()

        // buscar.php lists movies first (~75-85% of pages) and series toward the end; start from the tail.
        val probePages = listOf(
            (total - requestedPage + 1).coerceIn(1, total),
            ((total * 5) / 6 + requestedPage - 1).coerceIn(1, total),
            ((total * 3) / 4 + requestedPage - 1).coerceIn(1, total),
            (requestedPage + 10).coerceIn(1, total),
        ).distinct()

        for (p in probePages) {
            val candidate = fetchPublicCatalogPage(p)?.items?.filter { it.kind == PelisJuanitaItemKind.Series }.orEmpty()
            if (candidate.isNotEmpty()) return candidate
        }
        return emptyList()
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val trimmed = PelisJuanitaMarkup.normalizeSearchQuery(query)
        if (trimmed.isEmpty()) return null

        // 1) Buscar en la API de la app (buscar.php firmado con pj_token)
        val appResult = withAppApi { api ->
            runCatching { api.search(trimmed, page) }.getOrNull()
        }?.takeIf { it.items.isNotEmpty() || !sessionStore.read().hasPhpSession() }
        if (appResult != null) {
            return newSearchResponseList(
                list = appResult.items.filter { includeInCatalog(it.slug) }.map(::toSearchResponse),
                hasNext = appResult.hasNext,
            )
        }

        val rawJson = fetchPublicJson(PelisJuanitaMarkup.buildSearchApiUrl(trimmed, page))
        val jsonPage = rawJson?.let { PelisJuanitaMarkup.parseSearchJson(it) }
        if (jsonPage != null && (jsonPage.items.isNotEmpty() || !sessionStore.read().hasPhpSession())) {
            cachePublicRecords(jsonPage.items)
            return newSearchResponseList(
                list = jsonPage.items.filter { includeInCatalog(it.slug) }.map(::toSearchResponse),
                hasNext = jsonPage.hasNext,
            )
        }

        // Fallback to authenticated HTML search if buscar.php is unavailable or returned empty
        if (sessionStore.read().hasPhpSession()) {
            val unifiedAjax = fetchSite(
                PelisJuanitaMarkup.buildUnifiedSearchAjaxUrl(trimmed, page),
                "$mainUrl/movies/",
                isAjax = true,
            )
            val unifiedParsed = if (!unifiedAjax.gated && unifiedAjax.text.isNotBlank()) {
                PelisJuanitaMarkup.parseCatalogHtml(unifiedAjax.text, page)
            } else {
                null
            }
            if (unifiedParsed != null && unifiedParsed.items.isNotEmpty()) {
                return newSearchResponseList(
                    unifiedParsed.items.filter { includeInCatalogUrl(it.url) }.map(::toSearchResponse),
                    hasNext = unifiedParsed.hasNext,
                )
            }

            val searchPageRes = fetchSite(
                PelisJuanitaMarkup.buildSearchPageUrl(trimmed, page),
                "$mainUrl/movies/",
                isAjax = false,
            )
            val searchPageParsed = if (!searchPageRes.gated && searchPageRes.text.isNotBlank()) {
                PelisJuanitaMarkup.parseCatalogHtml(searchPageRes.text, page)
            } else {
                null
            }
            if (searchPageParsed != null && searchPageParsed.items.isNotEmpty()) {
                return newSearchResponseList(
                    searchPageParsed.items.filter { includeInCatalogUrl(it.url) }.map(::toSearchResponse),
                    hasNext = searchPageParsed.hasNext,
                )
            }

            val (mRes, sRes) = coroutineScope {
                val m = async {
                    fetchSite(PelisJuanitaMarkup.buildMovieSearchAjaxUrl(trimmed, page), "$mainUrl/movies/", isAjax = true)
                }
                val s = async {
                    fetchSite(PelisJuanitaMarkup.buildSeriesSearchAjaxUrl(trimmed, page), "$mainUrl/series/", isAjax = true)
                }
                m.await() to s.await()
            }
            val cards = buildList {
                if (!mRes.gated && mRes.text.isNotBlank()) addAll(PelisJuanitaMarkup.parseCatalogHtml(mRes.text, page).items)
                if (!sRes.gated && sRes.text.isNotBlank()) addAll(PelisJuanitaMarkup.parseCatalogHtml(sRes.text, page).items)
            }.distinctBy { it.url }
            val hasMore = (mRes.text.isNotBlank() && PelisJuanitaMarkup.parseCatalogHtml(mRes.text, page).hasNext) ||
                (sRes.text.isNotBlank() && PelisJuanitaMarkup.parseCatalogHtml(sRes.text, page).hasNext)
            if (cards.isNotEmpty() || jsonPage == null) {
                return newSearchResponseList(
                    cards.filter { includeInCatalogUrl(it.url) }.map(::toSearchResponse),
                    hasNext = hasMore,
                )
            }
        }

        if (jsonPage != null) {
            return newSearchResponseList(emptyList(), hasNext = false)
        }
        return null
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? =
        search(query, 1)?.items

    private suspend fun resolveMovieIdAndShell(slug: String, fetchShellIfMissing: Boolean): Pair<Long?, FetchedSitePage?> {
        val cached = movieIdCache[slug]
        if (cached != null && cached > 0) return cached to null

        val pub = lookupPublicRecord(slug, exactOnly = true)
        if (pub != null && pub.id > 0) {
            movieIdCache[slug] = pub.id
            return pub.id to null
        }

        if (!fetchShellIfMissing) return null to null
        val shell = fetchSite(
            url = PelisJuanitaMarkup.buildMovieShellUrl(slug),
            referer = "$mainUrl/movies/",
            isAjax = false,
        )
        if (shell.gated) {
            throw ErrorLoadingException(verificationMessage())
        }
        val extracted = PelisJuanitaMarkup.extractMovieIdFromShell(shell.text)
        if (extracted != null && extracted > 0) {
            movieIdCache[slug] = extracted
        }
        return extracted to shell
    }

    // ------------------------------------------------------------ App API load builders

    private fun JsonNode?.textOr(field: String): String =
        this?.get(field)?.asText("")?.trim().orEmpty()

    private fun JsonNode?.intOrApp(field: String): Int? =
        this?.get(field)?.asText("")?.trim()?.toIntOrNull()

    private fun JsonNode?.doubleOrApp(field: String): Double? =
        this?.get(field)?.asText("")?.trim()?.replace(',', '.')?.toDoubleOrNull()

    private fun appYear(detail: com.fasterxml.jackson.databind.JsonNode?): Int? =
        detail.textOr("año").ifBlank { detail.textOr("anio") }
            .let { Regex("""\b(19\d{2}|20\d{2})\b""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }

    private suspend fun buildMovieLoadResponseFromApp(
        api: PelisJuanitaAppApi,
        slug: String,
        publicUrl: String,
    ): LoadResponse? {
        val detail = api.fetchMovieDetail(slug) ?: return null
        rememberAdultFlag(slug, detail)
        val title = detail.textOr("titulo").ifBlank { detail.textOr("titulo2") }
        if (title.isBlank()) return null
        val genres = detail.textOr("genero").split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
        val actors = detail.textOr("reparto")
            .split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
            .take(20).map { Actor(it, null) }
        return newMovieLoadResponse(title, publicUrl, TvType.Movie, publicUrl) {
            val resolvedPoster = PelisJuanitaMarkup.resolvePosterUrl(detail.get("img_frente")?.asText())
            this.posterUrl = resolvedPoster
            // Igual que en el flujo web: si `img_fondo` viene vacío se usa el póster como fondo.
            this.backgroundPosterUrl = PelisJuanitaMarkup.resolveBackdropUrl(detail.get("img_fondo")?.asText())
                ?: resolvedPoster
            this.plot = detail.textOr("sinopsis").takeIf { it.isNotBlank() }
            this.year = appYear(detail)
            this.duration = detail.intOrApp("duracion")
            this.score = Score.from10(detail.doubleOrApp("votos") ?: detail.doubleOrApp("averageRating"))
            if (genres.isNotEmpty()) this.tags = genres
            if (actors.isNotEmpty()) addActors(actors)
            detail.textOr("trailer").takeIf { it.isNotBlank() }?.let { addTrailer(it) }
        }
    }

    private suspend fun buildSeriesLoadResponseFromApp(
        api: PelisJuanitaAppApi,
        slug: String,
    ): LoadResponse? {
        val detail = api.fetchSeriesDetail(slug) ?: return null
        rememberAdultFlag(slug, detail)
        val title = detail.textOr("nombre")
        if (title.isBlank()) return null
        val seasonsCount = detail.intOrApp("temporadas")?.coerceIn(1, 40) ?: 1
        val episodes = Collections.synchronizedList(mutableListOf<Episode>())
        val missingSeasons = Collections.synchronizedList(mutableListOf<Int>())

        val cachedSeasons = seasonEpisodesCache.getOrPut(slug) { ConcurrentHashMap() }

        fun appendNodes(season: Int, nodes: List<JsonNode>) {
            for (node in nodes) {
                val epNum = node.textOr("enum").toIntOrNull() ?: continue
                val sNum = node.textOr("snum").toIntOrNull() ?: season
                val epTitle = node.textOr("titulo").ifBlank { "Episodio $epNum" }
                val epUrl = "${PelisJuanitaMarkup.MAIN_URL}/series/ver-serie/$slug/" +
                    "${sNum.toString().padStart(2, '0')}x${epNum.toString().padStart(2, '0')}"
                val air = node.textOr("air_date").takeIf { it.isNotBlank() }
                val epPoster = node.get("img_frente")?.asText()
                    ?.let { PelisJuanitaMarkup.resolvePosterUrl(it) }
                episodes.add(
                    newEpisode(epUrl) {
                        this.name = epTitle
                        this.season = sNum
                        this.episode = epNum
                        this.runTime = node.intOrApp("duracion")
                        this.description = node.textOr("sinopsis").takeIf { it.isNotBlank() }
                        this.posterUrl = epPoster
                        air?.let { a -> this.addDate(a, "yyyy-MM-dd") }
                    },
                )
            }
        }
        // Presupuesto acotado: CloudStream corta `load` a los 45 s, así que las temporadas se
        // piden con un tope propio y se entrega lo que llegue (mejor serie parcial que Timeout).
        withTimeoutOrNull(SERIES_EPISODES_BUDGET_MS) {
            coroutineScope {
                (1..seasonsCount).map { season ->
                async(Dispatchers.IO) {
                    seasonGate.withPermit {
                        // Una temporada que falle (404, 429, 503) no debe tumbar la serie entera:
                        // antes, una sola excepción hacía que se perdiera todo y el provider cayera
                        // al HTML, que responde 403 y mostraba el mensaje de «requiere verificación».
                        cachedSeasons[season]?.let { cached ->
                            appendNodes(season, cached)
                            return@withPermit
                        }
                        val nodes = runCatching { api.fetchSeasonEpisodes(slug, season) }
                            .getOrElse { t ->
                                PelisJuanitaVidsrcDiag.log(
                                    "serie $slug T$season sin episodios: ${t.message?.take(70)}",
                                )
                                emptyList()
                            }
                        if (nodes.isEmpty()) {
                            missingSeasons.add(season)
                        } else {
                            cachedSeasons[season] = nodes
                            appendNodes(season, nodes)
                        }
                        }
                    }
                }.awaitAll()
            }
        }
        // Segunda pasada para las temporadas que el backend limitó en la ráfaga: de una en una
        // y con pausa, que es cuando el 429 desaparece. Se entrega antes de agotar el tope.
        if (missingSeasons.isNotEmpty() && missingSeasons.size < seasonsCount) {
            val recovered = Collections.synchronizedList(mutableListOf<Int>())
            withTimeoutOrNull(SERIES_RETRY_BUDGET_MS) {
                for (season in missingSeasons.sorted()) {
                    val nodes = runCatching { api.fetchSeasonEpisodes(slug, season) }
                        .getOrNull().orEmpty()
                    if (nodes.isNotEmpty()) {
                        cachedSeasons[season] = nodes
                        appendNodes(season, nodes)
                        recovered.add(season)
                    }
                    delay(1_000)
                }
            }
            PelisJuanitaVidsrcDiag.log(
                "serie $slug reintento temporadas=${missingSeasons.size} recuperadas=${recovered.size}",
            )
        }
        PelisJuanitaVidsrcDiag.log("serie $slug episodios=${episodes.size} de $seasonsCount temporadas")
        if (episodes.isEmpty()) return null
        val parentUrl = "${PelisJuanitaMarkup.MAIN_URL}/series/ver-serie/$slug"
        val genres = detail.textOr("genero").split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
        val actors = detail.textOr("reparto")
            .split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
            .take(20).map { Actor(it, null) }
        val sorted = episodes
            .distinctBy { it.season to it.episode }
            .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
        return newTvSeriesLoadResponse(title, parentUrl, TvType.TvSeries, sorted) {
            val resolvedPoster = PelisJuanitaMarkup.resolvePosterUrl(detail.get("img_frente")?.asText())
            this.posterUrl = resolvedPoster
            // Igual que en el flujo web: si `img_fondo` viene vacío se usa el póster como fondo.
            this.backgroundPosterUrl = PelisJuanitaMarkup.resolveBackdropUrl(detail.get("img_fondo")?.asText())
                ?: resolvedPoster
            this.plot = detail.textOr("sinopsis").takeIf { it.isNotBlank() }
            this.year = appYear(detail)
            this.score = Score.from10(detail.doubleOrApp("votos") ?: detail.doubleOrApp("averageRating"))
            if (genres.isNotEmpty()) this.tags = genres
            if (actors.isNotEmpty()) addActors(actors)
            detail.textOr("trailer").takeIf { it.isNotBlank() }?.let { addTrailer(it) }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val normalizedUrl = PelisJuanitaMarkup.resolveSiteUrl(url) ?: return null
        val target = PelisJuanitaMarkup.parseTargetUrl(normalizedUrl) ?: return null

        if (target.isSeries) {
            // 1) API de la app (pj_token): detalle y episodios sin verificación humana
            withAppApi { api -> buildSeriesLoadResponseFromApp(api, target.slug) }?.let { return it }

            val parentUrl = target.parentSeriesUrl
            val shellRes = fetchSite(
                url = PelisJuanitaMarkup.buildSerieShellUrl(target.slug),
                referer = "$mainUrl/series/",
                isAjax = false,
            )
            if (shellRes.gated) {
                throw ErrorLoadingException(verificationMessage())
            }

            val shellId = PelisJuanitaMarkup.extractSeriesIdFromShell(shellRes.text)
            val cachedId = seriesIdCache[target.slug]
            val publicRec = if (shellId == null || cachedId == null) lookupPublicRecord(target.slug, exactOnly = true) else null
            val serieId = shellId ?: cachedId ?: publicRec?.id
            if (serieId != null && serieId > 0) {
                seriesIdCache[target.slug] = serieId
            }

            val initSeason = target.season ?: 1
            val initEpisode = target.episode ?: 1
            var infoRes = fetchSite(
                url = PelisJuanitaMarkup.buildSerieInfoEpisodeUrl(target.slug, initSeason, initEpisode, serieId),
                referer = parentUrl,
                isAjax = true,
            )
            if (infoRes.gated) {
                throw ErrorLoadingException(verificationMessage())
            }

            var detail = PelisJuanitaMarkup.parseSeriesDetailHtml(infoRes.text, parentUrl)
            if (detail == null) {
                val seasonModeRes = fetchSite(
                    url = PelisJuanitaMarkup.buildSerieInfoSeasonModeUrl(target.slug, initSeason, serieId),
                    referer = parentUrl,
                    isAjax = true,
                )
                if (seasonModeRes.gated) {
                    throw ErrorLoadingException(verificationMessage())
                }
                if (seasonModeRes.text.isNotBlank()) {
                    detail = PelisJuanitaMarkup.parseSeriesDetailHtml(seasonModeRes.text, parentUrl)
                    if (detail != null) infoRes = seasonModeRes
                }
            }
            if (detail == null && shellRes.text.isNotBlank()) {
                detail = PelisJuanitaMarkup.parseSeriesDetailHtml(shellRes.text, parentUrl)
            }
            if (detail == null) {
                if (infoRes.code == 403 || infoRes.code == 503 || infoRes.text.isBlank()) {
                    throw ErrorLoadingException(verificationMessage())
                }
                return null
            }

            val allEpisodes = Collections.synchronizedList(detail.episodes.toMutableList())
            val knownSeasons = linkedSetOf<Int>().apply {
                addAll(detail.seasons)
                add(detail.currentSeason.coerceAtLeast(1))
                if (initSeason > 0) add(initSeason)
                publicRec?.seasonsCount?.let { sc ->
                    for (s in 1..sc.coerceAtMost(40)) add(s)
                }
            }.sorted()

            // Always fetch every season whose episodes are absent (including currentSeason when #ulTemporada awaits cargarEpisodiosDeTemporada).
            val missingSeasons = knownSeasons.filter { s -> allEpisodes.none { it.season == s } }
            if (missingSeasons.isNotEmpty()) {
                coroutineScope {
                    missingSeasons.map { seasonNum ->
                        async(Dispatchers.IO) {
                            seasonGate.withPermit {
                                val sRes = fetchSite(
                                    url = PelisJuanitaMarkup.buildSerieInfoSeasonUrl(
                                        target.slug,
                                        seasonNum,
                                        detail.currentSeason,
                                        detail.currentEpisode,
                                        serieId,
                                    ),
                                    referer = parentUrl,
                                    isAjax = true,
                                )
                                var seasonEpisodes = if (!sRes.gated && sRes.text.isNotBlank()) {
                                    PelisJuanitaMarkup.parseSeasonEpisodesHtml(sRes.text, target.slug, defaultSeason = seasonNum)
                                } else {
                                    emptyList()
                                }
                                if (seasonEpisodes.isEmpty() && !sRes.gated) {
                                    val epFallback = fetchSite(
                                        url = PelisJuanitaMarkup.buildSerieInfoEpisodeUrl(target.slug, seasonNum, 1, serieId),
                                        referer = parentUrl,
                                        isAjax = true,
                                    )
                                    if (!epFallback.gated && epFallback.text.isNotBlank()) {
                                        seasonEpisodes = PelisJuanitaMarkup.parseSeasonEpisodesHtml(
                                            epFallback.text,
                                            target.slug,
                                            defaultSeason = seasonNum,
                                        )
                                    }
                                }
                                if (seasonEpisodes.isNotEmpty()) {
                                    allEpisodes.addAll(seasonEpisodes)
                                }
                            }
                        }
                    }.awaitAll()
                }
            }

            val sortedEpisodes = allEpisodes
                .distinctBy { it.season to it.episode }
                .sortedWith(compareBy({ it.season }, { it.episode }))
                .map { ep ->
                    newEpisode(ep.url) {
                        this.name = ep.title
                        this.season = ep.season
                        this.episode = ep.episode
                        this.runTime = ep.runtimeMinutes
                        this.description = ep.description
                        ep.releaseDate?.let { this.addDate(it, "dd/MM/yyyy") }
                    }
                }

            if (sortedEpisodes.isEmpty() && (infoRes.code !in 200..299 || infoRes.text.isBlank())) {
                throw ErrorLoadingException(verificationMessage())
            }

            return newTvSeriesLoadResponse(detail.title, parentUrl, TvType.TvSeries, sortedEpisodes) {
                val resolvedPoster = detail.posterUrl ?: publicRec?.posterUrl
                this.posterUrl = resolvedPoster
                this.backgroundPosterUrl = detail.backdropUrl ?: publicRec?.backdropUrl ?: resolvedPoster
                this.plot = detail.synopsis
                this.year = detail.year
                this.duration = detail.durationMinutes
                this.score = Score.from10(detail.rating)
                if (detail.genres.isNotEmpty()) this.tags = detail.genres
                if (detail.actors.isNotEmpty()) {
                    addActors(detail.actors.map { Actor(it.name, it.imageUrl) })
                }
                if (detail.recommendations.isNotEmpty()) {
                    this.recommendations = detail.recommendations.map(::toSearchResponse)
                }
                detail.trailerUrl?.let { addTrailer(it) }
            }
        }

        // Movie
        // 1) API de la app (pj_token): detalle completo sin verificación humana
        withAppApi { api -> buildMovieLoadResponseFromApp(api, target.slug, target.publicUrl) }?.let { return it }

        val hasSession = sessionStore.read().hasPhpSession()
        val (movieId, initialShell) = if (hasSession) {
            resolveMovieIdAndShell(target.slug, fetchShellIfMissing = true)
        } else {
            movieIdCache[target.slug] to null
        }
        var movieShell = initialShell
        var movieRes = fetchSite(
            url = PelisJuanitaMarkup.buildMovieInfoUrl(target.slug, movieId),
            referer = target.publicUrl,
            isAjax = true,
        )
        var detail = if (!movieRes.gated && movieRes.text.isNotBlank()) {
            PelisJuanitaMarkup.parseMovieDetailHtml(movieRes.text, target.publicUrl)
                ?: movieShell?.text?.takeIf { it.isNotBlank() }?.let { PelisJuanitaMarkup.parseMovieDetailHtml(it, target.publicUrl) }
        } else {
            null
        }
        if (hasSession && detail == null) {
            if (movieShell == null) {
                movieShell = fetchSite(
                    url = PelisJuanitaMarkup.buildMovieShellUrl(target.slug),
                    referer = "$mainUrl/movies/",
                    isAjax = false,
                    useCache = false,
                )
                if (movieShell.gated) {
                    throw ErrorLoadingException(verificationMessage())
                }
                val shellId = PelisJuanitaMarkup.extractMovieIdFromShell(movieShell.text)
                if (shellId != null && shellId > 0) {
                    movieIdCache[target.slug] = shellId
                    if (shellId != movieId || movieRes.gated || movieRes.code !in 200..299 || movieRes.text.isBlank()) {
                        movieRes = fetchSite(
                            url = PelisJuanitaMarkup.buildMovieInfoUrl(target.slug, shellId),
                            referer = target.publicUrl,
                            isAjax = true,
                            useCache = false,
                        )
                    }
                } else if (movieRes.gated || movieRes.code == 403 || movieRes.code == 503) {
                    movieRes = fetchSite(
                        url = PelisJuanitaMarkup.buildMovieInfoUrl(target.slug, movieId),
                        referer = target.publicUrl,
                        isAjax = true,
                        useCache = false,
                    )
                }
                if (!movieRes.gated && movieRes.text.isNotBlank()) {
                    detail = PelisJuanitaMarkup.parseMovieDetailHtml(movieRes.text, target.publicUrl)
                }
                if (detail == null && !movieShell.gated && movieShell.text.isNotBlank()) {
                    detail = PelisJuanitaMarkup.parseMovieDetailHtml(movieShell.text, target.publicUrl)
                }
            }
            if (detail == null && (movieRes.gated || movieRes.code == 403 || movieRes.code == 503 || movieRes.text.isBlank())) {
                throw ErrorLoadingException(verificationMessage())
            }
        }
        if (detail != null) {
            val fallbackRec = if (detail.backdropUrl == null || detail.posterUrl == null) {
                lookupPublicRecord(target.slug)
            } else {
                null
            }
            val resolvedPoster = detail.posterUrl ?: fallbackRec?.posterUrl
            return newMovieLoadResponse(detail.title, target.publicUrl, TvType.Movie, target.publicUrl) {
                this.posterUrl = resolvedPoster
                this.backgroundPosterUrl = detail.backdropUrl ?: fallbackRec?.backdropUrl ?: resolvedPoster
                this.plot = detail.synopsis
                this.year = detail.year
                this.duration = detail.durationMinutes
                this.score = Score.from10(detail.rating)
                if (detail.genres.isNotEmpty()) this.tags = detail.genres
                if (detail.actors.isNotEmpty()) {
                    addActors(detail.actors.map { Actor(it.name, it.imageUrl) })
                }
                if (detail.recommendations.isNotEmpty()) {
                    this.recommendations = detail.recommendations.map(::toSearchResponse)
                }
                detail.trailerUrl?.let { addTrailer(it) }
            }
        }

        // Unverified movie fallback from public /tv/app/buscar.php metadata
        val rec = lookupPublicRecord(target.slug)
            ?: throw ErrorLoadingException(verificationMessage())
        return newMovieLoadResponse(rec.title, target.publicUrl, TvType.Movie, target.publicUrl) {
            this.posterUrl = rec.posterUrl
            this.backgroundPosterUrl = rec.backdropUrl ?: rec.posterUrl
            this.plot = rec.synopsis
            this.year = rec.year
            this.score = Score.from10(rec.rating)
            if (rec.genres.isNotEmpty()) this.tags = rec.genres
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        if (!PelisJuanitaMarkup.isSiteUrl(data)) {
            val links = resolveSingleSource(
                PelisJuanitaStreamSource(
                    serverName = "",
                    languageLabel = "Latino",
                    qualityLabel = "HD",
                    url = data,
                ),
                subtitleCallback,
            )
            links.forEach(callback)
            return links.isNotEmpty()
        }

        val target = PelisJuanitaMarkup.parseTargetUrl(data) ?: return false

        // 1) API de la app (pj_token): lista de servidores cifrada, sin verificación humana
        val appSources = withAppApi { api ->
            if (target.isSeries) {
                api.fetchEpisodeServers(target.slug, target.season ?: 1, target.episode ?: 1)
            } else {
                api.fetchMovieServers(target.slug)
            }
        }
        PelisJuanitaVidsrcDiag.log(
            "loadLinks target=${target.slug} serie=${target.isSeries} appSources=${appSources?.size} " +
                "urls=${appSources?.take(3)?.joinToString(" , ") { it.serverName + ":" + it.url.take(50) }}",
        )
        if (!appSources.isNullOrEmpty()) {
            return resolveAndEmitSources(appSources, subtitleCallback, callback)
        }

        var infoRes = if (target.isSeries) {
            val season = target.season ?: 1
            val episode = target.episode ?: 1
            var serieId = seriesIdCache[target.slug]
            if (serieId == null) {
                val shell = fetchSite(PelisJuanitaMarkup.buildSerieShellUrl(target.slug), "$mainUrl/series/")
                if (shell.gated) throw ErrorLoadingException(verificationMessage())
                serieId = PelisJuanitaMarkup.extractSeriesIdFromShell(shell.text)
                    ?: lookupPublicRecord(target.slug, exactOnly = true)?.id
                if (serieId != null && serieId > 0) seriesIdCache[target.slug] = serieId
            }
            fetchSite(
                url = PelisJuanitaMarkup.buildSerieInfoEpisodeUrl(target.slug, season, episode, serieId),
                referer = target.publicUrl,
                isAjax = true,
                useCache = true,
            )
        } else {
            val (movieId, _) = resolveMovieIdAndShell(target.slug, fetchShellIfMissing = sessionStore.read().hasPhpSession())
            fetchSite(
                url = PelisJuanitaMarkup.buildMovieInfoUrl(target.slug, movieId),
                referer = target.publicUrl,
                isAjax = true,
                useCache = true,
            )
        }

        if (infoRes.gated || infoRes.code == 403 || infoRes.code == 503) {
            throw ErrorLoadingException(verificationMessage())
        }

        var rawSources = PelisJuanitaMarkup.parseStreamSourcesHtml(infoRes.text)
        if (rawSources.isEmpty() && target.isSeries) {
            val season = target.season ?: 1
            val episode = target.episode ?: 1
            val serieShell = fetchSite(
                url = PelisJuanitaMarkup.buildSerieShellUrl(target.slug),
                referer = "$mainUrl/series/",
                isAjax = false,
                useCache = false,
            )
            if (serieShell.gated) {
                throw ErrorLoadingException(verificationMessage())
            }
            val shellId = PelisJuanitaMarkup.extractSeriesIdFromShell(serieShell.text)
                ?: seriesIdCache[target.slug]
                ?: lookupPublicRecord(target.slug, exactOnly = true)?.id
            if (shellId != null && shellId > 0) {
                seriesIdCache[target.slug] = shellId
            }
            infoRes = fetchSite(
                url = PelisJuanitaMarkup.buildSerieInfoEpisodeUrl(target.slug, season, episode, shellId),
                referer = target.publicUrl,
                isAjax = true,
                useCache = false,
            )
            if (infoRes.gated || infoRes.code == 403 || infoRes.code == 503) {
                throw ErrorLoadingException(verificationMessage())
            }
            rawSources = PelisJuanitaMarkup.parseStreamSourcesHtml(infoRes.text)
            if (rawSources.isEmpty() && serieShell.text.isNotBlank()) {
                rawSources = PelisJuanitaMarkup.parseStreamSourcesHtml(serieShell.text)
            }
        }
        if (rawSources.isEmpty() && !target.isSeries) {
            val movieShell = fetchSite(
                url = PelisJuanitaMarkup.buildMovieShellUrl(target.slug),
                referer = "$mainUrl/movies/",
                isAjax = false,
                useCache = false,
            )
            if (movieShell.gated) {
                throw ErrorLoadingException(verificationMessage())
            }
            val shellId = PelisJuanitaMarkup.extractMovieIdFromShell(movieShell.text)
                ?: movieIdCache[target.slug]
                ?: lookupPublicRecord(target.slug, exactOnly = true)?.id
            if (shellId != null && shellId > 0) {
                movieIdCache[target.slug] = shellId
            }
            infoRes = fetchSite(
                url = PelisJuanitaMarkup.buildMovieInfoUrl(target.slug, shellId),
                referer = target.publicUrl,
                isAjax = true,
                useCache = false,
            )
            if (infoRes.gated || infoRes.code == 403 || infoRes.code == 503) {
                throw ErrorLoadingException(verificationMessage())
            }
            rawSources = PelisJuanitaMarkup.parseStreamSourcesHtml(infoRes.text)
            if (rawSources.isEmpty() && movieShell.text.isNotBlank()) {
                rawSources = PelisJuanitaMarkup.parseStreamSourcesHtml(movieShell.text)
            }
        }
        if (rawSources.isEmpty()) return false

        return resolveAndEmitSources(rawSources, subtitleCallback, callback)
    }

    /** Deduplica, prioriza por idioma/servidor y resuelve en paralelo todas las fuentes. */
    private suspend fun resolveAndEmitSources(
        rawSources: List<PelisJuanitaStreamSource>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val langPriority = mapOf("Latino" to 0, "Español" to 1, "Subtitulado" to 2)
        val serverPriority = mapOf(
            "vimeus" to 0,
            "fastserver" to 1,
            "earnvids" to 2,
            "vidhide" to 2,
            "streamwish" to 3,
            "voe" to 4,
            "vidsrc" to 4,
            "vidara" to 5,
            "lulustream" to 6,
            "savefiles" to 7,
            "byse" to 8,
            "mixdrop" to 9,
            "dood" to 80,
            "waaw" to 90,
        )

        val orderedSources = rawSources
            .distinctBy { it.url }
            .sortedWith(
                compareBy(
                    { langPriority[it.languageLabel] ?: 5 },
                    { serverPriority[it.serverName.lowercase()] ?: 50 },
                ),
            )
            .take(24)

        val emittedCount = java.util.concurrent.atomic.AtomicInteger(0)
        coroutineScope {
            orderedSources.map { source ->
                async(Dispatchers.IO) {
                    linkGate.withPermit {
                        // Vidsrc/vsembed necesitan WebView + Turnstile (~20-35 s); el resto responde antes.
                        val budgetMs = if (isVidsrcSource(source)) 42_000L else 24_000L
                        withTimeoutOrNull(budgetMs) {
                            val links = resolveSingleSource(source, subtitleCallback)
                            for (link in links) {
                                callback(labelExtractorLink(source.languageLabel, source.serverName, source.qualityLabel, link))
                                emittedCount.incrementAndGet()
                            }
                        }
                    }
                }
            }.awaitAll()
        }

        return emittedCount.get() > 0
    }

    private fun isVidsrcSource(source: PelisJuanitaStreamSource): Boolean {
        val url = source.url.lowercase()
        return source.serverName.equals("vidsrc", ignoreCase = true) ||
            url.contains("vidsrc") ||
            url.contains("vsembed") ||
            url.contains("vsrc.")
    }

    private suspend fun resolveSingleSource(
        source: PelisJuanitaStreamSource,
        subtitleCallback: (SubtitleFile) -> Unit,
    ): List<ExtractorLink> {
        val collected = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val sink: (ExtractorLink) -> Unit = { collected.add(it) }
        val referer = "$mainUrl/"
        val lowerUrl = source.url.lowercase()
        val lowerSrv = source.serverName.lowercase()

        try {
            when {
                lowerSrv == "vimeus" || lowerUrl.contains("vimeus.") -> {
                    PelisJuanitaVimeusExtractor().getUrl(source.url, referer, subtitleCallback, sink)
                }
                lowerUrl.contains("vimeos.") -> {
                    PelisJuanitaVimeosExtractor.extract(source.url, referer, "Vimeos", subtitleCallback, sink)
                }
                lowerSrv == "fastserver" || lowerUrl.contains("fortamomar.") -> {
                    if (lowerUrl.contains("seriesplayer")) {
                        PelisJuanitaFastserverSeriesExtractor().getUrl(source.url, referer, subtitleCallback, sink)
                    } else {
                        PelisJuanitaFastserverMoviesExtractor().getUrl(source.url, referer, subtitleCallback, sink)
                    }
                }
                lowerSrv == "voe" || lowerUrl.contains("voe.") || lowerUrl.contains("caseyseemavoid") -> {
                    PelisJuanitaVoeExtractor.extract(source.url, referer, "Voe", subtitleCallback, sink)
                }
                lowerSrv == "earnvids" ||
                    lowerUrl.contains("morencius") ||
                    lowerUrl.contains("callistanise") ||
                    lowerUrl.contains("minochinos") ||
                    lowerUrl.contains("movearnpre") ||
                    lowerUrl.contains("dingtezuni") ||
                    lowerUrl.contains("mivalyo") ||
                    lowerUrl.contains("taylorplayer") ||
                    lowerUrl.contains("vidhide") ||
                    lowerUrl.contains("filelions") ||
                    lowerUrl.contains("peytonepre") ||
                    lowerUrl.contains("smoothpre") ||
                    lowerUrl.contains("dhtpre") ||
                    lowerUrl.contains("ryderjet") -> {
                    PelisJuanitaVidHideExtractor.extract(source.url, referer, "Earnvids", subtitleCallback, sink)
                }
                PelisJuanitaVidSrcSuParser.isVidsrcEmbedUrl(source.url) ||
                    (lowerSrv == "vidsrc" && !lowerUrl.contains("vsembed.com")) -> {
                    // 1) Mirrors del propio reproductor de Vidsrc vía primesrc (JSON abierto, sin
                    //    Turnstile). 2) Sólo si no dan nada, el WebView con el reto de Cloudflare.
                    val isTv = lowerUrl.contains("/embed/tv") || lowerUrl.contains("/tv/")
                    val mirrorOk = !isTv && PelisJuanitaPrimesrcFallback.resolve(
                        tmdbId = PelisJuanitaVidSrcSuParser.tmdbIdOf(source.url),
                        imdbId = PelisJuanitaVidSrcSuParser.imdbIdOf(source.url),
                        subtitleCallback = subtitleCallback,
                        callback = sink,
                    )
                    if (mirrorOk) {
                        // Los enlaces ya están: sólo faltan los subtítulos del embed.
                        PelisJuanitaVidSrcSuExtractor.emitEmbedSubtitles(source.url, referer, subtitleCallback)
                    } else {
                        PelisJuanitaVidSrcSuExtractor.extract(source.url, referer, "Vidsrc", subtitleCallback, sink)
                    }
                }
                lowerSrv == "streamwish" ||
                    lowerUrl.contains("streamwish") ||
                    lowerUrl.contains("hglink") ||
                    lowerUrl.contains("medixiru") ||
                    lowerUrl.contains("vsembed") ||
                    lowerUrl.contains("flaswish") ||
                    lowerUrl.contains("hlswish") ||
                    lowerUrl.contains("playerwish") ||
                    lowerUrl.contains("strwish") ||
                    lowerUrl.contains("dhcplay") -> {
                    PelisJuanitaStreamWishExtractor.extract(source.url, referer, "StreamWish", subtitleCallback, sink)
                }
                lowerSrv == "savefiles" || lowerUrl.contains("savefiles.") -> {
                    PelisJuanitaSavefilesExtractor().getUrl(source.url, referer, subtitleCallback, sink)
                }
                lowerSrv == "lulustream" ||
                    lowerUrl.contains("lulustream") ||
                    lowerUrl.contains("lplaygo") ||
                    lowerUrl.contains("luluvdo") ||
                    lowerUrl.contains("kinoger.pw") -> {
                    PelisJuanitaLplaygoExtractor().getUrl(source.url, referer, subtitleCallback, sink)
                    if (collected.isEmpty()) loadExtractor(source.url, referer, subtitleCallback, sink)
                }
                lowerSrv == "byse" || lowerUrl.contains("byse") || lowerUrl.contains("n1mwq.org") -> {
                    PelisJuanitaByseExtractor().getUrl(source.url, referer, subtitleCallback, sink)
                    if (collected.isEmpty()) loadExtractor(source.url, referer, subtitleCallback, sink)
                }
                lowerSrv == "mixdrop" || lowerUrl.contains("mixdrop") || lowerUrl.contains("mxdrop") -> {
                    PelisJuanitaMixDropTopExtractor.extract(source.url, referer, "MixDrop", subtitleCallback, sink)
                    if (collected.isEmpty()) {
                        loadExtractor(source.url, referer, subtitleCallback, sink)
                    }
                }
                lowerSrv == "vidara" || lowerUrl.contains("vidara") || lowerUrl.contains("oisauh") -> {
                    PelisJuanitaVidaraExtractor.extract(source.url, referer, "Vidara", subtitleCallback, sink)
                    if (collected.isEmpty()) {
                        loadExtractor(source.url, referer, subtitleCallback, sink)
                    }
                }
                else -> {
                    loadExtractor(source.url, referer, subtitleCallback, sink)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }

        return synchronized(collected) { collected.toList() }
    }

    private suspend fun labelExtractorLink(
        langLabel: String,
        serverName: String,
        reportedQuality: String,
        link: ExtractorLink,
    ): ExtractorLink {
        val cleanSource = link.name.ifBlank { serverName }
        val taggedName = if (cleanSource.startsWith("[")) cleanSource else "[$langLabel] $cleanSource"
        val resolvedQuality = if (link.quality != Qualities.Unknown.value) {
            link.quality
        } else {
            getQualityFromName(reportedQuality)
        }
        if (link is DrmExtractorLink) {
            return newDrmExtractorLink(link.source, taggedName, link.url, link.type, link.uuid) {
                referer = link.referer
                quality = resolvedQuality
                headers = link.headers
                extractorData = link.extractorData
                audioTracks = link.audioTracks
                kid = link.kid
                key = link.key
                kty = link.kty
                keyRequestParameters = link.keyRequestParameters
                licenseUrl = link.licenseUrl
            }
        }
        return newExtractorLink(link.source, taggedName, link.url, link.type) {
            referer = link.referer
            quality = resolvedQuality
            headers = link.headers
            extractorData = link.extractorData
            audioTracks = link.audioTracks
        }
    }
}
