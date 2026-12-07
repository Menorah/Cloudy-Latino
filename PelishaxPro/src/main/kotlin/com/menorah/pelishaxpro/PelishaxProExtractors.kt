package com.menorah.pelishaxpro

import com.fasterxml.jackson.core.type.TypeReference
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.ByseSX
import com.lagradost.cloudstream3.extractors.FilemoonV2
import com.lagradost.cloudstream3.extractors.StreamWishExtractor
import com.lagradost.cloudstream3.extractors.Vidara
import com.lagradost.cloudstream3.extractors.Vidmoly
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.extractorApis
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.math.BigInteger
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class PelishaxParsedStream(val key: String, val url: String)
internal data class PelishaxParsedSubtitle(val label: String, val url: String)
internal data class PelishaxParsedEmbed(
    val origin: String,
    val streams: List<PelishaxParsedStream>,
    val subtitles: List<PelishaxParsedSubtitle>,
)

internal object PelishaxHttpDefaults {
    const val UA = PelishaxProMarkup.DEFAULT_USER_AGENT
    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    fun fileCodeFromPath(url: String): String {
        val clean = url.trim().substringBefore('#').substringBefore('?').trimEnd('/')
        val path = runCatching { URI(clean).path.orEmpty() }.getOrDefault(clean)
        Regex("""/(?:e|d|v|file)/([A-Za-z0-9_-]+)""").find(path)?.groupValues?.getOrNull(1)?.let { return it }
        Regex("""/embed-([A-Za-z0-9_-]+)""").find(path)?.groupValues?.getOrNull(1)?.let { return it }
        return clean.substringAfterLast('/').substringBefore('.')
    }
}

internal object PelishaxHlsParser {
    private val DEMUXED_AUDIO_REGEX = Regex("""#EXT-X-MEDIA:[^\n]*TYPE=AUDIO""", RegexOption.IGNORE_CASE)
    private val RESOLUTION_HEIGHT_REGEX = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)

    fun hasDemuxedAudio(playlistText: String): Boolean = DEMUXED_AUDIO_REGEX.containsMatchIn(playlistText)

    fun parseMaxResolutionHeight(playlistText: String): Int? =
        RESOLUTION_HEIGHT_REGEX.findAll(playlistText)
            .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
            .maxOrNull()
}

/**
 * Filtro de candidatos: las páginas de estos players meten scripts de analítica
 * (`https://static.cloudflareinsights.com/beacon.min.js/...`) y el parser los tomaba por streams,
 * lo que acababa en «ERROR_CODE_IO_NETWORK_CONNECTION_FAILED» al reproducir.
 */
internal object PelishaxMediaUrl {
    private val JUNK_HOSTS = listOf(
        "cloudflareinsights.com", "googletagmanager.com", "google-analytics.com", "gstatic.com",
        "google.com", "hcaptcha.com", "yandex.ru", "mc.yandex", "doubleclick.net", "histats.com",
        "facebook.net", "jquery.com",
    )
    private val JUNK_EXTENSIONS = listOf(
        ".js", ".css", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".woff",
        ".woff2", ".ttf", ".json", ".html", ".htm", ".xml",
    )

    fun isJunk(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        if (JUNK_HOSTS.any { it in lower }) return true
        val path = lower.substringBefore('?')
        return JUNK_EXTENSIONS.any { path.endsWith(it) || "$it/" in path }
    }

    fun looksLikeMedia(url: String): Boolean =
        url.contains(".m3u8", ignoreCase = true) || url.contains(".mp4", ignoreCase = true)
}

internal object PelishaxHlsHelper {
    suspend fun emitHlsSafely(
        sourceName: String,
        displayName: String,
        masterUrl: String,
        referer: String,
        headers: Map<String, String> = emptyMap(),
        fallbackQuality: Int = Qualities.Unknown.value,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val playlistText = withTimeoutOrNull(4_500L) {
            runCatching {
                app.get(masterUrl, referer = referer, headers = headers, verify = false, timeout = 4L)
                    .takeIf { it.isSuccessful }
                    ?.text
            }.getOrNull()
        }

        if (PelishaxMediaUrl.isJunk(masterUrl)) return false
        val verified = !playlistText.isNullOrBlank() && playlistText.contains("#EXTM3U")
        // Un candidato que no es playlist y ni siquiera parece vídeo (p. ej. un .js de analítica)
        // se descarta aquí: antes se entregaba a ExoPlayer y fallaba con error de red.
        if (!verified && !PelishaxMediaUrl.looksLikeMedia(masterUrl)) return false

        if (verified) {
            val maxHeight = PelishaxHlsParser.parseMaxResolutionHeight(playlistText) ?: fallbackQuality
            if (PelishaxHlsParser.hasDemuxedAudio(playlistText)) {
                callback(
                    newExtractorLink(sourceName, displayName, masterUrl, ExtractorLinkType.M3U8) {
                        this.referer = referer
                        this.headers = headers
                        this.quality = maxHeight
                    },
                )
                return true
            }

            val generated = withTimeoutOrNull(4_500L) {
                runCatching {
                    M3u8Helper.generateM3u8(
                        source = sourceName,
                        streamUrl = masterUrl,
                        referer = referer,
                        quality = fallbackQuality,
                        headers = headers,
                        name = displayName,
                    )
                }.getOrElse { emptyList() }
            }.orEmpty()

            if (generated.isNotEmpty()) {
                generated.forEach(callback)
                return true
            }

            callback(
                newExtractorLink(sourceName, displayName, masterUrl, ExtractorLinkType.M3U8) {
                    this.referer = referer
                    this.headers = headers
                    this.quality = maxHeight
                },
            )
            return true
        }

        val generated = withTimeoutOrNull(4_500L) {
            runCatching {
                M3u8Helper.generateM3u8(
                    source = sourceName,
                    streamUrl = masterUrl,
                    referer = referer,
                    quality = fallbackQuality,
                    headers = headers,
                    name = displayName,
                )
            }.getOrElse { emptyList() }
        }.orEmpty()

        if (generated.isNotEmpty()) {
            generated.forEach(callback)
            return true
        }

        callback(
            newExtractorLink(sourceName, displayName, masterUrl, ExtractorLinkType.M3U8) {
                this.referer = referer
                this.headers = headers
                this.quality = fallbackQuality
            },
        )
        return true
    }
}

internal object PelishaxPackedParser {
    private const val ALPHABET_62 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private val PACKER_REGEX = Regex(
        """(?s)\}\s*\('([^'\\]*(?:\\.[^'\\]*)*)'\s*,\s*(\d+)\s*,\s*\d+\s*,\s*'([^'\\]*(?:\\.[^'\\]*)*)'\.split\('\|'\)""",
    )
    private val WORD_REGEX = Regex("""\b[0-9a-zA-Z]+\b""")
    private val LINKS_OBJECT_REGEX = Regex("""(?s)\b(?:(?:var|let|const)\s+)?links\s*=\s*(\{[^}]+\})""")
    private val SOURCES_ARRAY_REGEX = Regex("""(?s)["']?sources["']?\s*:\s*(\[[^\]]*\])""")
    private val TRACKS_ARRAY_REGEX = Regex("""(?s)["']?tracks["']?\s*:\s*(\[[^\]]*\])""")
    private val JS_FILE_STREAM_REGEX = Regex("""(?i)file\s*:\s*["']((?:https?:)?//[^\s"'<>]+|/[A-Za-z0-9_./~%-]+\.(?:m3u8|mp4|txt)(?:\?[^\s"'<>]*)?)["']""")
    private val JS_FILE_SUB_REGEX = Regex("""(?i)file\s*:\s*["']((?:https?:)?//[^\s"'<>]+|/[A-Za-z0-9_./~%-]+\.(?:vtt|srt)(?:\?[^\s"'<>]*)?)["']""")
    private val DIRECT_MEDIA_REGEX = Regex("""(?i)["']((?:https?:)?//[^\s"'<>]+|/[A-Za-z0-9_./~%-]+\.(?:m3u8|txt|mp4)(?:\?[^\s"'<>]*)?)["']""")

    fun normalizeVidHideEmbedUrl(url: String): String = when {
        url.contains("/d/") -> url.replace("/d/", "/v/")
        url.contains("/download/") -> url.replace("/download/", "/v/")
        url.contains("/file/") -> url.replace("/file/", "/v/")
        url.contains("/f/") -> url.replace("/f/", "/v/")
        else -> url
    }

    private fun resolveAgainstOrigin(origin: String, raw: String): String? {
        val clean = raw.trim().replace("\\/", "/")
        if (clean.isBlank()) return null
        return runCatching {
            URI("$origin/").resolve(clean).toString().takeIf { PelishaxProMarkup.validExternalUrl(it) != null }
        }.getOrNull()
    }

    private fun decodeToken(token: String, radix: Int): Int? {
        if (radix < 2 || radix > ALPHABET_62.length) return null
        val allowed = ALPHABET_62.substring(0, radix)
        var acc = 0
        for (ch in token) {
            val idx = allowed.indexOf(ch)
            if (idx < 0) return null
            acc = acc * radix + idx
        }
        return acc
    }

