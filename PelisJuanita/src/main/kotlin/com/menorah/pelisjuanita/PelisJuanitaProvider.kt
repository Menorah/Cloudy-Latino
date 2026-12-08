package com.menorah.pelisjuanita

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

class PelisJuanitaProvider(
    private val appContext: Context? = null,
    private val sessionStore: PelisJuanitaSessionStore =
        appContext?.let { AndroidPelisJuanitaSessionStore(it) } ?: InMemoryPelisJuanitaSessionStore(),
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
        "apk:estrenos" to "Estrenos (APK)",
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
    private data class CachedSearchPage(val page: PelisJuanitaSearchResultPage, val storedAtMs: Long)

    private val htmlCache = ConcurrentHashMap<String, CachedText>()
    private val publicCatalogCache = ConcurrentHashMap<Int, CachedSearchPage>()
    private val publicCatalogMutex = Mutex()
    private val movieIdCache = ConcurrentHashMap<String, Long>()
    private val seriesIdCache = ConcurrentHashMap<String, Long>()
    private val siteGate = Semaphore(4)
    private val seasonGate = Semaphore(4)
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
        seedInfoCache = null
    }

    private data class FetchedSitePage(
        val code: Int,
        val finalUrl: String,
        val text: String,
        val gated: Boolean,
    )

    // ------------------------------------------------------------------
    // Canal APK (token pj_token). Reemplaza el captcha web cuando se activa.
    // ------------------------------------------------------------------

    private data class ApkFetch(
        val code: Int,
        val text: String,
    ) {
        val ok: Boolean get() = code in 200..299
    }

    @Volatile
    private var seedInfoCache: PelisJuanitaApi.SeedInfo? = null

    private fun apiMode(): String =
        appContext?.let { PelisJuanitaSettings.apiMode(it) } ?: PelisJuanitaSettings.MODE_LEGACY

    private fun apiEligible(): Boolean = when (apiMode()) {
        PelisJuanitaSettings.MODE_APK -> true
        PelisJuanitaSettings.MODE_AUTO -> !sessionStore.read().hasPhpSession()
        else -> false
    }

    private fun tokenConfig(): PelisJuanitaApi.TokenConfig =
        appContext?.let { PelisJuanitaApi.tokenConfig(it) }
            ?: PelisJuanitaApi.TokenConfig()

    /** version.php (sin token): entrega sec_rule/sec_seed vigentes. */
    private suspend fun ensureSeedInfo(): PelisJuanitaApi.SeedInfo? {
        seedInfoCache?.let { return it }
        val headers = mapOf(
            "user-agent" to PelisJuanitaSessionHelper.DEFAULT_USER_AGENT,
            "Accept" to "application/json",
            "Accept-Language" to "es-MX,es;q=0.9,en;q=0.8",
        )
        return runCatching {
            val res = app.get(PelisJuanitaApi.versionUrl(), headers = headers, timeout = 15L)
            if (!res.isSuccessful) return@runCatching null
            PelisJuanitaApi.parseSeedInfo(res.text).also { seedInfoCache = it }
        }.getOrNull()
    }

    /**
     * Configuración efectiva: lo guardado en Ajustes, con seed/regla del servidor.
     * Si el usuario dejó seed/regla en blanco, se adoptan los de version.php.
     */
    private suspend fun effectiveTokenConfig(): PelisJuanitaApi.TokenConfig {
        val base = tokenConfig()
        val info = ensureSeedInfo() ?: return base
        val ctx = appContext ?: return base
        val manualSeed = PelisJuanitaSettings.readString(ctx, PelisJuanitaSettings.KEY_SEED).trim()
        val manualRule = PelisJuanitaSettings.readString(ctx, PelisJuanitaSettings.KEY_RULE).trim()
        val seed = manualSeed.takeUnless { it.isEmpty() || it.equals(PelisJuanitaApi.AUTO, true) } ?: info.secSeed
        val rule = manualRule.takeUnless { it.isEmpty() || it.equals(PelisJuanitaApi.AUTO, true) } ?: info.secRule
        return base.copy(seed = seed, rule = rule)
    }

    /** Serializa y espacia las llamadas al canal APK: el backend limita ráfagas con HTTP 429. */
    private val apkGate = Semaphore(2)
    private val apkPace = Mutex()
    private val homeApiCache = java.util.concurrent.atomic.AtomicReference<Pair<Long, String>?>(null)

    /** GET a un endpoint /tv/app con token. `null` = error de red. */
    private suspend fun fetchApkApi(
        endpoint: String,
        query: Map<String, String> = emptyMap(),
        allowCache: Boolean = false,
    ): ApkFetch? {
        if (allowCache && query.isEmpty()) {
            val cached = homeApiCache.get()
            if (cached != null && System.currentTimeMillis() - cached.first < 90_000L) {
                return ApkFetch(200, cached.second)
            }
        }
        val config = effectiveTokenConfig()
        val url = PelisJuanitaApi.buildUrl(endpoint, query, config)
        val headers = mapOf(
            "user-agent" to PelisJuanitaSessionHelper.DEFAULT_USER_AGENT,
            "Accept" to "application/json",
            "Accept-Language" to "es-MX,es;q=0.9,en;q=0.8",
            "Referer" to "$mainUrl/",
        )
        var attempt = 0
        while (true) {
            val result = apkGate.withPermit {
                // ~4 peticiones/s como máximo, incluso si la portada pide 28 filas a la vez.
                apkPace.withLock {
                    delay(120)
                    try {
                        val res = app.get(url, headers = headers, timeout = 20L)
                        ApkFetch(res.code, res.text)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
            if (result != null && result.code == 429 && attempt < 2) {
                attempt++
                PelisJuanitaApi.debug("apk: 429 en $endpoint, reintento $attempt")
                delay(1_500L * attempt)
                continue
            }
            if (allowCache && result != null && result.ok) {
                homeApiCache.set(System.currentTimeMillis() to result.text)
            }
            return result
        }
    }

    /** Filas de home.php (canales / agenda / estrenos). */
    private suspend fun getApkHomeRow(request: MainPageRequest, page: Int): HomePageResponse? {
        if (page > 1) return null
        val fetched = fetchApkApi("home.php", allowCache = true) ?: return null
        if (!fetched.ok) return null
        val names = PelisJuanitaApi.homeSectionNames(fetched.text)
        val index = names.indexOfFirst { name ->
            val norm = name.lowercase()
            when {
                request.name.contains("Canal", true) || request.name.contains("Vivo", true) ->
                    norm.contains("canal") || norm.contains("vivo")
                request.name.contains("Agenda", true) || request.name.contains("Deport", true) ->
                    norm.contains("agenda") || norm.contains("deport")
                request.name.contains("Estreno", true) ->
                    norm.contains("estreno")
                else -> norm == request.name.lowercase()
            }
        }.takeIf { it >= 0 } ?: return null
        val section = PelisJuanitaApi.parseHomeSection(
            fetched.text,
            index,
            assumeSeries = request.name.contains("Serie", ignoreCase = true),
        )
        val items = section.items
            .filter { apiMode() == PelisJuanitaSettings.MODE_APK || it.slug.isNotEmpty() }
            .map(::toSearchResponse)
        if (items.isEmpty()) return null
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = items,
                isHorizontalImages = request.horizontalImages,
            ),
            hasNext = false,
        )
    }

    /** Los `data` de mainPage ya vienen URL-encoded (p. ej. acci%C3%B3n); se decodifican una vez. */
    private fun decodeParam(raw: String): String =
        runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)

    private fun movieCatalogQuery(page: Int, data: String): Map<String, String> {
        val q = linkedMapOf("pagina" to page.toString())
        when {
            data.startsWith("ultimas-agregadas") -> q["orden"] = "recientes"
            data.startsWith("estrenos") -> q["orden"] = "estrenos"
            data.startsWith("populares") -> q["orden"] = "populares"
            data.startsWith("genero:") -> q["genero"] = decodeParam(data.removePrefix("genero:"))
            data.startsWith("audio:") -> q["audio"] = decodeParam(data.removePrefix("audio:"))
        }
        return q
    }

    private fun seriesCatalogQuery(page: Int, data: String): Map<String, String> {
        val q = linkedMapOf("pagina" to page.toString())
        when {
            data.startsWith("ultimos-episodios") -> q["ultimos-episodios"] = "1"
            data.startsWith("ultimas-agregadas") -> q["orden"] = "recientes"
            data.startsWith("estrenos") -> q["orden"] = "estrenos"
            data.startsWith("populares") -> q["orden"] = "populares"
            data.startsWith("genero:") -> q["genero"] = decodeParam(data.removePrefix("genero:"))
            data.startsWith("plataforma:") -> q["plataforma"] = decodeParam(data.removePrefix("plataforma:"))
        }
        return q
    }

    /** Catálogo JSON (movies.php o series.php) para la fila pedida. */
    private suspend fun getApkApiRow(request: MainPageRequest, page: Int): HomePageResponse? {
        if (request.data == "apk:estrenos") {
            val estrenos = fetchApkApi("movies.php", mapOf("orden" to "estrenos", "pagina" to page.toString()))
                ?: return null
            if (!estrenos.ok) return null
            val parsed = PelisJuanitaApi.parseCatalog(estrenos.text)
            if (parsed.items.isEmpty()) return null
            cachePublicRecords(parsed.items)
            return newHomePageResponse(
                list = HomePageList(
                    name = request.name,
                    list = parsed.items.filter(::includeInCatalog).map(::toSearchResponse),
                    isHorizontalImages = request.horizontalImages,
                ),
                hasNext = parsed.hasNext,
            )
        }
        val isSeries = request.data.startsWith("series:")
        val endpoint = if (isSeries) "series.php" else "movies.php"
        val query = if (isSeries) {
            seriesCatalogQuery(page, request.data.removePrefix("series:"))
        } else {
            movieCatalogQuery(page, request.data.removePrefix("pelis:"))
        }
        val fetched = fetchApkApi(endpoint, query) ?: return null
        if (!fetched.ok) return null
        val parsed = PelisJuanitaApi.parseCatalog(fetched.text, assumeSeries = isSeries)
        if (parsed.items.isEmpty()) return null
        cachePublicRecords(parsed.items)
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = parsed.items.map(::toSearchResponse),
                isHorizontalImages = request.horizontalImages,
            ),
            hasNext = parsed.hasNext,
        )
    }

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
            if (System.currentTimeMillis() - cached.storedAtMs < 60_000L) return cached.page
        }
        return publicCatalogMutex.withLock {
            publicCatalogCache[safePage]?.let { cached ->
                if (System.currentTimeMillis() - cached.storedAtMs < 60_000L) return@withLock cached.page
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

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        if (apiEligible()) {
            runCatching { getApkApiRow(request, page) }.getOrNull()?.let { return it }
            runCatching { getApkHomeRow(request, page) }.getOrNull()?.let { return it }
            // cae al flujo heredado (web) si la API no responde
        }
        if (request.data == "apk:estrenos") return null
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
                        list = parsed.items.map(::toSearchResponse),
                        isHorizontalImages = request.horizontalImages,
                    ),
                    hasNext = parsed.hasNext,
                )
            }
        }

        // Public catalog fallback via /tv/app/buscar.php before human verification
        val publicPage = fetchPublicCatalogPage(page) ?: return null
        val wantSeries = !req.isMovies
        val filtered = if (wantSeries) {
            fetchPublicSeriesItems(page, publicPage)
        } else {
            val movies = publicPage.items.filter { it.kind == PelisJuanitaItemKind.Movie }
            movies.ifEmpty { publicPage.items }
        }

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = filtered.map(::toSearchResponse),
                isHorizontalImages = request.horizontalImages,
            ),
            hasNext = if (wantSeries) filtered.isNotEmpty() else publicPage.hasNext,
        )
    }

    private suspend fun fetchPublicSeriesItems(
        requestedPage: Int,
        firstPage: PelisJuanitaSearchResultPage,
    ): List<PelisJuanitaSearchRecord> {
        val direct = firstPage.items.filter { it.kind == PelisJuanitaItemKind.Series }
        if (direct.isNotEmpty()) return direct

        val total = firstPage.totalPages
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

        val rawJson = fetchPublicJson(PelisJuanitaMarkup.buildSearchApiUrl(trimmed, page))
        val jsonPage = rawJson?.let { PelisJuanitaMarkup.parseSearchJson(it) }
        if (jsonPage != null && (jsonPage.items.isNotEmpty() || !sessionStore.read().hasPhpSession())) {
            cachePublicRecords(jsonPage.items)
            val apiItems = jsonPage.items.filter { includeInCatalog(it) }
            // Se filtra por la preferencia de adultos cuando el detalle ya la conoce.
            return newSearchResponseList(
                list = apiItems.map(::toSearchResponse),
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
                return newSearchResponseList(unifiedParsed.items.map(::toSearchResponse), hasNext = unifiedParsed.hasNext)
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
                return newSearchResponseList(searchPageParsed.items.map(::toSearchResponse), hasNext = searchPageParsed.hasNext)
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
                return newSearchResponseList(cards.map(::toSearchResponse), hasNext = hasMore)
            }
        }

        if (jsonPage != null) {
            return newSearchResponseList(emptyList(), hasNext = false)
        }
        return null
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? =
        search(query, 1)?.items

    /**
     * Filtro de catálogo: respeta la preferencia de adultos (es_adulto=1).
     * El título en sí no distingue contenido adulto en buscar.php; cuando el
     * canal APK está activo, la edad se consulta en el detalle (movies.php).
     */
    private fun includeInCatalog(record: PelisJuanitaSearchRecord): Boolean {
        val ctx = appContext ?: return true
        if (PelisJuanitaSettings.readBool(ctx, PelisJuanitaSettings.KEY_ADULT, false)) return true
        return !isKnownAdult(record.slug)
    }

    /** El catálogo no marca adultos; se aprende al abrir el detalle (ver rememberAdultFlag). */
    private fun isKnownAdult(slug: String): Boolean = adultSlugCache[slug] == true

    private val adultSlugCache = ConcurrentHashMap<String, Boolean>()

    /** Marca el slug como adulto si el detalle JSON lo dice (es_adulto=1). */
    private suspend fun rememberAdultFlag(slug: String) {
        if (appContext == null || adultSlugCache.containsKey(slug)) return
        val fetched = runCatching { fetchApkApi("movies.php", mapOf("slug" to slug)) }.getOrNull() ?: return
        if (!fetched.ok) return
        val flag = PelisJuanitaApi.intField(fetched.text, "es_adulto")
        if (flag != null) adultSlugCache[slug] = flag == 1
    }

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
            throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
        }
        val extracted = PelisJuanitaMarkup.extractMovieIdFromShell(shell.text)
        if (extracted != null && extracted > 0) {
            movieIdCache[slug] = extracted
        }
        return extracted to shell
    }

    override suspend fun load(url: String): LoadResponse? {
        val normalizedUrl = PelisJuanitaMarkup.resolveSiteUrl(url) ?: return null
        val target = PelisJuanitaMarkup.parseTargetUrl(normalizedUrl) ?: return null

        if (apiEligible()) {
            runCatching { loadFromApkApi(target) }.getOrNull()?.let { return it }
            // cae al flujo heredado (web/captcha) si la API no responde
        }

        if (target.isSeries) {
            val parentUrl = target.parentSeriesUrl
            val shellRes = fetchSite(
                url = PelisJuanitaMarkup.buildSerieShellUrl(target.slug),
                referer = "$mainUrl/series/",
                isAjax = false,
            )
            if (shellRes.gated) {
                throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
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
                throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
            }

            var detail = PelisJuanitaMarkup.parseSeriesDetailHtml(infoRes.text, parentUrl)
            if (detail == null) {
                val seasonModeRes = fetchSite(
                    url = PelisJuanitaMarkup.buildSerieInfoSeasonModeUrl(target.slug, initSeason, serieId),
                    referer = parentUrl,
                    isAjax = true,
                )
                if (seasonModeRes.gated) {
                    throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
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
                    throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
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
                throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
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
                    throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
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
                throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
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
            ?: throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
        return newMovieLoadResponse(rec.title, target.publicUrl, TvType.Movie, target.publicUrl) {
            this.posterUrl = rec.posterUrl
            this.backgroundPosterUrl = rec.backdropUrl ?: rec.posterUrl
            this.plot = rec.synopsis
            this.year = rec.year
            this.score = Score.from10(rec.rating)
            if (rec.genres.isNotEmpty()) this.tags = rec.genres
        }
    }

    // ------------------------------------------------------------------
    // Detalle vía canal APK (JSON)
    // ------------------------------------------------------------------

    private suspend fun loadFromApkApi(target: PelisJuanitaTargetUrl): LoadResponse? {
        return if (target.isSeries) loadSeriesFromApkApi(target) else loadMovieFromApkApi(target)
    }

    private suspend fun loadMovieFromApkApi(target: PelisJuanitaTargetUrl): LoadResponse? {
        val fetched = fetchApkApi("movies.php", mapOf("slug" to target.slug)) ?: return null
        if (!fetched.ok) return null
        val detail = PelisJuanitaApi.parseMovieDetail(fetched.text) ?: return null
        rememberAdultFlag(target.slug)

        val fallback = lookupPublicRecord(target.slug)
        return newMovieLoadResponse(detail.title, target.publicUrl, TvType.Movie, target.publicUrl) {
            this.posterUrl = detail.posterUrl ?: fallback?.posterUrl
            this.backgroundPosterUrl = detail.backdropUrl ?: fallback?.backdropUrl ?: this.posterUrl
            this.plot = detail.plot
            this.year = detail.year
            this.duration = detail.runtimeMinutes
            this.score = Score.from10(detail.rating)
            if (detail.genres.isNotEmpty()) this.tags = detail.genres
            if (detail.actors.isNotEmpty()) addActors(detail.actors.map { Actor(it) })
            detail.trailerUrl?.let { addTrailer(it) }
        }
    }

    private suspend fun loadSeriesFromApkApi(target: PelisJuanitaTargetUrl): LoadResponse? {
        val shell = fetchApkApi("series.php", mapOf("slug" to target.slug)) ?: return null
        if (!shell.ok) return null
        val detail = PelisJuanitaApi.parseSeriesDetail(shell.text) ?: return null

        val seasonCount = detail.seasons.coerceIn(1, 40)
        val episodes = Collections.synchronizedList(mutableListOf<com.lagradost.cloudstream3.Episode>())
        coroutineScope {
            seasonCount.let { count ->
                (1..count).map { season ->
                    async(Dispatchers.IO) {
                        seasonGate.withPermit {
                            val page = runCatching {
                                fetchApkApi(
                                    "series.php",
                                    mapOf("slug" to target.slug, "t" to season.toString()),
                                )
                            }.getOrNull() ?: return@withPermit
                            if (!page.ok) return@withPermit
                            val parsed = PelisJuanitaApi.parseEpisodePage(page.text, season)
                            val url = "${PelisJuanitaMarkup.MAIN_URL}/series/ver-serie/${target.slug}/" +
                                "${parsed.season.toString().padStart(2, '0')}x"
                            for (ep in parsed.episodes) {
                                episodes.add(
                                    newEpisode(url + ep.number.toString().padStart(2, '0')) {
                                        this.name = ep.title
                                        this.season = ep.season
                                        this.episode = ep.number
                                        this.runTime = ep.runtimeMinutes
                                        this.description = ep.synopsis.ifBlank { null }
                                        this.posterUrl = ep.stillUrl
                                        ep.airDate?.let { date ->
                                            this.addDate(date, "yyyy-MM-dd")
                                        }
                                    },
                                )
                            }
                        }
                    }
                }.awaitAll()
            }
        }
        val sorted = episodes.sortedWith(compareBy({ it.season }, { it.episode }))
        if (sorted.isEmpty()) return null

        val fallback = lookupPublicRecord(target.slug)
        return newTvSeriesLoadResponse(detail.title, target.parentSeriesUrl, TvType.TvSeries, sorted) {
            this.posterUrl = detail.posterUrl ?: fallback?.posterUrl
            this.backgroundPosterUrl = detail.backdropUrl ?: fallback?.backdropUrl ?: this.posterUrl
            this.plot = detail.plot
            this.year = detail.year
            this.score = Score.from10(detail.rating)
            if (detail.genres.isNotEmpty()) this.tags = detail.genres
            if (detail.actors.isNotEmpty()) addActors(detail.actors.map { Actor(it) })
            detail.trailerUrl?.let { addTrailer(it) }
        }
    }

    /**
     * Servidores vía canal APK: descifra `servidores` (AES) y resuelve cada link
     * con los extractores ya registrados por el complemento.
     */
    private suspend fun loadLinksFromApkApi(
        target: PelisJuanitaTargetUrl,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val fetched = if (target.isSeries) {
            fetchApkApi(
                "series.php",
                mapOf(
                    "slug" to target.slug,
                    "t" to (target.season ?: 1).toString(),
                    "e" to (target.episode ?: 1).toString(),
                ),
            )
        } else {
            fetchApkApi("movies.php", mapOf("slug" to target.slug))
        } ?: run {
            PelisJuanitaApi.debug("apk link: sin respuesta de red para ${target.slug}")
            return false
        }
        if (!fetched.ok) {
            PelisJuanitaApi.debug("apk link: HTTP ${fetched.code} para ${target.slug}")
            return false
        }

        val servers = PelisJuanitaApi.parseServers(fetched.text)
        PelisJuanitaApi.debug("apk link: ${target.slug} servidores=${servers.size}")
        if (servers.isEmpty()) return false

        val sources = servers
            .filter { it.url.isNotBlank() }
            .distinctBy { it.url }
            .map { entry ->
                PelisJuanitaStreamSource(
                    serverName = entry.serverName,
                    languageLabel = entry.audio.replaceFirstChar { c -> c.uppercase() }.ifBlank { "Latino" },
                    qualityLabel = entry.quality.ifBlank { "HD" },
                    url = entry.url,
                )
            }
            .take(24)

        val langPriority = mapOf("Latino" to 0, "Español" to 1, "Subtitulado" to 2)
        val ordered = sources.sortedBy { langPriority[it.languageLabel] ?: 5 }

        val emitted = java.util.concurrent.atomic.AtomicInteger(0)
        coroutineScope {
            ordered.map { source ->
                async(Dispatchers.IO) {
                    linkGate.withPermit {
                        withTimeoutOrNull(24_000L) {
                            val links = resolveSingleSource(source, subtitleCallback)
                            PelisJuanitaApi.debug(
                                "apk link: ${source.serverName}[${source.languageLabel}] -> ${links.size}",
                            )
                            for (link in links) {
                                callback(labelExtractorLink(source.languageLabel, source.serverName, source.qualityLabel, link))
                                emitted.incrementAndGet()
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        return emitted.get() > 0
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

        if (apiEligible()) {
            val served = runCatching {
                loadLinksFromApkApi(target, subtitleCallback, callback)
            }.getOrDefault(false)
            if (served) return true
            // cae al flujo heredado (web/captcha) si la API no devolvió servidores
        }

        var infoRes = if (target.isSeries) {
            val season = target.season ?: 1
            val episode = target.episode ?: 1
            var serieId = seriesIdCache[target.slug]
            if (serieId == null) {
                val shell = fetchSite(PelisJuanitaMarkup.buildSerieShellUrl(target.slug), "$mainUrl/series/")
                if (shell.gated) throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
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
            throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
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
                throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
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
                throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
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
                throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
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
                throw ErrorLoadingException(PelisJuanitaSessionHelper.VERIFICATION_REQUIRED_MESSAGE)
            }
            rawSources = PelisJuanitaMarkup.parseStreamSourcesHtml(infoRes.text)
            if (rawSources.isEmpty() && movieShell.text.isNotBlank()) {
                rawSources = PelisJuanitaMarkup.parseStreamSourcesHtml(movieShell.text)
            }
        }
        if (rawSources.isEmpty()) return false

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
                        withTimeoutOrNull(24_000L) {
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
                    PelisJuanitaVidSrcSuExtractor.extract(source.url, referer, "Vidsrc", subtitleCallback, sink)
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
