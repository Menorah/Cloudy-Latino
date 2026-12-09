package com.menorah.pelisjuanita

import android.util.Base64
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Proxy HLS local para los streams de vidsrc (`/{pl,pli,plp,pla,…}/<hash>`).
 *
 * El player web pide la playlist sin token y **estampa `?token=` en cada petición**
 * (maestro, calidades y segmentos). Además, las playlists `/plp/` sirven los segmentos
 * como `.jpg` con una foto pegada delante del MPEG-TS, que hay que recortar antes de
 * entregarlos al decodificador.
 *
 * ExoPlayer no puede hacer ninguna de las dos cosas, así que se intercala este servidor
 * en `127.0.0.1`: descarga con OkHttp, reescribe la playlist para que todo pase por aquí,
 * estampa el token en cada URL y recorta los bytes de la foto en los segmentos.
 */
internal object PelisJuanitaHlsProxy {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Safari/537.36"

    /** `/staticp/<a32>/<b32>/<22>-<hexlen>.jpg`: los bytes de la foto van delante del TS. */
    private val STATICP_REGEX = Regex(
        """/staticp/([0-9a-f]{32})/[0-9a-f]{32}/[A-Za-z0-9_-]{22}-([0-9a-f]{1,10})\.jpg""",
    )

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val started = AtomicBoolean(false)
    private var server: ServerSocket? = null

    @Volatile
    private var port: Int = 0

    /**
     * Arranca el servidor (una sola vez) y devuelve la URL local equivalente a [upstream].
     * Si algo falla devuelve `null` y el llamador usa la URL original.
     */
    fun wrap(upstream: String, referer: String, origin: String): String? {
        val p = ensureStarted() ?: return null
        val q = buildString {
            append("http://127.0.0.1:").append(p).append("/p")
            append("?u=").append(enc(upstream))
            if (referer.isNotBlank()) append("&r=").append(enc(referer))
            if (origin.isNotBlank()) append("&o=").append(enc(origin))
        }
        return q
    }

    /**
     * Igual que [wrap] pero pidiendo todo a través del `corsproxy` del sitio: sirve para
     * hosts que resuelven pero no responden desde la IP del dispositivo (`SocketTimeout`).
     */
    fun wrapRemote(upstream: String, referer: String, origin: String): String? {
        val base = wrap(upstream, referer, origin) ?: return null
        return "$base&x=1"
    }

    private fun corsProxy(target: String): String =
        "https://pelisjuanita.com/vidsrc/corsproxy.php?url=" +
            java.net.URLEncoder.encode(target, "UTF-8")

    /**
     * Envuelve una URL de subtítulo (OpenSubtitles sirve `.gz`) para que el reproductor
     * reciba texto plano: el proxy descomprime y, si hace falta, re-codifica a UTF-8.
     */
    fun wrapSubtitle(upstream: String): String? {
        val p = ensureStarted() ?: return null
        return "http://127.0.0.1:$p/s?u=${enc(upstream)}"
    }

    private fun ensureStarted(): Int? {
        if (started.get() && port > 0) return port
        synchronized(this) {
            if (started.get() && port > 0) return port
            return runCatching {
                val s = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
                server = s
                port = s.localPort
                started.set(true)
                Thread {
                    while (!s.isClosed) {
                        val socket = runCatching { s.accept() }.getOrNull() ?: break
                        Thread { runCatching { handle(socket) } }.apply { isDaemon = true }.start()
                    }
                }.apply { isDaemon = true }.start()
                port
            }.getOrNull()
        }
    }

    private fun handle(socket: Socket) = socket.use { sock ->
        val input = BufferedInputStream(sock.getInputStream())
        val out = sock.getOutputStream()
        val requestLine = readLine(input) ?: return@use
        val path = requestLine.split(' ').getOrNull(1).orEmpty()
        // Se consumen las cabeceras (no se necesitan: el proxy pone las suyas).
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
        }
        val query = path.substringAfter('?', "")
        if (path.startsWith("/s")) {
            serveSubtitle(out, query)
            return@use
        }
        val upstream = dec(param(query, "u"))
        if (upstream.isBlank()) {
            writeError(out, 400, "sin url")
            return@use
        }
        val referer = dec(param(query, "r"))
        val origin = dec(param(query, "o"))
        val target = withToken(upstream)
        val remote = param(query, "x") == "1"