    fun unpackAll(text: String): List<String> {
        val unpacked = mutableListOf<String>()
        for (match in PACKER_REGEX.findAll(text)) {
            val payload = match.groupValues[1]
                .replace("\\'", "'")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
            val radix = match.groupValues[2].toIntOrNull() ?: continue
            val words = match.groupValues[3].split('|')
            unpacked += WORD_REGEX.replace(payload) { m ->
                val idx = decodeToken(m.value, radix)
                if (idx != null && idx in words.indices && words[idx].isNotEmpty()) words[idx] else m.value
            }
        }
        return unpacked
    }

    fun parse(html: String, finalUrl: String): PelishaxParsedEmbed {
        val origin = PelishaxProMarkup.hostBaseUrl(finalUrl, finalUrl)
        val doc = Jsoup.parse(html, finalUrl)
        val scripts = doc.select("script").map { it.data() }.filter { it.isNotBlank() }
        val blocks = mutableListOf<String>()
        for (script in scripts) {
            blocks += unpackAll(script)
            blocks += script
        }
        if (scripts.isEmpty()) {
            blocks += unpackAll(html)
            blocks += html
        }

        val linksMap = linkedMapOf<String, String>()
        val sourceUrls = mutableListOf<String>()
        val subtitles = mutableListOf<PelishaxParsedSubtitle>()

        for (block in blocks) {
            for (match in LINKS_OBJECT_REGEX.findAll(block)) {
                val rawObj = match.groupValues[1].replace("\\/", "/")
                val parsed = runCatching {
                    PelishaxProMarkup.jsonMapper.readValue(
                        rawObj,
                        object : TypeReference<Map<String, String>>() {},
                    )
                }.getOrNull().orEmpty()
                for ((k, v) in parsed) {
                    val resolved = resolveAgainstOrigin(origin, v) ?: continue
                    linksMap.putIfAbsent(k.lowercase(Locale.ROOT), resolved)
                }
            }

            for (match in SOURCES_ARRAY_REGEX.findAll(block)) {
                val arrText = match.groupValues[1].replace("\\/", "/")
                val entries = runCatching {
                    PelishaxProMarkup.jsonMapper.readValue(
                        arrText,
                        object : TypeReference<List<Map<String, Any?>>>() {},
                    )
                }.getOrNull()
                if (entries != null) {
                    for (entry in entries) {
                        val rawFile = entry["file"]?.toString() ?: entry["src"]?.toString() ?: continue
                        val resolved = resolveAgainstOrigin(origin, rawFile) ?: continue
                        if (rawFile.startsWith("http", true) || rawFile.startsWith("/")) {
                            sourceUrls += resolved
                        }
                    }
                } else {
                    for (m in JS_FILE_STREAM_REGEX.findAll(arrText)) {
                        val rawFile = m.groupValues[1]
                        if (rawFile.contains("get_slides", true)) continue
                        resolveAgainstOrigin(origin, rawFile)?.let { sourceUrls += it }
                    }
                }
            }

            for (match in TRACKS_ARRAY_REGEX.findAll(block)) {
                val arrText = match.groupValues[1].replace("\\/", "/")
                val entries = runCatching {
                    PelishaxProMarkup.jsonMapper.readValue(
                        arrText,
                        object : TypeReference<List<Map<String, Any?>>>() {},
                    )
                }.getOrNull()
                if (entries != null) {
                    for (entry in entries) {
                        val kind = entry["kind"]?.toString()?.lowercase(Locale.ROOT).orEmpty()
                        if (kind.isNotEmpty() && !kind.contains("caption") && !kind.contains("subtitle")) continue
                        val file = entry["file"]?.toString()?.let { resolveAgainstOrigin(origin, it) } ?: continue
                        if (file.contains("thumbnail", true) || file.contains("get_slides", true)) continue
                        val label = entry["label"]?.toString()?.trim()?.takeIf { it.isNotBlank() } ?: "Subtítulos"
                        subtitles += PelishaxParsedSubtitle(label, file)
                    }
                } else {
                    for (m in JS_FILE_SUB_REGEX.findAll(arrText)) {
                        val resolved = resolveAgainstOrigin(origin, m.groupValues[1]) ?: continue
                        if (!resolved.contains("thumbnail", true)) {
                            subtitles += PelishaxParsedSubtitle("Subtítulos", resolved)
                        }
                    }
                }
            }
        }

        val ordered = mutableListOf<PelishaxParsedStream>()
        val seenUrls = mutableSetOf<String>()
        fun addStream(key: String, u: String?) {
            if (u == null || PelishaxMediaUrl.isJunk(u)) return
            if (seenUrls.add(u)) ordered += PelishaxParsedStream(key, u)
        }
        addStream("hls2", linksMap["hls2"])
        addStream("hls", linksMap["hls"])
        for (src in sourceUrls) addStream("source", src)
        addStream("hls3", linksMap["hls3"])
        addStream("hls4", linksMap["hls4"])
        for ((k, v) in linksMap) addStream(k, v)

        if (ordered.isEmpty()) {
            for (block in blocks) {
                for (m in DIRECT_MEDIA_REGEX.findAll(block)) {
                    val raw = m.groupValues[1]
                    if (raw.contains("get_slides", true)) continue
                    addStream("regex", resolveAgainstOrigin(origin, raw))
                }
            }
        }

        return PelishaxParsedEmbed(
            origin = origin,
            streams = ordered,
            subtitles = subtitles.distinctBy { it.url },
        )
    }
}

internal object PelishaxVsembedCrypto {
    val DEFAULT_KEY_CHARS = listOf(
        "\uD83E\uDD2B", "\uD83E\uDD10", "\uD83D\uDD12", "\uD83D\uDD10",
        "\uD83D\uDD11", "\uD83D\uDDDD\uFE0F", "\uD83E\uDEF5", "\uD83D\uDC40",
    )
    val DEFAULT_SALT_CHARS = listOf(
        "\uD83D\uDD10", "\uD83D\uDDDD\uFE0F", "\uD83D\uDD11",
        "\uD83D\uDEAA", "\uD83D\uDEE1\uFE0F", "\u26A1",
    )

    private fun hexToBytes(hex: String): ByteArray {
        val clean = if (hex.length % 2 == 0) hex else "0$hex"
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    fun generateKeyHex(
        keyChars: List<String> = DEFAULT_KEY_CHARS,
        epochDay: Long = System.currentTimeMillis() / 86_400_000L,
    ): String {
        val sb = StringBuilder()
        for (ch in keyChars) if (ch.isNotEmpty()) sb.append(Character.codePointAt(ch, 0).toString(16))
        sb.append(epochDay.toString(16))
        return sb.toString().take(32).padEnd(32, '0')
    }

    fun generateIvHex(host: String, saltChars: List<String> = DEFAULT_SALT_CHARS): String {
        val sb = StringBuilder()
        for (ch in saltChars) if (ch.isNotEmpty()) sb.append(Character.codePointAt(ch, 0).toString(16))
        if (host.isNotEmpty()) sb.append(bytesToHex(host.toByteArray(StandardCharsets.UTF_8)))
        return sb.toString().take(32).padEnd(32, '0')
    }

    fun encryptHex(
        plain: String,
        host: String,
        keyChars: List<String> = DEFAULT_KEY_CHARS,
        saltChars: List<String> = DEFAULT_SALT_CHARS,
    ): String {
        val keyBytes = hexToBytes(generateKeyHex(keyChars))
        val ivBytes = hexToBytes(generateIvHex(host, saltChars))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        return bytesToHex(cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8)))
    }

    fun decryptHex(
        hexCiphertext: String,
        host: String,
        keyChars: List<String> = DEFAULT_KEY_CHARS,
        saltChars: List<String> = DEFAULT_SALT_CHARS,
    ): String? = runCatching {
        val keyBytes = hexToBytes(generateKeyHex(keyChars))
        val ivBytes = hexToBytes(generateIvHex(host, saltChars))
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        String(cipher.doFinal(hexToBytes(hexCiphertext)), StandardCharsets.UTF_8)
    }.getOrNull()
}

