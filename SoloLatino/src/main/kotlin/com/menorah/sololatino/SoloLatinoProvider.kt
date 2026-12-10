package com.menorah.sololatino

import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addDuration
import com.lagradost.cloudstream3.addEpisodes
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeLoadResponse
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.nodes.Document
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean


/**
 * Trazas del complemento. Se leen en el móvil con:
 * `adb logcat -d -s SoloLatino:I *:S`
 */
internal object SoloLatinoLog {
    private const val TAG = "SoloLatino"

    fun log(message: String) {
        runCatching { android.util.Log.i(TAG, message) }
    }
}

/**
 * Provider de sololatino.net.
 *
 * El sitio está detrás de Cloudflare (reto gestionado para IPs sospechosas) y además
 * protege su API de reproductores con un escudo propio (`X-SL-Render`). Para no
 * repetir el baneo que sufrió el desarrollo inicial:
 *
 *  - **Limitador de ritmo**: todas las peticiones a sololatino.net pasan por
 *    [SoloLatinoPoliteness.around], que serializa y espacia las peticiones.
 *  - **Caché del home**: la primera página de cada sección se cachea 10 minutos.
 *  - **Sin ráfagas**: el home expone 7 secciones que se cargan bajo demanda, no en paralelo.
 *  - **Resolución perezosa de servidores**: solo se llama a `/api/player-url` cuando el
 *    usuario pide enlaces, y únicamente para los servidores visibles del episodio.
 */