        var usedRemote = remote
        var data = if (remote) null else runCatching { download(target, referer, origin) }.getOrNull()
        if (data == null) {
            // El host resuelve pero no responde desde esta IP (SocketTimeout / 403 de CDN):
            // se pide desde el servidor del sitio, que sí lo alcanza.
            if (!remote) {
                PelisJuanitaVidsrcDiag.log(
                    "proxy: directo falló ${target.substringBefore('?').take(70)}; probando corsproxy",
                )
            }
            data = runCatching { download(corsProxy(target), "", null) }.getOrNull()
            usedRemote = true
            PelisJuanitaVidsrcDiag.log("proxy: corsproxy bytes=${data?.size ?: 0}")
        }
        if (data == null) {
            writeError(out, 502, "fallo upstream")
            return@use
        }
        val bytes = data

        val isPlaylist = looksLikePlaylist(target, bytes)
        if (isPlaylist) {
            val text = String(bytes, Charsets.UTF_8)
            val rewritten = rewritePlaylist(text, upstream, referer, origin, usedRemote)
            writeBody(out, "application/vnd.apple.mpegurl", rewritten.toByteArray())
        } else {
            val payload = stripPhoto(target, bytes)
            writeBody(out, contentTypeFor(target), payload)
        }
    }

    /** Descarga un subtítulo, lo descomprime si viene en gzip y lo entrega como UTF-8. */
    private fun serveSubtitle(out: OutputStream, query: String) {
        val upstream = dec(param(query, "u"))
        if (upstream.isBlank()) {
            writeError(out, 400, "sin url")
            return
        }
        val req = Request.Builder()
            .url(upstream)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "*/*")
            .header("X-User-Agent", "trailers.to-UA")
            .header("Referer", "https://www.opensubtitles.org/")
            .get()
            .build()
        val raw = runCatching {
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) null else res.body?.bytes()
            }
        }.getOrNull()
        if (raw == null) {
            PelisJuanitaVidsrcDiag.log("subs proxy: fallo ${upstream.take(90)}")
            writeError(out, 502, "fallo subtitle")
            return
        }
        val unzipped = if (raw.size > 2 && raw[0] == 0x1f.toByte() && raw[1] == 0x8b.toByte()) {
            runCatching {
                GZIPInputStream(ByteArrayInputStream(raw)).use { it.readBytes() }
            }.getOrDefault(raw)
        } else {
            raw
        }
        val text = decodeSubtitleText(unzipped)
        PelisJuanitaVidsrcDiag.log(
            "subs proxy: bytes=${raw.size} descomprimido=${unzipped.size} srt=${text.contains("-->")}",
        )
        writeBody(out, "text/plain; charset=utf-8", text.toByteArray(Charsets.UTF_8))
    }

    /** UTF-8 si es válido; si no, windows-1252 (habitual en subtítulos antiguos). */
    private fun decodeSubtitleText(bytes: ByteArray): String {
        val utf8 = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes))
                .toString()
        }.getOrNull()
        if (utf8 != null) return utf8
        return runCatching { String(bytes, charset("windows-1252")) }.getOrDefault(String(bytes, Charsets.ISO_8859_1))
    }

    /** Descarga [url] y devuelve el cuerpo, o `null` si no fue 2xx. */
    private fun download(url: String, referer: String, origin: String?): ByteArray? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "*/*")
            .header("Accept-Language", "es-MX,es;q=0.9,en;q=0.8")
            .apply {
                if (referer.isNotBlank()) header("Referer", referer)
                if (origin.isNullOrBlank()) Unit else header("Origin", origin)
            }
            .get()
            .build()
        return client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) return null
            res.body?.bytes()
        }
    }

    /** Reescribe cada URI de la playlist para que pase por este proxy. */
    private fun rewritePlaylist(
        text: String,
        upstream: String,
        referer: String,
        origin: String,
        remote: Boolean,
    ): String {
        val out = StringBuilder(text.length + 512)
        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            when {
                line.isEmpty() -> out.append(rawLine).append('\n')
                line.startsWith("#") -> {
                    // #EXT-X-KEY / #EXT-X-MAP / #EXT-X-MEDIA llevan URI="…"
                    out.append(rewriteTagUris(rawLine, upstream, referer, origin, remote)).append('\n')
                }
                else -> out.append(wrapChild(line, upstream, referer, origin, remote)).append('\n')
            }
        }
        return out.toString()
    }

    private fun rewriteTagUris(
        line: String,
        upstream: String,
        referer: String,
        origin: String,
        remote: Boolean,
    ): String {
        if (!line.contains("URI=\"")) return line
        val sb = StringBuilder()
        var i = 0
        while (i < line.length) {
            val idx = line.indexOf("URI=\"", i)
            if (idx < 0) {
                sb.append(line, i, line.length)
                break
            }
            sb.append(line, i, idx)
            val end = line.indexOf('"', idx + 5)
            if (end < 0) {
                sb.append(line, idx, line.length)
                break
            }
            val uri = line.substring(idx + 5, end)
            sb.append("URI=\"").append(wrapChild(uri, upstream, referer, origin, remote)).append('"')
            i = end + 1
        }
        return sb.toString()
    }

    private fun wrapChild(
        uri: String,
        upstream: String,
        referer: String,
        origin: String,
        remote: Boolean,
    ): String {
        val absolute = resolve(upstream, uri)
        return buildString {
            append("http://127.0.0.1:").append(port).append("/p")
            append("?u=").append(enc(absolute))
            if (referer.isNotBlank()) append("&r=").append(enc(referer))
            if (origin.isNotBlank()) append("&o=").append(enc(origin))
            if (remote) append("&x=1")
        }
    }

    private fun resolve(base: String, uri: String): String = runCatching {
        URL(URL(base), uri).toString()
    }.getOrDefault(uri)

    /** Añade `token=` (el que ya trae la URL, o el de la playlist padre) si falta. */
    private fun withToken(url: String): String {
        if (url.contains("token=", ignoreCase = true)) return url
        val token = currentToken
        if (token.isBlank()) return url
        val sep = if (url.contains('?')) '&' else '?'
        return "$url${sep}token=$token"
    }

    /** Token activo (se fija al emitir el enlace; las URLs hijas lo heredan). */
    @Volatile
    var currentToken: String = ""
        private set

    fun setToken(token: String) {
        currentToken = token
    }

    private fun looksLikePlaylist(url: String, bytes: ByteArray): Boolean {
        if (bytes.size < 7) return false
        val head = String(bytes, 0, minOf(8, bytes.size), Charsets.UTF_8)
        if (head.startsWith("#EXTM3U")) return true
        return url.contains(".m3u8", ignoreCase = true)
    }

    /** Recorta los bytes de la foto que `/plp/` antepone a cada segmento. */
    private fun stripPhoto(url: String, bytes: ByteArray): ByteArray {
        val m = STATICP_REGEX.find(url) ?: return bytes
        val photo = runCatching {
            m.groupValues[2].toLong(16) - m.groupValues[1].take(7).toLong(16)
        }.getOrDefault(0L)
        if (photo <= 0 || photo >= bytes.size) return bytes
        return bytes.copyOfRange(photo.toInt(), bytes.size)
    }

    private fun contentTypeFor(url: String): String = when {
        url.endsWith(".m4s", true) || url.endsWith(".mp4", true) -> "video/mp4"
        url.endsWith(".aac", true) -> "audio/aac"
        else -> "video/mp2t"
    }

    private fun writeBody(out: OutputStream, type: String, body: ByteArray) {
        val head = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ").append(type).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray())
        out.write(body)
        out.flush()
    }

    private fun writeError(out: OutputStream, code: Int, msg: String) {
        val body = msg.toByteArray()
        val head = buildString {
            append("HTTP/1.1 ").append(code).append(" Error\r\n")
            append("Content-Type: text/plain; charset=utf-8\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray())
        out.write(body)
        out.flush()
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 8192) break
        }
        return sb.toString()
    }

    private fun param(query: String, key: String): String =
        query.split('&').firstOrNull { it.startsWith("$key=") }?.substringAfter('=').orEmpty()

    private fun enc(value: String): String = Base64.encodeToString(
        value.toByteArray(Charsets.UTF_8),
        Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
    )

    private fun dec(value: String): String {
        if (value.isBlank()) return ""
        return runCatching {
            val pad = when (value.length % 4) {
                2 -> "=="
                3 -> "="
                else -> ""
            }
            String(Base64.decode(value + pad, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
        }.getOrDefault("")
    }
}
