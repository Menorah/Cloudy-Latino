package com.menorah.allcalidad

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import java.net.URI

internal const val ALLCALIDAD_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

/** Desempaquetador Dean Edwards (`eval(function(p,a,c,k,e,d){...})`) usado por los reproductores. */
internal object AllCalidadPacker {
    private val EVAL_START_REGEX = Regex("""eval\(\s*function\(p,a,c,k,e,[dr]\)\{""")
    private val PARAMS_REGEX = Regex(
        """\}\(\s*'(.*?)'\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*'(.*?)'\.split\('\|'\)""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val WORD_REGEX = Regex("""\b\w+\b""")
    private const val ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

    private fun baseN(value: Int, radix: Int): String {
        if (value <= 0) return "0"
        var number = value
        val builder = StringBuilder()
        while (number > 0) {
            builder.append(ALPHABET[number % radix])
            number /= radix
        }
        return builder.reverse().toString()
    }

    fun unpackAll(html: String): List<String> {
        val out = mutableListOf<String>()
        for (startMatch in EVAL_START_REGEX.findAll(html)) {
            val sliceEnd = minOf(html.length, startMatch.range.first + 200_000)
            val window = html.substring(startMatch.range.first, sliceEnd)
            val match = PARAMS_REGEX.find(window) ?: continue
            val payload = match.groupValues[1]
                .replace("\\'", "'")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
            val radix = match.groupValues[2].toIntOrNull()?.coerceIn(2, 62) ?: continue
            val count = match.groupValues[3].toIntOrNull() ?: continue
            val symbols = match.groupValues[4].split('|')
            val dictionary = HashMap<String, String>(count)
            for (index in count - 1 downTo 0) {
                val key = baseN(index, radix)
                val word = symbols.getOrNull(index)?.takeIf { it.isNotEmpty() } ?: key
                dictionary[key] = word
            }
            out += WORD_REGEX.replace(payload) { found -> dictionary[found.value] ?: found.value }
        }
        return out
    }

    fun unpackFirst(html: String): String? = unpackAll(html).firstOrNull()
}

internal object AllCalidadVimeosParser {
    private val STREAM_ASSIGNMENT_REGEX = Regex(
        """["']?(?:hls|hls2|hls3|hls4|file|src|url|stream|source|playlist)["']?\s*[:=]\s*["']([^"']+)["']""",
    )
    private val ABSOLUTE_STREAM_REGEX = Regex("""https?://[^\s"'<>]+\.(?:m3u8|mp4)[^\s"'<>]*""")
    private val RELATIVE_STREAM_REGEX = Regex("""["'](/[^\s"'<>]+\.(?:m3u8|mp4)[^\s"'<>]*)["']""")
    private val TRACK_FILE_REGEX = Regex("""file\s*:\s*["']([^"']+)["']""")
    private val TRACK_LABEL_REGEX = Regex("""label\s*:\s*["']([^"']+)["']""")
    private val TRACK_KIND_REGEX = Regex("""kind\s*:\s*["']([^"']+)["']""")
    private val SRV_PARAM_REGEX = Regex("""[?&]srv=([a-z0-9-]+)""", RegexOption.IGNORE_CASE)

    /**
     * Antesala de Vimeos («Loading video…»): un formulario que el propio sitio autoenvía por POST
     * con `pg_challenge`, `pg_credential` y `pg_context`. Sin ese POST no hay player que parsear.
     */
    private val PLAYBACK_FORM_REGEX = Regex(
        """<form[^>]+id=["']playback["'][^>]*action=["']([^"']*)["'][^>]*>(.*?)</form>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val INPUT_TAG_REGEX = Regex("""<input[^>]*>""", RegexOption.IGNORE_CASE)
    private val NAME_ATTR_REGEX = Regex("""name=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val VALUE_ATTR_REGEX = Regex("""value=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
    private val GUARD_REGEX = Regex(
        """XVSPlaybackGuard\.create\(\s*\{(.*?)\}\s*\)""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val GUARD_URL_REGEX = Regex("""["']url["']\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val GUARD_CREDENTIAL_REGEX =
        Regex("""["']credential["']\s*:\s*["']([A-Za-z0-9._-]{8,})["']""", RegexOption.IGNORE_CASE)

    /** Cabecera que el guard exige en el CDN: sin ella todo HLS responde 403. */
    const val PLAYBACK_HEADER = "X-XVS-Playback"

    data class PlaybackGate(val action: String, val fields: Map<String, String>)

    /** Devuelve el formulario de la antesala si el HTML todavía no es el reproductor. */
    fun playbackGate(html: String): PlaybackGate? {
        val form = PLAYBACK_FORM_REGEX.find(html) ?: return null
        val action = form.groupValues[1].ifBlank { return null }
        val fields = linkedMapOf<String, String>()
        for (tag in INPUT_TAG_REGEX.findAll(form.groupValues[2])) {
            val name = NAME_ATTR_REGEX.find(tag.value)?.groupValues?.getOrNull(1) ?: continue
            val value = VALUE_ATTR_REGEX.find(tag.value)?.groupValues?.getOrNull(1).orEmpty()
            if (name.isNotBlank()) fields[name] = value
        }
        if (fields.isEmpty()) return null
        return PlaybackGate(action, fields)
    }

    /** URL del master playlist que el guard de Vimeos publica en `XVSPlaybackGuard.create({...})`. */
    fun guardStream(html: String): String? {
        val block = GUARD_REGEX.find(html)?.groupValues?.getOrNull(1) ?: return null
        val url = GUARD_URL_REGEX.find(block)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        return url.takeIf { it.contains(".m3u8", true) || it.contains(".mp4", true) }
    }

    /**
     * Credencial del guard (`credential`): el JS del reproductor la envía como `X-XVS-Playback`.
     * Comprobado con sonda: el master devuelve 200 `#EXTM3U` solo con esa cabecera.
     */
    fun guardCredential(html: String): String? {
        for (block in AllCalidadPacker.unpackAll(html) + html) {
            val match = GUARD_CREDENTIAL_REGEX.find(block) ?: continue
            val value = match.groupValues[1].trim()
            if (value.isNotEmpty()) return value
        }
        return null
    }

    /** Código del reproductor pedido por la antesala (`file_code`). */
    fun fileCode(html: String): String? =
        playbackGate(html)?.fields?.get("file_code")?.takeIf { it.isNotBlank() }

    data class Parsed(
        val streams: List<String>,
        val subtitles: List<Pair<String, String>>,
        /** Cabeceras que el CDN exige además de `Referer`/`Origin` (p. ej. `X-XVS-Playback`). */
        val playbackHeaders: Map<String, String> = emptyMap(),
    )

    fun originOf(url: String, fallback: String = "https://vimeos.net"): String = runCatching {
        val uri = URI(url)
        "${uri.scheme}://${uri.authority}"
    }.getOrDefault(fallback)

    /** El token `cf` solo es válido dentro del iframe de videoapp.zip; fuera de él rompe el player. */
    fun stripCfParam(url: String): String {
        val queryIndex = url.indexOf('?')
        if (queryIndex < 0) return url
        val base = url.substring(0, queryIndex)
        val kept = url.substring(queryIndex + 1)
            .split('&')
            .filter { part -> part.isNotBlank() && !part.substringBefore('=').equals("cf", true) }
        return if (kept.isEmpty()) base else "$base?${kept.joinToString("&")}"
    }

    /** `p8.vimeos.zip` suele responder 502; se prueban los espejos `srv=` antes de entregar el enlace. */
    fun buildMirrorCandidates(rawUrl: String): List<String> {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return listOf(rawUrl)
        val host = uri.host ?: return listOf(rawUrl)
        val candidates = linkedSetOf(rawUrl)
        val srv = SRV_PARAM_REGEX.find(rawUrl)?.groupValues?.getOrNull(1)
        if (srv != null && host.contains('.')) {
            val domain = host.substringAfter('.')
            candidates += rawUrl.replaceFirst("://$host", "://$srv.$domain")
            candidates += rawUrl.replaceFirst("://$host", "://$srv.vimeos.zip")
            candidates += rawUrl.replaceFirst("://$host", "://$srv.vimeos.net")
        }
        if (host.startsWith("p8.", ignoreCase = true)) {
            candidates += rawUrl.replaceFirst("://$host", "://p9.vimeos.zip")
            candidates += rawUrl.replaceFirst("://$host", "://s1.vimeos.net")
        }
        return candidates.toList()
    }

    fun parse(html: String, baseUrl: String): Parsed {
        val origin = originOf(baseUrl)
        val blocks = AllCalidadPacker.unpackAll(html) + html
        val streams = linkedSetOf<String>()
        val subtitles = mutableListOf<Pair<String, String>>()
        var credential: String? = null

        for (block in blocks) {
            if (credential == null) credential = guardCredential(block)
            for (found in GUARD_REGEX.findAll(block)) {
                val value = GUARD_URL_REGEX.find(found.groupValues[1])?.groupValues?.getOrNull(1)?.trim().orEmpty()
                if (value.contains(".m3u8", true) || value.contains(".mp4", true)) {
                    resolve(value, baseUrl, origin)?.let { streams += it }
                }
            }
            for (found in STREAM_ASSIGNMENT_REGEX.findAll(block)) {
                val value = found.groupValues[1].trim()
                if (!value.contains(".m3u8", ignoreCase = true) && !value.contains(".mp4", ignoreCase = true)) continue
                resolve(value, baseUrl, origin)?.let { streams += it }
            }
            ABSOLUTE_STREAM_REGEX.findAll(block).forEach { streams += it.value.replace("\\/", "/") }
            RELATIVE_STREAM_REGEX.findAll(block).forEach { found ->
                resolve(found.groupValues[1], baseUrl, origin)?.let { streams += it }
            }

            for (body in trackObjects(block)) {
                val kind = TRACK_KIND_REGEX.find(body)?.groupValues?.getOrNull(1).orEmpty()
                if (kind.isNotEmpty() &&
                    !kind.equals("captions", true) &&
                    !kind.equals("subtitles", true)
                ) {
                    continue
                }
                val file = TRACK_FILE_REGEX.find(body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                if (file.isEmpty() || !file.contains(".vtt", true) && !file.contains(".srt", true)) continue
                if (file.contains("empty.srt", true) || file.contains("_search.vtt", true)) continue
                val label = TRACK_LABEL_REGEX.find(body)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                if (label.contains("upload captions", true)) continue
                val absolute = resolve(file, baseUrl, origin) ?: continue
                subtitles += (label.ifEmpty { "Español" }) to absolute
            }
        }

        return Parsed(
            streams = streams.map { it.replace("\\/", "/") }.distinct(),
            subtitles = subtitles.distinctBy { it.second },
            playbackHeaders = credential?.let { mapOf(PLAYBACK_HEADER to it) } ?: emptyMap(),
        )
    }

    /**
     * Recorre `tracks:[{...},{...}]` sin expresiones regulares con llaves, porque el
     * motor de regex de Android (ICU) rechaza `[^}]` y deja la clase sin inicializar.
     */
    private fun trackObjects(block: String): List<String> {
        val start = block.indexOf("tracks")
        if (start < 0) return emptyList()
        val open = block.indexOf('[', start)
        if (open < 0) return emptyList()
        val close = block.indexOf(']', open)
        if (close < 0) return emptyList()
        val tracks = block.substring(open + 1, close)
        return tracks.split('{').drop(1).map { chunk ->
            val body = chunk.substringBefore('}')
            body
        }.filter { it.isNotBlank() }
    }

    private fun resolve(raw: String, baseUrl: String, origin: String): String? {
        val value = raw.trim().replace("\\/", "/")
        if (value.isBlank()) return null
        val absolute = when {
            value.startsWith("https://", true) -> value
            value.startsWith("http://", true) -> "https://" + value.substring(7)
            value.startsWith("//") -> "https:$value"
            value.startsWith("/") -> origin + value
            else -> runCatching { URI("$baseUrl/").resolve(value).toString() }.getOrNull()
        } ?: return null
        return absolute.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }
    }
}

/** `true` cuando el enlace es un playlist HLS (`.m3u8`); si no, se trata como vídeo directo. */
internal fun isHlsUrl(url: String): Boolean = url.contains(".m3u8", ignoreCase = true)

internal fun streamTypeOf(url: String): ExtractorLinkType =
    if (isHlsUrl(url)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO

internal fun qualityValueFor(label: String?): Int {
    val low = label?.lowercase().orEmpty()
    Regex("""(2160|1080|720|480|360|240)""").find(low)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { height ->
        return when (height) {
            2160 -> 2160
            1080 -> 1080
            720 -> 720
            480 -> 480
            360 -> 360
            else -> 240
        }
    }
    return when {
        "4k" in low || "uhd" in low -> 2160
        "full hd" in low || "fullhd" in low -> 1080
        "hd" in low || "dual" in low -> 1080
        "cam" in low || "ts" == low -> 240
        else -> 1080
    }
}

/**
 * Registra en CloudStream los enlaces y subtítulos obtenidos de un reproductor
 * (Vimeos, Videoapp o cualquier host desconocido que sirva un m3u8/mp4 embebido).
 */
internal suspend fun emitAllCalidadStreams(
    parsed: AllCalidadVimeosParser.Parsed,
    pageUrl: String,
    displayName: String,
    qualityLabel: String?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit,
) {
    for ((label, subUrl) in parsed.subtitles) {
        subtitleCallback(newSubtitleFile(AllCalidadApi.formatSubtitleLabel(label), subUrl))
    }
    if (parsed.streams.isEmpty()) return
    val origin = AllCalidadVimeosParser.originOf(pageUrl)
    val streamHeaders = mapOf(
        "Origin" to origin,
        "Referer" to "$origin/",
        "user-agent" to ALLCALIDAD_UA,
    ) + parsed.playbackHeaders
    val quality = qualityValueFor(qualityLabel)
    for (stream in parsed.streams) {
        callback(
            newExtractorLink(
                source = displayName,
                name = displayName,
                url = stream,
                type = streamTypeOf(stream),
            ) {
                this.referer = "$origin/"
                this.headers = streamHeaders
                this.quality = quality
            },
        )
    }
}

/**
 * Reproductor `vimeos.net`, el servidor principal de AllCalidad: la página entrega un
 * master playlist HLS empaquetado con Dean Edwards y pistas de subtítulos VTT.
 */
class AllCalidadVimeosExtractor : ExtractorApi() {
    override val name = "Vimeos"
    override val mainUrl = "https://vimeos.net"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        extract(url, referer, name, null, subtitleCallback, callback)
    }

    suspend fun extract(
        url: String,
        referer: String?,
        displayName: String,
        qualityLabel: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val cleanUrl = AllCalidadVimeosParser.stripCfParam(url)
        val effReferer = referer ?: "${AllCalidadApi.BASE}/"
        val requestHeaders = mapOf(
            "user-agent" to ALLCALIDAD_UA,
            "Referer" to effReferer,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        )
        val firstResponse = runCatching { app.get(cleanUrl, headers = requestHeaders, timeout = 25L) }.getOrNull()
        if (firstResponse == null || !firstResponse.isSuccessful) return

        var finalUrl = firstResponse.url
        var html = firstResponse.text
        // Vimeos responde primero con la antesala «Loading video…» y un formulario que hay que
        // enviar por POST: es su guard de reproducción (pg_challenge / pg_credential / pg_context).
        val gate = AllCalidadVimeosParser.playbackGate(html)
        if (gate != null) {
            val actionUrl = runCatching { URI(finalUrl).resolve(gate.action).toString() }
                .getOrDefault("${AllCalidadVimeosParser.originOf(finalUrl)}/${gate.action.trimStart('/')}")
            val postHeaders = requestHeaders + mapOf(
                "Content-Type" to "application/x-www-form-urlencoded",
                "Origin" to AllCalidadVimeosParser.originOf(finalUrl),
                "Referer" to finalUrl,
            )
            val posted = runCatching {
                app.post(actionUrl, data = gate.fields, headers = postHeaders, timeout = 25L)
            }.getOrNull()
            if (posted == null || !posted.isSuccessful) return
            finalUrl = posted.url
            html = posted.text
            // Si el guard vuelve a pedir el formulario, se envía otra vez (máximo dos vueltas).
            val secondGate = AllCalidadVimeosParser.playbackGate(html)
            if (secondGate != null) {
                val secondAction = runCatching { URI(finalUrl).resolve(secondGate.action).toString() }
                    .getOrDefault(actionUrl)
                val retried = runCatching {
                    app.post(secondAction, data = secondGate.fields, headers = postHeaders, timeout = 25L)
                }.getOrNull()
                if (retried != null && retried.isSuccessful) {
                    finalUrl = retried.url
                    html = retried.text
                }
            }
        }

        var parsed = AllCalidadVimeosParser.parse(html, finalUrl)
        if (parsed.streams.isEmpty()) {
            val bareUrl = cleanUrl.substringBefore('?')
            val retry = runCatching { app.get(bareUrl, headers = requestHeaders, timeout = 25L) }.getOrNull()
            if (retry != null && retry.isSuccessful) {
                val retryGate = AllCalidadVimeosParser.playbackGate(retry.text)
                var retryHtml = retry.text
                var retryUrl = retry.url
                if (retryGate != null) {
                    val actionUrl = runCatching { URI(retryUrl).resolve(retryGate.action).toString() }
                        .getOrDefault("${AllCalidadVimeosParser.originOf(retryUrl)}/${retryGate.action.trimStart('/')}")
                    val posted = runCatching {
                        app.post(
                            actionUrl,
                            data = retryGate.fields,
                            headers = requestHeaders + mapOf(
                                "Content-Type" to "application/x-www-form-urlencoded",
                                "Origin" to AllCalidadVimeosParser.originOf(retryUrl),
                                "Referer" to retryUrl,
                            ),
                            timeout = 25L,
                        )
                    }.getOrNull()
                    if (posted != null && posted.isSuccessful) {
                        retryUrl = posted.url
                        retryHtml = posted.text
                    }
                }
                finalUrl = retryUrl
                parsed = AllCalidadVimeosParser.parse(retryHtml, finalUrl)
            }
        }

        val origin = AllCalidadVimeosParser.originOf(finalUrl)
        val credential = parsed.playbackHeaders[AllCalidadVimeosParser.PLAYBACK_HEADER]
            ?: AllCalidadVimeosParser.guardCredential(html)
        val streamHeaders = mapOf(
            "Origin" to origin,
            "Referer" to "$origin/",
            "user-agent" to ALLCALIDAD_UA,
        ) + (credential?.let { mapOf(AllCalidadVimeosParser.PLAYBACK_HEADER to it) } ?: emptyMap())
        val workingStreams = parsed.streams.map { stream -> pickWorkingMirror(stream, streamHeaders) }
        emitAllCalidadStreams(
            parsed = AllCalidadVimeosParser.Parsed(workingStreams, parsed.subtitles, parsed.playbackHeaders),
            pageUrl = finalUrl,
            displayName = displayName,
            qualityLabel = qualityLabel,
            subtitleCallback = subtitleCallback,
            callback = callback,
        )
    }

    private suspend fun pickWorkingMirror(rawUrl: String, streamHeaders: Map<String, String>): String {
        for (candidate in AllCalidadVimeosParser.buildMirrorCandidates(rawUrl)) {
            val check = runCatching {
                app.get(candidate, headers = streamHeaders, timeout = 8L)
            }.getOrNull() ?: continue
            if (check.isSuccessful && check.text.contains("#EXTM3U")) return candidate
        }
        return rawUrl
    }
}

internal object AllCalidadVideoappParser {
    private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
    private val EMBEDDED_VIMEOS_REGEX = Regex("""https?://(?:[a-z0-9-]+\.)?vimeos\.(?:net|zip)/[^\s"'<>]+""")

    fun findTarget(html: String): String? =
        IFRAME_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?: EMBEDDED_VIMEOS_REGEX.find(html)?.value
}

/**
 * Reproductor `videoapp.zip` (VideoAPI). La página devuelve un `<iframe>` hacia
 * `vimeos.net` con un token `cf` que solo es válido dentro del iframe.
 */
class AllCalidadVideoappExtractor : ExtractorApi() {
    override val name = "Videoapp"
    override val mainUrl = "https://videoapp.zip"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        extract(url, referer, name, null, subtitleCallback, callback)
    }

    suspend fun extract(
        url: String,
        referer: String?,
        displayName: String,
        qualityLabel: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val effReferer = referer ?: "${AllCalidadApi.BASE}/"
        val headers = mapOf("user-agent" to ALLCALIDAD_UA, "Referer" to effReferer)
        val response = runCatching { app.get(url, headers = headers, timeout = 25L) }.getOrNull()
        if (response == null || !response.isSuccessful) return

        val target = AllCalidadVideoappParser.findTarget(response.text) ?: return

        val cleaned = AllCalidadVimeosParser.stripCfParam(target)
        if (cleaned.contains("vimeos.", true)) {
            AllCalidadVimeosExtractor().extract(
                url = cleaned,
                referer = response.url,
                displayName = displayName,
                qualityLabel = qualityLabel,
                subtitleCallback = subtitleCallback,
                callback = callback,
            )
            return
        }

        runCatching {
            loadExtractor(cleaned, response.url, subtitleCallback, callback)
        }.onFailure { error ->
            if (error is CancellationException) throw error
        }
    }
}

/**
 * Reproductor genérico de AllCalidad: el tema anuncia otros hosts (`goodstream.one`, `otp`)
 * además de Vimeos/Videoapp. Se desempaqueta el HTML igual que Vimeos y, si el host solo
 * entrega un `<iframe>`, se delega al extractor de Vimeos.
 */
class AllCalidadGenericExtractor : ExtractorApi() {
    override val name = "AllCalidad"
    override val mainUrl = "https://allcalidad.re"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        extract(url, referer, name, null, subtitleCallback, callback)
    }

    suspend fun extract(
        url: String,
        referer: String?,
        displayName: String,
        qualityLabel: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val effReferer = referer ?: "${AllCalidadApi.BASE}/"
        val headers = mapOf(
            "user-agent" to ALLCALIDAD_UA,
            "Referer" to effReferer,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        )
        val response = runCatching { app.get(url, headers = headers, timeout = 25L) }.getOrNull() ?: return
        if (!response.isSuccessful) return

        val parsed = AllCalidadVimeosParser.parse(response.text, response.url)
        if (parsed.streams.isEmpty()) {
            val inner = AllCalidadApi.parseEmbedUrlsFromHtml(response.text).firstOrNull { it.contains("vimeos.") }
            if (inner != null) {
                AllCalidadVimeosExtractor().extract(
                    url = inner,
                    referer = response.url,
                    displayName = displayName,
                    qualityLabel = qualityLabel,
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                )
            }
            return
        }
        emitAllCalidadStreams(
            parsed = parsed,
            pageUrl = response.url,
            displayName = displayName,
            qualityLabel = qualityLabel,
            subtitleCallback = subtitleCallback,
            callback = callback,
        )
    }
}
