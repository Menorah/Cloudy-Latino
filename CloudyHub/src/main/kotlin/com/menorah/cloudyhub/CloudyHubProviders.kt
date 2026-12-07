package com.menorah.cloudyhub

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.ProviderType
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SeasonData
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.addDate
import com.lagradost.cloudstream3.mainPage
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

abstract class BaseCloudyHubProvider(
    protected val configStore: CloudyHubConfigStore,
    protected val networkClient: CloudyHubNetworkClient,
    protected val aggregator: CloudyHubAggregator,
) : MainAPI() {
    override var mainUrl = "https://www.themoviedb.org"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val providerType = ProviderType.MetaProvider
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AnimeMovie,
    )

    override val getMainPageTimeoutMs: Long? = 30_000L
    override val searchTimeoutMs: Long? = 25_000L
    override val quickSearchTimeoutMs: Long? = 15_000L
    override val loadTimeoutMs: Long? = 30_000L
    // Presupuesto global del agregado: debe superar lo que declaran los complementos internos
    // (PelisJuanita pide hasta 60 s para `loadLinks`) para que el watchdog de CloudStream no corte
    // el agregado antes de que terminen sus proveedores.
    override val loadLinksTimeoutMs: Long? = 180_000L

    protected fun encodeFeedSpec(spec: CloudyHubFeedSpec): MainPageData =
        mainPage(CloudyHubJson.mapper.writeValueAsString(spec), spec.title)

    protected fun TmdbCatalogEntry.toSearchResponse(): SearchResponse {
        val url = "$mainUrl/$mediaType/$id"
        val scoreObj = voteAverage?.takeIf { it > 0.0 }?.let { Score.from10(it) }
        return when {
            mediaType == "movie" && isAnime -> newMovieSearchResponse(title, url, TvType.AnimeMovie) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.year = this@toSearchResponse.year
                this.score = scoreObj
            }
            mediaType == "movie" -> newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.year = this@toSearchResponse.year
                this.score = scoreObj
            }
            isAnime -> newAnimeSearchResponse(title, url, TvType.Anime) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.score = scoreObj
            }
            else -> newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = this@toSearchResponse.posterUrl
                this.year = this@toSearchResponse.year
                this.score = scoreObj
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val spec = runCatching {
            CloudyHubJson.mapper.readValue(request.data, CloudyHubFeedSpec::class.java)
        }.getOrNull() ?: return newHomePageResponse(request, emptyList(), hasNext = false)

        val settings = configStore.read()
        val result = networkClient.fetchCatalog(spec, page, settings)
        return newHomePageResponse(
            request,
            result.items.map { it.toSearchResponse() },
            hasNext = result.hasNext,
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val clean = query.trim()
        if (clean.isEmpty()) return newSearchResponseList(emptyList(), hasNext = false)
        val settings = configStore.read()
        val result = networkClient.searchMulti(clean, page, settings)
        return newSearchResponseList(
            result.items.map { it.toSearchResponse() },
            hasNext = result.hasNext,
        )
    }

    override suspend fun search(query: String): List<SearchResponse>? = search(query, 1)?.items

    override suspend fun quickSearch(query: String): List<SearchResponse>? {
        val clean = query.trim()
        if (clean.length < 2) return emptyList()
        return search(clean, 1)?.items
    }

    override suspend fun load(url: String): LoadResponse? {
        val match = TMDB_URL_REGEX.find(url)
            ?: throw ErrorLoadingException("URL de TMDB inválida: $url")
        val mediaType = if (match.groupValues[1].equals("tv", ignoreCase = true)) "tv" else "movie"
        val tmdbId = match.groupValues[2].toIntOrNull()
            ?: throw ErrorLoadingException("ID de TMDB inválido: $url")

        val settings = configStore.read()

        val (detail, mdblist) = coroutineScope {
            val detailDef = async { networkClient.fetchDetail(tmdbId, mediaType, settings) }
            val mdbDef = async { networkClient.fetchMdblist(tmdbId, mediaType, settings) }
            detailDef.await() to mdbDef.await()
        }

        val info = detail ?: throw ErrorLoadingException("No se pudo cargar la ficha de TMDB (#$tmdbId)")
        val canonicalUrl = "$mainUrl/${info.mediaType}/${info.id}"

        val primaryScore10 = mdblist?.resolveScoreOutOf10(settings.primaryScoreEnum(), info.voteAverage)
            ?: info.voteAverage?.takeIf { it > 0.0 }
        val scoreObj = primaryScore10?.let { Score.from10(it) }

        val badges = if (settings.showMdblistBadges) {
            mdblist?.toRatingBadges(info.voteAverage)
                ?: CloudyHubParsers.buildStandaloneRatingBadges(info.voteAverage)
        } else {
            emptyList()
        }

        val resolvedLogoUrl = if (settings.showTitleLogos) info.logoUrl else null

        CloudyHubRatingRegistry.put(
            CloudyHubRatingSnapshot(
                canonicalUrl = canonicalUrl,
                title = info.title,
                year = info.year,
                badges = badges,
                plainOverview = info.overview,
                logoUrl = resolvedLogoUrl,
            ),
        )

        val combinedTags = info.genres.distinct()
        val composedPlot = if (badges.isNotEmpty()) {
            buildString {
                append(CloudyHubParsers.formatHtmlFallbackLine(badges))
                if (!info.overview.isNullOrBlank()) {
                    append("<br><br>")
                    append(CloudyHubParsers.escapeHtml(info.overview))
                }
            }
        } else {
            info.overview
        }

        val actorsList = info.actors.map { a ->
            ActorData(
                actor = Actor(a.name, a.imageUrl),
                roleString = a.character,
            )
        }
        val recList = info.recommendations
            .filter { !(it.id == info.id && it.mediaType == info.mediaType) }
            .map { it.toSearchResponse() }

        return if (info.mediaType == "movie") {
            val payload = CloudyHubPlayPayload(
                tmdbId = info.id,
                imdbId = info.imdbId,
                mediaType = "movie",
                isAnime = info.isAnime,
                title = info.title,
                originalTitle = info.originalTitle,
                alternativeTitles = info.alternativeTitles,
                year = info.year,
            )
            val dataJson = CloudyHubJson.mapper.writeValueAsString(payload)
            val tvType = if (info.isAnime) TvType.AnimeMovie else TvType.Movie
            newMovieLoadResponse(info.title, canonicalUrl, tvType, dataJson) {
                this.posterUrl = info.posterUrl
                this.backgroundPosterUrl = info.backdropUrl ?: info.posterUrl
                this.logoUrl = resolvedLogoUrl
                this.year = info.year
                this.plot = composedPlot
                this.tags = combinedTags
                this.duration = info.runtimeMinutes
                this.score = scoreObj
                this.contentRating = info.contentRating
                this.recommendations = recList
                addImdbId(info.imdbId)
                addTMDbId(info.id.toString())
                if (settings.showTrailers) {
                    addTrailer(info.trailerUrls)
                }
                if (actorsList.isNotEmpty()) this.actors = actorsList
            }
        } else {
            val seasonGate = Semaphore(5)
            val seasonEpisodes = coroutineScope {
                info.seasons.map { season ->
                    async {
                        seasonGate.withPermit {
                            networkClient.fetchSeasonEpisodes(info.id, season.seasonNumber, settings)
                        }
                    }
                }.awaitAll().flatten()
            }

            val csEpisodes: List<Episode> = seasonEpisodes.map { ep ->
                val epPayload = CloudyHubPlayPayload(
                    tmdbId = info.id,
                    imdbId = info.imdbId,
                    mediaType = "tv",
                    isAnime = info.isAnime,
                    title = info.title,
                    originalTitle = info.originalTitle,
                    alternativeTitles = info.alternativeTitles,
                    year = info.year,
                    season = ep.season,
                    episode = ep.episode,
                )
                val epDataJson = CloudyHubJson.mapper.writeValueAsString(epPayload)
                newEpisode(url = epDataJson, fix = false, initializer = {
                    this.name = ep.name
                    this.season = ep.season
                    this.episode = ep.episode
                    this.posterUrl = ep.stillUrl ?: info.backdropUrl ?: info.posterUrl
                    this.description = ep.overview
                    this.runTime = ep.runtime
                    if (!ep.airDate.isNullOrBlank()) {
                        addDate(ep.airDate)
                    }
                })
            }

            val seasonNames = info.seasons.map { s ->
                SeasonData(s.seasonNumber, s.name, s.seasonNumber)
            }
            val tvType = if (info.isAnime) TvType.Anime else TvType.TvSeries

            newTvSeriesLoadResponse(info.title, canonicalUrl, tvType, csEpisodes) {
                this.comingSoon = csEpisodes.isEmpty()
                this.posterUrl = info.posterUrl
                this.backgroundPosterUrl = info.backdropUrl ?: info.posterUrl
                this.logoUrl = resolvedLogoUrl
                this.year = info.year
                this.plot = composedPlot
                this.tags = combinedTags
                this.duration = info.runtimeMinutes
                this.score = scoreObj
                this.contentRating = info.contentRating
                this.showStatus = when (info.isOngoing) {
                    true -> ShowStatus.Ongoing
                    false -> ShowStatus.Completed
                    null -> null
                }
                this.seasonNames = seasonNames
                this.recommendations = recList
                addImdbId(info.imdbId)
                addTMDbId(info.id.toString())
                if (settings.showTrailers) {
                    addTrailer(info.trailerUrls)
                }
                if (actorsList.isNotEmpty()) this.actors = actorsList
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val payload = runCatching {
            CloudyHubJson.mapper.readValue(data, CloudyHubPlayPayload::class.java)
        }.getOrNull() ?: return false

        return aggregator.collectLinks(
            payload = payload,
            isCasting = isCasting,
            subtitleCallback = subtitleCallback,
            callback = callback,
        )
    }

    companion object {
        private val TMDB_URL_REGEX = Regex("""themoviedb\.org/(movie|tv)/(\d+)""", RegexOption.IGNORE_CASE)
    }
}

class CloudyHubGeneralProvider(
    configStore: CloudyHubConfigStore,
    networkClient: CloudyHubNetworkClient,
    aggregator: CloudyHubAggregator,
) : BaseCloudyHubProvider(configStore, networkClient, aggregator) {
    override var name = CloudyHubSettings.GENERAL_PROVIDER_NAME

    override val mainPage: List<MainPageData>
        get() {
            val settings = configStore.read()
            val selected = HomeCategory.entries.filter { it.id in settings.enabledCategories }
                .ifEmpty { HomeCategory.entries.filter { it.defaultEnabled } }
            return selected.map { cat ->
                encodeFeedSpec(CloudyHubCatalogBuilder.feedSpecsForCategory(cat, settings))
            }
        }
}

class CloudyHubServiceProvider(
    val service: StreamingService,
    configStore: CloudyHubConfigStore,
    networkClient: CloudyHubNetworkClient,
    aggregator: CloudyHubAggregator,
) : BaseCloudyHubProvider(configStore, networkClient, aggregator) {
    override var name = service.providerName

    override val mainPage: List<MainPageData>
        get() {
            val settings = configStore.read()
            return CloudyHubCatalogBuilder.feedSpecsForService(service, settings)
                .map { encodeFeedSpec(it) }
        }
}
