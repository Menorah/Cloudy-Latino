package com.menorah.allcalidad

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.concurrent.ConcurrentHashMap
import android.util.Log
import android.view.Surface
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.CancellationException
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
import android.os.SystemClock

// Added to a temporary build only; never part of the published plugin.
object PlaybackProbe {
    fun start(context: Context) {
        kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            try {
                delay(4000)
                withTimeout(900_000) {
                    val provider = AllCalidadProvider()

                    val started = SystemClock.elapsedRealtime()
                    val sections = withContext(Dispatchers.IO) {
                        coroutineScope {
                            provider.mainPage.map { section ->
                                async {
                                    runCatching {
                                        val page = provider.getMainPage(
                                            1,
                                            MainPageRequest(section.name, section.data, section.horizontalImages),
                                        )
                                        section.name to page.items.flatMap { it.list }.size
                                    }.getOrElse { section.name to 0 }
                                }
                            }.awaitAll()
                        }
                    }
                    val elapsed = SystemClock.elapsedRealtime() - started
                    val emptySections = sections.filter { it.second == 0 }.map { it.first }
                    Log.i("CSPlaybackProbe", "home sections=${sections.size} empty=$emptySections elapsedMs=$elapsed")
                    check(emptySections.isEmpty()) { "empty home sections: $emptySections" }
                    check(elapsed < 90_000) { "home too slow: $elapsed ms" }

                    val quick = provider.quickSearch("odisea")
                    check(!quick.isNullOrEmpty()) { "quick search returned nothing" }
                    val search = provider.search("odisea", 1)
                    check(search != null && search.items.isNotEmpty()) { "paged search returned nothing" }

                    val movieUrl = "https://allcalidad.re/peliculas/la-odisea-2026/"
                    val movieLoad = provider.load(movieUrl) as? MovieLoadResponse ?: error("movie load failed")
                    check(!movieLoad.posterUrl.isNullOrBlank()) { "missing movie poster" }
                    check(movieLoad.plot?.isNotBlank() == true) { "missing movie overview" }
                    check(movieLoad.year != null) { "missing movie year" }

                    val seriesUrl = "https://allcalidad.re/series/palacio-2026/"
                    val seriesLoad = provider.load(seriesUrl) as? TvSeriesLoadResponse ?: error("series load failed")
                    check(seriesLoad.episodes.isNotEmpty()) { "series episodes empty" }
                    check(!seriesLoad.seasonNames.isNullOrEmpty()) { "series seasons empty" }

                    val animeUrl = "https://allcalidad.re/animes/arcane-2021/"
                    val animeLoad = provider.load(animeUrl) as? TvSeriesLoadResponse ?: error("anime load failed")
                    check(animeLoad.episodes.isNotEmpty()) { "anime episodes empty" }

                    val genreSection = sections.first { it.first == "Terror" }
                    check(genreSection.second > 0) { "genre section empty" }
                    val yearSection = sections.first { it.first == "Estrenos 2026" }
                    check(yearSection.second > 0) { "year section empty" }


                    val apiHeaders = mapOf(
                        "Accept" to "application/json, text/plain, */*",
                        "Referer" to "https://allcalidad.re/",
                        "user-agent" to ALLCALIDAD_UA,
                    )
                    val playerJson = app.get(
                        "https://allcalidad.re/api/rest/player?post_id=58978&_any=1",
                        headers = apiHeaders,
                        timeout = 30L,
                    ).text
                    val embeds = AllCalidadApi.parsePlayer(playerJson)
                    Log.i("CSPlaybackProbe", "diag embeds=${embeds.size} urls=${embeds.map { it.url }}")
                    val vimeosUrl = embeds.firstOrNull { it.server.contains("vimeos") }?.url
                    if (vimeosUrl != null) {
                        val embedResponse = runCatching {
                            app.get(
                                vimeosUrl,
                                headers = mapOf(
                                    "user-agent" to ALLCALIDAD_UA,
                                    "Referer" to "https://allcalidad.re/",
                                ),
                                timeout = 30L,
                            )
                        }
                        val embedText = embedResponse.getOrNull()?.text.orEmpty()
                        val unpacked = try {
                            AllCalidadPacker.unpackAll(embedText)
                        } catch (t: Throwable) {
                            logThrowable("packer", t)
                            emptyList()
                        }
                        val parsedStreams = try {
                            AllCalidadVimeosParser.parse(embedText, vimeosUrl)
                        } catch (t: Throwable) {
                            logThrowable("parser", t)
                            AllCalidadVimeosParser.Parsed(emptyList(), emptyList())
                        }
                        Log.i(
                            "CSPlaybackProbe",
                            "diag vimeos status=${embedResponse.getOrNull()?.code} bytes=${embedText.length} " +
                                "hasEval=${embedText.contains("eval(function(p,a,c,k,e")} " +
                                "unpacked=${unpacked.map { it.length }} streams=${parsedStreams.streams} " +
                                "subs=${parsedStreams.subtitles.map { it.first }} " +
                                "err=${embedResponse.exceptionOrNull()?.javaClass?.simpleName}",
                        )
                    }
                    // El player de Vimeos vive detrás de un "playback guard": el WebView ejecuta el
                    // formulario y el JS del guard, así que interceptamos la petición real del HLS
                    // (URL + cabeceras) para saber qué exige el CDN.
                    sniffVimeosPlayer(context, "https://vimeos.net/embed-1yw8z6t2l5zo.html")

                    val beastUrl = "https://allcalidad.re/peliculas/el-corazon-de-la-bestia-2026/"
                    val beastLoad = provider.load(beastUrl) as? MovieLoadResponse ?: error("beast load failed")
                    val beastLinks = collectLinks(provider, beastLoad.dataUrl)
                    Log.i(
                        "CSPlaybackProbe",
                        "beast links=" + beastLinks.map { it.name } + " count=" + beastLinks.size,
                    )
                    val beastPostId = AllCalidadApi.parsePlayerPostId(beastLoad.dataUrl)
                    val beastJson = if (beastPostId != null) {
                        runCatching {
                            app.get(AllCalidadApi.buildPlayerUrl(beastPostId), headers = apiHeaders, timeout = 30L).text
                        }.getOrDefault("")
                    } else ""
                    val beastEmbeds = runCatching { AllCalidadApi.parsePlayer(beastJson) }.getOrDefault(emptyList())
                    val diagParts = mutableListOf<String>()
                    for (e in beastEmbeds) {
                        val got = mutableListOf<ExtractorLink>()
                        val failure = runCatching {
                            loadExtractor(e.url, "https://allcalidad.re/", {}, { got.add(it) })
                        }.exceptionOrNull()
                        diagParts += "${e.url} -> ${got.map { it.name }} err=${failure?.let { it::class.simpleName + ": " + it.message }}"
                    }
                    val extractDiag = diagParts.joinToString(" ;; ")
                    Log.i("CSPlaybackProbe", "beast postId=$beastPostId embeds=${beastEmbeds.map { it.url }}")
                    Log.i("CSPlaybackProbe", "beast extract diag=$extractDiag")
                    // Voe puede estar caído para una copia concreta: se prueba con un enlace
                    // del catálogo que sí responde para saber si el extractor funciona.
                    val voeCandidates = beastEmbeds.filter { it.url.contains("voe.") }.map { it.url } +
                        listOf("https://voe.sx/e/64cccbevwdgp")
                    val voeReport = mutableListOf<String>()
                    for (candidate in voeCandidates.distinct()) {
                        val got = mutableListOf<ExtractorLink>()
                        val failure = runCatching {
                            loadExtractor(candidate, "https://allcalidad.re/", {}, { got.add(it) })
                        }.exceptionOrNull()
                        voeReport += "$candidate -> ${got.map { it.name + "|" + it.url.take(60) }} err=${failure?.message}"
                    }
                    Log.i("CSPlaybackProbe", "voe report=${voeReport.joinToString(" ;; ")}")
                    check(beastLinks.any { it.name.contains("Vimeos", true) }) {
                        "beast sin Vimeos: ${beastLinks.map { it.name }}"
                    }
                    check(beastLinks.any { it.name.contains("Videoapp", true) }) {
                        "beast sin Videoapp: ${beastLinks.map { it.name }}"
                    }
                    // La copia de Voe de un título concreto puede estar caída (404 del propio Voe);
                    // lo que sí se exige es que el extractor Voe funcione con un enlace vivo.
                    check(voeReport.any { it.contains("[Voe") }) {
                        "el extractor Voe no resolvio ningun enlace de prueba: $voeReport"
                    }
                    if (voeReport.first().contains("-> [Voe")) {
                        check(beastLinks.any { it.name.contains("Voe", true) }) {
                            "beast sin Voe pese a embed vivo: ${beastLinks.map { it.name }}"
                        }
                    }

                    val movieLinks = collectLinks(provider, movieLoad.dataUrl)
                    Log.i("CSPlaybackProbe", "movie links=${movieLinks.map { "${it.name}|${it.quality}" }}")
                    check(movieLinks.any { it.name.contains("Vimeos", true) }) { "no Vimeos link for movie" }
                    check(movieLinks.any { it.name.contains("Videoapp", true) }) { "no Videoapp link for movie" }

                    val errors = mutableListOf<String>()
                    val targets = mutableListOf(
                        "movie La Odisea" to movieLoad.dataUrl,
                        "movie El corazon de la bestia" to beastLoad.dataUrl,
                        "series Palacio S01E01" to seriesLoad.episodes.first().data,
                        "anime Arcane S01E01" to animeLoad.episodes.first().data,
                    )
                    for ((label, data) in targets) {
                        try {
                            testPlayback(context, provider, label, data)
                        } catch (e: TimeoutCancellationException) {
                            errors.add("$label: timeout")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            errors.add("$label: ${t.message}")
                        }
                    }
                    check(errors.isEmpty()) { "playback failures: $errors" }
                }
                Log.i("CSPlaybackProbe", "PASS all")
            } catch (t: Throwable) {
                Log.e("CSPlaybackProbe", "FAIL ${t.javaClass.simpleName}: ${t.message}", t)
            }
        }
    }


    private fun logThrowable(prefix: String, t: Throwable) {
        var current: Throwable? = t
        var depth = 0
        while (current != null && depth < 6) {
            Log.e("CSPlaybackProbe", "$prefix depth=$depth ${current.javaClass.name}: ${current.message}")
            current = current.cause
            depth++
        }
        if (t is ExceptionInInitializerError) {
            Log.e("CSPlaybackProbe", "$prefix initializer=${t.exception?.javaClass?.name}: ${t.exception?.message}")
            t.exception?.stackTrace?.take(8)?.forEach { Log.e("CSPlaybackProbe", "$prefix at $it") }
        }
        val stack = Log.getStackTraceString(t).take(1500).replace("\n", " | ")
        Log.e("CSPlaybackProbe", prefix + " stack=" + stack)
    }

    private suspend fun collectLinks(
        provider: AllCalidadProvider,
        data: String,
    ): List<ExtractorLink> {
        val links = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
        withContext(Dispatchers.IO) {
            provider.loadLinks(data, false, {}, { links.add(it) })
        }
        return synchronized(links) { links.toList() }
    }


    private suspend fun sniffVimeosPlayer(context: Context, embedUrl: String) {
        val found = mutableListOf<String>()
        var segments = 0
        val headerMap = ConcurrentHashMap<String, Map<String, String>>()
        withContext(Dispatchers.Main) {
            val view = WebView(context)
            runCatching {
                view.settings.javaScriptEnabled = true
                view.settings.domStorageEnabled = true
                view.settings.userAgentString = ALLCALIDAD_UA
            }
            view.webChromeClient = object : android.webkit.WebChromeClient() {
                override fun onConsoleMessage(message: android.webkit.ConsoleMessage?): Boolean {
                    val text = message?.message().orEmpty()
                    if (text.contains("error", true) || text.contains("403") || text.contains("fail", true)) {
                        Log.i("CSPlaybackProbe", "vimeosweb console=${text.take(140)}")
                    }
                    return true
                }
            }
            view.webViewClient = object : WebViewClient() {
                override fun onPageStarted(v: WebView?, url: String?, favicon: Bitmap?) {
                    Log.i("CSPlaybackProbe", "vimeosweb nav=$url")
                }

                override fun shouldInterceptRequest(
                    v: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? {
                    val url = request.url.toString()
                    if (url.contains(".m3u8") || url.contains("master")) {
                        synchronized(found) { if (found.size < 12) found += url }
                        headerMap[url] = request.requestHeaders
                        Log.i(
                            "CSPlaybackProbe",
                            "vimeosweb headers=" + request.requestHeaders.entries.joinToString(", ") {
                                it.key + "=" + it.value.take(90)
                            },
                        )
                    }
                    if (url.endsWith(".ts") || url.contains(".ts?")) {
                        segments++
                    }
                    return null
                }
            }
            view.loadUrl(embedUrl)
            delay(14_000)
            runCatching {
                view.stopLoading()
                view.destroy()
            }
        }
        Log.i("CSPlaybackProbe", "vimeosweb found=${found.size} segments=$segments urls=${found.take(2)}")
        for (url in found.distinct().take(3)) {
            val headers = headerMap[url].orEmpty()
                .filterKeys { key -> key.lowercase() !in setOf("host", "content-length", "connection") }
            val check = runCatching { app.get(url, headers = headers, timeout = 15L) }.getOrNull()
            Log.i(
                "CSPlaybackProbe",
                "vimeosweb replay status=${check?.code} exthls=${check?.text?.contains("#EXTM3U")} " +
                    "headers=${headers.keys} url=${url.take(120)}",
            )
        }
        val interesting = found.distinct().take(1).firstOrNull()
        if (interesting != null) {
            val headers = headerMap[interesting].orEmpty()
            val credentialish = headers.filterKeys {
                it.contains("cred", true) || it.contains("guard", true) || it.contains("auth", true)
            }
            if (credentialish.isNotEmpty()) {
                Log.i("CSPlaybackProbe", "vimeosweb credential-headers=${credentialish.keys}")
            }
        }
    }

    private suspend fun testPlayback(
        context: Context,
        provider: AllCalidadProvider,
        label: String,
        data: String,
    ) {
        val found = collectLinks(provider, data)
        Log.i("CSPlaybackProbe", "$label extracted=${found.size} labels=${found.map { it.name }}")
        check(found.isNotEmpty()) { "$label produced no links" }
        val errors = mutableListOf<String>()
        for (link in found.take(4)) {
            try {
                play(context, link)
                Log.i("CSPlaybackProbe", "PASS $label (${link.name}) frame and playback")
                return
            } catch (e: TimeoutCancellationException) {
                errors.add("${link.name}: playback timeout")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                errors.add(
                    "${link.name}: " + generateSequence(t) { it.cause }.take(5).joinToString(" -> ") {
                        "${it.javaClass.simpleName}: ${it.message?.take(140)}"
                    },
                )
            }
        }
        error("$label no playable link: $errors")
    }

    private suspend fun play(context: Context, link: ExtractorLink) = withTimeout(40_000) {
        val texture = SurfaceTexture(0)
        val surface = Surface(texture)
        val headers = link.headers.toMutableMap()
        if (link.referer.isNotBlank() && headers.keys.none { it.equals("Referer", true) }) {
            headers["Referer"] = link.referer
        }
        val factory = DefaultHttpDataSource.Factory().setDefaultRequestProperties(headers)
        val item = MediaItem.Builder().setUri(link.url).apply {
            if (link.type == ExtractorLinkType.M3U8) setMimeType(MimeTypes.APPLICATION_M3U8)
        }.build()
        val media = DefaultMediaSourceFactory(factory).createMediaSource(item)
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
            Log.i("CSPlaybackProbe", "decoded ${player.videoSize.width}x${player.videoSize.height} url=${link.url.substringBefore('?')}")
        } finally {
            player.release()
            surface.release()
            texture.release()
        }
    }
}