class SoloLatinoProvider : MainAPI() {
    override var mainUrl = SoloLatinoMarkup.DEFAULT_MAIN_URL
    override var name = "SoloLatino"
    override val hasMainPage = true
    override var lang = "mx"
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AsianDrama,
    )

    override val getMainPageTimeoutMs: Long? = 45_000L
    override val searchTimeoutMs: Long? = 45_000L
    override val loadTimeoutMs: Long? = 30_000L
    override val loadLinksTimeoutMs: Long? = 60_000L

    override val mainPage = mainPageOf(
        SoloLatinoMarkup.SECTION_HOME_EPISODES to "Últimos Episodios",
        "$mainUrl/peliculas" to "Películas",
        "$mainUrl/series" to "Series",
        "$mainUrl/animes" to "Animes",
        "$mainUrl/doramas" to "Doramas",
        "$mainUrl/red/netflix" to "Netflix",
        "$mainUrl/red/amazon-prime-video" to "Prime Video",
    )

    // ------------------------------------------------------------------ sesión

    /** Una sola instancia: CloudflareKiller limpia las cookies del WebView al crearse. */
    private object SiteSession {
        val cloudflareKiller = CloudflareKiller()

        /** Offset de la hora del servidor, aprendido de la cabecera `Date` (necesario para el escudo). */
        @Volatile
        var serverOffsetMs: Long = 0L

        /**
         * Cookies del sitio (`laravel_session`, `XSRF-TOKEN`, `cf_*`…). La API de reproductores es
         * una ruta de Sanctum: Laravel compara el token CSRF contra el de **la sesión**, así que el
         * POST tiene que llevar todas las cookies de la página, no sólo el token.
         */
        private val jar = ConcurrentHashMap<String, String>()

        fun absorb(cookies: Map<String, String>?) {
            cookies?.forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) jar[name] = value
            }
        }

        fun cookies(): Map<String, String> = jar.toMap()

        fun xsrfRaw(): String? = jar["XSRF-TOKEN"]

        fun forgetCsrf() {
            jar.remove("XSRF-TOKEN")
        }

        fun noteDateHeader(dateHeader: String?) {
            SoloLatinoMarkup.serverOffsetMs(dateHeader)?.let { serverOffsetMs = it }
        }
    }

    private suspend fun siteGet(
        url: String,
        referer: String = "$mainUrl/",
        timeout: Long = 15L,
        fresh: Boolean = false,
        sendCookies: Boolean = true,
        useInterceptor: Boolean = true,
    ) = SoloLatinoPoliteness.around {
        val jar = if (sendCookies) SiteSession.cookies() else emptyMap()
        val headers = if (fresh) {
            SoloLatinoMarkup.defaultHeaders + mapOf(
                "Cache-Control" to "no-cache",
                "Pragma" to "no-cache",
            )
        } else {
            SoloLatinoMarkup.defaultHeaders
        }
        // Las cookies viajan también en los GET: el sitio tiene una regla de Cloudflare del tipo
        // «bypass cache on cookie» y, sin `sololatinonet-session`, la ficha sale de la caché con
        // tokens de otra sesión (la API responde después 404).
        try {
            app.get(
                url,
                referer = referer,
                headers = headers,
                cookies = jar,
                interceptor = if (useInterceptor) SiteSession.cloudflareKiller else null,
                timeout = timeout,
            ).also {
                SiteSession.noteDateHeader(it.headers["Date"])
                SiteSession.absorb(it.cookies)
                SoloLatinoLog.log(
                    "GET ${url.take(120)} -> ${it.code} bytes=${it.text.length} " +
                        "enviadas=${jar.size} set-cookies=${it.cookies.keys.joinToString(",")} " +
                        "cf=${it.headers["cf-cache-status"] ?: "-"} age=${it.headers["age"] ?: "-"} " +
                        SoloLatinoMarkup.bodyHint(it.text),
                )
            }
        } catch (t: Throwable) {
            // Sin esta traza un timeout o un reto de Cloudflare se pierde: la petición nunca llega
            // a registrar respuesta y el usuario sólo ve «Enlaces no encontrados».
            SoloLatinoLog.log(
                "GET ${url.take(120)} -> ERROR ${t.javaClass.simpleName}: ${t.message?.take(140)} " +
                    "enviadas=${jar.size}",
            )
            throw t
        }
    }

    private data class CachedPage(
        val list: List<SearchResponse>,
        val hasNext: Boolean,
        val fetchedAtMs: Long,
    )

    private val pageOneCache = ConcurrentHashMap<String, CachedPage>()

    // ------------------------------------------------------------ mapeo a la app

    private val kindMemory = ConcurrentHashMap<String, SoloLatinoMarkup.SoloCardKind>()

    private fun rememberKinds(cards: List<SoloLatinoMarkup.SoloCard>) {
        for (card in cards) {
            kindMemory[card.url.trimEnd('/')] = card.kind
        }
    }

    private fun SoloLatinoMarkup.SoloCard.toSearchResponse(): SearchResponse = when (kind) {
        SoloLatinoMarkup.SoloCardKind.MOVIE -> newMovieSearchResponse(title, url, TvType.Movie) {
            posterUrl = this@toSearchResponse.posterUrl
            year = this@toSearchResponse.year
        }
        SoloLatinoMarkup.SoloCardKind.ANIME -> newAnimeSearchResponse(title, url, TvType.Anime) {
            posterUrl = this@toSearchResponse.posterUrl
            year = this@toSearchResponse.year
        }
        SoloLatinoMarkup.SoloCardKind.DORAMA -> newTvSeriesSearchResponse(title, url, TvType.AsianDrama) {
            posterUrl = this@toSearchResponse.posterUrl
            year = this@toSearchResponse.year
        }
        SoloLatinoMarkup.SoloCardKind.SERIES -> newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
            posterUrl = this@toSearchResponse.posterUrl
            year = this@toSearchResponse.year
        }
    }

    private fun homeEpisodeTitle(ep: SoloLatinoMarkup.SoloHomeEpisode): String {
        val tag = when {
            ep.season != null && ep.episode != null -> " T${ep.season}E${ep.episode}"
            ep.episode != null -> " E${ep.episode}"
            else -> ""
        }
        return ep.seriesTitle + tag
    }

    private fun SoloLatinoMarkup.SoloHomeEpisode.toSearchResponse(): SearchResponse =
        newTvSeriesSearchResponse(homeEpisodeTitle(this), seriesUrl, TvType.TvSeries) {
            posterUrl = this@toSearchResponse.posterUrl
        }

    private fun tvTypeFor(kind: SoloLatinoMarkup.SoloCardKind): TvType = when (kind) {
        SoloLatinoMarkup.SoloCardKind.MOVIE -> TvType.Movie
        SoloLatinoMarkup.SoloCardKind.ANIME -> TvType.Anime
        SoloLatinoMarkup.SoloCardKind.DORAMA -> TvType.AsianDrama
        SoloLatinoMarkup.SoloCardKind.SERIES -> TvType.TvSeries
    }

    // --------------------------------------------------------------- pagina ppal

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1 && request.data == SoloLatinoMarkup.SECTION_HOME_EPISODES) {
            return newHomePageResponse(request, emptyList(), hasNext = false)
        }

        if (request.data == SoloLatinoMarkup.SECTION_HOME_EPISODES) {
            val cached = pageOneCache[request.data]
            if (cached != null && System.currentTimeMillis() - cached.fetchedAtMs < SoloLatinoPoliteness.HOME_CACHE_TTL_MS) {
                return newHomePageResponse(request, cached.list, hasNext = cached.hasNext)
            }
            val res = runCatching { siteGet("$mainUrl/") }.getOrNull()
                ?: return newHomePageResponse(request, emptyList(), hasNext = false)
            if (!res.isSuccessful) return newHomePageResponse(request, emptyList(), hasNext = false)
            val doc = res.document
            val episodes = SoloLatinoMarkup.parseHomeEpisodes(doc).map { it.toSearchResponse() }
            val payload = CachedPage(episodes, false, System.currentTimeMillis())
            pageOneCache[request.data] = payload
            return newHomePageResponse(request, episodes, hasNext = false)
        }

        val targetUrl = if (page > 1) "${request.data}?page=$page" else request.data
        val cacheKey = request.data

        if (page == 1) {
            val cached = pageOneCache[cacheKey]
            if (cached != null && System.currentTimeMillis() - cached.fetchedAtMs < SoloLatinoPoliteness.HOME_CACHE_TTL_MS) {
                return newHomePageResponse(request, cached.list, hasNext = cached.hasNext)
            }
        }

        val res = runCatching { siteGet(targetUrl) }.getOrNull()
            ?: return newHomePageResponse(request, emptyList(), hasNext = false)
        if (!res.isSuccessful) return newHomePageResponse(request, emptyList(), hasNext = false)

        val doc = res.document
        val cards = SoloLatinoMarkup.parseCards(doc)
        rememberKinds(cards)
        val hasNext = SoloLatinoMarkup.hasNextPage(doc)

        if (page == 1 && cards.isNotEmpty()) {
            pageOneCache[cacheKey] = CachedPage(cards.map { it.toSearchResponse() }, hasNext, System.currentTimeMillis())
        }
        return newHomePageResponse(request, cards.map { it.toSearchResponse() }, hasNext = hasNext)
    }

    // ------------------------------------------------------------------ búsqueda

    private data class SearchState(
        var firstUrlPageOne: String? = null,
    )

    private val searchState = SearchState()

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return newSearchResponseList(emptyList(), hasNext = false)

        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val targetUrl = if (page > 1) "$mainUrl/buscar?q=$encoded&page=$page" else "$mainUrl/buscar?q=$encoded"

        val res = runCatching { siteGet(targetUrl) }.getOrNull()
            ?: return newSearchResponseList(emptyList(), hasNext = false)
        if (!res.isSuccessful) return newSearchResponseList(emptyList(), hasNext = false)

        val doc = res.document
        val cards = SoloLatinoMarkup.parseCards(doc)

        // Si el sitio ignora el parámetro page, la página 2 devolvería lo mismo que la 1:
        // en ese caso cortamos la paginación para no repetir resultados.
        val firstUrl = cards.firstOrNull()?.url
        if (page == 1) {
            searchState.firstUrlPageOne = firstUrl
        } else if (firstUrl != null && firstUrl == searchState.firstUrlPageOne) {
            return newSearchResponseList(emptyList(), hasNext = false)
        }

        rememberKinds(cards)
        val hasNext = SoloLatinoMarkup.hasNextPage(doc) && cards.isNotEmpty()
        return newSearchResponseList(cards.map { it.toSearchResponse() }, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    // ---------------------------------------------------------------------- load

    override suspend fun load(url: String): LoadResponse? {
        val resolvedUrl = SoloLatinoMarkup.resolveUrl(mainUrl, url)

        // Un episodio se abre como su serie: CloudStream mostrará la lista completa.
        if (SoloLatinoMarkup.isEpisodeUrl(resolvedUrl)) {
            val episodeRes = runCatching { siteGet(resolvedUrl) }.getOrNull() ?: return null
            if (!episodeRes.isSuccessful) return null
            val episodeDoc = episodeRes.document
            val parentUrl = SoloLatinoMarkup.parentSeriesUrl(episodeDoc, resolvedUrl)
            if (parentUrl != null && parentUrl != resolvedUrl) {
                runCatching { load(parentUrl) }.getOrNull()?.let { return it }
            }
        }

        val res = runCatching { siteGet(resolvedUrl) }.getOrNull() ?: return null
        if (!res.isSuccessful) return null

        val finalUrl = res.url
        val doc = res.document
        val cachedKind = kindMemory[finalUrl.trimEnd('/')]
        val detail = SoloLatinoMarkup.parseDetail(doc, finalUrl, cachedKind) ?: return null

        if (detail.kind == SoloLatinoMarkup.SoloCardKind.MOVIE) {
            return newMovieLoadResponse(detail.title, finalUrl, TvType.Movie, finalUrl) {
                posterUrl = detail.posterUrl
                backgroundPosterUrl = detail.backgroundUrl
                year = detail.year
                plot = detail.plot
                tags = detail.tags
                detail.rating?.let { score = Score.from10(it / 1000.0) }
                addActors(detail.cast)
                detail.duration?.let { addDuration(it) }
            }
        }

        val tvType = tvTypeFor(detail.kind)
        val episodes = detail.episodes.map { ep ->
            newEpisode(ep.url) {
                name = ep.name
                this.episode = ep.episode
                this.season = ep.season
                posterUrl = ep.posterUrl ?: detail.posterUrl
                ep.description?.let { description = it }
            }
        }

        val showStatus = when {
            detail.showStatusText?.contains("returning", ignoreCase = true) == true ||
                detail.showStatusText?.contains("emisi", ignoreCase = true) == true -> ShowStatus.Ongoing
            detail.showStatusText?.contains("ended", ignoreCase = true) == true ||
                detail.showStatusText?.contains("finalizad", ignoreCase = true) == true -> ShowStatus.Completed
            else -> null
        }

        if (detail.kind == SoloLatinoMarkup.SoloCardKind.ANIME) {
            return newAnimeLoadResponse(detail.title, finalUrl, TvType.Anime) {
                posterUrl = detail.posterUrl
                backgroundPosterUrl = detail.backgroundUrl
                year = detail.year
                plot = detail.plot
                tags = detail.tags
                detail.rating?.let { score = Score.from10(it / 1000.0) }
                this.showStatus = showStatus
                addActors(detail.cast)
                addEpisodes(com.lagradost.cloudstream3.DubStatus.Dubbed, episodes)
            }
        }

        return newTvSeriesLoadResponse(detail.title, finalUrl, tvType, episodes) {
            posterUrl = detail.posterUrl
            backgroundPosterUrl = detail.backgroundUrl
            year = detail.year
            plot = detail.plot
            tags = detail.tags
            detail.rating?.let { score = Score.from10(it / 1000.0) }
            this.showStatus = showStatus
            addActors(detail.cast)
        }
    }

    // ----------------------------------------------------------------- enlaces

    /**
     * Laravel emite los `data-player-token` contra la sesión del cliente y la API los valida con
     * esa misma sesión. Sin cookies, Cloudflare puede además servir una copia cacheada de la ficha
     * con tokens de otra sesión: la API contesta entonces 404. Por eso se abre sesión (204 +
     * `XSRF-TOKEN`) antes de pedir la página.
     */
    private suspend fun ensureSession() {
        if (SiteSession.cookies().isNotEmpty()) return
        runCatching { siteGet("$mainUrl/sanctum/csrf-cookie") }
        SoloLatinoLog.log(
            "sesión: cookies=${SiteSession.cookies().keys.joinToString(",").ifBlank { "ninguna" }}",
        )
    }

    private data class PlayerApiResult(
        val url: String?,
        val status: Int,
        val detail: String,
    )

    /**
     * Cabecera CSRF que espera el sitio. Su `app.js` usa Sanctum: si no hay cookie `XSRF-TOKEN`
     * pide `GET /sanctum/csrf-cookie` antes de cada POST. Sin ese token Laravel contesta 419 y no
     * se resuelve ningún servidor; de ahí el «Enlaces no encontrados».
     */
    private suspend fun csrfHeader(doc: Document?): Pair<String, String>? {
        SiteSession.xsrfRaw()?.let { raw ->
            SoloLatinoMarkup.decodeXsrfCookie(raw)?.let {
                SoloLatinoLog.log("csrf: cookie XSRF-TOKEN (${it.length} chars)")
                return "X-XSRF-TOKEN" to it
            }
        }
        runCatching { siteGet("$mainUrl/sanctum/csrf-cookie") }
        SiteSession.xsrfRaw()?.let { raw ->
            SoloLatinoMarkup.decodeXsrfCookie(raw)?.let {
                SoloLatinoLog.log("csrf: obtenido de /sanctum/csrf-cookie (${it.length} chars)")
                return "X-XSRF-TOKEN" to it
            }
        }
        // Último recurso: el token que Blade deja en el `<meta>` de la propia página.
        doc?.let { SoloLatinoMarkup.parseCsrfMeta(it) }?.let {
            SoloLatinoLog.log("csrf: meta csrf-token (${it.length} chars)")
            return "X-CSRF-TOKEN" to it
        }
        SoloLatinoLog.log("csrf: SIN token (la API devolverá 419 si la ruta es de Sanctum)")
        return null
    }

    /**
     * `POST /api/player-url` (o `/api/player-embed`) tal como lo hace el `app.js`:
     * JSON, cabeceras `Accept`/`Origin`/`Referer`, `X-SL-Render` (SHA-256 de
     * `<token>:<minuto servidor>:<sal>`, 16 hex) y **todas** las cookies de la sesión.
     */
    private suspend fun callPlayerApi(
        endpoint: String,
        token: String,
        pageUrl: String,
        csrf: Pair<String, String>?,
        requestedMinute: Long? = null,
    ): PlayerApiResult {
        val epochMinute = requestedMinute ?: SoloLatinoMarkup.epochMinute(
            System.currentTimeMillis(),
            SiteSession.serverOffsetMs,
        )
        val headers = buildMap {
            // Base: las mismas cabeceras que el `fetch` del sitio (`Sec-Fetch-*` incluidos), que
            // es lo que un WAF usa para distinguir el XHR del navegador de un cliente cualquiera.
            putAll(SoloLatinoMarkup.apiHeaders)
            put("User-Agent", SoloLatinoMarkup.UA)
            put("Accept", "application/json")
            put("Content-Type", "application/json")
            put("Origin", mainUrl)
            put("Referer", pageUrl)
            put("X-Requested-With", "XMLHttpRequest")
            put("X-SL-Render", SoloLatinoMarkup.renderShieldHeader(token, epochMinute))
            csrf?.let { put(it.first, it.second) }
        }

        SoloLatinoLog.log(
            "api POST $endpoint minuto=$epochMinute offset=${SiteSession.serverOffsetMs}ms " +
                "csrf=${csrf?.first ?: "ninguno"} cookies=${SiteSession.cookies().size}",
        )
        val res = runCatching {
            SoloLatinoPoliteness.around {
                app.post(
                    "$mainUrl$endpoint",
                    headers = headers,
                    cookies = SiteSession.cookies(),
                    json = mapOf("t" to token),
                    referer = pageUrl,
                    timeout = 15L,
                )
            }
        }.getOrNull() ?: return PlayerApiResult(null, 0, "sin respuesta")

        SiteSession.noteDateHeader(res.headers["Date"])
        SiteSession.absorb(res.cookies)

        val body = res.text.take(160).replace("\n", " ")
        SoloLatinoLog.log("api POST $endpoint -> ${res.code} body=${res.text.take(120).replace("\n", " ")}")
        if (!res.isSuccessful) return PlayerApiResult(null, res.code, body)
        val url = runCatching {
            val node = SoloLatinoMarkup.JSON.readTree(res.text)
            node.get("url")?.asText()?.takeIf { it.startsWith("http") }
                ?: node.get("player_url")?.asText()?.takeIf { it.startsWith("http") }
        }.getOrNull()
        return PlayerApiResult(url, res.code, if (url == null) body else "ok")
    }

    /**
     * Resuelve el token de un botón. `X-SL-Render` lleva el **minuto** del servidor: si el borde
     * del minuto cae entre la ficha y el POST (o el reloj del móvil va algo desfasado) el escudo
     * falla y la API contesta 404 con `{"message": ""}`. Por eso se prueban el minuto anterior y el
     * siguiente; ante 419 se refresca el token CSRF y se reintenta el mismo minuto.
     */
    private suspend fun resolvePlayerServer(
        server: SoloLatinoMarkup.SoloPlayerServer,
        doc: Document?,
        pageUrl: String,
    ): PlayerApiResult {
        val token = server.token
            ?: return PlayerApiResult(server.resolvedUrl, 0, "url directa")

        var csrf = csrfHeader(doc)
        val baseMinute = SoloLatinoMarkup.epochMinute(
            System.currentTimeMillis(),
            SiteSession.serverOffsetMs,
        )
        var result = PlayerApiResult(null, 0, "sin intento")

        for (minute in longArrayOf(baseMinute - 1, baseMinute, baseMinute + 1)) {
            var attempt = callPlayerApi(server.endpoint, token, pageUrl, csrf, minute)
            if (attempt.url == null && (attempt.status == 419 || attempt.status == 401)) {
                // Sesión caducada: se pide un token CSRF nuevo y se repite este mismo minuto.
                SiteSession.forgetCsrf()
                csrf = csrfHeader(doc)
                if (csrf != null) attempt = callPlayerApi(server.endpoint, token, pageUrl, csrf, minute)
            }
            result = attempt
            if (attempt.url != null || attempt.status != 404) return attempt
            SoloLatinoLog.log("escudo: minuto $minute rechazado, se prueba otro")
        }
        return result
    }

    /** El diagnóstico se lanza una sola vez por proceso. */
    private val apiDiagnosed = AtomicBoolean(false)

    /**
     * Cuando la API contesta 404 no se sabe si el problema es el token, el escudo, la sesión o la
     * propia ruta. Estas sondas lo separan de un vistazo en el log:
     *
     *  - `GET /api/player-url` → **405** si la ruta existe (sólo admite POST), **404** si no existe.
     *  - `POST {}` sin token → **422** de validación si la ruta y el CSRF están bien.
     *  - `POST` con token y sin escudo → si funciona, el escudo sobra; si sigue 404, no es el escudo.
     *  - `POST /api/player-embed` con el mismo token → el endpoint de los embeds perezosos.
     */
    private suspend fun diagnoseApi(pageUrl: String, token: String, csrf: Pair<String, String>?) {
        if (!apiDiagnosed.compareAndSet(false, true)) return
        SoloLatinoLog.log("diag: la API da 404; se prueban variantes para localizar la pared")

        suspend fun probe(
            label: String,
            method: String,
            endpoint: String,
            json: Map<String, String>?,
            shield: Boolean,
        ) {
            val headers = buildMap {
                putAll(SoloLatinoMarkup.apiHeaders)
                put("User-Agent", SoloLatinoMarkup.UA)
                put("Accept", "application/json")
                put("Origin", mainUrl)
                put("Referer", pageUrl)
                if (json != null) put("Content-Type", "application/json")
                if (shield) {
                    put(
                        "X-SL-Render",
                        SoloLatinoMarkup.renderShieldHeader(
                            token,
                            SoloLatinoMarkup.epochMinute(
                                System.currentTimeMillis(),
                                SiteSession.serverOffsetMs,
                            ),
                        ),
                    )
                }
                csrf?.let { put(it.first, it.second) }
            }
            val res = runCatching {
                SoloLatinoPoliteness.around {
                    if (method == "GET") {
                        app.get(
                            "$mainUrl$endpoint",
                            headers = headers,
                            cookies = SiteSession.cookies(),
                            referer = pageUrl,
                            timeout = 12L,
                        )
                    } else {
                        app.post(
                            "$mainUrl$endpoint",
                            headers = headers,
                            cookies = SiteSession.cookies(),
                            json = json ?: emptyMap<String, String>(),
                            referer = pageUrl,
                            timeout = 12L,
                        )
                    }
                }
            }.getOrElse { t ->
                SoloLatinoLog.log("diag $label -> ERROR ${t.javaClass.simpleName}: ${t.message?.take(110)}")
                return
            }
            SoloLatinoLog.log("diag $label -> ${res.code} ${res.text.take(160).replace("\n", " ")}")
        }

        probe("GET /api/player-url (405 = existe)", "GET", "/api/player-url", null, false)
        probe("POST {} sin token", "POST", "/api/player-url", emptyMap(), false)
        probe("POST token sin escudo", "POST", "/api/player-url", mapOf("t" to token), false)
        probe("POST /api/player-embed", "POST", "/api/player-embed", mapOf("t" to token), true)
    }

    /**
     * Añade un parámetro único a la URL. Cloudflare ignoraba `Cache-Control: no-cache` y seguía
     * sirviendo la ficha desde su caché (`cf=HIT age=…`); con un query distinto la clave de caché
     * también cambia y el origen vuelve a renderizar la página para **nuestra** sesión.
     */
    private fun cacheBust(url: String): String {
        val sep = if (url.contains('?')) '&' else '?'
        return "$url${sep}sl=${System.currentTimeMillis()}"
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val resolvedUrl = SoloLatinoMarkup.resolveUrl(mainUrl, data)

        ensureSession()

        val emittedAny = AtomicBoolean(false)
        val fallos = java.util.Collections.synchronizedList(mutableListOf<String>())

        var primer404: Pair<String, String>? = null

        suspend fun attempt(bust: Boolean): Pair<Boolean, Boolean> {
            // Primero se pide la ficha tal cual (como el navegador). Si su API contesta 404, se
            // repite con un query único para que Cloudflare no sirva su copia cacheada.
            val target = if (bust) cacheBust(resolvedUrl) else resolvedUrl
            val res = runCatching { siteGet(target, fresh = bust) }
                .recoverCatching { t ->
                    // Si el interceptor de Cloudflare o un timeout tumban la petición con la sesión
                    // puesta, se repite sin cookies (la copia pública suele servirse sin reto).
                    SoloLatinoLog.log("ficha: reintento sin cookies tras ${t.javaClass.simpleName}")
                    // Sin interceptor: si Cloudflare reta, se ve el reto en el log en vez de colgarse.
                    siteGet(target, fresh = bust, sendCookies = false, useInterceptor = false)
                }
                .getOrNull()
                ?: throw ErrorLoadingException("SoloLatino no responde; revisa tu conexión")
            if (!res.isSuccessful) {
                throw ErrorLoadingException("SoloLatino devolvió HTTP ${res.code} al abrir la ficha")
            }

            val doc = res.document
            val servers = SoloLatinoMarkup.parsePlayerServers(doc)
            SoloLatinoLog.log(
                "ficha ${res.url.take(110)} bust=$bust servidores=${servers.size} " +
                    servers.joinToString(" | ") {
                        "${it.label}[${it.lang}]" +
                            if (it.token != null) "+token(${it.token.take(18)}…)" else "+url"
                    },
            )
            // Extracto del bloque de reproductor: sirve para ver si el sitio añadió algún atributo
            // nuevo (endpoint, tipo, token) sin adivinar.
            runCatching {
                doc.selectFirst("#player-section")?.outerHtml()
                    ?.replace(Regex("\\s+"), " ")
                    ?.let { SoloLatinoLog.log("player-section: ${it.take(1200)}") }
            }
            if (servers.isEmpty()) {
                throw ErrorLoadingException("La ficha no trae servidores: el sitio cambió el reproductor")
            }

            var sawNotFound = false
            servers.amap { server ->
                val playerUrl = server.resolvedUrl ?: run {
                    val api = resolvePlayerServer(server, doc, res.url)
                    if (api.status == 404) {
                        sawNotFound = true
                        if (primer404 == null) server.token?.let { primer404 = it to res.url }
                    }
                    if (api.url == null) {
                        val motivo = if (api.status > 0) "HTTP ${api.status}" else api.detail.ifBlank { "sin respuesta" }
                        val extra = if (api.detail.isNotBlank() && api.detail != "ok" && motivo != api.detail) {
                            " · ${api.detail}"
                        } else {
                            ""
                        }
                        fallos += "${server.label}: $motivo$extra"
                    }
                    api.url
                }
                if (playerUrl.isNullOrBlank()) return@amap

                SoloLatinoLog.log("servidor ${server.label} -> ${playerUrl.take(110)}")
                SoloLatinoExtractorDispatcher.extract(
                    url = playerUrl,
                    refererPageUrl = res.url,
                    serverLabel = server.label,
                    lang = server.lang,
                    subtitleCallback = subtitleCallback,
                    callback = { link ->
                        emittedAny.set(true)
                        callback(link)
                    },
                )
            }
            return emittedAny.get() to sawNotFound
        }

        val (okFirst, notFound) = attempt(bust = false)
        // Un 404 en la API puede ser un token emitido para otra sesión (página cacheada por
        // Cloudflare): antes de reintentar se sondean las variantes para saber dónde está la pared.
        if (!okFirst && notFound) {
            primer404?.let { (token, page) -> diagnoseApi(page, token, csrfHeader(null)) }
            SoloLatinoLog.log("reintento: la API dio 404, se pide la ficha esquivando la caché")
            fallos.clear()
            attempt(bust = true)
        }

        SoloLatinoLog.log(
            "resultado enlaces=${emittedAny.get()} fallos=${fallos.joinToString("; ").take(300)}",
        )
        if (!emittedAny.get()) {
            val detalle = if (fallos.isEmpty()) "" else " — " + fallos.joinToString("; ").take(240)
            throw ErrorLoadingException("El sitio no entregó enlaces$detalle")
        }
        return true
    }
}

/**
 * Cortesía con el sitio: serializa y espacia las peticiones a sololatino.net para no
 * disparar las reglas anti-bot que ya provocaron un baneo (Error 1006) durante el
 * desarrollo de una extensión anterior.
 */
internal object SoloLatinoPoliteness {
    const val HOME_CACHE_TTL_MS = 10L * 60L * 1000L

    private const val MIN_DELAY_MS = 650L
    private val mutex = Mutex()

    @Volatile
    private var lastRequestAtMs = 0L

    suspend fun <T> around(block: suspend () -> T): T = mutex.withLock {
        val wait = lastRequestAtMs + MIN_DELAY_MS - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        try {
            block()
        } finally {
            lastRequestAtMs = System.currentTimeMillis()
        }
    }
}
