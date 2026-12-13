package com.menorah.hdfull

import android.content.Context
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbUrl
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SeasonData
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPage
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.nicehttp.cookies
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.jsoup.Jsoup
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class HDFullProvider(
    private val appContext: Context? = null,
    private val sessionStore: HDFullSessionStore =
        appContext?.let { AndroidHDFullSessionStore(it) } ?: InMemoryHDFullSessionStore(),
) : MainAPI() {

    override var mainUrl = HDFullAuthHelper.DEFAULT_MAIN_URL
    override var name = "HDFull"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AnimeMovie,
    )

    override val getMainPageTimeoutMs: Long? = 50_000L
    override val searchTimeoutMs: Long? = 30_000L
    override val quickSearchTimeoutMs: Long? = 20_000L
    override val loadTimeoutMs: Long? = 50_000L
    override val loadLinksTimeoutMs: Long? = 50_000L

    override val mainPage = mainPageOf(
        *HDFullMarkup.MAIN_PAGE_ENTRIES.map { (data, title) -> mainPage(data, title) }.toTypedArray(),
    )

    private data class CachedText(val text: String, val storedAtMs: Long)
    private data class SiteResponse(val code: Int, val finalUrl: String, val text: String)

    private val htmlCache = ConcurrentHashMap<String, CachedText>()
    private val nextPageUrlCache = ConcurrentHashMap<String, String>()
    private val reloginMutex = Mutex()
    private val homeMutex = Mutex()
    private val siteGate = Semaphore(4)
    private val seasonGate = Semaphore(4)

    @Volatile
    private var cachedCsrfToken: String = ""

    @Volatile
    private var cachedCsrfAtMs: Long = 0L

    fun clearCaches() {
        htmlCache.clear()
        nextPageUrlCache.clear()
        cachedCsrfToken = ""
        cachedCsrfAtMs = 0L
    }

    private fun activeBaseUrl(): String {
        val b = sessionStore.read().normalizedBaseUrl()
        if (mainUrl != b) mainUrl = b
        return b
    }

    private suspend fun ensureSession(): HDFullSessionData {
        val current = sessionStore.read()
        if (current.hasPhpSession()) return current
        if (current.hasCredentials()) {
            return reloginLocked(force = false)
        }
        throw ErrorLoadingException(HDFullAuthHelper.AUTH_REQUIRED_MESSAGE)
    }

    private suspend fun reloginLocked(force: Boolean): HDFullSessionData = reloginMutex.withLock {
        val latest = sessionStore.read()
        if (!force && latest.hasPhpSession() && System.currentTimeMillis() - latest.verifiedAtMs < 15_000L) {
            return@withLock latest
        }
        if (!latest.hasCredentials()) {
            throw ErrorLoadingException(HDFullAuthHelper.AUTH_REQUIRED_MESSAGE)
        }
        val outcome = HDFullAuthClient.performLogin(
            baseUrl = latest.normalizedBaseUrl(),
            username = latest.username,
            password = latest.password,
            uiLanguage = latest.normalizedLanguage(),
            seedCookieHeader = latest.cookieHeader,
        )
        if (!outcome.success) {
            sessionStore.clearSessionCookiesOnly()
            throw ErrorLoadingException(outcome.message)
        }
        val updated = latest.copy(
            cookieHeader = outcome.cookieHeader,
            verifiedAtMs = System.currentTimeMillis(),
        )
        sessionStore.save(updated)
        clearCaches()
        updated
    }

    private suspend fun fetchSite(
        url: String,
        referer: String = "${activeBaseUrl()}/",
        postForm: Map<String, String>? = null,
        isAjax: Boolean = false,
        useCache: Boolean = true,
        retryOnAuth: Boolean = true,
    ): SiteResponse {
        val cacheKey = if (postForm == null) url else "$url#${postForm.entries.joinToString("&")}"
        if (useCache) {
            htmlCache[cacheKey]?.let { cached ->
                if (System.currentTimeMillis() - cached.storedAtMs < 90_000L) {
                    return SiteResponse(200, url, cached.text)
                }
            }
        }

        val session = ensureSession()
        val base = session.normalizedBaseUrl()
        val headers = HDFullAuthHelper.buildRequestHeaders(
            session = session,
            referer = referer,
            isAjax = isAjax,
            includeCookieHeader = false,
        )
        val cookieMap = session.cookieMap().apply {
            this["language"] = session.normalizedLanguage()
        }

        val res = siteGate.withPermit {
            try {
                if (postForm != null) {
                    app.post(url, headers = headers, cookies = cookieMap, data = postForm, timeout = 18L)
                } else {
                    app.get(url, headers = headers, cookies = cookieMap, timeout = 18L)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                throw ErrorLoadingException("Error de conexión con HDFull (${t.message ?: "red"})")
            }
        }

        // Persist any rotated session cookies
        val respCookies = res.cookies.filterValues { it.isNotBlank() }
        if (respCookies.isNotEmpty()) {
            val freshHeader = respCookies.entries.joinToString("; ") { (k, v) -> "$k=$v" }
            val merged = HDFullAuthHelper.mergeCookieHeaders(session.cookieHeader, freshHeader)
            if (merged != session.cookieHeader) {
                sessionStore.save(session.copy(cookieHeader = merged))
            }
        }

        // Cache CSRF token when visible in page
        if (!isAjax && res.text.contains("__csrf_magic")) {
            HDFullAuthHelper.extractCsrfToken(res.text)?.let { tok ->
                cachedCsrfToken = tok
                cachedCsrfAtMs = System.currentTimeMillis()
            }
        }

        if (HDFullAuthHelper.looksLikeCloudflareChallenge(res.code, res.text)) {
            throw ErrorLoadingException("HDFull pidió verificación antibots. Abre Ajustes (⚙) -> Abrir navegador para renovar tu sesión.")
        }

        val isShowScopedEpisodeQuery = isAjax &&
            url.endsWith("/a/episodes") &&
            postForm?.containsKey("show") == true
        val isUnauthorized = HDFullAuthHelper.looksLikeLoginPage(res.code, res.url, res.text) ||
            (isAjax && url.endsWith("/a/episodes") && !isShowScopedEpisodeQuery && res.text.isBlank())

        if (isUnauthorized) {
            clearCaches()
            if (retryOnAuth && session.hasCredentials()) {
                reloginLocked(force = true)
                return fetchSite(url, referer, postForm, isAjax, useCache = false, retryOnAuth = false)
            }
            if (retryOnAuth && !session.hasCredentials()) {
                sessionStore.clearSessionCookiesOnly()
            }
            throw ErrorLoadingException(HDFullAuthHelper.AUTH_REQUIRED_MESSAGE)
        }

        if (res.code in 200..299 && res.text.isNotBlank() && useCache) {
            if (htmlCache.size > 96) htmlCache.clear()
            htmlCache[cacheKey] = CachedText(res.text, System.currentTimeMillis())
        }

        return SiteResponse(res.code, res.url.ifBlank { url }, res.text)
    }

    private suspend fun getCsrfToken(base: String): String {
        val now = System.currentTimeMillis()
        if (cachedCsrfToken.isNotEmpty() && now - cachedCsrfAtMs < 300_000L) {
            return cachedCsrfToken
        }
        val home = fetchSite("$base/", referer = "$base/", useCache = false)
        val token = HDFullAuthHelper.extractCsrfToken(home.text)
            ?: throw ErrorLoadingException("No se pudo obtener el token de búsqueda de HDFull.")
        cachedCsrfToken = token
        cachedCsrfAtMs = System.currentTimeMillis()
        return token
    }

    private fun HDFullCatalogCard.toSearchResponse(forceAnime: Boolean = false): SearchResponse {
        val effectiveKind = if (forceAnime && kind == HDFullMediaKind.SERIES) HDFullMediaKind.ANIME else kind
        return when (effectiveKind) {
            HDFullMediaKind.ANIME -> newAnimeSearchResponse(title, url, TvType.Anime) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this@toSearchResponse.rating10?.let { this.score = Score.from10(it) }
            }
            HDFullMediaKind.SERIES, HDFullMediaKind.EPISODE, HDFullMediaKind.LIST ->
                newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                    this.posterUrl = this@toSearchResponse.posterUrl
                    this@toSearchResponse.rating10?.let { this.score = Score.from10(it) }
                }
            HDFullMediaKind.MOVIE -> newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this@toSearchResponse.rating10?.let { this.score = Score.from10(it) }
            }
        }
    }

    private fun HDFullEpisodeRecord.toHomeSearchResponse(forceAnime: Boolean = false): SearchResponse {
        val label = "$showTitle ${season}x${episode.toString().padStart(2, '0')}"
        val type = if (forceAnime) TvType.Anime else TvType.TvSeries
        return if (forceAnime) {
            newAnimeSearchResponse(label, episodeUrl, type) {
                this.posterUrl = thumbUrl ?: showPosterUrl
            }
        } else {
            newTvSeriesSearchResponse(label, episodeUrl, type) {
                this.posterUrl = thumbUrl ?: showPosterUrl
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = activeBaseUrl()
        val data = request.data

        if (data.startsWith("ajax:episodes:")) {
            val action = data.removePrefix("ajax:episodes:")
            val start = (page - 1) * 24
            val resp = fetchSite(
                url = "$base/a/episodes",
                referer = "$base/episodios",
                postForm = mapOf(
                    "action" to action,
                    "start" to start.toString(),
                    "limit" to "24",
                    "elang" to "ALL",
                ),
                isAjax = true,
                useCache = true,
            )
            val lang = sessionStore.read().normalizedLanguage()
            val episodes = HDFullMarkup.parseEpisodesJson(resp.text, base, lang)
            val isAnime = action.equals("anime", ignoreCase = true)
            val items = episodes.map { it.toHomeSearchResponse(forceAnime = isAnime) }
            return newHomePageResponse(
                HomePageList(request.name, items, isHorizontalImages = request.horizontalImages),
                hasNext = episodes.size >= 24,
            )
        }

        if (data == "home:movies-new" || data == "home:movies-updated") {
            if (page > 1) return newHomePageResponse(request, emptyList(), hasNext = false)
            val path = if (data == "home:movies-new") "/peliculas-estreno" else "/peliculas-actualizadas"
            val targetUrl = "$base$path"
            val resp = fetchSite(targetUrl, referer = "$base/")
            val parsed = HDFullMarkup.parseCatalogPage(Jsoup.parse(resp.text, targetUrl), base, currentPage = 1)
            return newHomePageResponse(request, parsed.items.map { it.toSearchResponse() }, hasNext = false)
        }

        if (data == "home:recommended" || data == "home:popular-movies" || data == "home:popular-shows") {
            if (page > 1) return newHomePageResponse(request, emptyList(), hasNext = false)
            val resp = homeMutex.withLock {
                fetchSite("$base/", referer = "$base/")
            }
            val cards = HDFullMarkup.parseHomeSection(Jsoup.parse(resp.text, "$base/"), data, base)
            return newHomePageResponse(request, cards.map { it.toSearchResponse() }, hasNext = false)
        }

        if (data == "home:my-shows") {
            if (page > 1) return newHomePageResponse(request, emptyList(), hasNext = false)
            val resp = fetchSite("$base/my-shows", referer = "$base/", useCache = false)
            val doc = Jsoup.parse(resp.text, "$base/my-shows")
            val cards = HDFullMarkup.parseCatalogPage(doc, base, currentPage = 1).items
                .ifEmpty {
                    // On /my-shows pending episodes can also be rendered inside #my-shows or home-thumb-item
                    doc.select(".home-thumb-item a[href]").mapNotNull { a ->
                        val href = HDFullMarkup.resolveUrl(base, a.attr("href")) ?: return@mapNotNull null
                        if (!HDFullMarkup.isSiteUrl(href, base)) return@mapNotNull null
                        val img = a.selectFirst("img")
                        val title = img?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: img?.attr("title")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: return@mapNotNull null
                        HDFullCatalogCard(
                            title = title,
                            url = href,
                            posterUrl = HDFullMarkup.resolveCdnOrSiteUrl(base, img?.attr("src")),
                            kind = HDFullMarkup.detectKindFromUrl(href),
                        )
                    }.distinctBy { it.url }
                }
            return newHomePageResponse(request, cards.map { it.toSearchResponse() }, hasNext = false)
        }

        // Standard catalog path: "catalog:/peliculas/date", "catalog:/tags-peliculas/action", etc.
        val path = data.removePrefix("catalog:")
        val cachedPageUrl = if (page > 1) nextPageUrlCache["$data#$page"] else null
        val targetUrl = when {
            cachedPageUrl != null -> cachedPageUrl
            page <= 1 -> "$base$path"
            path.startsWith("/peliculas/") || path.startsWith("/series/") -> "$base$path/$page"
            else -> "$base$path/$page"
        }

        val resp = fetchSite(targetUrl, referer = "$base/")
        val parsed = HDFullMarkup.parseCatalogPage(Jsoup.parse(resp.text, targetUrl), base, currentPage = page)
        if (parsed.nextPageUrl != null) {
            nextPageUrlCache["$data#${page + 1}"] = parsed.nextPageUrl
        }
        val forceAnime = path.equals("/tags-tv/anime", ignoreCase = true)
        return newHomePageResponse(
            request,
            parsed.items.map { it.toSearchResponse(forceAnime = forceAnime) },
            hasNext = parsed.hasNext,
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        if (page > 1) return newSearchResponseList(emptyList(), hasNext = false)
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return newSearchResponseList(emptyList(), hasNext = false)

        val base = activeBaseUrl()
        var token = getCsrfToken(base)
        var resp = runSearchPost(base, token, trimmed)

        if (HDFullAuthHelper.looksLikeCsrfFailure(resp.code, resp.text)) {
            val freshFrom403 = HDFullAuthHelper.extractCsrfToken(resp.text)
            cachedCsrfToken = ""
            token = freshFrom403 ?: getCsrfToken(base)
            cachedCsrfToken = token
            cachedCsrfAtMs = System.currentTimeMillis()
            resp = runSearchPost(base, token, trimmed)
        }

        val cards = HDFullMarkup.parseSearchResults(Jsoup.parse(resp.text, "$base/buscar"), base)
        return newSearchResponseList(cards.map { it.toSearchResponse() }, hasNext = false)
    }

    private suspend fun runSearchPost(base: String, csrfToken: String, query: String): SiteResponse {
        val searchUrl = "$base/buscar"
        val session = ensureSession()
        val headers = HDFullAuthHelper.buildRequestHeaders(session, referer = "$base/", includeCookieHeader = false)
        val cookieMap = session.cookieMap().apply { this["language"] = session.normalizedLanguage() }

        val res = siteGate.withPermit {
            app.post(
                searchUrl,
                headers = headers,
                cookies = cookieMap,
                data = mapOf(
                    "__csrf_magic" to csrfToken,
                    "menu" to "search",
                    "query" to query,
                ),
                timeout = 18L,
            )
        }

        if (HDFullAuthHelper.looksLikeLoginPage(res.code, res.url, res.text)) {
            clearCaches()
            if (session.hasCredentials()) {
                reloginLocked(force = true)
                val freshToken = getCsrfToken(base)
                return runSearchPost(base, freshToken, query)
            }
            throw ErrorLoadingException(HDFullAuthHelper.AUTH_REQUIRED_MESSAGE)
        }

        return SiteResponse(res.code, res.url.ifBlank { searchUrl }, res.text)
    }

    override suspend fun search(query: String): List<SearchResponse>? = search(query, 1)?.items

    override suspend fun quickSearch(query: String): List<SearchResponse>? =
        if (query.trim().length < 2) emptyList() else search(query, 1)?.items

    override suspend fun load(url: String): LoadResponse? {
        val base = activeBaseUrl()
        val resolved = HDFullMarkup.resolveUrl(base, url) ?: return null
        val resp = fetchSite(resolved, referer = "$base/")
        val doc = Jsoup.parse(resp.text, resolved)
        val detail = HDFullMarkup.parseDetail(doc, resolved, base)

        // When user clicks an episode card from Home (e.g. Episodios Estreno), promote to full TV Series page
        if (detail.kind == HDFullMediaKind.EPISODE && !detail.parentSeriesUrl.isNullOrBlank()) {
            val parentResp = runCatching { fetchSite(detail.parentSeriesUrl, referer = resolved) }.getOrNull()
            if (parentResp != null) {
                val parentDetail = HDFullMarkup.parseDetail(
                    Jsoup.parse(parentResp.text, detail.parentSeriesUrl),
                    detail.parentSeriesUrl,
                    base,
                )
                return buildLoadResponse(parentDetail, parentResp.text, base)
            }
        }

        return buildLoadResponse(detail, resp.text, base)
    }

    private suspend fun buildLoadResponse(
        detail: HDFullDetailData,
        rawHtml: String,
        base: String,
    ): LoadResponse {
        val actorData = detail.actors.map { ActorData(Actor(it)) }
        val trailerUrl = HDFullMarkup.extractYouTubeTrailerUrl(rawHtml)

        when (detail.kind) {
            HDFullMediaKind.MOVIE, HDFullMediaKind.EPISODE -> {
                return newMovieLoadResponse(detail.title, detail.url, TvType.Movie, detail.url) {
                    this.posterUrl = detail.posterUrl
                    this.backgroundPosterUrl = detail.backdropUrl
                    this.plot = detail.plot
                    this.year = detail.year
                    detail.rating10?.let { this.score = Score.from10(it) }
                    if (detail.genres.isNotEmpty()) this.tags = detail.genres
                    if (actorData.isNotEmpty()) this.actors = actorData
                    detail.imdbUrl?.let { addImdbUrl(it) }
                    trailerUrl?.let { addTrailer(it) }
                }
            }

            HDFullMediaKind.LIST -> {
                val asEpisodes = detail.listItems.mapIndexed { idx, item ->
                    newEpisode(url = item.url, fix = false, initializer = {
                        this.name = item.title
                        this.season = 1
                        this.episode = idx + 1
                        this.posterUrl = item.posterUrl ?: detail.posterUrl
                    })
                }
                return newTvSeriesLoadResponse(detail.title, detail.url, TvType.TvSeries, asEpisodes) {
                    this.comingSoon = asEpisodes.isEmpty()
                    this.posterUrl = detail.posterUrl
                }
            }

            HDFullMediaKind.SERIES, HDFullMediaKind.ANIME -> {
                val tvType = if (detail.kind == HDFullMediaKind.ANIME) TvType.Anime else TvType.TvSeries
                val loadedEpisodes = fetchAllSeasonEpisodes(detail, base)
                    .ifEmpty { detail.fallbackEpisodes }

                val csEpisodes: List<Episode> = loadedEpisodes.map { ep ->
                    newEpisode(url = ep.episodeUrl, fix = false, initializer = {
                        val badgeStr = ep.languages.takeIf { it.isNotEmpty() }
                            ?.joinToString(", ") { HDFullMarkup.displayLangBadge(it) }
                        this.name = ep.episodeTitle
                        this.season = ep.season
                        this.episode = ep.episode
                        this.posterUrl = ep.thumbUrl ?: ep.showPosterUrl ?: detail.posterUrl
                        if (!badgeStr.isNullOrBlank()) {
                            this.description = "Audios: $badgeStr"
                        }
                    })
                }

                val seasonNamesList = if (detail.seasons.isNotEmpty()) {
                    detail.seasons.map { s -> SeasonData(s.seasonNumber, s.name, s.seasonNumber) }
                } else {
                    loadedEpisodes.map { it.season }.distinct().sorted().map { s ->
                        SeasonData(s, "Temporada $s", s)
                    }
                }

                return newTvSeriesLoadResponse(detail.title, detail.url, tvType, csEpisodes) {
                    this.comingSoon = csEpisodes.isEmpty()
                    this.posterUrl = detail.posterUrl
                    this.backgroundPosterUrl = detail.backdropUrl
                    this.plot = detail.plot
                    this.year = detail.year
                    this.showStatus = when (detail.isOngoing) {
                        true -> ShowStatus.Ongoing
                        false -> ShowStatus.Completed
                        null -> null
                    }
                    detail.rating10?.let { this.score = Score.from10(it) }
                    if (detail.genres.isNotEmpty()) this.tags = detail.genres
                    if (actorData.isNotEmpty()) this.actors = actorData
                    detail.imdbUrl?.let { addImdbUrl(it) }
                    trailerUrl?.let { addTrailer(it) }
                    if (seasonNamesList.isNotEmpty()) this.seasonNames = seasonNamesList
                }
            }
        }
    }

    private suspend fun fetchAllSeasonEpisodes(
        detail: HDFullDetailData,
        base: String,
    ): List<HDFullEpisodeRecord> {
        val uiLang = sessionStore.read().normalizedLanguage()
        val fallbackPermalink = detail.showPermalink.orEmpty()
        val fallbackTitle = detail.title

        val collected = mutableListOf<HDFullEpisodeRecord>()
        val queriedSeasonNumbers = HashSet<Int>()

        if (detail.seasons.isNotEmpty()) {
            val seasonResults = coroutineScope {
                detail.seasons.map { season ->
                    queriedSeasonNumbers.add(season.seasonNumber)
                    async(Dispatchers.IO) {
                        seasonGate.withPermit {
                            runCatching {
                                val seasonResp = runCatching {
                                    fetchSite(season.url, referer = detail.url)
                                }.getOrNull()
                                val ctx = seasonResp?.text?.let(HDFullMarkup::parseSeasonContext)
                                val sid = ctx?.first ?: detail.showId ?: return@runCatching emptyList()
                                val ssid = ctx?.second ?: season.seasonNumber.toString()
                                val ajaxResp = fetchSite(
                                    url = "$base/a/episodes",
                                    referer = season.url,
                                    postForm = mapOf(
                                        "action" to "season",
                                        "start" to "0",
                                        "limit" to "0",
                                        "show" to sid,
                                        "season" to ssid,
                                    ),
                                    isAjax = true,
                                    useCache = true,
                                )
                                HDFullMarkup.parseEpisodesJson(
                                    jsonText = ajaxResp.text,
                                    baseUrl = base,
                                    uiLanguage = uiLang,
                                    fallbackPermalink = fallbackPermalink,
                                    fallbackShowTitle = fallbackTitle,
                                    fallbackSeason = season.seasonNumber,
                                )
                            }.getOrElse { emptyList() }
                        }
                    }
                }.awaitAll()
            }
            collected.addAll(seasonResults.flatten())
        }

        // Fallback for single-season / non-standard shows where #season-list has no /temporada-N links
        // or returned empty from season URLs: query show.js `action=latest` + direct `action=season`!
        val showId = detail.showId
        if (collected.isEmpty() && !showId.isNullOrBlank()) {
            val latestEpisodes = runCatching {
                val latestResp = fetchSite(
                    url = "$base/a/episodes",
                    referer = detail.url,
                    postForm = mapOf(
                        "action" to "latest",
                        "start" to "0",
                        "limit" to "500",
                        "elang" to "ALL",
                        "show" to showId,
                    ),
                    isAjax = true,
                    useCache = true,
                )
                HDFullMarkup.parseEpisodesJson(
                    jsonText = latestResp.text,
                    baseUrl = base,
                    uiLanguage = uiLang,
                    fallbackPermalink = fallbackPermalink,
                    fallbackShowTitle = fallbackTitle,
                )
            }.getOrElse { emptyList() }
            collected.addAll(latestEpisodes)

            val candidateSeasons = (latestEpisodes.map { it.season } + listOf(1, 0))
                .distinct()
                .filter { it !in queriedSeasonNumbers }

            if (candidateSeasons.isNotEmpty()) {
                val directSeasons = coroutineScope {
                    candidateSeasons.map { sNum ->
                        async(Dispatchers.IO) {
                            seasonGate.withPermit {
                                runCatching {
                                    val ajaxResp = fetchSite(
                                        url = "$base/a/episodes",
                                        referer = detail.url,
                                        postForm = mapOf(
                                            "action" to "season",
                                            "start" to "0",
                                            "limit" to "0",
                                            "show" to showId,
                                            "season" to sNum.toString(),
                                        ),
                                        isAjax = true,
                                        useCache = true,
                                    )
                                    HDFullMarkup.parseEpisodesJson(
                                        jsonText = ajaxResp.text,
                                        baseUrl = base,
                                        uiLanguage = uiLang,
                                        fallbackPermalink = fallbackPermalink,
                                        fallbackShowTitle = fallbackTitle,
                                        fallbackSeason = sNum,
                                    )
                                }.getOrElse { emptyList() }
                            }
                        }
                    }.awaitAll()
                }
                collected.addAll(directSeasons.flatten())
            }
        }

        if (collected.isEmpty()) return emptyList()
        return collected
            .distinctBy { "${it.season}x${it.episode}" }
            .sortedWith(compareBy({ it.season }, { it.episode }))
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val base = activeBaseUrl()
        val targetUrl = HDFullMarkup.resolveUrl(base, data) ?: return false
        HDFullLog.i("loadLinks → $targetUrl")
        val resp = fetchSite(targetUrl, referer = "$base/", useCache = false)
        val doc = Jsoup.parse(resp.text, targetUrl)
        val preferredAudio = sessionStore.read().normalizedPreferredAudio()
        val mirrors = HDFullMarkup.parsePlayableMirrors(resp.text, doc, preferredAudio)
        if (mirrors.isEmpty()) {
            HDFullLog.w(
                "loadLinks: sin espejos en la página (HTTP ${resp.code}) · " +
                    "varAd=${HDFullCrypto.extractAdVar(resp.text) != null} · " +
                    "selectores=${doc.select("#embed-list .embed-selector").size}",
            )
            return false
        }
        val porIdioma = mirrors.groupingBy { HDFullMarkup.displayLangBadge(it.langCode) }.eachCount()
        HDFullLog.i("loadLinks: ${mirrors.size} espejo(s) reproducibles → $porIdioma")

        val emitted = AtomicBoolean(false)
        val seen = Collections.synchronizedSet(mutableSetOf<String>())
        val lock = Any()

        val safeSubCallback: (SubtitleFile) -> Unit = { sub ->
            if (seen.add("SUB|${sub.url}")) {
                synchronized(lock) { subtitleCallback(sub) }
            }
        }

        // Limit to the top 24 prioritized streaming mirrors to avoid slamming 100+ redundant embeds
        // Presupuesto global: los espejos con captcha no pueden encadenarse sin fin.
        val deadlineMs = System.currentTimeMillis() + 34_000L
        // Los reproductores con captcha se resuelven despacio y hay límite por IP:
        // se atienden los primeros (Latino primero) y el resto se deja para otra pasada.
        val conCaptcha = setOf("powwideo", "powvideo", "streamplay", "straemplay")
        val esConCaptcha = { url: String -> conCaptcha.any { it in url.lowercase(Locale.ROOT) } }
        val sinCaptcha = mirrors.filterNot { esConCaptcha(it.embedUrl) }
        val pendientesCaptcha = mirrors.filter { esConCaptcha(it.embedUrl) }
        val seleccion = sinCaptcha + pendientesCaptcha.take(3)
        HDFullLog.d("loadLinks: se intentan ${seleccion.size} de ${mirrors.size} espejo(s)")

        // PowVideo y Streamplay solo entregan el vídeo si una persona resuelve su
        // reCAPTCHA, así que cuando no hay otras fuentes se abre el reproductor en un
        // WebView para marcarlo a mano (igual que en el navegador).
        val emitir: (ExtractorLink) -> Unit = { link ->
            if (seen.add("${link.url}|${link.name}")) {
                synchronized(lock) {
                    emitted.set(true)
                    callback(link)
                }
            }
        }

        var captchaOfrecido = false
        if (sinCaptcha.isEmpty() && pendientesCaptcha.isNotEmpty()) {
            captchaOfrecido = true
            resolverCaptchaAMano(pendientesCaptcha, targetUrl, emitir)
        }

        if (sinCaptcha.isNotEmpty()) {
            seleccion.amap { mirror ->
                HDFullExtractorDispatcher.extractMirror(
                    mirror = mirror,
                    pageReferer = targetUrl,
                    deadlineMs = deadlineMs,
                    subtitleCallback = safeSubCallback,
                    callback = emitir,
                )
            }
        }

        if (!emitted.get() && !captchaOfrecido && pendientesCaptcha.isNotEmpty()) {
            resolverCaptchaAMano(pendientesCaptcha, targetUrl, emitir)
        }

        if (!emitted.get()) {
            HDFullLog.w("loadLinks: 0 enlaces extraídos de ${mirrors.size} espejo(s)")
        } else {
            HDFullLog.i("loadLinks: enlaces entregados (${seen.size} únicos)")
        }
        return emitted.get()
    }

    /**
     * Abre el reproductor en un WebView para que el usuario resuelva su reCAPTCHA y
     * entrega las fuentes que aparezcan. Se prueban como mucho dos espejos: si el
     * usuario cierra el diálogo se deja de insistir.
     */
    private suspend fun resolverCaptchaAMano(
        espejos: List<HDFullPlayableMirror>,
        pageReferer: String,
        emitir: (ExtractorLink) -> Unit,
    ) {
        if (!HDFullCaptchaManual.disponible()) {
            HDFullLog.w("captcha manual: no se pudo acceder a la actividad de la app")
            return
        }
        // PowVideo primero: es el que reproduce en el navegador con este episodio.
        val orden = espejos.sortedBy { if ("powwideo" in it.embedUrl || "powvideo" in it.embedUrl) 0 else 1 }
        for (mirror in orden.take(2)) {
            val desde = System.currentTimeMillis()
            val fuentes = HDFullCaptchaManual.resolver(mirror.embedUrl, pageReferer)
            HDFullLog.d(
                "captcha manual: el diálogo estuvo abierto ${(System.currentTimeMillis() - desde) / 1000} s " +
                    "→ ${fuentes.size} fuente(s)",
            )
            if (fuentes.isNotEmpty()) {
                val nombre = if ("streamplay" in mirror.embedUrl || "straemplay" in mirror.embedUrl) {
                    "Streamplay"
                } else {
                    "PowVideo"
                }
                HDFullLog.i("captcha manual: ${fuentes.size} fuente(s) de $nombre (${mirror.embedUrl})")
                emitParsedSources(
                    sourceName = nombre,
                    sources = fuentes,
                    referer = mirror.embedUrl,
                    headers = mapOf(
                        "User-Agent" to HDFullAuthHelper.DEFAULT_USER_AGENT,
                        "Referer" to mirror.embedUrl,
                    ),
                    callback = emitir,
                )
                return
            }
            if (HDFullCaptchaManual.cancelado) {
                HDFullLog.d("captcha manual: cerrado por el usuario")
                return
            }
        }
    }
}