open class PelishaxStreamWishExtractor : ExtractorApi() {
    override val name = "StreamWish"
    override val mainUrl = "https://streamwish.to"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        extract(url, referer, name, subtitleCallback, callback)
    }

    companion object {
        // `streamwish.to` responde hoy un shell de 819 B («Loading…» + main.js). Estos espejos
        // devuelven el player empaquetado real (comprobado con la sonda de extracción).
        private val REDIRECT_HOSTS = listOf(
            "https://streamwish.fun",
            "https://medixiru.com",
            "https://playerwish.com",
            "https://hglink.to",
            "https://hlswish.com",
            "https://flaswish.com",
            "https://streamwish.site",
        )
        private val JS_ASSET_REGEX = Regex("""src=["']((?:https?://[^"']+|/?assets/[^"']+)\.js)["']""")

        private fun isVsembedUrl(url: String): Boolean =
            runCatching {
                val uri = URI(url)
                val host = uri.host.orEmpty().lowercase(Locale.ROOT)
                val path = uri.rawPath.orEmpty().lowercase(Locale.ROOT)
                "vsembed" in host && !path.startsWith("/embed/movie") && !path.startsWith("/embed/tv")
            }.getOrDefault(false)

        suspend fun extract(
            url: String,
            referer: String?,
            sourceName: String = "StreamWish",
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit,
        ): Boolean {
            val baseHeaders = mapOf(
                "User-Agent" to PelishaxHttpDefaults.UA,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "es-419,es;q=0.9,en;q=0.8",
            )
            val effReferer = referer?.takeIf { it.isNotBlank() } ?: "${PelishaxProMarkup.MAIN_URL}/"
            var res = runCatching {
                app.get(url, referer = effReferer, headers = baseHeaders, timeout = 10L)
            }.getOrNull() ?: return false

            val directParsed = PelishaxPackedParser.parse(res.text, res.url)
            if (directParsed.streams.isNotEmpty() && emitParsed(directParsed, sourceName, subtitleCallback, callback)) {
                return true
            }

            if (!isVsembedUrl(res.url) &&
                (res.text.contains("main.js", ignoreCase = true) ||
                    res.text.contains("Loading...", ignoreCase = true) ||
                    !res.text.contains("jwplayer", ignoreCase = true))
            ) {
                val fileCode = PelishaxHttpDefaults.fileCodeFromPath(url)
                if (fileCode.isNotEmpty()) {
                    for (mirror in REDIRECT_HOSTS) {
                        val hopped = runCatching {
                            app.get("$mirror/e/$fileCode", referer = res.url, headers = baseHeaders, timeout = 6L)
                        }.getOrNull() ?: continue
                        res = hopped
                        if (isVsembedUrl(res.url)) break
                        val mirrorParsed = PelishaxPackedParser.parse(res.text, res.url)
                        if (mirrorParsed.streams.isNotEmpty() &&
                            emitParsed(mirrorParsed, sourceName, subtitleCallback, callback)
                        ) {
                            return true
                        }
                    }
                }
            }

            if (isVsembedUrl(res.url)) {
                if (extractFromVsembed(res.url, res.text, sourceName, subtitleCallback, callback)) {
                    return true
                }
            }

            var fallbackOk = false
            runCatching {
                StreamWishExtractor().getUrl(url, effReferer, subtitleCallback) { link ->
                    // El extractor genérico de CloudStream también puede colar un script del player;
                    // solo se aceptan URLs que parezcan vídeo.
                    if (!PelishaxMediaUrl.isJunk(link.url) &&
                        (PelishaxMediaUrl.looksLikeMedia(link.url) || link.type != ExtractorLinkType.M3U8)
                    ) {
                        fallbackOk = true
                        callback(link)
                    }
                }
            }
            return fallbackOk
        }

        private suspend fun extractFromVsembed(
            pageUrl: String,
            pageHtml: String,
            sourceName: String,
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit,
        ): Boolean {
            val uri = runCatching { URI(pageUrl) }.getOrNull() ?: return false
            val origin = "${uri.scheme}://${uri.authority}"
            val host = uri.host ?: "vsembed.com"
            val shortCode = uri.rawPath.orEmpty().trimEnd('/').substringAfterLast('/')
            if (shortCode.isEmpty()) return false

            val apiHeaders = mapOf(
                "User-Agent" to PelishaxHttpDefaults.UA,
                "Accept" to "application/json, text/plain, */*",
                "Referer" to pageUrl,
            )

            var keyChars = PelishaxVsembedCrypto.DEFAULT_KEY_CHARS
            var saltChars = PelishaxVsembedCrypto.DEFAULT_SALT_CHARS
            var encParam = PelishaxVsembedCrypto.encryptHex(shortCode, host, keyChars, saltChars)
            var trackRes = runCatching {
                app.get("$origin/api/stream/tracking?c=$encParam&ld=1", referer = pageUrl, headers = apiHeaders, timeout = 8L)
            }.getOrNull()
            var decryptedJson = trackRes?.headers?.get("x-tracking")?.let {
                PelishaxVsembedCrypto.decryptHex(it, host, keyChars, saltChars)
            }

            if (decryptedJson == null) {
                val assetPath = JS_ASSET_REGEX.find(pageHtml)?.groupValues?.getOrNull(1)
                if (assetPath != null) {
                    val assetUrl = runCatching { uri.resolve(assetPath).toString() }.getOrDefault("$origin$assetPath")
                    val bundleText = runCatching {
                        app.get(assetUrl, referer = pageUrl, headers = apiHeaders, timeout = 8L).text
                    }.getOrNull()
                    if (bundleText != null) {
                        val parsedKeys = parseCharArray(bundleText, "keyChars")
                        val parsedSalts = parseCharArray(bundleText, "saltChars")
                        if (!parsedKeys.isNullOrEmpty() && !parsedSalts.isNullOrEmpty()) {
                            keyChars = parsedKeys
                            saltChars = parsedSalts
                            encParam = PelishaxVsembedCrypto.encryptHex(shortCode, host, keyChars, saltChars)
                            trackRes = runCatching {
                                app.get("$origin/api/stream/tracking?c=$encParam&ld=1", referer = pageUrl, headers = apiHeaders, timeout = 8L)
                            }.getOrNull()
                            decryptedJson = trackRes?.headers?.get("x-tracking")?.let {
                                PelishaxVsembedCrypto.decryptHex(it, host, keyChars, saltChars)
                            }
                        }
                    }
                }
            }

            val jsonText = decryptedJson ?: return false
            val root = runCatching { PelishaxProMarkup.jsonMapper.readTree(jsonText) }.getOrNull() ?: return false
            val streamNode = root.get("stream") ?: root
            val hlsUrl = streamNode.get("hls")?.asText()?.trim()?.takeIf { it.startsWith("http", ignoreCase = true) }
            val tiktokUrl = streamNode.get("tiktok")?.asText()?.trim()?.takeIf { it.startsWith("http", ignoreCase = true) }
            val streamHeaders = mapOf(
                "Origin" to origin,
                "Referer" to "$origin/",
                "User-Agent" to PelishaxHttpDefaults.UA,
            )

            var emitted = false
            val candidates = listOfNotNull(hlsUrl, tiktokUrl).distinct()
            for (candidate in candidates) {
                if (PelishaxHlsHelper.emitHlsSafely(sourceName, sourceName, candidate, "$origin/", streamHeaders, callback = callback)) {
                    emitted = true
                    break
                }
            }

            if (emitted) {
                runCatching {
                    val infoRes = app.get("$origin/api/stream?s=$shortCode&ld=1", referer = pageUrl, headers = apiHeaders, timeout = 6L)
                    if (infoRes.isSuccessful) {
                        val subsNode = PelishaxProMarkup.jsonMapper.readTree(infoRes.text).get("data")?.get("subtitles")
                        if (subsNode != null && subsNode.isArray) {
                            for (sub in subsNode) {
                                val subUrl = sub.get("file")?.asText() ?: sub.get("url")?.asText() ?: continue
                                val subLabel = sub.get("label")?.asText() ?: sub.get("language")?.asText() ?: "Subtítulos"
                                if (subUrl.startsWith("http", ignoreCase = true)) {
                                    subtitleCallback(newSubtitleFile(subLabel, subUrl))
                                }
                            }
                        }
                    }
                }
            }
            return emitted
        }

        private fun parseCharArray(bundleText: String, fieldName: String): List<String>? {
            val match = Regex("""(?:this\.|\blet\s+|\bconst\s+|\bvar\s+)?$fieldName\s*=\s*(\[[^\]]+\])""")
                .find(bundleText)?.groupValues?.getOrNull(1) ?: return null
            return runCatching {
                PelishaxProMarkup.jsonMapper.readValue(match, object : TypeReference<List<String>>() {})
            }.getOrNull()
        }

        private suspend fun emitParsed(
            parsed: PelishaxParsedEmbed,
            sourceName: String,
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit,
        ): Boolean {
            for (sub in parsed.subtitles) subtitleCallback(newSubtitleFile(sub.label, sub.url))
            val streamHeaders = mapOf(
                "Origin" to parsed.origin,
                "Referer" to "${parsed.origin}/",
                "User-Agent" to PelishaxHttpDefaults.UA,
            )
            for (stream in parsed.streams) {
                if (PelishaxHlsHelper.emitHlsSafely(sourceName, sourceName, stream.url, "${parsed.origin}/", streamHeaders, callback = callback)) {
                    return true
                }
            }
            return false
        }
    }
}

class PelishaxVsembedExtractor : PelishaxStreamWishExtractor() {
    override val mainUrl = "https://vsembed.com"
}

class PelishaxFlaswishExtractor : PelishaxStreamWishExtractor() {
    override val mainUrl = "https://flaswish.com"
}

class PelishaxHlswishExtractor : PelishaxStreamWishExtractor() {
    override val mainUrl = "https://hlswish.com"
}

class PelishaxStreamWishSiteExtractor : PelishaxStreamWishExtractor() {
    override val mainUrl = "https://streamwish.site"
}

class PelishaxPlayerWishExtractor : PelishaxStreamWishExtractor() {
    override val mainUrl = "https://playerwish.com"
}

class PelishaxHglinkExtractor : PelishaxStreamWishExtractor() {
    override val mainUrl = "https://hglink.to"
}

class PelishaxMedixiruExtractor : PelishaxStreamWishExtractor() {
    override val mainUrl = "https://medixiru.com"
}

