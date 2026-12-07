package com.menorah.cloudyhub

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.ProviderType
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.DrmExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

data class DiscoveredProviderInfo(
    val api: MainAPI,
    val name: String,
    val lang: String,
    val supportsMovies: Boolean,
    val supportsSeries: Boolean,
    val supportsAnime: Boolean,
)

class CloudyHubAggregator(
    private val configStore: CloudyHubConfigStore,
) {
    private data class CachedProviderLoad(
        val storedAtMs: Long,
        val response: LoadResponse?,
    )

    private data class CapturedLink(
        val providerName: String,
        val link: ExtractorLink,
        val audio: AudioLanguage,
    )

    private val loadCache = ConcurrentHashMap<String, CachedProviderLoad>()

    fun clearCaches() {
        loadCache.clear()
    }

    fun discoverInstalledProviders(): List<DiscoveredProviderInfo> {
        val snapshot = runCatching {
            APIHolder.allProviders.withLock { APIHolder.allProviders.toList() }
        }.getOrDefault(emptyList())

        val seenNames = HashSet<String>()
        val discovered = mutableListOf<DiscoveredProviderInfo>()
        for (api in snapshot) {
            val apiName = api.name.trim()
            if (apiName.isEmpty()) continue
            if (CloudyHubSettings.isSelfProviderName(apiName)) continue
            if (api.providerType == ProviderType.MetaProvider) continue
            if (!seenNames.add(apiName)) continue

            discovered.add(
                DiscoveredProviderInfo(
                    api = api,
                    name = apiName,
                    lang = api.lang.trim().ifEmpty { "?" },
                    supportsMovies = TvType.Movie in api.supportedTypes || TvType.AnimeMovie in api.supportedTypes,
                    supportsSeries = TvType.TvSeries in api.supportedTypes,
                    supportsAnime = TvType.Anime in api.supportedTypes || TvType.AnimeMovie in api.supportedTypes,
                ),
            )
        }
        return discovered.sortedBy { it.name.lowercase() }
    }

    private fun selectedOrderedProviders(
        payload: CloudyHubPlayPayload,
        settings: CloudyHubSettings,
    ): Pair<List<DiscoveredProviderInfo>, List<String>> {
        val discovered = discoverInstalledProviders()
        val byName = discovered.associateBy { it.name }
        val orderedNames = settings.orderedProviders(discovered.map { it.name })

        val eligible = mutableListOf<DiscoveredProviderInfo>()
        for (name in orderedNames) {
            if (!settings.isProviderSelected(name)) continue
            val info = byName[name] ?: continue
            val typeOk = if (payload.isMovie()) {
                info.supportsMovies || info.supportsAnime
            } else {
                info.supportsSeries || info.supportsAnime
            }
            if (typeOk) eligible.add(info)
        }
        return eligible to orderedNames
    }

    private fun SearchResponse.toCandidate(): SourceSearchCandidate {
        val yearVal = when (this) {
            is MovieSearchResponse -> this.year
            is TvSeriesSearchResponse -> this.year
            else -> null
        } ?: CloudyHubMatcher.extractYearFromTitle(this.name)
        val t = this.type
        val movieLike = t == TvType.Movie || t == TvType.AnimeMovie || this is MovieSearchResponse
        val seriesLike = t == TvType.TvSeries || t == TvType.AsianDrama || this is TvSeriesSearchResponse
        val animeLike = t == TvType.Anime || t == TvType.AnimeMovie || this is AnimeSearchResponse

        return SourceSearchCandidate(
            title = this.name,
            url = this.url,
            year = yearVal,
            isMovieLike = movieLike,
            isSeriesLike = seriesLike,
            isAnimeLike = animeLike,
        )
    }

    private fun Episode.toCandidate(index: Int): SourceEpisodeCandidate =
        SourceEpisodeCandidate(
            season = this.season,
            episode = this.episode,
            title = this.name,
            data = this.data,
            index = index,
        )

    internal suspend fun searchBestCandidate(
        api: MainAPI,
        payload: CloudyHubPlayPayload,
    ): SourceSearchCandidate? {
        val queries = payload.candidateTitles().distinct().take(3)
        for (q in queries) {
            // `MainAPI.search(String)` está obsoleto y lanza NotImplementedError en los plugins que
            // solo implementan `search(String, Int)` (PelisJuanita): se usa la versión paginada y,
            // si no devuelve nada, se reintenta con la antigua por compatibilidad.
            val results = runCatching { api.search(q, 1)?.items }
                .getOrNull()
                .orEmpty()
                .ifEmpty { runCatching { api.search(q) }.getOrNull().orEmpty() }
            if (results.isEmpty()) continue
            val best = CloudyHubMatcher.pickBestCandidate(
                payload = payload,
                candidates = results.map { it.toCandidate() },
            )
            if (best != null) return best
        }
        return null
    }

    private suspend fun loadMatchedProviderResponse(
        info: DiscoveredProviderInfo,
        payload: CloudyHubPlayPayload,
    ): LoadResponse? {
        val cacheKey = "${info.name}|${payload.mediaType}|${payload.tmdbId}"
        val now = System.currentTimeMillis()
        loadCache[cacheKey]?.let { cached ->
            if (now - cached.storedAtMs < MATCH_CACHE_TTL_MS) {
                return cached.response
            }
        }

        val bestMatch = searchBestCandidate(info.api, payload) ?: run {
            loadCache[cacheKey] = CachedProviderLoad(now, null)
            return null
        }

        val loaded = try {
            info.api.load(bestMatch.url)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        loadCache[cacheKey] = CachedProviderLoad(now, loaded)
        return loaded
    }

    private fun resolveTargetDataUrls(
        loaded: LoadResponse,
        payload: CloudyHubPlayPayload,
        preferredAudio: PreferredAudio,
    ): List<String> {
        if (payload.isMovie()) {
            return when (loaded) {
                is MovieLoadResponse -> listOfNotNull(loaded.dataUrl.takeIf { it.isNotBlank() })
                is TvSeriesLoadResponse -> listOfNotNull(loaded.episodes.firstOrNull()?.data)
                is AnimeLoadResponse -> {
                    val out = LinkedHashSet<String>()
                    val lists = orderedAnimeLists(loaded, preferredAudio)
                    for (eps in lists) {
                        eps.firstOrNull()?.data?.takeIf { it.isNotBlank() }?.let { out.add(it) }
                    }
                    out.toList()
                }
                else -> emptyList()
            }
        }

        return when (loaded) {
            is TvSeriesLoadResponse -> {
                val cands = loaded.episodes.mapIndexed { idx, ep -> ep.toCandidate(idx) }
                listOfNotNull(CloudyHubMatcher.findMatchingEpisode(cands, payload.season, payload.episode)?.data)
            }
            is AnimeLoadResponse -> {
                val out = LinkedHashSet<String>()
                for (eps in orderedAnimeLists(loaded, preferredAudio)) {
                    val cands = eps.mapIndexed { idx, ep -> ep.toCandidate(idx) }
                    CloudyHubMatcher.findMatchingEpisode(cands, payload.season, payload.episode)
                        ?.data
                        ?.takeIf { it.isNotBlank() }
                        ?.let { out.add(it) }
                }
                out.toList()
            }
            is MovieLoadResponse -> {
                listOfNotNull(loaded.dataUrl.takeIf { it.isNotBlank() })
            }
            else -> emptyList()
        }
    }

    private fun orderedAnimeLists(
        anime: AnimeLoadResponse,
        preferredAudio: PreferredAudio,
    ): List<List<Episode>> {
        val dubbed = anime.episodes[DubStatus.Dubbed].orEmpty()
        val subbed = anime.episodes[DubStatus.Subbed].orEmpty()
        val none = anime.episodes[DubStatus.None].orEmpty()
        return when (preferredAudio) {
            PreferredAudio.SUBTITLED -> listOf(subbed, dubbed, none)
            else -> listOf(dubbed, subbed, none)
        }.filter { it.isNotEmpty() }
    }

    private suspend fun wrapAndRelabelLink(
        providerName: String,
        link: ExtractorLink,
        detectedAudio: AudioLanguage,
    ): ExtractorLink {
        val displayName = CloudyHubAudio.formatDisplayName(providerName, link.name, detectedAudio)
        val sourceLabel = CloudyHubAudio.formatSourceName(providerName, link.source)

        return if (link is DrmExtractorLink) {
            newDrmExtractorLink(
                source = sourceLabel,
                name = displayName,
                url = link.url,
                type = link.type,
                uuid = link.uuid,
            ) {
                this.referer = link.referer
                this.quality = link.quality
                this.headers = link.headers
                this.extractorData = link.extractorData
                this.audioTracks = link.audioTracks
                this.kid = link.kid
                this.key = link.key
                this.kty = link.kty
                this.keyRequestParameters = link.keyRequestParameters
                this.licenseUrl = link.licenseUrl
            }
        } else {
            newExtractorLink(
                source = sourceLabel,
                name = displayName,
                url = link.url,
                type = link.type,
            ) {
                this.referer = link.referer
                this.quality = link.quality
                this.headers = link.headers
                this.extractorData = link.extractorData
                this.audioTracks = link.audioTracks
            }
        }
    }

    suspend fun collectLinks(
        payload: CloudyHubPlayPayload,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val settings = configStore.read()
        val (providers, orderedNames) = selectedOrderedProviders(payload, settings)
        if (providers.isEmpty()) return false

        val baseTimeoutMs = settings.normalizedTimeoutSec() * 1000L
        val capturedLinks = Collections.synchronizedList(mutableListOf<CapturedLink>())
        val seenSubUrls = Collections.synchronizedSet(HashSet<String>())

        val safeSubCallback: (SubtitleFile) -> Unit = { sub ->
            if (sub.url.isNotBlank() && seenSubUrls.add(sub.url)) {
                subtitleCallback(sub)
            }
        }

        coroutineScope {
            providers.map { info ->
                async {
                    val discoveryTimeout = stageTimeoutMs(
                        baseTimeoutMs,
                        info.api.searchTimeoutMs,
                        info.api.loadTimeoutMs,
                    )
                    val loaded = withTimeoutOrNull(discoveryTimeout) {
                        loadMatchedProviderResponse(info, payload)
                    } ?: return@async
                    val targetDatas = resolveTargetDataUrls(
                        loaded = loaded,
                        payload = payload,
                        preferredAudio = settings.preferredAudioEnum(),
                    )
                    val linksTimeout = stageTimeoutMs(baseTimeoutMs, info.api.loadLinksTimeoutMs)
                    for (epData in targetDatas) {
                        try {
                            withTimeoutOrNull(linksTimeout) {
                                info.api.loadLinks(
                                    data = epData,
                                    isCasting = isCasting,
                                    subtitleCallback = safeSubCallback,
                                    callback = { link ->
                                        if (link.url.isNotBlank()) {
                                            val audio = CloudyHubAudio.classify(link.source, link.name, link.url)
                                            capturedLinks.add(
                                                CapturedLink(
                                                    providerName = info.name,
                                                    link = link,
                                                    audio = audio,
                                                ),
                                            )
                                        }
                                    },
                                )
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            // Isolate misbehaving external plugins so other providers still deliver links
                            runCatching {
                                android.util.Log.w(
                                    "CloudyHub",
                                    "loadLinks de ${info.name} falló: ${t.javaClass.simpleName}: ${t.message}",
                                )
                            }
                        }
                    }
                }
            }.awaitAll()
        }

        val sorted = CloudyHubAudio.filterSortAndDeduplicate(
            items = capturedLinks.toList(),
            settings = settings,
            providerOrder = orderedNames,
        ) { entry ->
            CapturedStreamMeta(
                providerName = entry.providerName,
                source = entry.link.source,
                name = entry.link.name,
                url = entry.link.url,
                referer = entry.link.referer,
                quality = entry.link.quality,
                hasExplicitAudioTracks = entry.link.audioTracks.isNotEmpty(),
            )
        }

        if (sorted.isEmpty()) return false

        for (entry in sorted) {
            callback(wrapAndRelabelLink(entry.providerName, entry.link, entry.audio))
        }
        return true
    }

    companion object {
        private const val MATCH_CACHE_TTL_MS = 30 * 60 * 1000L

        /** Tope duro por etapa: ningún plugin puede colgar el agregado. */
        private const val MAX_STAGE_TIMEOUT_MS = 180_000L

        /**
         * Los plugins declaran sus propios tiempos (`searchTimeoutMs`, `loadTimeoutMs`,
         * `loadLinksTimeoutMs`). Se usa el mayor entre el ajuste del usuario y lo declarado:
         * PelisJuanita necesita hasta 60 s para resolver sus fuentes y con el ajuste por defecto
         * (10 s) se quedaba sin enlaces.
         */
        internal fun stageTimeoutMs(defaultMs: Long, vararg declaredMs: Long?): Long {
            val declared = declaredMs.filterNotNull().maxOrNull() ?: 0L
            return maxOf(defaultMs, declared).coerceIn(4_000L, MAX_STAGE_TIMEOUT_MS)
        }
    }
}
