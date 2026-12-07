package com.menorah.cloudyhub

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

// Added to a temporary build only; never part of the published plugin.
object PlaybackProbe {
    private const val TAG = "CSPlaybackProbe"

    fun start(context: Context) {
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            try {
                // Se espera a que CloudStream cargue el resto de complementos instalados.
                delay(15_000)
                withTimeout(900_000) {
                    val providers = runCatching {
                        APIHolder.allProviders.withLock { APIHolder.allProviders.toList() }
                    }.getOrDefault(emptyList())
                    Log.i(
                        TAG,
                        "providers=" + providers.joinToString(", ") {
                            "${it.name}:${it.providerType}:types=${it.supportedTypes.map { tv -> tv.name }}:lang=${it.lang}"
                        },
                    )

                    val store = AndroidCloudyHubConfigStore(context)
                    val names = providers.map { it.name.trim() }.filter { it.isNotEmpty() }.distinct()
                    store.save(
                        store.read().copy(
                            knownProviders = names.toSet(),
                            enabledProviders = names.toSet(),
                            autoIncludeNewProviders = true,
                            perProviderTimeoutSec = 10,
                        ),
                    )

                    val discovered = runCatching { CloudyHubAggregator(store).discoverInstalledProviders() }
                        .getOrElse { emptyList() }
                    Log.i(
                        TAG,
                        "descubiertos=" + discovered.joinToString(", ") {
                            "${it.name} movies=${it.supportsMovies} series=${it.supportsSeries}"
                        },
                    )
                    val settingsNow = store.read()
                    for (info in discovered) {
                        Log.i(
                            TAG,
                            "elegible ${info.name}=${settingsNow.isProviderSelected(info.name)} " +
                                "timeout=${settingsNow.normalizedTimeoutSec()}s",
                        )
                    }
                    measureProviderDirectly(providers, "PelisJuanita", "intensamente")
                    measureAggregator(store, "movie")
                    measureAggregator(store, "tv")
                    Log.i(TAG, "PASS all")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "FAIL ${t.javaClass.simpleName}: ${t.message}", t)
            }
        }
    }

    private suspend fun measureProviderDirectly(
        providers: List<com.lagradost.cloudstream3.MainAPI>,
        target: String,
        query: String,
    ) {
        val api = providers.firstOrNull { it.name.contains(target, ignoreCase = true) }
        if (api == null) {
            Log.i(TAG, "directo $target: no instalado (providers=${providers.map { it.name }})")
            return
        }
        val t0 = SystemClock.elapsedRealtime()
        val searchError = StringBuilder()
        val results = runCatching { api.search(query) }.getOrElse { e ->
            searchError.append("${e.javaClass.simpleName}: ${e.message?.take(160)}")
            null
        }.orEmpty()
        Log.i(
            TAG,
            "directo $target search=${results.size} ms=${SystemClock.elapsedRealtime() - t0} " +
                "err=[$searchError] urls=${results.take(2).map { it.url }}",
        )
        val t0b = SystemClock.elapsedRealtime()
        val pagedError = StringBuilder()
        val paged = runCatching { api.search(query, 1)?.items }.getOrElse { e ->
            pagedError.append("${e.javaClass.simpleName}: ${e.message?.take(160)}")
            null
        }.orEmpty()
        Log.i(
            TAG,
            "directo $target search(page=1)=${paged.size} ms=${SystemClock.elapsedRealtime() - t0b} err=[$pagedError]",
        )
        val first = paged.firstOrNull() ?: results.firstOrNull() ?: return
        val t1 = SystemClock.elapsedRealtime()
        val loaded = runCatching { api.load(first.url) }.getOrNull()
        val data = when (loaded) {
            is MovieLoadResponse -> loaded.dataUrl
            is TvSeriesLoadResponse -> loaded.episodes.firstOrNull()?.data
            else -> null
        }
        Log.i(
            TAG,
            "directo $target load=${loaded?.name} data=${data?.take(90)} ms=${SystemClock.elapsedRealtime() - t1}",
        )
        if (data.isNullOrBlank()) return
        val links = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val t2 = SystemClock.elapsedRealtime()
        val ok = runCatching {
            api.loadLinks(data, false, {}, { links.add(it) })
        }.getOrElse { e ->
            Log.i(TAG, "directo $target loadLinks throw ${e.javaClass.simpleName}: ${e.message?.take(140)}")
            false
        }
        Log.i(
            TAG,
            "directo $target loadLinks ok=$ok links=${links.size} ms=${SystemClock.elapsedRealtime() - t2} names=${links.map { it.name.take(40) }}",
        )
    }

    private suspend fun measureAggregator(store: CloudyHubConfigStore, mediaType: String) {
        val payload = if (mediaType == "movie") {
            CloudyHubPlayPayload(
                tmdbId = 1022789,
                mediaType = "movie",
                title = "Intensamente 2",
                originalTitle = "Inside Out 2",
                year = 2024,
            )
        } else {
            CloudyHubPlayPayload(
                tmdbId = 93405,
                mediaType = "tv",
                title = "El juego del calamar",
                originalTitle = "Squid Game",
                year = 2021,
                season = 1,
                episode = 1,
            )
        }
        for (budget in intArrayOf(10, 30)) {
            store.save(store.read().copy(perProviderTimeoutSec = budget))
            val aggregator = CloudyHubAggregator(store)
            val links = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
            val started = SystemClock.elapsedRealtime()
            val ok = runCatching {
                aggregator.collectLinks(payload, false, {}, { links.add(it) })
            }.getOrElse { e ->
                Log.i(TAG, "agg $mediaType budget=$budget throw ${e.javaClass.simpleName}: ${e.message?.take(140)}")
                false
            }
            val snapshot = synchronized(links) { links.toList() }
            val byProvider = snapshot.map { link -> link.name.substringBefore(']').trimStart('[') }.groupingBy { it }.eachCount()
            Log.i(
                TAG,
                "agg $mediaType budget=$budget ok=$ok ms=${SystemClock.elapsedRealtime() - started} " +
                    "links=${snapshot.size} providers=$byProvider",
            )
            Log.i(TAG, "agg $mediaType budget=$budget names=${snapshot.map { it.name.take(50) }}")
        }
    }
}