open class PelishaxVidHideExtractor : ExtractorApi() {
    override val name = "Earnvids"
    override val mainUrl = "https://vidhidevip.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        extract(url, referer, name, subtitleCallback, callback)
    }

    companion object {
        private val MIRROR_ORIGINS = listOf(
            "https://vidhidepre.com",
            "https://callistanise.com",
            "https://vidhidevip.com",
            "https://peytonepre.com",
            "https://smoothpre.com",
            "https://ryderjet.com",
            "https://morencius.com",
            "https://minochinos.com",
        )
        private val UNRELIABLE_HOSTS = setOf("vidhidepro.com", "dhtpre.com")

        suspend fun extract(
            url: String,
            referer: String?,
            sourceName: String = "Earnvids",
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit,
        ): Boolean {
            val normalizedUrl = PelishaxPackedParser.normalizeVidHideEmbedUrl(url)
            val parsedUri = runCatching { URI(normalizedUrl) }.getOrNull()
            val pathWithQuery = buildString {
                append(parsedUri?.rawPath?.ifEmpty { "/" } ?: "/")
                val q = parsedUri?.rawQuery
                if (!q.isNullOrEmpty()) append("?$q")
            }
            val origOrigin = PelishaxProMarkup.hostBaseUrl(normalizedUrl, mainUrlFallback(normalizedUrl))
            val origHost = parsedUri?.host?.lowercase(Locale.ROOT).orEmpty()
            val candidateUrls = buildList {
                if (origHost !in UNRELIABLE_HOSTS) add(normalizedUrl)
                for (mirror in MIRROR_ORIGINS) {
                    if (!mirror.equals(origOrigin, ignoreCase = true)) add("$mirror$pathWithQuery")
                }
                if (origHost in UNRELIABLE_HOSTS) add(normalizedUrl)
            }

            val reqHeaders = mapOf(
                "User-Agent" to PelishaxHttpDefaults.UA,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "es-419,es;q=0.9,en;q=0.8",
            )
            val effReferer = referer?.takeIf { it.isNotBlank() } ?: "${PelishaxProMarkup.MAIN_URL}/"

            var emittedSubs = false
            for (candidate in candidateUrls) {
                val res = try {
                    app.get(candidate, referer = effReferer, headers = reqHeaders, timeout = 7L)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } ?: continue
                // 404/410 en un espejo solo descarta ese espejo: el host del sitio suele estar muerto
                // (vidhidevip.com devuelve 404) y el player real vive en vidhidepre/callistanise.
                if (!res.isSuccessful) continue

                val parsed = PelishaxPackedParser.parse(res.text, res.url)
                if (parsed.streams.isEmpty()) {
                    if (res.text.contains("File was deleted", ignoreCase = true) ||
                        res.text.contains("File not found", ignoreCase = true) ||
                        res.text.contains("no longer available", ignoreCase = true)
                    ) {
                        break
                    }
                    continue
                }

                if (!emittedSubs) {
                    for (sub in parsed.subtitles) subtitleCallback(newSubtitleFile(sub.label, sub.url))
                    emittedSubs = true
                }
                val streamHeaders = mapOf(
                    "Origin" to parsed.origin,
                    "Referer" to "${parsed.origin}/",
                    "User-Agent" to PelishaxHttpDefaults.UA,
                )
                for (stream in parsed.streams) {
                    if (PelishaxHlsHelper.emitHlsSafely(
                            sourceName = sourceName,
                            displayName = sourceName,
                            masterUrl = stream.url,
                            referer = "${parsed.origin}/",
                            headers = streamHeaders,
                            callback = callback,
                        )
                    ) {
                        return true
                    }
                }
            }
            return false
        }

        private fun mainUrlFallback(url: String): String =
            if ("callistanise" in url) "https://callistanise.com" else "https://vidhidevip.com"
    }
}

class PelishaxCallistaniseExtractor : PelishaxVidHideExtractor() {
    override val mainUrl = "https://callistanise.com"
}

class PelishaxVidHideProExtractor : PelishaxVidHideExtractor() {
    override val mainUrl = "https://vidhidepro.com"
}

class PelishaxVidHidePreExtractor : PelishaxVidHideExtractor() {
    override val mainUrl = "https://vidhidepre.com"
}

class PelishaxPeytonepreExtractor : PelishaxVidHideExtractor() {
    override val mainUrl = "https://peytonepre.com"
}

class PelishaxSmoothpreExtractor : PelishaxVidHideExtractor() {
    override val mainUrl = "https://smoothpre.com"
}

class PelishaxRyderjetExtractor : PelishaxVidHideExtractor() {
    override val mainUrl = "https://ryderjet.com"
}

internal object PelishaxBysePow {
    fun hashNonce(input: ByteArray): IntArray {
        val e = intArrayOf(0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt())

        fun mix() {
            e[0] = e[0] + e[1]; e[3] = (e[3] xor e[0]).rotateLeft(16)
            e[2] = e[2] + e[3]; e[1] = (e[1] xor e[2]).rotateLeft(12)
            e[0] = e[0] + e[1]; e[3] = (e[3] xor e[0]).rotateLeft(8)
            e[2] = e[2] + e[3]; e[1] = (e[1] xor e[2]).rotateLeft(7)
        }

        for (b in input) {
            e[0] = (e[0] + (b.toInt() and 0xFF)).rotateLeft(7)
            mix()
        }
        repeat(8) { mix() }

        val r = IntArray(512)
        for (i in 0 until 512) {
            mix()
            r[i] = e[0] xor e[2]
        }

        val mult1 = 0x9e3779b1.toInt()
        val mult2 = 0x85ebca77.toInt()
        repeat(2) {
            for (s in 0 until 512) {
                val a = r[s] and 511
                var c = (r[s] + r[a]).rotateLeft(13)
                c = c xor (r[(s + 1) and 511] * mult1)
                r[s] = c
                e[0] = e[0] xor c
                mix()
            }
        }

        val out = IntArray(8)
        for (i in 0 until 8) {
            mix()
            var s = e[0]
            val base = i * 64
            for (c in 0 until 64) {
                val d = r[base + c]
                s = (s + d).rotateLeft(5)
                s = s xor (d * mult2)
            }
            out[i] = s xor e[2]
        }
        return out
    }

    fun countLeadingZeroBits(words: IntArray): Int {
        var bits = 0
        for (w in words) {
            if (w == 0) bits += 32 else return bits + Integer.numberOfLeadingZeros(w)
        }
        return bits
    }

    fun solveBlocking(nonce: String, difficulty: Int, maxAttempts: Int = 500_000): String? {
        val target = difficulty.coerceIn(1, 28)
        val prefix = "$nonce:".toByteArray(StandardCharsets.UTF_8)
        val digits = ByteArray(10)
        for (attempt in 0 until maxAttempts) {
            var n = attempt
            var len = 0
            if (n == 0) {
                digits[0] = '0'.code.toByte()
                len = 1
            } else {
                while (n > 0) {
                    digits[len++] = ('0'.code + (n % 10)).toByte()
                    n /= 10
                }
            }
            val buf = ByteArray(prefix.size + len)
            System.arraycopy(prefix, 0, buf, 0, prefix.size)
            for (i in 0 until len) buf[prefix.size + i] = digits[len - 1 - i]
            if (countLeadingZeroBits(hashNonce(buf)) >= target) return attempt.toString()
        }
        return null
    }

    suspend fun solve(nonce: String, difficulty: Int, maxAttempts: Int = 500_000): String? =
        withContext(Dispatchers.Default) { solveBlocking(nonce, difficulty, maxAttempts) }
}

internal data class PelishaxByseSource(val url: String, val height: Int, val bitrateKbps: Int, val label: String?)
internal data class PelishaxByseTrack(val label: String, val url: String)
internal data class PelishaxBysePlaybackData(val sources: List<PelishaxByseSource>, val tracks: List<PelishaxByseTrack>)

internal object PelishaxByseCrypto {
    private const val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val B64_DECODE_TABLE = IntArray(256) { -1 }.apply {
        for (i in B64_ALPHABET.indices) this[B64_ALPHABET[i].code] = i
        this['-'.code] = 62
        this['_'.code] = 63
    }

    fun decodeBase64Flexible(input: String): ByteArray {
        val cleaned = input.trim().replace("\r", "").replace("\n", "").trimEnd('=')
        if (cleaned.isEmpty()) return ByteArray(0)
        val out = ByteArray((cleaned.length * 3) / 4)
        var outIdx = 0
        var acc = 0
        var bits = 0
        for (ch in cleaned) {
            val code = ch.code
            val val6 = if (code in B64_DECODE_TABLE.indices) B64_DECODE_TABLE[code] else -1
            if (val6 < 0) continue
            acc = (acc shl 6) or val6
            bits += 6
            if (bits >= 8) {
                bits -= 8
                if (outIdx < out.size) out[outIdx++] = ((acc ushr bits) and 0xFF).toByte()
            }
        }
        return if (outIdx == out.size) out else out.copyOf(outIdx)
    }

