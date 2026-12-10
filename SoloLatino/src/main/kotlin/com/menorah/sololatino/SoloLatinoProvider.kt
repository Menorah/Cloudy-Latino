package com.menorah.sololatino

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
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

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

        fun noteDateHeader(dateHeader: String?) {
            SoloLatinoMarkup.serverOffsetMs(dateHeader)?.let { serverOffsetMs = it }
        }
    }

    private suspend fun siteGet(
        url: String,
        referer: String = "$mainUrl/",
        timeout: Long = 15L,
    ) = SoloLatinoPoliteness.around {
        app.get(
            url,
            referer = referer,
            headers = SoloLatinoMarkup.defaultHeaders,
            interceptor = SiteSession.cloudflareKiller,
            timeout = timeout,
        )
    }.also { SiteSession.noteDateHeader(it.headers["Date"]) }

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
     * Resuelve el token de un botón de servidor contra la API del sitio.
     * Reproduce el flujo del app.js: cabeceras JSON + `X-XSRF-TOKEN` (cookie de la
     * página) + `X-SL-Render` (SHA-256 de `<token>:<minuto servidor>:<sal>`, 16 hex).
     */
    private suspend fun resolvePlayerServer(
        server: SoloLatinoMarkup.SoloPlayerServer,
        rawXsrf: String?,
        pageUrl: String,
    ): String? {
        val token = server.token ?: return server.resolvedUrl

        val xsrfHeader = SoloLatinoMarkup.decodeXsrfCookie(rawXsrf)

        val epochMinute = SoloLatinoMarkup.epochMinute(
            System.currentTimeMillis(),
            SiteSession.serverOffsetMs,
        )
        val shield = SoloLatinoMarkup.renderShieldHeader(token, epochMinute)

        val headers = buildMap {
            put("User-Agent", SoloLatinoMarkup.UA)
            put("Accept", "application/json")
            put("Origin", mainUrl)
            put("Referer", pageUrl)
            put("X-Requested-With", "XMLHttpRequest")
            put("X-SL-Render", shield)
            if (xsrfHeader != null) put("X-XSRF-TOKEN", xsrfHeader)
        }

        val cookies = rawXsrf?.let { mapOf("XSRF-TOKEN" to it) } ?: emptyMap()

        val res = SoloLatinoPoliteness.around {
            app.post(
                "$mainUrl${server.endpoint}",
                headers = headers,
                cookies = cookies,
                json = mapOf("t" to token),
                referer = pageUrl,
                timeout = 15L,
            )
        }
        if (!res.isSuccessful) return null

        return runCatching {
            val node = SoloLatinoMarkup.JSON.readTree(res.text)
            when {
                node.has("url") -> node.get("url").asText().takeIf { it.startsWith("http") }
                node.has("player_url") -> node.get("player_url").asText().takeIf { it.startsWith("http") }
                else -> null
            }
        }.getOrNull() ?: server.resolvedUrl
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val resolvedUrl = SoloLatinoMarkup.resolveUrl(mainUrl, data)

        val res = runCatching { siteGet(resolvedUrl) }.getOrNull() ?: return false
        if (!res.isSuccessful) return false

        val doc = res.document
        val servers = SoloLatinoMarkup.parsePlayerServers(doc)
        if (servers.isEmpty()) return false

        val emittedAny = AtomicBoolean(false)

        servers.amap { server ->
            val playerUrl = server.resolvedUrl ?: resolvePlayerServer(server, res.cookies["XSRF-TOKEN"], res.url)
            if (playerUrl.isNullOrBlank()) return@amap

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

        return emittedAny.get()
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
