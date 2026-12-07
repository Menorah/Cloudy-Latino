package com.menorah.cuevana3v

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class Cuevana3vProvider : MainAPI() {
    override var mainUrl = Cuevana3vMarkup.MAIN_URL
    override var name = "Cuevana3v"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val getMainPageTimeoutMs: Long? = 75_000L
    override val searchTimeoutMs: Long? = 30_000L
    override val quickSearchTimeoutMs: Long? = 25_000L
    override val loadTimeoutMs: Long? = 45_000L
    override val loadLinksTimeoutMs: Long? = 60_000L

    override val mainPage = mainPageOf(
        "/episodios/recientes" to "Últimos Episodios",
        "/peliculas" to "Películas Online",
        "/peliculas?orden=tendencias" to "Películas Destacadas",
        "/series" to "Series Online",
        "/series?orden=tendencias" to "Series Destacadas",
        "/series?genero=anime" to "Anime",
        "/peliculas?genero=accion" to "Acción",
        "/peliculas?genero=aventura" to "Aventura",
        "/peliculas?genero=animacion" to "Animación",
        "/peliculas?genero=ciencia-ficcion" to "Ciencia Ficción",
        "/peliculas?genero=comedia" to "Comedia",
        "/peliculas?genero=drama" to "Drama",
        "/peliculas?genero=suspenso" to "Suspenso",
        "/peliculas?genero=terror" to "Terror",
        "/peliculas?anio=2026" to "Estrenos 2026",
    )

    private data class CachedHtml(val text: String, val storedAtMs: Long)

    private val tungConfigRef = AtomicReference(Cuevana3vMarkup.defaultTungConfig)
    private val tungConfigMutex = Mutex()
    private val tungConfigFetchedAtMs = AtomicLong(0L)
    private val htmlCache = ConcurrentHashMap<String, CachedHtml>()
    private val nextRequestAllowedAtMs = AtomicLong(0L)
    private val siteGate = Semaphore(3)
    private val seasonGate = Semaphore(3)
    private val linkGate = Semaphore(4)

    private val siteHeaders = mapOf(
        "User-Agent" to Cuevana3vMarkup.DEFAULT_USER_AGENT,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "es-MX,es;q=0.9,en;q=0.8",
        "Referer" to "$mainUrl/",
    )

    private suspend fun getHtml(
        url: String,
        referer: String = "$mainUrl/",
        timeoutSec: Long = 18L,
        useCache: Boolean = true,
    ): String? {
        val now = System.currentTimeMillis()
        if (useCache) {
            val cached = htmlCache[url]
            if (cached != null && now - cached.storedAtMs < 120_000L) {
                return cached.text
            }
        }

        for (attempt in 0..3) {
            val waitUntil = nextRequestAllowedAtMs.get()
            val delayMs = waitUntil - System.currentTimeMillis()
            if (delayMs > 0) kotlinx.coroutines.delay(delayMs)

            var retryWaitMs = 0L
            val html = try {
                siteGate.withPermit {
                    val cooldown = nextRequestAllowedAtMs.get() - System.currentTimeMillis()
                    if (cooldown > 0) kotlinx.coroutines.delay(cooldown)
                    nextRequestAllowedAtMs.updateAndGet { prev ->
                        maxOf(prev, System.currentTimeMillis() + 90L)
                    }
                    val res = app.get(
                        url,
                        referer = referer,
                        headers = siteHeaders,
                        timeout = timeoutSec,
                    )
                    when {
                        res.isSuccessful -> res.text
                        res.code == 429 || res.code in 500..599 -> {
                            val retryHeaderSec = res.headers["Retry-After"]?.trim()?.toLongOrNull()
                            retryWaitMs = ((retryHeaderSec?.times(1000L)) ?: (1400L * (attempt + 1)))
                                .coerceIn(1000L, 6000L)
                            nextRequestAllowedAtMs.updateAndGet { prev ->
                                maxOf(prev, System.currentTimeMillis() + retryWaitMs)
                            }
                            null
                        }
                        else -> null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                retryWaitMs = 600L * (attempt + 1)
                null
            }

            if (html != null) {
                if (useCache) {
                    if (htmlCache.size > 96) htmlCache.clear()
                    htmlCache[url] = CachedHtml(html, System.currentTimeMillis())
                }
                return html
            }
            if (attempt < 3) {
                kotlinx.coroutines.delay(if (retryWaitMs > 0) retryWaitMs else 700L * (attempt + 1))
            }
        }
        return null
    }

    private fun toSearchResponse(card: CuevanaCatalogCard): SearchResponse {
        return when (card.kind) {
            CuevanaItemKind.Movie -> newMovieSearchResponse(card.title, card.url, TvType.Movie) {
                this.posterUrl = card.posterUrl
                this.year = card.year
            }
            CuevanaItemKind.Series, CuevanaItemKind.Episode ->
                newTvSeriesSearchResponse(card.title, card.url, TvType.TvSeries) {
                    this.posterUrl = card.posterUrl
                    this.year = card.year
                }
        }
    }

    private fun buildPagedUrl(basePath: String, page: Int): String {
        val base = if (basePath.startsWith("http", ignoreCase = true)) basePath else "$mainUrl$basePath"
        if (page <= 1) return base
        val sep = if ('?' in base) '&' else '?'
        return "${base}${sep}page=$page"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        if (page > 1 && request.data.contains("orden=tendencias", ignoreCase = true)) {
            return newHomePageResponse(request, emptyList(), hasNext = false)
        }
        val targetUrl = buildPagedUrl(request.data, page)
        val html = getHtml(targetUrl) ?: return newHomePageResponse(request, emptyList(), hasNext = false)
        val cards = Cuevana3vMarkup.parseCatalogItems(html)
        val items = cards.map(::toSearchResponse)
        val hasNext = Cuevana3vMarkup.hasNextPage(html, targetUrl, page, cards.size)
        return newHomePageResponse(request, items, hasNext = hasNext)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return newSearchResponseList(emptyList(), hasNext = false)
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        val targetUrl = buildPagedUrl("/explorar?s=$encoded", page)
        val html = getHtml(targetUrl) ?: return newSearchResponseList(emptyList(), hasNext = false)
        val cards = Cuevana3vMarkup.parseCatalogItems(html)
        val hasNext = Cuevana3vMarkup.hasNextPage(html, targetUrl, page, cards.size)
        return newSearchResponseList(cards.map(::toSearchResponse), hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        return search(query, 1)?.items
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? {
        return search(query, 1)?.items
    }

    override suspend fun load(url: String): LoadResponse? {
        val normalized = Cuevana3vMarkup.resolveSiteUrl(url) ?: return null
        if (Cuevana3vMarkup.isMovieUrl(normalized)) {
            val html = getHtml(normalized) ?: return null
            val detail = Cuevana3vMarkup.parseMovieDetail(html, normalized)
            return newMovieLoadResponse(detail.title, detail.url, TvType.Movie, detail.url) {
                this.posterUrl = detail.posterUrl
                this.backgroundPosterUrl = detail.backgroundPosterUrl
                this.plot = detail.plot
                this.year = detail.year
                this.duration = detail.durationMinutes
                this.score = Score.from10(detail.rating)
                if (detail.genres.isNotEmpty()) this.tags = detail.genres
                if (detail.actors.isNotEmpty()) addActors(detail.actors)
                if (detail.recommendations.isNotEmpty()) {
                    this.recommendations = detail.recommendations.map(::toSearchResponse)
                }
            }
        }

        // Episodes opened from "Últimos Episodios" resolve to their parent series page so all seasons/episodes load.
        val seriesUrl = Cuevana3vMarkup.extractSeriesUrlFromUrl(normalized)
        val html = getHtml(seriesUrl) ?: return null
        val detail = Cuevana3vMarkup.parseSeriesDetail(html, seriesUrl)

        val seasonEpisodes = if (detail.seasons.isNotEmpty()) {
            coroutineScope {
                detail.seasons.map { seasonRef ->
                    async(Dispatchers.IO) {
                        seasonGate.withPermit {
                            val seasonHtml = getHtml(seasonRef.url, referer = detail.url) ?: return@withPermit emptyList()
                            Cuevana3vMarkup.parseSeasonEpisodes(seasonHtml, seasonRef.season)
                        }
                    }
                }.awaitAll().flatten()
            }
        } else {
            detail.directEpisodes
        }

        val episodes = seasonEpisodes
            .distinctBy { it.url }
            .sortedWith(compareBy<CuevanaEpisodeCard> { it.season }.thenBy { it.episode })
            .map { ep ->
                newEpisode(ep.url) {
                    this.name = ep.title
                    this.season = ep.season
                    this.episode = ep.episode
                    this.posterUrl = ep.posterUrl
                }
            }

        return newTvSeriesLoadResponse(detail.title, detail.url, TvType.TvSeries, episodes) {
            this.posterUrl = detail.posterUrl
            this.backgroundPosterUrl = detail.backgroundPosterUrl
            this.plot = detail.plot
            this.year = detail.year
            this.score = Score.from10(detail.rating)
            if (detail.genres.isNotEmpty()) this.tags = detail.genres
            if (detail.actors.isNotEmpty()) addActors(detail.actors)
        }
    }

    /**
     * Configuración del router de tokens (`tungtungsahur`): tabla de prefijos por clave y clave XOR.
     * Se refresca cuando caduca ([TUNG_CONFIG_TTL_MS]) o cuando el token no se puede descifrar con
     * la copia actual, que es lo que ocurre cada vez que el sitio rota los servidores.
     */
    private suspend fun currentTungConfig(forceRefresh: Boolean = false): TungServerConfig {
        val cached = tungConfigRef.get()
        val age = System.currentTimeMillis() - tungConfigFetchedAtMs.get()
        if (!forceRefresh && age in 0 until TUNG_CONFIG_TTL_MS) return cached

        return tungConfigMutex.withLock {
            val latest = tungConfigRef.get()
            val latestAge = System.currentTimeMillis() - tungConfigFetchedAtMs.get()
            if (!forceRefresh && latestAge in 0 until TUNG_CONFIG_TTL_MS) return@withLock latest
            if (forceRefresh && System.currentTimeMillis() - tungConfigFetchedAtMs.get() < 5_000L) {
                return@withLock latest
            }
            val html = getHtml(
                "${Cuevana3vMarkup.TUNG_URL}/",
                referer = "$mainUrl/",
                timeoutSec = 12L,
                useCache = false,
            )
            val parsed = html?.let { Cuevana3vMarkup.parseTungConfig(it) }
            if (parsed != null) {
                tungConfigRef.set(parsed)
                tungConfigFetchedAtMs.set(System.currentTimeMillis())
                parsed
            } else {
                latest
            }
        }
    }

    /** Descifra un `data-server` y, si falla, reintenta con la configuración recién descargada. */
    private suspend fun resolveServerUrl(rawServerUrl: String): String? {
        val cachedConfig = currentTungConfig()
        Cuevana3vMarkup.decodeTungUrl(rawServerUrl, cachedConfig)?.let { return it }
        val freshConfig = currentTungConfig(forceRefresh = true)
        if (freshConfig === cachedConfig) return null
        return Cuevana3vMarkup.decodeTungUrl(rawServerUrl, freshConfig)
    }

    private suspend fun labelExtractorLink(langLabel: String, serverFallbackName: String, link: ExtractorLink): ExtractorLink {
        val rawName = link.name.ifBlank { serverFallbackName }.let { name ->
            // Los masters HLS entregan una variante por resolución con el mismo nombre; se anota la
            // calidad para que la lista no muestre varias filas idénticas.
            // `Qualities.Unknown.value` vale 400 en CloudStream: no debe mostrarse como "400p".
            val qualityLabel = if (link.quality > 0 && link.quality != Qualities.Unknown.value) {
                "${link.quality}p"
            } else {
                null
            }
            if (qualityLabel == null || name.contains(qualityLabel, ignoreCase = true)) {
                name
            } else {
                "$name · $qualityLabel"
            }
        }
        val baseName = rawName
        val taggedName = if (baseName.startsWith("[")) baseName else "[$langLabel] $baseName"
        if (link is DrmExtractorLink) {
            return newDrmExtractorLink(link.source, taggedName, link.url, link.type, link.uuid) {
                referer = link.referer
                quality = link.quality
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
            quality = link.quality
            headers = link.headers
            extractorData = link.extractorData
            audioTracks = link.audioTracks
        }
    }

    private fun hostOf(url: String): String =
        runCatching { java.net.URI(url).host?.lowercase().orEmpty() }.getOrDefault("")

    /**
     * Sigue los envoltorios de la pestaña "Multilenguaje [CC]" hasta el reproductor real:
     *
     * - `vsembed.ru` publica un iframe con `data-api="/vs_src.php?...&id=…"` cuyo JSON trae `src`.
     * - `vidapi.xyz` publica un iframe relativo a `stream.vidapi.site`, que es otro envoltorio.
     * - Cualquier página con el empaquetado de VidHide se extrae directamente.
     */
    private suspend fun extractFromEmbedChain(
        url: String,
        sourceName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        sink: (ExtractorLink) -> Unit,
        depth: Int,
        referer: String = "${Cuevana3vMarkup.TUNG_URL}/",
    ): Boolean {
        if (depth > 2) return false
        // Primero se lo damos a los extractores de la app (los mantiene CloudStream, no nosotros).
        if (Cuevana3vMarkup.APP_EXTRACTOR_HOSTS.any { url.contains(it, ignoreCase = true) }) {
            if (tryAppExtractors(url, referer, subtitleCallback, sink)) return true
        }
        val response = try {
            app.get(
                url,
                referer = referer,
                headers = siteHeaders,
                timeout = 18,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
        if (!response.isSuccessful) return false
        val html = response.text
        if (html.isBlank()) return false

        if (CuevanaVidHideParser.parse(html, response.url).streams.isNotEmpty()) {
            return CuevanaVidHideExtractor.extractFromHtml(
                html,
                response.url,
                sourceName,
                subtitleCallback,
                sink,
            )
        }

        val doc = org.jsoup.Jsoup.parse(html, response.url)
        // vsembed: JSON con la URL real del reproductor.
        val apiPath = doc.selectFirst("iframe[data-api]")?.attr("data-api")?.takeIf { it.isNotBlank() }
        if (apiPath != null) {
            val apiUrl = Cuevana3vMarkup.resolveSiteUrl(apiPath, response.url) ?: return false
            val json = try {
                app.get(apiUrl, referer = response.url, headers = siteHeaders, timeout = 15).text
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val src = json
                ?.let { runCatching { Cuevana3vMarkup.jsonMapper.readTree(it).path("src").asText() }.getOrNull() }
                ?.takeIf { it.startsWith("http") }
            if (src != null) {
                return extractFromEmbedChain(
                    src,
                    sourceName,
                    subtitleCallback,
                    sink,
                    depth + 1,
                    referer = response.url,
                ) ||
                    CuevanaVidHideExtractor.extract(src, "${Cuevana3vMarkup.TUNG_URL}/", sourceName, subtitleCallback, sink)
            }
        }

        val frame: org.jsoup.nodes.Element? = doc.selectFirst("iframe")
        val frameAttr: String = frame?.attr("data-src").orEmpty().ifBlank { frame?.attr("src").orEmpty() }
        val iframeUrl = frameAttr.takeIf { it.isNotBlank() && !it.startsWith("about:", ignoreCase = true) }
            ?: return false
        val next = Cuevana3vMarkup.resolveSiteUrl(iframeUrl, response.url) ?: return false
        if (next == url) return false
        return extractFromEmbedChain(
            next,
            sourceName,
            subtitleCallback,
            sink,
            depth + 1,
            referer = response.url,
        ) ||
            CuevanaVidHideExtractor.extract(next, "${Cuevana3vMarkup.TUNG_URL}/", sourceName, subtitleCallback, sink)
    }

    /**
     * Delegación en el registro de extractores de CloudStream (`loadExtractor`). Si la app reconoce
     * el embed devuelve los enlaces ya normalizados; si no, devuelve `false` y seguimos con la cadena
     * propia. Se ejecuta con `runCatching` porque la firma cambia entre versiones de la API.
     */
    private suspend fun tryAppExtractors(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        sink: (ExtractorLink) -> Unit,
    ): Boolean {
        var found = 0
        val ok = runCatching {
            com.lagradost.cloudstream3.utils.loadExtractor(
                url,
                referer,
                subtitleCallback,
            ) { link ->
                found++
                sink(link)
            }
        }.getOrDefault(false)
        return ok && found > 0
    }

    private suspend fun resolveSingleSource(
        source: CuevanaPlayerSource,
        targetUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
    ): List<ExtractorLink> {
        val collected = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val sink: (ExtractorLink) -> Unit = { collected.add(it) }
        val tungReferer = "${Cuevana3vMarkup.TUNG_URL}/"
        val lowerUrl = targetUrl.lowercase()
        val lowerSrv = source.serverName.lowercase()

        val host = hostOf(targetUrl)
        val tokenPlayer = Cuevana3vMarkup.TOKEN_PLAYER_HOSTS.any { host == it || host.endsWith(".$it") }

        try {
            when {
                tokenPlayer || lowerSrv == "hyper" || lowerSrv == "nebula" || lowerUrl.contains("filemoon") -> {
                    CuevanaVidHideExtractor.extract(targetUrl, tungReferer, source.serverName, subtitleCallback, sink)
                }
                else -> {
                    // Los embeds de la pestaña "Multilenguaje [CC]" (vsembed, vidapi, vidlink, …)
                    // son envoltorios: hay que seguirlos hasta el reproductor real.
                    extractFromEmbedChain(targetUrl, source.serverName, subtitleCallback, sink, depth = 0)
                    if (collected.isEmpty()) {
                        loadExtractor(targetUrl, tungReferer, subtitleCallback, sink)
                    }
                    if (collected.isEmpty()) {
                        CuevanaVidHideExtractor.extract(targetUrl, tungReferer, source.serverName, subtitleCallback, sink)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }

        return synchronized(collected) { collected.toList() }
    }

    private suspend fun keepReachableLinks(links: List<ExtractorLink>): List<ExtractorLink> {
        if (links.isEmpty()) return links
        return coroutineScope {
            links.map { link ->
                async(Dispatchers.IO) {
                    linkGate.withPermit { link to shouldKeep(link) }
                }
            }.awaitAll().filter { it.second }.map { it.first }
        }
    }

    /**
     * Los reproductores por token (Matrix/Hyper/Nebula) van por su propio CDN, que responde 403 al
     * cliente HTTP del complemento pero sí acepta al reproductor (Media3 usa otra pila). Por eso no
     * se descartan: se deja que el reproductor lo intente. La comprobación se reserva para los
     * embeds de terceros (Multilenguaje), que sí devuelven URLs caducadas.
     */
    private suspend fun shouldKeep(link: ExtractorLink): Boolean {
        val trusted = Cuevana3vMarkup.TOKEN_PLAYER_SOURCE_NAMES.any {
            link.source.contains(it, ignoreCase = true) || link.name.contains(it, ignoreCase = true)
        }
        if (trusted) return true
        return isReachable(link)
    }

    private suspend fun isReachable(link: ExtractorLink): Boolean {
        if (!link.url.startsWith("http", ignoreCase = true)) return true
        val baseHeaders = link.headers.toMutableMap()
        if (link.referer.isNotBlank() && baseHeaders.keys.none { it.equals("Referer", ignoreCase = true) }) {
            baseHeaders["Referer"] = link.referer
        }
        val isManifest = link.type == com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8
        // Un manifiesto se pide entero (son unos pocos KB) y se exige #EXTM3U: así no llegan al
        // reproductor URLs que solo devuelven HTML y provocan ERROR_CODE_PARSING_MANIFEST_MALFORMED.
        val headers = if (isManifest) baseHeaders else baseHeaders + ("Range" to "bytes=0-1")
        return try {
            val response = app.get(link.url, headers = headers, timeout = 10)
            when {
                response.code in 200..399 || response.code == 416 -> {
                    if (!isManifest) {
                        true
                    } else {
                        val head = response.text.trimStart()
                        head.isEmpty() || head.startsWith("#EXTM3U")
                    }
                }
                // 404/410 ⇒ muerto. Un 403 en un vídeo suele depender de cabeceras que el
                // reproductor añade por su cuenta, así que se conserva.
                response.code == 403 && !isManifest -> true
                else -> false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Si no se puede comprobar (red, timeout), se conserva: mejor intentarlo que ocultarlo.
            true
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val pageUrl = Cuevana3vMarkup.resolveSiteUrl(data) ?: return false
        val html = getHtml(pageUrl) ?: return false
        val rawSources = Cuevana3vMarkup.parsePlayerTabs(html)
        if (rawSources.isEmpty()) return false

        val langPriority = mapOf(
            "Latino" to 0,
            "Castellano" to 1,
            "Subtitulado" to 2,
            "Multilenguaje" to 3,
        )
        val serverPriority = mapOf(
            "hyper" to 0,
            "nebula" to 1,
            "filemoon" to 2,
            "dood" to 3,
        )

        val orderedSources = rawSources.sortedWith(
            compareBy<CuevanaPlayerSource> { langPriority[it.language] ?: 4 }
                .thenBy { serverPriority[it.serverName.lowercase()] ?: 5 },
        )

        val decodedPairs = orderedSources.mapNotNull { src ->
            val resolved = resolveServerUrl(src.rawServerUrl) ?: return@mapNotNull null
            src to resolved
        }.distinctBy { (src, resolvedUrl) -> "${src.language}|$resolvedUrl" }

        if (decodedPairs.isEmpty()) return false

        val collectedResults = Collections.synchronizedList(mutableListOf<Pair<Int, ExtractorLink>>())
        withTimeoutOrNull(45_000L) {
            coroutineScope {
                decodedPairs.mapIndexed { idx, (src, resolvedUrl) ->
                    async(Dispatchers.IO) {
                        linkGate.withPermit {
                            withTimeoutOrNull(16_000L) {
                                val links = resolveSingleSource(src, resolvedUrl, subtitleCallback)
                                for (link in links) {
                                    collectedResults.add(idx to labelExtractorLink(src.language, src.serverName, link))
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        val ordered = collectedResults.sortedBy { it.first }.map { it.second }.distinctBy { it.url }
        // Muchos embeds "Multilenguaje" devuelven URLs ya caducadas (403/404). Si el enlace no
        // responde se descarta, en vez de aparecer en la lista y fallar con ERROR_CODE_IO_BAD_HTTP_STATUS.
        val reachable = withTimeoutOrNull(20_000L) { keepReachableLinks(ordered) } ?: ordered
        val seenUrls = hashSetOf<String>()
        var emitted = false
        for (link in reachable) {
            if (seenUrls.add(link.url)) {
                callback(link)
                emitted = true
            }
        }
        return emitted
    }

    private companion object {
        /** La tabla de servidores del router cambia con frecuencia; se relee cada 10 minutos. */
        const val TUNG_CONFIG_TTL_MS = 10 * 60 * 1000L
    }
}