    fun base64UrlNoPad(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun ecKeyPairP256(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

    private fun toFixedUnsigned32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(32)
        if (raw.size >= 32) {
            System.arraycopy(raw, raw.size - 32, out, 0, 32)
        } else {
            System.arraycopy(raw, 0, out, 32 - raw.size, raw.size)
        }
        return out
    }

    fun toJwkPublicKey(pub: ECPublicKey): Map<String, String> = mapOf(
        "kty" to "EC",
        "crv" to "P-256",
        "x" to base64UrlNoPad(toFixedUnsigned32(pub.w.affineX)),
        "y" to base64UrlNoPad(toFixedUnsigned32(pub.w.affineY)),
    )

    fun derSignatureToP1363(der: ByteArray, componentSize: Int = 32): ByteArray {
        require(der.size >= 8 && der[0].toInt() == 0x30) { "Invalid DER ECDSA signature" }
        var pos = 1
        val seqLenByte = der[pos++].toInt() and 0xFF
        if ((seqLenByte and 0x80) != 0) pos += (seqLenByte and 0x7F)
        require(pos < der.size && der[pos++].toInt() == 0x02) { "Missing DER R integer" }
        val rLen = der[pos++].toInt() and 0xFF
        val rBytes = der.copyOfRange(pos, pos + rLen)
        pos += rLen
        require(pos < der.size && der[pos++].toInt() == 0x02) { "Missing DER S integer" }
        val sLen = der[pos++].toInt() and 0xFF
        val sBytes = der.copyOfRange(pos, pos + sLen)

        val out = ByteArray(componentSize * 2)
        fun copyUnsigned(src: ByteArray, dstOffset: Int) {
            var start = 0
            while (start < src.size - 1 && src[start].toInt() == 0) start++
            val len = src.size - start
            val copyLen = minOf(len, componentSize)
            System.arraycopy(src, start + (len - copyLen), out, dstOffset + (componentSize - copyLen), copyLen)
        }
        copyUnsigned(rBytes, 0)
        copyUnsigned(sBytes, componentSize)
        return out
    }

    fun signChallengeNonce(nonce: String, keyPair: KeyPair): String {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(keyPair.private)
        sig.update(nonce.toByteArray(StandardCharsets.UTF_8))
        return base64UrlNoPad(derSignatureToP1363(sig.sign()))
    }

    fun resolveAesKeyBytes(keyParts: List<String>, version: String?): ByteArray? {
        if (keyParts.size < 2) return null
        val verNum = version?.trim()?.toIntOrNull()
        if (verNum != null && verNum in 1..20) {
            val idx1 = verNum - 1
            val idx2 = 30 - verNum
            if (idx1 in keyParts.indices && idx2 in keyParts.indices) {
                return decodeBase64Flexible(keyParts[idx1]) + decodeBase64Flexible(keyParts[idx2])
            }
        }
        return decodeBase64Flexible(keyParts[0]) + decodeBase64Flexible(keyParts[1])
    }

    fun decryptPlaybackDetails(
        ivB64Url: String,
        payloadB64Url: String,
        keyParts: List<String>,
        version: String? = null,
    ): PelishaxBysePlaybackData? {
        val keyBytes = resolveAesKeyBytes(keyParts, version) ?: return null
        val ivBytes = decodeBase64Flexible(ivB64Url)
        val cipherBytes = decodeBase64Flexible(payloadB64Url)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, ivBytes))
        var plain = String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
        if (plain.startsWith("\uFEFF")) plain = plain.substring(1)

        val root = runCatching { PelishaxProMarkup.jsonMapper.readTree(plain) }.getOrNull() ?: return null
        val sourcesNode = root.get("sources") ?: return null
        if (!sourcesNode.isArray) return null

        val parsedSources = mutableListOf<PelishaxByseSource>()
        for (node in sourcesNode) {
            val u = node.get("url")?.asText()?.trim().orEmpty()
            if (!u.startsWith("http", ignoreCase = true)) continue
            parsedSources += PelishaxByseSource(
                url = u,
                height = node.get("height")?.asInt(0) ?: 0,
                bitrateKbps = node.get("bitrate_kbps")?.asInt(0) ?: node.get("bitrate")?.asInt(0) ?: 0,
                label = node.get("label")?.asText()?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
        if (parsedSources.isEmpty()) return null
        val ordered = parsedSources.sortedWith(
            compareByDescending<PelishaxByseSource> { it.height }.thenByDescending { it.bitrateKbps },
        )

        val tracks = mutableListOf<PelishaxByseTrack>()
        val tracksNode = root.get("tracks") ?: root.get("subtitles")
        if (tracksNode != null && tracksNode.isArray) {
            for (sub in tracksNode) {
                val subUrl = (sub.get("url")?.asText() ?: sub.get("file")?.asText())?.trim().orEmpty()
                if (!subUrl.startsWith("http", ignoreCase = true)) continue
                val subLabel = (sub.get("label")?.asText() ?: sub.get("language")?.asText() ?: sub.get("title")?.asText())
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: "Subtítulos"
                tracks += PelishaxByseTrack(label = subLabel, url = subUrl)
            }
        }
        return PelishaxBysePlaybackData(sources = ordered, tracks = tracks)
    }
}

open class PelishaxByseExtractor : ExtractorApi() {
    override val name = "Byse"
    override val mainUrl = "https://byse.sx"
    override val requiresReferer = true

