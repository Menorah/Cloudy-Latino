package com.menorah.pelishaxpro

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.Log
import android.view.Surface
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import java.net.InetAddress
import java.net.URI

// Added to a temporary build only; never part of the published plugin.
object PlaybackProbe {
    fun start(context: Context) {
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            try {
                delay(4000)
                withTimeout(900_000) {
                    val provider = PelishaxProProvider()
                    val sections = withContext(Dispatchers.IO) {
                        coroutineScope {
                            provider.mainPage.take(6).map { section ->
                                async {
                                    runCatching {
                                        provider.getMainPage(1, MainPageRequest(section.name, section.data, section.horizontalImages))
                                            .items.flatMap { it.list }.size
                                    }.getOrDefault(-1) to section.name
                                }
                            }.awaitAll()
                        }
                    }
                    Log.i("CSPlaybackProbe", "home sections=${sections.size} sizes=${sections.map { it.second to it.first }}")

                    val movie = "https://pelishaxpro.com/movies/1255833"
                    val series = "https://pelishaxpro.com/series/254630"
                    val episode = "https://pelishaxpro.com/tv/254630/1/2"

                    val movieLoad = provider.load(movie)
                    Log.i("CSPlaybackProbe", "movie load=${movieLoad?.name}")
                    val seriesLoad = provider.load(series) as? TvSeriesLoadResponse
                    Log.i("CSPlaybackProbe", "series episodes=${seriesLoad?.episodes?.size}")
                    check(seriesLoad != null && seriesLoad.episodes.isNotEmpty()) { "series sin episodios" }

                    testPlayback(context, provider, "movie", movie)
                    testPlayback(context, provider, "episode", episode)
                    testPlayback(context, provider, "movie Misión bolsa mágica", "https://pelishaxpro.com/movies/1137888")
                    val vision = provider.load("https://pelishaxpro.com/series/213375") as? TvSeriesLoadResponse
                    val firstVision = vision?.episodes?.firstOrNull()
                    if (firstVision != null) {
                        testPlayback(context, provider, "episode VisionQuest", firstVision.data)
                    }

                    Log.i("CSPlaybackProbe", "PASS all")
                }
            } catch (t: Throwable) {
                Log.e("CSPlaybackProbe", "FAIL ${t.javaClass.simpleName}: ${t.message}", t)
            }
        }
    }

    private suspend fun testPlayback(
        context: Context,
        provider: PelishaxProProvider,
        label: String,
        page: String,
    ) {
        val links = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val ok = withContext(Dispatchers.IO) { provider.loadLinks(page, false, {}, { links.add(it) }) }
        val found = synchronized(links) { links.toList() }
        Log.i("CSPlaybackProbe", "$label extracted=${found.size} labels=${found.map { it.name }}")
        Log.i("CSPlaybackProbe", "$label urls=${found.map { it.url.take(150) }}")
        check(ok && found.isNotEmpty()) { "$label produced no links" }

        // Diagnóstico de red por host: reproduce el «connection failed» del reproductor.
        for (host in found.mapNotNull { runCatching { URI(it.url).host }.getOrNull() }.distinct()) {
            val resolved = runCatching {
                withTimeout(15_000) { withContext(Dispatchers.IO) { InetAddress.getAllByName(host).map { it.hostAddress } } }
            }
            Log.i("CSPlaybackProbe", "$label dns $host -> ${resolved.getOrElse { it.javaClass.simpleName + ": " + it.message }}")
        }

        val errors = mutableListOf<String>()
        var played = 0
        for (link in found) {
            try {
                play(context, link)
                played++
                Log.i("CSPlaybackProbe", "PASS $label (${link.name}) frame and playback")
            } catch (e: TimeoutCancellationException) {
                errors.add("${link.name}: playback timeout")
                Log.i("CSPlaybackProbe", "MISS $label (${link.name}) timeout")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                errors.add("${link.name}: ${t.javaClass.simpleName}: ${t.message}")
                Log.i("CSPlaybackProbe", "MISS $label (${link.name}) ${t.javaClass.simpleName}: ${t.message?.take(160)}")
            }
        }
        Log.i("CSPlaybackProbe", "$label played=$played/${found.size} failed=${errors.size}")
        check(played > 0) { "$label no playable link: $errors" }
    }

    private suspend fun play(context: Context, link: ExtractorLink) = withTimeout(35_000) {
        val texture = SurfaceTexture(0)
        val surface = Surface(texture)
        val headers = link.headers.toMutableMap()
        if (link.referer.isNotBlank() && headers.keys.none { it.equals("Referer", true) }) headers["Referer"] = link.referer
        val factory = DefaultHttpDataSource.Factory().setDefaultRequestProperties(headers)
        val media = HlsMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(link.url))
        val player = ExoPlayer.Builder(context).build()
        try {
            player.setVideoSurface(surface)
            player.setMediaSource(media)
            player.prepare()
            player.playWhenReady = true
            while (true) {
                player.playerError?.let { throw it }
                if ((player.videoDecoderCounters?.renderedOutputBufferCount ?: 0) > 0 && player.currentPosition > 1000) break
                delay(250)
            }
            check(player.videoSize.width > 0 && player.videoSize.height > 0) { "no decoded video" }
        } finally {
            player.release()
            surface.release()
            texture.release()
        }
    }
}
