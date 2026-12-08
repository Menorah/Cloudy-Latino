package com.menorah.cuevana3v

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.Log
import android.view.Surface
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import coil3.SingletonImageLoader
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.*

// Added to a temporary build only; never part of the published plugin.
object PlaybackProbe {
    fun start(context: Context) {
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            try {
                delay(4000)
                withTimeout(600_000) {
                    val provider = Cuevana3vProvider()
                    val started = android.os.SystemClock.elapsedRealtime()
                    val homePages = withContext(Dispatchers.IO) {
                        coroutineScope {
                            provider.mainPage.map { section ->
                                async {
                                    val page = provider.getMainPage(
                                        1,
                                        MainPageRequest(section.name, section.data, section.horizontalImages),
                                    ) ?: error("null mainPage for ${section.name}")
                                    section.name to page.items.flatMap { it.list }
                                }
                            }.awaitAll()
                        }
                    }
                    val elapsed = android.os.SystemClock.elapsedRealtime() - started
                    val emptySections = homePages.filter { it.second.isEmpty() }.map { it.first }
                    Log.i("CSPlaybackProbe", "home sections=${homePages.size} empty=$emptySections elapsedMs=$elapsed")
                    check(emptySections.isEmpty()) { "empty home sections: $emptySections" }
                    check(elapsed < 45_000) { "home too slow: $elapsed ms" }

                    // Check page 2 of main catalog
                    val moviesSection = provider.mainPage.first { it.data == "/peliculas" }
                    val moviesP2 = provider.getMainPage(2, MainPageRequest(moviesSection.name, moviesSection.data, moviesSection.horizontalImages))
                    val moviesP2Items = moviesP2?.items?.flatMap { it.list }.orEmpty()
                    if (moviesP2Items.isEmpty()) {
                        val rawP2 = withContext(Dispatchers.IO) {
                            com.lagradost.cloudstream3.app.get(
                                "https://cuevana3v.pro/peliculas?page=2",
                                referer = "https://cuevana3v.pro/",
                                headers = mapOf("User-Agent" to Cuevana3vMarkup.DEFAULT_USER_AGENT),
                                timeout = 20,
                            )
                        }
                        error("empty /peliculas page 2 (http=${rawP2.code}, len=${rawP2.text.length}, parsed=${Cuevana3vMarkup.parseCatalogItems(rawP2.text).size})")
                    }

                    val searchMatrix = provider.search("matrix", 1) ?: error("null search matrix")
                    check(searchMatrix.items.isNotEmpty()) { "empty matrix search" }
                    val searchLaP2 = provider.search("la", 2) ?: error("null search la page 2")
                    check(searchLaP2.items.isNotEmpty()) { "empty search la page 2" }

                    val recentEpCards = homePages.first { it.first == "Últimos Episodios" }.second
                    val movieCards = homePages.first { it.first == "Películas Online" }.second
                    val seriesCards = homePages.first { it.first == "Series Online" }.second

                    // Latest episode promoted to parent TvSeries
                    val firstEpCardUrl = recentEpCards.first().url
                    val epParentLoad = provider.load(firstEpCardUrl) as? TvSeriesLoadResponse
                        ?: error("latest episode load failed for $firstEpCardUrl")
                    check(epParentLoad.episodes.isNotEmpty()) { "promoted parent series episodes empty for $firstEpCardUrl" }
                    check(!epParentLoad.posterUrl.isNullOrBlank()) { "missing series poster" }

                    // Multi-season series check (Dexter: Resurrección)
                    val dexterUrl = "https://cuevana3v.pro/serie/dexter-resurreccion"
                    val dexterLoad = provider.load(dexterUrl) as? TvSeriesLoadResponse
                        ?: error("dexter series load failed")
                    check(dexterLoad.episodes.size >= 4) { "expected multi-episode series on Dexter" }

                    // Movie check (Los Juegos del Hambre: Amanecer en la cosecha)
                    val hungerUrl = "https://cuevana3v.pro/pelicula/los-juegos-del-hambre-amanecer-en-la-cosecha"
                    val hungerLoad = provider.load(hungerUrl) as? MovieLoadResponse
                        ?: error("hunger movie load failed")
                    check(!hungerLoad.posterUrl.isNullOrBlank()) { "missing movie poster" }
                    check(hungerLoad.duration != null && hungerLoad.duration!! > 60) { "missing movie duration" }

                    // Movie 2 check (Matrix Resurrections — 3 Spanish variants)
                    val matrixUrl = "https://cuevana3v.pro/pelicula/matrix-resurrections"
                    val matrixLoad = provider.load(matrixUrl) as? MovieLoadResponse
                        ?: error("matrix movie load failed")

                    // Verify Coil image loading across home, search, and load responses
                    val posterChecks = mutableListOf<Triple<String, String?, Map<String, String>?>>()
                    recentEpCards.take(2).forEachIndexed { i, c -> posterChecks.add(Triple("home-ep-$i", c.posterUrl, c.posterHeaders)) }
                    movieCards.take(3).forEachIndexed { i, c -> posterChecks.add(Triple("home-movie-$i", c.posterUrl, c.posterHeaders)) }
                    seriesCards.take(2).forEachIndexed { i, c -> posterChecks.add(Triple("home-series-$i", c.posterUrl, c.posterHeaders)) }
                    searchMatrix.items.take(2).forEachIndexed { i, c -> posterChecks.add(Triple("search-matrix-$i", c.posterUrl, c.posterHeaders)) }
                    posterChecks.add(Triple("load-epParent-poster", epParentLoad.posterUrl, epParentLoad.posterHeaders))
                    posterChecks.add(Triple("load-dexter-poster", dexterLoad.posterUrl, dexterLoad.posterHeaders))
                    posterChecks.add(Triple("load-dexter-bg", dexterLoad.backgroundPosterUrl, dexterLoad.posterHeaders))
                    posterChecks.add(Triple("load-hunger-poster", hungerLoad.posterUrl, hungerLoad.posterHeaders))
                    posterChecks.add(Triple("load-hunger-bg", hungerLoad.backgroundPosterUrl, hungerLoad.posterHeaders))

                    for ((label, pUrl, pHeaders) in posterChecks) {
                        verifyCoilImage(context, label, pUrl, pHeaders)
                    }
                    Log.i("CSPlaybackProbe", "PASS coil posters=${posterChecks.size}")

                    val targets = listOf(
                        Triple("latest ep (${firstEpCardUrl.substringAfter("/serie/")})", epParentLoad.episodes.last().data, null),
                        Triple("dexter s2e4", dexterLoad.episodes.last().data, null),
                        Triple("movie hunger (Hyper)", hungerLoad.dataUrl, "Hyper"),
                        Triple("movie hunger (Nebula)", hungerLoad.dataUrl, "Nebula"),
                        Triple("movie matrix", matrixLoad.dataUrl, null),
                    )

                    // Inventario de la pestaña "Multilenguaje [CC]" (hosts con anti-bot): solo se
                    // informa, no se exige, porque desde el runner suelen responder 403.
                    runCatching {
                        val multilangLoad = provider.load("https://cuevana3v.pro/pelicula/encontrando-la-navidad")
                            as? MovieLoadResponse
                        if (multilangLoad != null) {
                            val multi = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
                            withContext(Dispatchers.IO) {
                                provider.loadLinks(multilangLoad.dataUrl, false, {}, { multi.add(it) })
                            }
                            val snapshot = synchronized(multi) { multi.toList() }
                            Log.i(
                                "CSPlaybackProbe",
                                "multilenguaje links=${snapshot.size} " +
                                    snapshot.joinToString(", ") { "${it.name}[q=${it.quality}]" },
                            )
                        }
                    }

                    // Diagnóstico puntual de Matrix (lplaygo) y Goldmember (vsembed): se informa qué
                    // devuelve cada envoltorio y si el stream final es un manifiesto válido.
                    runCatching { probeUserMovies(context, provider) }
                        .onFailure { Log.i("CSPlaybackProbe", "user probe error: ${it.message}") }
                    runCatching { diagnoseExtraction(provider) }
                        .onFailure { Log.i("CSPlaybackProbe", "diag2 error: ${it.message}") }

                    val errors = mutableListOf<String>()
                    for ((label, data, requiredServer) in targets) {
                        try {
                            testPlayback(context, provider, label, data, requiredServer)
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

    /**
     * Comprueba los dos casos que reportó el usuario: `secretos` (debe salir Matrix) y
     * `resident-evil-noche-cero` (Goldmember y su manifiesto). Se registra en pocas líneas porque
     * GitHub limita las anotaciones por job.
     */
    private suspend fun probeUserMovies(context: Context, provider: Cuevana3vProvider) {
        val tag = "CSPlaybackProbe"
        for ((slug, expected) in listOf("secretos" to "Matrix", "resident-evil-noche-cero" to "Goldmember")) {
            val load = runCatching {
                provider.load("https://cuevana3v.pro/pelicula/$slug") as? MovieLoadResponse
            }.getOrNull() ?: run {
                Log.i(tag, "user $slug load=null")
                continue
            }
            val collected = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
            val ok = withContext(Dispatchers.IO) {
                runCatching { provider.loadLinks(load.dataUrl, false, {}, { collected.add(it) }) }.getOrDefault(false)
            }
            val links = synchronized(collected) { collected.toList() }
            Log.i(tag, "user $slug ok=$ok links=${links.size} " + links.joinToString(", ") { it.name })
            val target = links.firstOrNull { it.name.contains(expected, ignoreCase = true) }
            if (target == null) {
                Log.i(tag, "user $slug esperado=$expected ausente")
                continue
            }
            val head = runCatching {
                com.lagradost.cloudstream3.app.get(
                    target.url,
                    referer = target.referer,
                    headers = target.headers + mapOf("Range" to "bytes=0-512"),
                    timeout = 20,
                )
            }.getOrNull()
            Log.i(
                tag,
                "user $slug $expected url=${target.url.take(90)} http=${head?.code} " +
                    "playlist=${head?.text?.trimStart()?.startsWith("#EXTM3U")}",
            )
            val diag3 = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val uri = java.net.URI(target.url)
                val host = uri.host
                val pathQ = uri.rawPath + "?" + uri.rawQuery
                val v4 = runCatching {
                    java.net.InetAddress.getAllByName(host).first { it is java.net.Inet4Address }.hostAddress
                }
                val v6 = runCatching {
                    java.net.InetAddress.getAllByName(host).firstOrNull { it is java.net.Inet6Address }?.hostAddress
                }
                val chromeHeaders = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
                    "Accept" to "*/*",
                    "Accept-Language" to "es-419,es;q=0.9,en;q=0.8",
                    "Sec-Fetch-Dest" to "empty",
                    "Sec-Fetch-Mode" to "cors",
                    "Sec-Fetch-Site" to "cross-site",
                )
                val chrome = runCatching {
                    com.lagradost.cloudstream3.app.get(
                        target.url,
                        referer = target.referer,
                        headers = chromeHeaders,
                        timeout = 20,
                    ).code
                }.getOrElse { -1 }
                val okhttpCode = runCatching {
                    com.lagradost.cloudstream3.app.get(target.url, referer = target.referer, timeout = 20).code
                }.getOrElse { -1 }
                val raw = rawGet(host, pathQ, target.referer, null)
                val raw4 = v4.getOrNull()?.let { rawGet(host, pathQ, target.referer, it) }
                "diag3 matrix okhttp=$okhttpCode chrome=$chrome raw=$raw raw4=$raw4 " +
                    "v4=${v4.getOrNull()} v6=${v6.getOrNull() != null}"
            }
            Log.i(tag, diag3)
            val javaStatus = runCatching {
                val conn = java.net.URL(target.url).openConnection() as java.net.HttpURLConnection
                conn.setRequestProperty("Referer", target.referer)
                conn.setRequestProperty("Origin", "https://lplaygo.com")
                conn.requestMethod = "GET"
                conn.connectTimeout = 15_000
                conn.readTimeout = 15_000
                val code = conn.responseCode
                conn.disconnect()
                code
            }.getOrElse { -1 }
            val playResult = runCatching { play(context, target) }
                .fold({ "ok" }, { e ->
                    "fail:" + generateSequence(e) { it.cause }.take(4)
                        .joinToString(" -> ") { "${it.javaClass.simpleName}: ${it.message?.take(90)}" }
                })
            Log.i(tag, "user $slug $expected javaHttp=$javaStatus play=$playResult")
        }
    }

    /** Separa si el fallo de Matrix está al descifrar el token o al extraer el reproductor. */
    private suspend fun diagnoseExtraction(provider: Cuevana3vProvider) = withContext(Dispatchers.IO) {
        val tag = "CSPlaybackProbe"
        val headers = mapOf("User-Agent" to Cuevana3vMarkup.DEFAULT_USER_AGENT)
        val page = com.lagradost.cloudstream3.app.get(
            "https://cuevana3v.pro/pelicula/secretos",
            referer = "https://cuevana3v.pro/",
            headers = headers,
            timeout = 20,
        ).text
        val tabs = Cuevana3vMarkup.parsePlayerTabs(page)
        val matrix = tabs.firstOrNull { it.serverName.contains("Matrix", ignoreCase = true) }
        if (matrix == null) {
            Log.i(tag, "diag2 matrix tab ausente")
            return@withContext
        }
        val cfgHtml = com.lagradost.cloudstream3.app.get(
            "${Cuevana3vMarkup.TUNG_URL}/",
            referer = "https://cuevana3v.pro/",
            headers = headers,
            timeout = 20,
        ).text
        val cfg = Cuevana3vMarkup.parseTungConfig(cfgHtml) ?: Cuevana3vMarkup.defaultTungConfig
        val resolved = Cuevana3vMarkup.decodeTungUrl(matrix.rawServerUrl, cfg)
        val direct = mutableListOf<ExtractorLink>()
        val extracted = resolved?.let { url ->
            runCatching {
                CuevanaVidHideExtractor.extract(
                    url,
                    "${Cuevana3vMarkup.TUNG_URL}/",
                    "Matrix",
                    {},
                    { direct.add(it) },
                )
            }.getOrElse { e -> Log.i(tag, "diag2 extract throw ${e.javaClass.simpleName}: ${e.message}"); false }
        }
        Log.i(
            tag,
            "diag2 matrix resolved=${resolved?.take(70)} ok=$extracted links=${direct.size} " +
                direct.joinToString(", ") { "${it.name}[q=${it.quality}]" },
        )
        val first = direct.firstOrNull()
        if (first != null) {
            val plain = runCatching {
                com.lagradost.cloudstream3.app.get(first.url, referer = first.referer, headers = first.headers, timeout = 20)
            }.getOrNull()
            val ranged = runCatching {
                com.lagradost.cloudstream3.app.get(
                    first.url,
                    referer = first.referer,
                    headers = first.headers + mapOf("Range" to "bytes=0-2048"),
                    timeout = 20,
                )
            }.getOrNull()
            val identity = runCatching {
                com.lagradost.cloudstream3.app.get(
                    first.url,
                    referer = first.referer,
                    headers = first.headers + mapOf("Accept-Encoding" to "identity", "Accept" to "*/*"),
                    timeout = 20,
                )
            }.getOrNull()
            val noHeaders = runCatching {
                com.lagradost.cloudstream3.app.get(first.url, timeout = 20)
            }.getOrNull()
            Log.i(
                tag,
                "diag2 matrix plain=${plain?.code} identity=${identity?.code} bare=${noHeaders?.code} " +
                    "playlist=${identity?.text?.trimStart()?.startsWith("#EXTM3U")}",
            )
        }

        // Cadena de Goldmember: qué devuelve cada salto y si el stream es un manifiesto.
        val goldTab = tabs.firstOrNull { it.serverName.contains("Goldmember", ignoreCase = true) }
        val goldUrl = goldTab?.let { Cuevana3vMarkup.decodeTungUrl(it.rawServerUrl, cfg) }
        if (goldUrl != null) {
            val vsPage = com.lagradost.cloudstream3.app.get(goldUrl, referer = "https://tungtungsahur.cuevana3v.pro/", headers = headers, timeout = 20)
            val apiPath = org.jsoup.Jsoup.parse(vsPage.text, vsPage.url).selectFirst("iframe[data-api]")?.attr("data-api")
            val json = apiPath?.let {
                com.lagradost.cloudstream3.app.get("https://vsembed.ru$it", referer = vsPage.url, headers = headers, timeout = 20).text
            }
            val src = json?.let { Cuevana3vMarkup.jsonMapper.readTree(it).path("src").asText() }
            val player = src?.let {
                com.lagradost.cloudstream3.app.get(it, referer = vsPage.url, headers = headers, timeout = 20)
            }
            val parsed = player?.let { CuevanaVidHideParser.parse(it.text, it.url) }
            val stream = parsed?.streams?.firstOrNull()
            val streamResp = stream?.let {
                runCatching {
                    com.lagradost.cloudstream3.app.get(it.url, referer = "${parsed.finalOrigin}/", headers = headers, timeout = 20)
                }.getOrNull()
            }
            val body = player?.text.orEmpty()
            val snippet = body.substring(
                (body.indexOf("sources").let { if (it < 0) 0 else it }).coerceIn(0, maxOf(0, body.length - 1)),
                minOf(body.length, (body.indexOf("sources").let { if (it < 0) 0 else it } + 320).coerceAtLeast(0)),
            ).replace("\n", " ").replace("\r", " ")
            Log.i(
                tag,
                "diag2 gold player=${player?.code} len=${body.length} packer=${body.contains("eval(function(p,a,c,k,e")} " +
                    "sources=${body.contains("sources")} links=${body.contains("links")} m3u8=${body.contains(".m3u8")} " +
                    "iframe=${body.contains("<iframe")} streams=${parsed?.streams?.size} snip=$snippet",
            )
        }
    }

    private suspend fun testPlayback(
        context: Context,
        provider: Cuevana3vProvider,
        label: String,
        data: String,
        requiredServer: String? = null,
    ) {
        val links = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val ok = withContext(Dispatchers.IO) { provider.loadLinks(data, false, {}, { links.add(it) }) }
        val found = synchronized(links) { links.toList() }
        Log.i(
            "CSPlaybackProbe",
            "$label extracted=${found.size} labels=" +
                found.joinToString(", ") { link -> "${link.name}[q=${link.quality}]" },
        )
        Log.i(
            "CSPlaybackProbe",
            "$label urls=" + found.joinToString(", ") { link -> link.url.take(90) },
        )
        check(ok && found.isNotEmpty()) { "$label produced no links" }
        val candidates = if (requiredServer != null) {
            found.filter { it.name.contains(requiredServer, ignoreCase = true) }.also {
                check(it.isNotEmpty()) { "$label missing required server $requiredServer in ${found.map { l -> l.name }}" }
            }
        } else {
            found
        }
        val errors = mutableListOf<String>()
        for (link in candidates.take(6)) {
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

    private suspend fun play(context: Context, link: ExtractorLink) = withTimeout(30_000) {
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
        } finally {
            player.release()
            surface.release()
            texture.release()
        }
    }

    private suspend fun verifyCoilImage(
        context: Context,
        label: String,
        url: String?,
        headers: Map<String, String>?,
    ) {
        check(!url.isNullOrBlank()) { "Poster URL missing for $label" }
        val builder = ImageRequest.Builder(context)
            .data(url)
            .memoryCachePolicy(coil3.request.CachePolicy.DISABLED)
            .diskCachePolicy(coil3.request.CachePolicy.DISABLED)
        if (url.startsWith("http", ignoreCase = true)) {
            builder.httpHeaders(
                NetworkHeaders.Builder().also { hb ->
                    hb["User-Agent"] = USER_AGENT
                    headers?.forEach { (k, v) -> hb[k] = v }
                }.build()
            )
        }
        val result = SingletonImageLoader.get(context).execute(builder.build())
        when (result) {
            is SuccessResult -> {
                check(result.image.width >= 50 && result.image.height >= 50) {
                    "Coil image too small for $label ($url): ${result.image.width}x${result.image.height}"
                }
            }
            is ErrorResult -> {
                error("Coil failed for $label ($url): ${result.throwable.javaClass.simpleName}: ${result.throwable.message}")
            }
        }
    }

    /** GET mínimo por TLS propio (HTTP/1.1) para comparar con la pila del reproductor. */
    private fun rawGet(host: String, pathAndQuery: String, referer: String, ip: String?): String {
        return try {
            val addr = if (ip != null) java.net.InetAddress.getByName(ip) else java.net.InetAddress.getByName(host)
            val socket = java.net.Socket()
            socket.connect(java.net.InetSocketAddress(addr, 443), 15_000)
            val factory = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, null, null) }.socketFactory
            val ssl = factory.createSocket(socket, host, 443, true) as javax.net.ssl.SSLSocket
            val params = ssl.sslParameters
            params.serverNames = listOf<javax.net.ssl.SNIServerName>(javax.net.ssl.SNIHostName(host))
            ssl.sslParameters = params
            ssl.startHandshake()
            val request = buildString {
                append("GET ").append(pathAndQuery).append(" HTTP/1.1\r\n")
                append("Host: ").append(host).append("\r\n")
                append("User-Agent: ").append(Cuevana3vMarkup.DEFAULT_USER_AGENT).append("\r\n")
                append("Referer: ").append(referer).append("\r\n")
                append("Accept: */*\r\n")
                append("Connection: close\r\n\r\n")
            }
            ssl.outputStream.write(request.toByteArray())
            ssl.outputStream.flush()
            val line = ssl.inputStream.bufferedReader().readLine().orEmpty()
            ssl.close()
            line.split(" ").getOrNull(1) ?: line.take(20)
        } catch (e: Exception) {
            "E:" + e.javaClass.simpleName
        }
    }
}