    companion object {
        private const val ATTEST_TTL_MS = 10L * 60L * 1000L

        private data class AttestedOriginState(
            val keyPair: KeyPair,
            val fingerprint: Map<String, Any?>,
            val cookies: MutableMap<String, String>,
            val attestedAtMs: Long,
        )

        private val originStates = ConcurrentHashMap<String, AttestedOriginState>()
        private val originMutexes = ConcurrentHashMap<String, Mutex>()

        private fun jsonBody(payload: Any) =
            PelishaxProMarkup.jsonMapper.writeValueAsString(payload).toRequestBody(PelishaxHttpDefaults.JSON_MEDIA)

        private suspend fun getOrCreateAttestedState(
            origin: String,
            referer: String,
            forceRefresh: Boolean = false,
        ): AttestedOriginState? {
            val existing = originStates[origin]
            if (!forceRefresh && existing != null && (System.currentTimeMillis() - existing.attestedAtMs) < ATTEST_TTL_MS) {
                return existing
            }
            val mutex = originMutexes.getOrPut(origin) { Mutex() }
            return mutex.withLock {
                val rechecked = originStates[origin]
                if (!forceRefresh && rechecked != null && (System.currentTimeMillis() - rechecked.attestedAtMs) < ATTEST_TTL_MS) {
                    return@withLock rechecked
                }
                val cookies = if (forceRefresh) linkedMapOf() else rechecked?.cookies?.toMutableMap() ?: linkedMapOf()
                val keyPair = if (forceRefresh) PelishaxByseCrypto.ecKeyPairP256() else rechecked?.keyPair ?: PelishaxByseCrypto.ecKeyPairP256()
                val baseHeaders = mapOf(
                    "User-Agent" to PelishaxHttpDefaults.MOBILE_UA,
                    "Accept" to "application/json, */*",
                    "Origin" to origin,
                    "Referer" to referer,
                )

                val chalRes = runCatching {
                    app.post(
                        "$origin/api/videos/access/challenge",
                        headers = baseHeaders,
                        cookies = cookies,
                        requestBody = jsonBody(emptyMap<String, Any>()),
                        timeout = 10L,
                    )
                }.getOrNull() ?: return@withLock null
                cookies.putAll(chalRes.cookies)
                if (!chalRes.isSuccessful) return@withLock null

                val chalNode = runCatching { PelishaxProMarkup.jsonMapper.readTree(chalRes.text) }.getOrNull() ?: return@withLock null
                val challengeId = chalNode.get("challenge_id")?.asText()?.trim().orEmpty()
                val nonce = chalNode.get("nonce")?.asText()?.trim().orEmpty()
                if (challengeId.isEmpty() || nonce.isEmpty()) return@withLock null

                val signature = PelishaxByseCrypto.signChallengeNonce(nonce, keyPair)
                val pubJwk = PelishaxByseCrypto.toJwkPublicKey(keyPair.public as ECPublicKey)
                val attestPayload = linkedMapOf<String, Any?>(
                    "viewer_id" to if (forceRefresh) null else rechecked?.fingerprint?.get("viewer_id"),
                    "device_id" to if (forceRefresh) null else rechecked?.fingerprint?.get("device_id"),
                    "challenge_id" to challengeId,
                    "nonce" to nonce,
                    "signature" to signature,
                    "public_key" to pubJwk,
                    "client" to mapOf(
                        "user_agent" to PelishaxHttpDefaults.MOBILE_UA,
                        "platform" to "Linux armv8l",
                        "languages" to listOf("es-419", "es"),
                        "timezone" to "America/Mexico_City",
                    ),
                    "storage" to emptyMap<String, Any>(),
                    "attributes" to mapOf("entropy" to "low"),
                )
                val attestRes = runCatching {
                    app.post(
                        "$origin/api/videos/access/attest",
                        headers = baseHeaders,
                        cookies = cookies,
                        requestBody = jsonBody(attestPayload),
                        timeout = 10L,
                    )
                }.getOrNull() ?: return@withLock null
                cookies.putAll(attestRes.cookies)
                if (!attestRes.isSuccessful) return@withLock null

                val attNode = runCatching { PelishaxProMarkup.jsonMapper.readTree(attestRes.text) }.getOrNull() ?: return@withLock null
                val viewerId = attNode.get("viewer_id")?.asText()?.trim().orEmpty()
                val deviceId = attNode.get("device_id")?.asText()?.trim().orEmpty()
                val token = attNode.get("token")?.asText()?.trim().orEmpty()
                if (viewerId.isEmpty() || token.isEmpty()) return@withLock null

                val fp = linkedMapOf<String, Any?>(
                    "viewer_id" to viewerId,
                    "device_id" to deviceId.ifEmpty { viewerId },
                    "token" to token,
                    "confidence" to (attNode.get("confidence")?.asDouble(0.8) ?: 0.8),
                )
                val state = AttestedOriginState(
                    keyPair = keyPair,
                    fingerprint = fp,
                    cookies = Collections.synchronizedMap(cookies),
                    attestedAtMs = System.currentTimeMillis(),
                )
                originStates[origin] = state
                state
            }
        }

        private fun parsePlaybackNode(rawJson: String): PelishaxBysePlaybackData? {
            val root = runCatching { PelishaxProMarkup.jsonMapper.readTree(rawJson) }.getOrNull() ?: return null
            val playback = root.get("playback") ?: return null
            val iv = playback.get("iv")?.asText().orEmpty()
            val payload = playback.get("payload")?.asText().orEmpty()
            val version = playback.get("version")?.asText()
            val keyParts = playback.get("key_parts")?.mapNotNull { it.asText() }.orEmpty()
            if (iv.isBlank() || payload.isBlank() || keyParts.size < 2) return null
            return runCatching { PelishaxByseCrypto.decryptPlaybackDetails(iv, payload, keyParts, version) }.getOrNull()
        }

        suspend fun extractByse(
            url: String,
            referer: String?,
            sourceName: String,
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit,
        ): Boolean {
            val cleanUrl = url.trim().substringBefore('#')
            val base = PelishaxProMarkup.hostBaseUrl(cleanUrl, "https://byse.sx")
            val code = PelishaxHttpDefaults.fileCodeFromPath(cleanUrl)
            if (code.isBlank()) return false

            val baseHeaders = mapOf("User-Agent" to PelishaxHttpDefaults.MOBILE_UA, "Accept" to "*/*")
            val detailsRes = runCatching {
                app.get("$base/api/videos/$code/embed/details", referer = cleanUrl, headers = baseHeaders, timeout = 8L)
            }.getOrNull()?.takeIf { it.isSuccessful } ?: runCatching {
                app.get("$base/api/videos/$code/details", referer = cleanUrl, headers = baseHeaders, timeout = 8L)
            }.getOrNull()?.takeIf { it.isSuccessful }

            val embedFrameUrl = detailsRes?.text?.let { raw ->
                runCatching { PelishaxProMarkup.jsonMapper.readTree(raw).get("embed_frame_url")?.asText()?.trim() }.getOrNull()
            }?.takeIf { it.startsWith("http", ignoreCase = true) }

            val targetPairs = buildList {
                if (!embedFrameUrl.isNullOrBlank()) {
                    val fOrigin = PelishaxProMarkup.hostBaseUrl(embedFrameUrl, base)
                    val fCode = PelishaxHttpDefaults.fileCodeFromPath(embedFrameUrl).ifBlank { code }
                    add(Triple(fOrigin, fCode, embedFrameUrl))
                }
                if (embedFrameUrl == null || !embedFrameUrl.startsWith(base, ignoreCase = true)) {
                    add(Triple(base, code, cleanUrl))
                }
            }

            for ((targetOrigin, targetCode, targetRef) in targetPairs) {
                val effRef = targetRef.ifBlank { "$targetOrigin/" }
                val quickGet = runCatching {
                    app.get(
                        "$targetOrigin/api/videos/$targetCode/embed/playback",
                        headers = mapOf(
                            "User-Agent" to PelishaxHttpDefaults.MOBILE_UA,
                            "Accept" to "*/*",
                            "Referer" to effRef,
                            "X-Embed-Parent" to cleanUrl,
                        ),
                        timeout = 8L,
                    )
                }.getOrNull()
                var decrypted = quickGet?.takeIf { it.isSuccessful }?.let { parsePlaybackNode(it.text) }

                if (decrypted == null) {
                    val wasCached = originStates[targetOrigin]?.let {
                        (System.currentTimeMillis() - it.attestedAtMs) < ATTEST_TTL_MS
                    } == true
                    val state = getOrCreateAttestedState(targetOrigin, effRef)

                    suspend fun requestPlayback(activeState: AttestedOriginState, isEmbedMode: Boolean): PelishaxBysePlaybackData? {
                        val prefix = if (isEmbedMode) "embed/" else ""
                        val embedParent = referer?.takeIf { it.isNotBlank() } ?: "${PelishaxProMarkup.MAIN_URL}/"
                        val embedParentHost = runCatching { URI(embedParent).host.orEmpty() }.getOrDefault("pelishaxpro.com")
                        val pbHeaders = linkedMapOf(
                            "User-Agent" to PelishaxHttpDefaults.MOBILE_UA,
                            "Accept" to "application/json, */*",
                            "Origin" to targetOrigin,
                            "Referer" to effRef,
                        ).apply {
                            if (isEmbedMode) {
                                put("X-Embed-Origin", embedParentHost)
                                put("X-Embed-Referer", embedParent)
                                put("X-Embed-Parent", embedParent)
                            }
                        }

                        val bodyMap = mapOf("fingerprint" to activeState.fingerprint)
                        var pbRes = app.post(
                            "$targetOrigin/api/videos/$targetCode/${prefix}playback",
                            headers = pbHeaders,
                            cookies = activeState.cookies,
                            requestBody = jsonBody(bodyMap),
                            timeout = 10L,
                        )
                        activeState.cookies.putAll(pbRes.cookies)

                        if (pbRes.code == 428 || pbRes.text.contains("captcha_required", ignoreCase = true)) {
                            val capRes = app.post(
                                "$targetOrigin/api/videos/$targetCode/${prefix}captcha",
                                headers = pbHeaders,
                                cookies = activeState.cookies,
                                requestBody = jsonBody(bodyMap),
                                timeout = 10L,
                            )
                            activeState.cookies.putAll(capRes.cookies)
                            if (!capRes.isSuccessful) return null

                            val capNode = runCatching { PelishaxProMarkup.jsonMapper.readTree(capRes.text) }.getOrNull() ?: return null
                            val powNonce = capNode.get("pow_nonce")?.asText().orEmpty()
                            val powDiff = capNode.get("pow_difficulty")?.asInt(12) ?: 12
                            val powToken = capNode.get("pow_token")?.asText().orEmpty()
                            if (powNonce.isEmpty() || powToken.isEmpty()) return null

                            val solution = PelishaxBysePow.solve(powNonce, powDiff) ?: return null
                            val verifyPayload = mapOf(
                                "pow_token" to powToken,
                                "solution" to solution,
                                "fingerprint" to activeState.fingerprint,
                            )
                            val verRes = app.post(
                                "$targetOrigin/api/videos/$targetCode/${prefix}captcha/verify",
                                headers = pbHeaders,
                                cookies = activeState.cookies,
                                requestBody = jsonBody(verifyPayload),
                                timeout = 10L,
                            )
                            activeState.cookies.putAll(verRes.cookies)
                            if (!verRes.isSuccessful) return null

                            val captchaToken = runCatching {
                                PelishaxProMarkup.jsonMapper.readTree(verRes.text).get("token")?.asText()?.trim()
                            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null

                            pbRes = app.post(
                                "$targetOrigin/api/videos/$targetCode/${prefix}playback",
                                headers = pbHeaders + ("X-Captcha-Token" to captchaToken),
                                cookies = activeState.cookies,
                                requestBody = jsonBody(bodyMap),
                                timeout = 10L,
                            )
                            activeState.cookies.putAll(pbRes.cookies)
                        }

                        if (!pbRes.isSuccessful) return null
                        return parsePlaybackNode(pbRes.text)
                    }

                    if (state != null) {
                        decrypted = runCatching { requestPlayback(state, isEmbedMode = false) }.getOrNull()
                            ?: runCatching { requestPlayback(state, isEmbedMode = true) }.getOrNull()
                        if (decrypted == null && wasCached) {
                            originStates.remove(targetOrigin, state)
                            val refreshed = getOrCreateAttestedState(targetOrigin, effRef, forceRefresh = true)
                            if (refreshed != null) {
                                decrypted = runCatching { requestPlayback(refreshed, isEmbedMode = false) }.getOrNull()
                                    ?: runCatching { requestPlayback(refreshed, isEmbedMode = true) }.getOrNull()
                            }
                        }
                    }
                }

                if (decrypted != null && decrypted.sources.isNotEmpty()) {
                    for (sub in decrypted.tracks) subtitleCallback(newSubtitleFile(sub.label, sub.url))
                    val streamHeaders = mapOf(
                        "Origin" to targetOrigin,
                        "Referer" to "$targetOrigin/",
                        "User-Agent" to PelishaxHttpDefaults.MOBILE_UA,
                    )
                    val best = decrypted.sources.first()
                    val isM3u8 = best.url.contains(".m3u8", ignoreCase = true) ||
                        best.url.contains("/hls/", ignoreCase = true) ||
                        best.url.contains("master", ignoreCase = true)
                    val displayName = best.label?.let { "$sourceName ($it)" } ?: sourceName
                    if (isM3u8) {
                        PelishaxHlsHelper.emitHlsSafely(
                            sourceName = sourceName,
                            displayName = displayName,
                            masterUrl = best.url,
                            referer = "$targetOrigin/",
                            headers = streamHeaders,
                            fallbackQuality = if (best.height > 0) best.height else Qualities.Unknown.value,
                            callback = callback,
                        )
                    } else {
                        callback(
                            newExtractorLink(sourceName, displayName, best.url, INFER_TYPE) {
                                this.referer = "$targetOrigin/"
                                this.headers = streamHeaders
                                this.quality = if (best.height > 0) best.height else getQualityFromName(best.label)
                            },
                        )
                    }
                    return true
                }
            }
            return false
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        if (extractByse(url, referer, name, subtitleCallback, callback)) return
        runCatching { ByseSX().getUrl(url, referer, subtitleCallback, callback) }
    }
}

class PelishaxByseSxExtractor : PelishaxByseExtractor() {
    override val mainUrl = "https://byse.sx"
}

open class PelishaxFilemoonExtractor : PelishaxByseExtractor() {
    override val name = "Filemoon"
    override val mainUrl = "https://filemoon.sx"

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        if (extractByse(url, referer, name, subtitleCallback, callback)) return

        var fallbackOk = false
        runCatching {
            ByseSX().getUrl(url, referer, subtitleCallback) { link ->
                fallbackOk = true
                callback(link)
            }
        }
        if (fallbackOk) return

        val cleanUrl = url.trim().substringBefore('#')
        val base = PelishaxProMarkup.hostBaseUrl(cleanUrl, mainUrl)
        val html = runCatching {
            app.get(cleanUrl, referer = referer ?: "$base/", headers = mapOf("User-Agent" to PelishaxHttpDefaults.UA), timeout = 12L).text
        }.getOrNull()
        if (!html.isNullOrBlank()) {
            val iframeSrc = Jsoup.parse(html, cleanUrl).selectFirst("iframe[src]")?.attr("src")?.trim()
            val pageUrl = if (!iframeSrc.isNullOrBlank()) {
                PelishaxProMarkup.resolveUrl(base, iframeSrc) ?: cleanUrl
            } else {
                cleanUrl
            }
            val pageHtml = if (pageUrl != cleanUrl) {
                runCatching {
                    app.get(pageUrl, referer = cleanUrl, headers = mapOf("User-Agent" to PelishaxHttpDefaults.UA), timeout = 12L).text
                }.getOrDefault(html)
            } else {
                html
            }
            val parsed = PelishaxPackedParser.parse(pageHtml, pageUrl)
            if (parsed.streams.isNotEmpty()) {
                for (sub in parsed.subtitles) subtitleCallback(newSubtitleFile(sub.label, sub.url))
                val streamHeaders = mapOf("Referer" to "${parsed.origin}/", "Origin" to parsed.origin)
                for (s in parsed.streams) {
                    if (PelishaxHlsHelper.emitHlsSafely(name, name, s.url, "${parsed.origin}/", streamHeaders, callback = callback)) {
                        return
                    }
                }
            }
        }

        runCatching { FilemoonV2().getUrl(url, referer, subtitleCallback, callback) }
    }
}

class PelishaxFilemoonToExtractor : PelishaxFilemoonExtractor() {
    override val mainUrl = "https://filemoon.to"
}

open class PelishaxVidmolyExtractor : ExtractorApi() {
    override val name = "Vidmoly"
    override val mainUrl = "https://vidmoly.biz"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val base = PelishaxProMarkup.hostBaseUrl(url, mainUrl)
        val headers = mapOf(
            "User-Agent" to PelishaxHttpDefaults.UA,
            "Referer" to (referer ?: "$base/"),
            "Sec-Fetch-Dest" to "iframe",
        )
        val resp = runCatching { app.get(url, headers = headers, timeout = 15L) }.getOrNull()
        if (resp != null && resp.isSuccessful) {
            val parsed = PelishaxPackedParser.parse(resp.text, resp.url)
            if (parsed.streams.isNotEmpty()) {
                for (sub in parsed.subtitles) subtitleCallback(newSubtitleFile(sub.label, sub.url))
                val streamHeaders = mapOf(
                    "User-Agent" to PelishaxHttpDefaults.UA,
                    "Referer" to "${parsed.origin}/",
                    "Origin" to parsed.origin,
                )
                var emitted = false
                for (s in parsed.streams) {
                    if (s.url.contains(".m3u8", ignoreCase = true) || !s.url.contains(".mp4", ignoreCase = true)) {
                        if (PelishaxHlsHelper.emitHlsSafely(name, name, s.url, "${parsed.origin}/", streamHeaders, callback = callback)) {
                            emitted = true
                            break
                        }
                    } else {
                        callback(
                            newExtractorLink(name, name, s.url, ExtractorLinkType.VIDEO) {
                                this.referer = "${parsed.origin}/"
                                this.headers = streamHeaders
                            },
                        )
                        emitted = true
                    }
                }
                if (emitted) return
            }
        }
        runCatching { Vidmoly().getUrl(url, referer, subtitleCallback, callback) }
    }
}

class PelishaxVidmolyToExtractor : PelishaxVidmolyExtractor() {
    override val mainUrl = "https://vidmoly.to"
}

class PelishaxVidmolyMeExtractor : PelishaxVidmolyExtractor() {
    override val mainUrl = "https://vidmoly.me"
}

class PelishaxVidmolyNetExtractor : PelishaxVidmolyExtractor() {
    override val mainUrl = "https://vidmoly.net"
}

open class PelishaxVidaraExtractor : ExtractorApi() {
    override val name = "Vidara"
    override val mainUrl = "https://vidara.to"
    override val requiresReferer = false

    companion object {
        private val MIRROR_ORIGINS = listOf("https://vidara.to", "https://oisauh.com", "https://sufgbva.com")
        private val INLINE_MIRROR_ORIGIN_REGEX = Regex("""MIRROR_ORIGIN\s*=\s*['"](https?://[^'"]+)['"]""")

        suspend fun extract(
            url: String,
            referer: String?,
            sourceName: String = "Vidara",
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit,
        ): Boolean {
            val fileCode = PelishaxHttpDefaults.fileCodeFromPath(url)
            if (fileCode.isBlank()) return false

            val urlOrigin = PelishaxProMarkup.hostBaseUrl(url, "https://vidara.to")
            val candidateOrigins = linkedSetOf<String>()
            candidateOrigins += urlOrigin

            // Probe embed HTML briefly if mirror origin is declared inline
            runCatching {
                val html = app.get(
                    url,
                    referer = referer ?: "${PelishaxProMarkup.MAIN_URL}/",
                    headers = mapOf("User-Agent" to PelishaxHttpDefaults.UA),
                    timeout = 6L,
                ).text
                INLINE_MIRROR_ORIGIN_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { candidateOrigins += it }
            }
            candidateOrigins += MIRROR_ORIGINS

            val payload = PelishaxProMarkup.jsonMapper.writeValueAsString(
                mapOf("filecode" to fileCode, "device" to "desktop"),
            )
            val baseHeaders = mapOf(
                "User-Agent" to PelishaxHttpDefaults.UA,
                "Accept" to "application/json, text/plain, */*",
            )

            for (origin in candidateOrigins) {
                val res = try {
                    app.post(
                        "$origin/api/stream",
                        referer = url,
                        headers = baseHeaders + ("Origin" to origin),
                        requestBody = payload.toRequestBody(PelishaxHttpDefaults.JSON_MEDIA),
                        timeout = 8L,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } ?: continue
                if (!res.isSuccessful) continue

                val root = runCatching { PelishaxProMarkup.jsonMapper.readTree(res.text) }.getOrNull() ?: continue
                val streamUrl = root.get("streaming_url")?.asText()?.trim()
                    ?.takeIf { it.startsWith("http", ignoreCase = true) } ?: continue

                val subs = root.get("subtitles")
                if (subs != null && subs.isArray) {
                    for (sub in subs) {
                        val subUrl = (sub.get("file_path") ?: sub.get("url") ?: sub.get("file"))
                            ?.asText()?.trim().orEmpty()
                        if (!subUrl.startsWith("http", ignoreCase = true)) continue
                        val subLang = (sub.get("language") ?: sub.get("label"))
                            ?.asText()?.trim()?.takeIf { it.isNotEmpty() } ?: "Subtítulos"
                        subtitleCallback(newSubtitleFile(subLang, subUrl))
                    }
                }

                val streamHeaders = mapOf(
                    "Origin" to origin,
                    "Referer" to "$origin/",
                    "User-Agent" to PelishaxHttpDefaults.UA,
                )
                return PelishaxHlsHelper.emitHlsSafely(
                    sourceName = sourceName,
                    displayName = sourceName,
                    masterUrl = streamUrl,
                    referer = "$origin/",
                    headers = streamHeaders,
                    callback = callback,
                )
            }

            var fallbackOk = false
            runCatching {
                Vidara().getUrl(url, referer, subtitleCallback) { link ->
                    fallbackOk = true
                    callback(link)
                }
            }
            return fallbackOk
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        extract(url, referer, name, subtitleCallback, callback)
    }
}

class PelishaxVidaraSoExtractor : PelishaxVidaraExtractor() {
    override val mainUrl = "https://vidara.so"
}

class PelishaxVidaraCcExtractor : PelishaxVidaraExtractor() {
    override val mainUrl = "https://vidaraa.cc"
}

class PelishaxSufgbvaExtractor : PelishaxVidaraExtractor() {
    override val mainUrl = "https://sufgbva.com"
}

open class PelishaxOkRuExtractor : ExtractorApi() {
    override val name = "OK.ru"
    override val mainUrl = "https://ok.ru"
    override val requiresReferer = true

    companion object {
        fun normalizeEmbedUrl(url: String): String = PelishaxProMarkup.normalizeOkRuEmbedUrl(url)

        fun qualityWeight(label: String): Int = when (label.lowercase(Locale.ROOT)) {
            "ultra", "2160p", "4k" -> Qualities.P2160.value
            "quad", "1440p" -> Qualities.P1440.value
            "full", "1080p" -> Qualities.P1080.value
            "hd", "720p" -> Qualities.P720.value
            "sd", "480p" -> Qualities.P480.value
            "low", "360p" -> Qualities.P360.value
            "lowest", "240p" -> Qualities.P240.value
            "mobile", "144p" -> Qualities.P144.value
            else -> getQualityFromName(label)
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val embedUrl = normalizeEmbedUrl(url)
        val reqHeaders = mapOf(
            "User-Agent" to PelishaxHttpDefaults.UA,
            "Referer" to (referer ?: "${PelishaxProMarkup.MAIN_URL}/"),
        )
        val resp = runCatching { app.get(embedUrl, headers = reqHeaders, timeout = 12L) }.getOrNull()
        var emitted = false
        if (resp != null && resp.isSuccessful) {
            val doc = Jsoup.parse(resp.text, resp.url)
            val dataOptions = doc.selectFirst("[data-options]")?.attr("data-options").orEmpty()
            if (dataOptions.isNotBlank()) {
                val root = runCatching { PelishaxProMarkup.jsonMapper.readTree(dataOptions) }.getOrNull()
                val metaRaw = root?.get("flashvars")?.get("metadata")?.asText().orEmpty()
                val meta = if (metaRaw.isNotBlank()) {
                    runCatching { PelishaxProMarkup.jsonMapper.readTree(metaRaw) }.getOrNull()
                } else {
                    null
                }
                if (meta != null) {
                    val streamHeaders = mapOf("Referer" to "https://ok.ru/", "User-Agent" to PelishaxHttpDefaults.UA)
                    val hlsUrl = (meta.get("hlsManifestUrl") ?: meta.get("ondemandHls"))?.asText()?.trim()
                    if (!hlsUrl.isNullOrBlank() && hlsUrl.startsWith("http", ignoreCase = true)) {
                        if (PelishaxHlsHelper.emitHlsSafely(name, name, hlsUrl, "https://ok.ru/", streamHeaders, callback = callback)) {
                            emitted = true
                        }
                    }
                    val videos = meta.get("videos")
                    if (videos != null && videos.isArray) {
                        for (vid in videos) {
                            val vidUrl = vid.get("url")?.asText()?.trim() ?: continue
                            val qName = vid.get("name")?.asText()?.trim().orEmpty()
                            if (!vidUrl.startsWith("http", ignoreCase = true)) continue
                            callback(
                                newExtractorLink(name, if (qName.isNotEmpty()) "$name ($qName)" else name, vidUrl, ExtractorLinkType.VIDEO) {
                                    this.referer = "https://ok.ru/"
                                    this.headers = streamHeaders
                                    this.quality = qualityWeight(qName)
                                },
                            )
                            emitted = true
                        }
                    }
                }
            }
        }
        if (emitted) return

        runCatching {
            extractorApis
                .firstOrNull { it !is PelishaxOkRuExtractor && embedUrl.startsWith(it.mainUrl, ignoreCase = true) }
                ?.getUrl(embedUrl, referer, subtitleCallback, callback)
        }
    }
}

class PelishaxMediafireExtractor : ExtractorApi() {
    override val name = "Mediafire"
    override val mainUrl = "https://www.mediafire.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val resp = runCatching {
            app.get(url, referer = referer, headers = mapOf("User-Agent" to PelishaxHttpDefaults.UA), timeout = 12L)
        }.getOrNull() ?: return
        if (!resp.isSuccessful) return
        val doc = Jsoup.parse(resp.text, resp.url)
        val directUrl = doc.selectFirst("a#downloadButton[href]")?.attr("href")?.trim() ?: return
        if (!directUrl.startsWith("http", ignoreCase = true)) return
        val label = doc.selectFirst("div.dl-btn-label")?.text()?.trim().orEmpty()
        callback(
            newExtractorLink(name, if (label.isNotBlank()) "Mediafire ($label)" else name, directUrl, ExtractorLinkType.VIDEO) {
                this.referer = resp.url
                this.quality = getQualityFromName(label)
            },
        )
    }
}

internal object PelishaxExtractorDispatcher {
    private val streamWish = PelishaxStreamWishExtractor()
    private val vidHide = PelishaxVidHideExtractor()
    private val filemoon = PelishaxFilemoonExtractor()
    private val vidmoly = PelishaxVidmolyExtractor()
    private val vidara = PelishaxVidaraExtractor()
    private val okRu = PelishaxOkRuExtractor()
    private val mediafire = PelishaxMediafireExtractor()

    fun displayServerName(server: PelishaxServerItem, host: String): String {
        return when {
            "streamwish" in host || "vsembed" in host || "flaswish" in host || "hlswish" in host ||
                "playerwish" in host || "hglink" in host || "medixiru" in host -> "StreamWish"
            "vidhide" in host || "callistanise" in host || "peytonepre" in host || "smoothpre" in host ||
                "ryderjet" in host || "morencius" in host || "minochinos" in host || "movearnpre" in host -> "Earnvids"
            "filemoon" in host || host.startsWith("byse") || host == "n1mwq.org" -> "Filemoon"
            "vidmoly" in host -> "Vidmoly"
            "vidara" in host || "vidaarax" in host || "sufgbva" in host || "oisauh" in host -> "Vidara"
            "ok.ru" in host || "odnoklassniki" in host -> "OK.ru"
            "mediafire" in host -> "Mediafire"
            else -> server.label
                .replace(Regex("""\s*-\s*(ESP|ENG|JAP|LAT|CAST|SUB)\s*$""", RegexOption.IGNORE_CASE), "")
                .trim()
                .ifEmpty { host }
        }
    }

    suspend fun extractServer(
        server: PelishaxServerItem,
        pageReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val url = PelishaxProMarkup.validExternalUrl(server.url) ?: return
        val host = runCatching { URI(url).host.orEmpty().lowercase(Locale.ROOT).removePrefix("www.") }.getOrDefault("")
        if (host.isEmpty()) return

        val fallbackName = displayServerName(server, host)
        val collected = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        withTimeoutOrNull(20_000L) {
            try {
                when {
                    "streamwish" in host || "vsembed" in host || "flaswish" in host || "hlswish" in host ||
                        "playerwish" in host || "hglink" in host || "medixiru" in host || "dhcplay" in host ||
                        "strwish" in host -> {
                        streamWish.getUrl(url, pageReferer, subtitleCallback) { collected.add(it) }
                    }
                    "vidhide" in host || "callistanise" in host || "peytonepre" in host || "smoothpre" in host ||
                        "ryderjet" in host || "morencius" in host || "minochinos" in host || "movearnpre" in host ||
                        "dingtezuni" in host || "mivalyo" in host || "taylorplayer" in host -> {
                        vidHide.getUrl(url, pageReferer, subtitleCallback) { collected.add(it) }
                    }
                    "filemoon" in host || host.startsWith("byse") || host == "n1mwq.org" -> {
                        filemoon.getUrl(url, pageReferer, subtitleCallback) { collected.add(it) }
                    }
                    "vidmoly" in host -> {
                        vidmoly.getUrl(url, pageReferer, subtitleCallback) { collected.add(it) }
                    }
                    "vidara" in host || "vidaarax" in host || "sufgbva" in host || "oisauh" in host ||
                        "vidavaca" in host || "odysseusa" in host || "handfacesnap" in host || "namefacesnap" in host -> {
                        vidara.getUrl(url, pageReferer, subtitleCallback) { collected.add(it) }
                    }
                    "ok.ru" in host || "odnoklassniki" in host -> {
                        okRu.getUrl(url, pageReferer, subtitleCallback) { collected.add(it) }
                    }
                    "mediafire" in host -> {
                        mediafire.getUrl(url, pageReferer, subtitleCallback) { collected.add(it) }
                    }
                    else -> {
                        loadExtractor(url, pageReferer, subtitleCallback) { collected.add(it) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Skip dead mirror
            }
        }

        val snapshot = synchronized(collected) { collected.toList() }
        for (link in snapshot) {
            callback(labelLink(link, fallbackName, server.langTag))
        }
    }

    private suspend fun labelLink(
        link: ExtractorLink,
        fallbackServer: String,
        langTag: String,
    ): ExtractorLink {
        val baseSource = link.source.ifBlank { fallbackServer }
        val baseName = link.name.ifBlank { baseSource }
        val taggedName = if (baseName.contains("[$langTag]", ignoreCase = true)) {
            baseName
        } else {
            "$baseName [$langTag]"
        }
        return newExtractorLink(
            source = baseSource,
            name = taggedName,
            url = link.url,
            type = link.type,
        ) {
            this.referer = link.referer
            this.quality = link.quality
            this.headers = link.headers
            this.extractorData = link.extractorData
        }
    }
}
