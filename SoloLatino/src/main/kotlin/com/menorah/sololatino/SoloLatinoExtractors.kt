package com.menorah.sololatino

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

/**
 * Extractores para los reproductores que devuelve la API de sololatino.net.
 *
 * El sitio resuelve sus botones de servidor a dos familias de URLs:
 *  1. `https://player.pelisserieshoy.com/f/<id>?et=...` — reproductor propio (Plyr + hls.js)
 *     que habla con `POST /s.php` (acciones `1`=escanear, `click`, `2`=resolver) y entrega el
 *     stream a través del proxy `/p.php?url=<m3u8>&sig=<sig>`.
 *  2. `https://embed69.org/f/<id>` — envoltorio cuyo iframe apunta a un espejo de VOE
 *     (p. ej. `caseyseemavoid.com/e/<slug>`), que carga su configuración cifrada (F7) en un
 *     `script[type="application/json"]`.
 *
 * También se incluye un extractor de VOE genérico para los espejos y para cualquier
 * `data-resolved-url` futuro que apunte directamente a un espejo.
 */
internal object SoloLatinoHttpDefaults {
    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    fun hostBaseUrl(url: String, fallback: String): String = runCatching {
        val u = URI(url.trim())
        val scheme = u.scheme?.ifBlank { "https" } ?: "https"
        val auth = u.authority?.takeIf { it.isNotBlank() } ?: return@runCatching fallback
        "$scheme://$auth"
    }.getOrDefault(fallback)

    fun absolutize(baseUrl: String, url: String): String {
        val trimmed = url.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
        if (trimmed.startsWith("//")) return "https:$trimmed"
        val origin = Regex("""^(https?://[^/]+)""").find(baseUrl.trim())?.groupValues?.getOrNull(1) ?: return trimmed
        return if (trimmed.startsWith("/")) origin + trimmed else "$origin/$trimmed"
    }
}

/**
 * Descifrado del payload F7 de VOE (verificado contra un espejo real):
 * rot13 → sustituir tokens de ruido por `_` → eliminar `_` → base64 → desplazar cada
 * carácter -3 → invertir la cadena → base64 → JSON.
 */
internal object SoloLatinoVoeDecoder {
    private val JSON_ARRAY_SCRIPT_REGEX = Regex(
        """<script[^>]+type=["']application/json["'][^>]*>\s*\[\s*"([^"]+)"\s*\]\s*</script>""",
        RegexOption.IGNORE_CASE,
    )
    private val REDIRECT_PATTERNS = listOf(
        Regex("""window\.location\.href\s*=\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE),
        Regex("""window\.location\.replace\s*\(\s*['"]([^'"]+)['"]\s*\)""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+http-equiv=["']refresh["'][^>]+content=["'][^"']*url=([^"';\s>]+)["']""", RegexOption.IGNORE_CASE),
    )
    private val REPL_TOKENS = listOf("@$", "^^", "~@", "%?", "*~", "!!", "#&")
    private val ALTCHA_WIDGET_REGEX = Regex(
        """<altcha-widget[^>]+challengeurl=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )

    fun findRedirectUrl(html: String): String? {
        for (rx in REDIRECT_PATTERNS) {
            val u = rx.find(html)?.groupValues?.getOrNull(1)?.trim()
            if (!u.isNullOrBlank() && u.startsWith("http", ignoreCase = true)) return u
        }
        return null
    }

    fun findAltchaChallengeUrl(html: String): String? =
        ALTCHA_WIDGET_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()?.ifBlank { null }

    /** Resuelve el «proof of work» de Altcha que algunos espejos de VOE exigen. */
    fun solveAltchaPayload(challengeJson: String): String? {
        val node = runCatching { SoloLatinoMarkup.JSON.readTree(challengeJson) }.getOrNull() ?: return null
        val algorithm = node.path("algorithm").asText("SHA-256")
        if (!algorithm.equals("SHA-256", ignoreCase = true)) return null
        val challenge = node.path("challenge").asText("")
        val salt = node.path("salt").asText("")
        val maxNumber = node.path("maxnumber").asLong(100_000L).coerceAtMost(2_000_000L)
        val signature = node.path("signature").asText("")
        if (challenge.isBlank() || salt.isBlank() || signature.isBlank()) return null

        val md = MessageDigest.getInstance("SHA-256")
        var found: Long? = null
        for (n in 0..maxNumber) {
            val digest = md.digest("$salt$n".toByteArray(StandardCharsets.UTF_8))
            if (digest.toHex() == challenge) {
                found = n
                break
            }
        }
        val number = found ?: return null
        val payload = mapOf(
            "algorithm" to algorithm,
            "challenge" to challenge,
            "number" to number,
            "salt" to salt,
            "signature" to signature,
        )
        val raw = SoloLatinoMarkup.JSON.writeValueAsBytes(payload)
        return Base64.getEncoder().encodeToString(raw)
    }

    fun decryptF7Payload(encoded: String): JsonNode? = runCatching {
        var step1 = rot13(encoded)
        for (tok in REPL_TOKENS) {
            step1 = step1.replace(tok, "_")
        }
        val step3 = step1.replace("_", "")
        val b1 = String(decodeBase64Flexible(step3), StandardCharsets.UTF_8)
        val shifted = buildString(b1.length) {
            for (ch in b1) append((ch.code - 3).toChar())
        }
        val reversed = shifted.reversed()
        val b2 = String(decodeBase64Flexible(reversed), StandardCharsets.UTF_8)
        SoloLatinoMarkup.JSON.readTree(b2)
    }.getOrNull()

    fun extractPayloadFromHtml(html: String): JsonNode? {
        val raw = JSON_ARRAY_SCRIPT_REGEX.find(html)?.groupValues?.getOrNull(1) ?: return null
        return decryptF7Payload(raw)
    }

    private fun rot13(input: String): String = buildString(input.length) {
        for (c in input) {
            when (c) {
                in 'a'..'z' -> append('a' + (c - 'a' + 13) % 26)
                in 'A'..'Z' -> append('A' + (c - 'A' + 13) % 26)
                else -> append(c)
            }
        }
    }

    private fun decodeBase64Flexible(input: String): ByteArray {
        val clean = input.trim().replace("\n", "").replace("\r", "")
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        return Base64.getDecoder().decode(padded)
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}

/**
 * HLS «educado»: intenta expandir el master para ofrecer calidades y, si algo falla,
 * entrega siempre el enlace maestro en vez de perder la fuente.
 */
internal object SoloLatinoHls {
    private val RESOLUTION_HEIGHT_REGEX = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)

    suspend fun emitHlsSafely(
        sourceName: String,
        displayName: String,
        masterUrl: String,
        referer: String,
        headers: Map<String, String> = emptyMap(),
        fallbackQuality: Int = Qualities.Unknown.value,
        callback: (ExtractorLink) -> Unit,
    ) {
        val playlistText = withTimeoutOrNull(4_500L) {
            runCatching {
                app.get(masterUrl, referer = referer, headers = headers, timeout = 4L)
                    .takeIf { it.isSuccessful }
                    ?.text
            }.getOrNull()
        }

        if (!playlistText.isNullOrBlank() && playlistText.contains("#EXTM3U")) {
            val maxHeight = RESOLUTION_HEIGHT_REGEX.findAll(playlistText)
                .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
                .maxOrNull()
            val quality = maxHeight ?: fallbackQuality

            val generated = withTimeoutOrNull(4_500L) {
                runCatching {
                    M3u8Helper.generateM3u8(
                        source = sourceName,
                        streamUrl = masterUrl,
                        referer = referer,
                        quality = quality,
                        headers = headers,
                        name = displayName,
                    )
                }.getOrElse { emptyList() }
            }.orEmpty()

            if (generated.isNotEmpty()) {
                generated.forEach(callback)
                return
            }
        }

        callback(
            newExtractorLink(sourceName, displayName, masterUrl, ExtractorLinkType.M3U8) {
                this.referer = referer
                this.headers = headers
                this.quality = fallbackQuality
            },
        )
    }
}

/** Extractor de espejos de VOE (voe.sx y familia «avoid»). */
open class SoloLatinoVoeExtractor : ExtractorApi() {
    override var name = "VOE"
    override var mainUrl = "https://voe.sx"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val baseHeaders = mapOf("User-Agent" to SoloLatinoHttpDefaults.UA)
        var currentUrl = url
        var html = ""
        var resolvedBase = SoloLatinoHttpDefaults.hostBaseUrl(url, mainUrl)

        repeat(4) {
            val resp = runCatching {
                app.get(currentUrl, referer = referer ?: "$resolvedBase/", headers = baseHeaders, timeout = 15L)
            }.getOrNull()
            if (resp == null) {
                SoloLatinoLog.log("voe: ${currentUrl.take(90)} sin respuesta")
                return@repeat
            }
            SoloLatinoLog.log("voe: ${currentUrl.take(90)} -> ${resp.code} bytes=${resp.text.length}")
            if (!resp.isSuccessful) return@repeat
            currentUrl = resp.url
            resolvedBase = SoloLatinoHttpDefaults.hostBaseUrl(currentUrl, mainUrl)
            html = resp.text

            // Algunos espejos piden un proof-of-work de Altcha antes de servir el player.
            val altchaUrl = SoloLatinoVoeDecoder.findAltchaChallengeUrl(html)
            if (altchaUrl != null) {
                val absAltcha = SoloLatinoHttpDefaults.absolutize(resolvedBase, altchaUrl)
                val chJson = runCatching {
                    app.get(absAltcha, referer = currentUrl, headers = baseHeaders, timeout = 10L).text
                }.getOrNull()
                val solved = chJson?.let { SoloLatinoVoeDecoder.solveAltchaPayload(it) }
                if (solved != null) {
                    val verifyResp = runCatching {
                        app.post(
                            currentUrl,
                            data = mapOf("altcha" to solved),
                            headers = baseHeaders + ("Referer" to currentUrl),
                            timeout = 12L,
                        )
                    }.getOrNull()
                    if (verifyResp != null && verifyResp.isSuccessful) {
                        html = verifyResp.text
                    }
                }
            }

            val nextRedirect = SoloLatinoVoeDecoder.findRedirectUrl(html)
            if (!nextRedirect.isNullOrBlank() && nextRedirect != currentUrl) {
                currentUrl = SoloLatinoHttpDefaults.absolutize(resolvedBase, nextRedirect)
            } else {
                return@repeat
            }
        }

        if (html.isBlank()) return
        val headers = mapOf(
            "Referer" to "$resolvedBase/",
            "Origin" to resolvedBase,
            "User-Agent" to SoloLatinoHttpDefaults.UA,
        )

        val node = SoloLatinoVoeDecoder.extractPayloadFromHtml(html)
        SoloLatinoLog.log("voe: payload=${node != null} altcha=${SoloLatinoVoeDecoder.findAltchaChallengeUrl(html) != null}")
        if (node != null) {
            for (cap in node.path("captions")) {
                val capUrl = cap.path("file").asText("").trim()
                val label = cap.path("label").asText("Español").trim()
                if (capUrl.startsWith("http")) {
                    subtitleCallback(newSubtitleFile(lang = label, url = capUrl))
                }
            }
            val hls = node.path("source").asText("").trim()
            if (hls.startsWith("http")) {
                SoloLatinoHls.emitHlsSafely(name, name, hls, "$resolvedBase/", headers, callback = callback)
            }
            val mp4 = node.path("direct_access_url").asText("").trim()
            if (mp4.startsWith("http") && mp4 != hls) {
                callback(
                    newExtractorLink(name, "$name MP4", mp4, ExtractorLinkType.VIDEO) {
                        this.referer = "$resolvedBase/"
                        this.headers = headers
                    },
                )
            }
            if (hls.startsWith("http") || mp4.startsWith("http")) return
        }

        val directHls = Regex("""['"]hls['"]\s*:\s*['"](https?://[^'"]+)['"]""").find(html)?.groupValues?.getOrNull(1)
        if (!directHls.isNullOrBlank()) {
            SoloLatinoHls.emitHlsSafely(name, name, directHls, "$resolvedBase/", headers, callback = callback)
            return
        }
        val directMp4 = Regex("""['"]mp4['"]\s*:\s*['"](https?://[^'"]+)['"]""").find(html)?.groupValues?.getOrNull(1)
        if (!directMp4.isNullOrBlank()) {
            callback(
                newExtractorLink(name, name, directMp4, ExtractorLinkType.VIDEO) {
                    this.referer = "$resolvedBase/"
                    this.headers = headers
                },
            )
        }
    }
}

class SoloLatinoCaseySeeExtractor : SoloLatinoVoeExtractor() {
    override var mainUrl = "https://caseyseemavoid.com"
}

/**
 * Reproductor propio de sololatino en `player.pelisserieshoy.com/f/<id>`.
 *
 * Flujo verificado en el JS del player:
 *  1. La página declara `const _t = '<token>'`.
 *  2. `POST /s.php` con `a=1&tok=_t` devuelve `{"s": [["Etiqueta", "url"], ...]}`.
 *  3. `POST /s.php` con `a=click&tok=_t&ts=0` registra el clic (mantiene el token vivo).
 *  4. `POST /s.php` con `a=2&v=<url>&tok=_t` devuelve `{"u": "<m3u8>", "sig": "..."}`.
 *  5. El stream se reproduce vía `/p.php?url=<u>&sig=<sig>` con Referer del player.
 */
open class SoloLatinoPelisPlayerExtractor : ExtractorApi() {
    override var name = "SoloLatino"
    override var mainUrl = "https://player.pelisserieshoy.com"
    override val requiresReferer = true

    companion object {
        /** Límite de servidores resolvidos por episodio para no martillar /s.php. */
        private const val MAX_SERVERS = 4
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val base = SoloLatinoHttpDefaults.hostBaseUrl(url, mainUrl)
        // La navegación lleva el Referer de la ficha (como Chrome); el `Referer` del propio
        // reproductor sólo se usa en los POST de `/s.php`, que es desde donde los manda su JS.
        val pageHeaders = SoloLatinoMarkup.navigationHeaders(crossSite = true)
        val headers = mapOf(
            "User-Agent" to SoloLatinoHttpDefaults.UA,
            "Accept" to "application/json, text/plain, */*",
            "Referer" to url,
            "Origin" to base,
        )

        SoloLatinoLog.log("pelis: GET ${url.take(120)} referer=${referer?.take(80) ?: "-"}")
        suspend fun pedir(cookies: Map<String, String>) = runCatching {
            app.get(
                url,
                referer = referer ?: "$base/",
                headers = pageHeaders,
                cookies = cookies,
                timeout = 15L,
            )
        }.getOrNull()

        var pageRes = pedir(emptyMap())
        if (pageRes == null) {
            SoloLatinoLog.log("pelis: la página no respondió")
            return
        }
        SoloLatinoLog.log(
            "pelis: page ${pageRes.code} bytes=${pageRes.text.length} final=${pageRes.url.take(90)} " +
                SoloLatinoMarkup.bodyHint(pageRes.text),
        )
        if (!pageRes.isSuccessful) return

        // El player identifica a quien no es un navegador y responde con un 302 a google.com. NO
        // significa que esté caído: en un WebView real (mismo motor que Chrome) reproduce, así que
        // en ese caso se va directo a la sonda del WebView.
        val antiBot = pageRes.url.contains("google.", ignoreCase = true)
        if (antiBot) {
            SoloLatinoLog.log("pelis: HTTP redirige a google.com (bloqueo anti-bot), se abre el WebView")
        }

        var token = if (antiBot) null else SoloLatinoMarkup.extractPelisToken(pageRes.text)
        if (token == null && !antiBot && pageRes.cookies.isNotEmpty()) {
            // Algunos players sólo pintan el reproductor cuando vuelven las cookies de la primera
            // visita (sesión de Cloudflare incluida): segundo intento con ellas.
            SoloLatinoLog.log("pelis: sin token, reintento con cookies=${pageRes.cookies.keys}")
            pageRes = pedir(pageRes.cookies)
            if (pageRes != null) {
                SoloLatinoLog.log(
                    "pelis: page2 ${pageRes.code} bytes=${pageRes.text.length} final=${pageRes.url.take(90)} " +
                        SoloLatinoMarkup.bodyHint(pageRes.text),
                )
                token = SoloLatinoMarkup.extractPelisToken(pageRes.text)
            }
        }
        // El player identifica a quien no es un navegador y redirige a google.com: un WebView real
        // (mismo motor TLS/JS que Chrome) sí ve el reproductor y su DOM ya resuelto.
        var streams: List<String> = emptyList()
        if (token == null) {
            // ¿El host entero está redirigiendo? Un 3xx a google desde la raíz significa que el
            // reproductor se cayó o está «aparcado», no que nos esté cloaking-eando.
            runCatching {
                app.get("$base/", headers = pageHeaders, allowRedirects = false, timeout = 10L)
            }.getOrNull()?.let { raiz ->
                SoloLatinoLog.log(
                    "pelis: raiz $base -> ${raiz.code} location=${raiz.headers["Location"]?.take(80) ?: "-"}",
                )
            }
            SoloLatinoLog.log("pelis: sin token por HTTP; se abre el player en un WebView")
            val probe = SoloLatinoWebView.probe(url, referer)
            token = probe?.token
            // Lo que el player pide por red vale tanto como lo que deje en el DOM.
            val deRed = probe?.capturadas.orEmpty().filter { MEDIA_REGEX.containsMatchIn(it) }
            streams = (probe?.streams.orEmpty() + deRed).distinct()
            SoloLatinoLog.log("pelis: webview dom=${probe?.streams?.size ?: 0} red=${deRed.size}")
            if (probe != null && token == null && streams.isEmpty()) {
                SoloLatinoLog.log("pelis: webview excerpt=${probe.excerpt}")
            }
        }
        if (streams.isNotEmpty()) {
            SoloLatinoLog.log("pelis: streams del webview=${streams.size}")
            for ((index, stream) in streams.withIndex()) {
                val displayName = if (index == 0) "Principal" else "Principal ${index + 1}"
                SoloLatinoHls.emitHlsSafely(
                    name,
                    displayName,
                    stream,
                    "$base/",
                    mapOf("Referer" to url, "Origin" to base),
                    callback = callback,
                )
            }
            return
        }
        if (token == null) {
            SoloLatinoLog.log("pelis: SIN token ni stream (¿cambió el player?)")
            return
        }
        SoloLatinoLog.log("pelis: token=${token.take(14)}…")

        // Escaneo de servidores disponibles.
        val scanJson = runCatching {
            app.post(
                "$base/s.php",
                data = mapOf("a" to "1", "tok" to token),
                headers = headers,
                referer = url,
                timeout = 12L,
            )
        }.getOrNull()
        if (scanJson == null) {
            SoloLatinoLog.log("pelis: /s.php a=1 no respondió")
            return
        }
        SoloLatinoLog.log("pelis: scan a=1 -> ${scanJson.code} ${scanJson.text.take(160).replace("\n", " ")}")
        if (!scanJson.isSuccessful) return

        val servers = SoloLatinoMarkup.parsePelisScanServers(scanJson.text)
        SoloLatinoLog.log("pelis: servidores=${servers.size} ${servers.joinToString { it.first }.take(120)}")
        if (servers.isEmpty()) return

        // Registrar clic (el token caduca si el player no informa el clic).
        runCatching {
            app.post(
                "$base/s.php",
                data = mapOf("a" to "click", "tok" to token, "ts" to "0"),
                headers = headers,
                referer = url,
                timeout = 10L,
            )
        }.onSuccess { SoloLatinoLog.log("pelis: click -> ${it.code}") }
            .onFailure { SoloLatinoLog.log("pelis: click error=${it.javaClass.simpleName}") }

        for ((label, serverUrl) in servers.take(MAX_SERVERS)) {
            val resolveRes = runCatching {
                app.post(
                    "$base/s.php",
                    data = mapOf("a" to "2", "v" to serverUrl, "tok" to token),
                    headers = headers,
                    referer = url,
                    timeout = 12L,
                )
            }.getOrNull()
            if (resolveRes == null) {
                SoloLatinoLog.log("pelis: resolve[$label] sin respuesta")
                continue
            }
            SoloLatinoLog.log(
                "pelis: resolve[$label] -> ${resolveRes.code} ${resolveRes.text.take(160).replace("\n", " ")}",
            )
            if (!resolveRes.isSuccessful) continue

            val resolved = SoloLatinoMarkup.parsePelisResolveResponse(resolveRes.text)
            if (resolved == null) {
                SoloLatinoLog.log("pelis: resolve[$label] sin url/sig")
                continue
            }
            val playable = SoloLatinoMarkup.buildPelisProxyUrl(base, resolved.first, resolved.second)

            val displayName = if (label.isBlank()) name else "$name ($label)"
            val isM3u8 = esHls(resolved.first)
            if (isM3u8) {
                SoloLatinoHls.emitHlsSafely(name, displayName, playable, "$base/", callback = callback)
            } else {
                callback(
                    newExtractorLink(name, displayName, playable, INFER_TYPE) {
                        this.referer = "$base/"
                        this.headers = mapOf("Referer" to "$base/", "Origin" to base)
                    },
                )
            }
        }
    }
}

/**
 * `embed69.org/f/<id>`: envoltorio cuyo iframe apunta al reproductor real
 * (espejo de VOE). Resolvemos el iframe y delegamos al extractor adecuado.
 */
open class SoloLatinoEmbed69Extractor : ExtractorApi() {
    override var name = "Embed69"
    override var mainUrl = "https://embed69.org"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val base = SoloLatinoHttpDefaults.hostBaseUrl(url, mainUrl)
        // Ladder de cabeceras: con las mínimas (UA sólo) este host devolvía 200 y con las de
        // navegador completo contesta 444. Se prueban de menos a más y se queda la primera que
        // entregue la página.
        val uaMinimo = mapOf("User-Agent" to SoloLatinoHttpDefaults.UA)
        val uaNavegador = SoloLatinoMarkup.navigationHeaders(crossSite = true)
        suspend fun pedir(cabeceras: Map<String, String>, etiqueta: String) = runCatching {
            app.get(
                url,
                referer = referer ?: SoloLatinoMarkup.DEFAULT_MAIN_URL,
                headers = cabeceras,
                timeout = 15L,
            )
        }.getOrNull().also { r ->
            SoloLatinoLog.log("embed69: intento $etiqueta -> ${r?.code ?: 0} bytes=${r?.text?.length ?: 0}")
        }

        val primero = pedir(uaMinimo, "minimas")
        val res = when {
            primero != null && primero.isSuccessful && primero.text.length > 500 -> primero
            // Sólo se reintenta si hubo respuesta HTTP (444/403 por cabeceras). Si la petición ni
            // llegó (código 0), insistir gasta el tiempo que necesita el WebView.
            primero != null -> pedir(uaNavegador, "navegador") ?: primero
            else -> pedir(uaNavegador, "navegador")
        }
        if (res == null || !res.isSuccessful) {
            // Sin HTML no se puede leer el iframe, pero embed69 sí se abre en un navegador real:
            // se va directo al WebView (es el camino que reproduce).
            SoloLatinoLog.log("embed69: la página no respondió (${res?.code ?: 0}), se usa el WebView")
            porWebView(url, base, subtitleCallback, callback)
            return
        }
        SoloLatinoLog.log(
            "embed69: page ${res.code} bytes=${res.text.length} final=${res.url.take(90)} " +
                SoloLatinoMarkup.bodyHint(res.text),
        )

        // 1) La página trae TODOS los mirrors cifrados (LAT y SUB): se descifran y se emiten.
        val mirrors = SoloLatinoMarkup.mirrorsDeEmbed69(res.text)
        if (mirrors.isNotEmpty()) {
            SoloLatinoLog.log(
                "embed69: mirrors=${mirrors.size} " +
                    mirrors.joinToString(", ") { "${it.idioma}/${it.servidor}" }.take(200),
            )
            val cuantos = porMirrors(mirrors, url, base, subtitleCallback, callback)
            SoloLatinoLog.log("embed69: enlaces por mirrors=$cuantos")
            if (cuantos > 0) return
        } else {
            SoloLatinoLog.log("embed69: sin dataLink descifrable")
        }

        val doc = Jsoup.parse(res.text, res.url)
        val inner = doc.selectFirst("iframe[src]")?.attr("src")?.trim()
        if (inner.isNullOrBlank()) {
            SoloLatinoLog.log("embed69: SIN iframe en la página")
            // El player moderno no deja iframe: monta la config cifrada (F7) en un JSON y la
            // descifra su JS. Si la reconocemos, se emite el stream directamente.
            val node = SoloLatinoVoeDecoder.extractPayloadFromHtml(res.text)
            SoloLatinoLog.log("embed69: payload=${node != null}")
            if (node != null) {
                emitirPayload(node, base, subtitleCallback, callback, nombre = name)
                return
            }
            SoloLatinoLog.log(
                "embed69: scripts=${doc.select("script[src]").map { it.attr("src").take(80) }.take(6)}",
            )
            SoloLatinoLog.log("embed69: excerpt=${res.text.replace(Regex("\\s+"), " ").take(300)}")

            porWebView(url, base, subtitleCallback, callback)
            return
        }
        val innerUrl = SoloLatinoHttpDefaults.absolutize(base, inner)
        SoloLatinoLog.log("embed69: iframe=$innerUrl")

        SoloLatinoExtractorDispatcher.extract(
            url = innerUrl,
            refererPageUrl = url,
            serverLabel = name,
            lang = "mx",
            subtitleCallback = subtitleCallback,
            callback = callback,
        )
    }

    /**
     * Emite un enlace por mirror descifrado. each mirror abre su propio reproductor: se le pide la
     * página, se desempaqueta su JS y se saca el `master.m3u8`. VOE se delega a su extractor.
     */
    private suspend fun porMirrors(
        mirrors: List<SoloLatinoMarkup.Mirror>,
        pagina: String,
        base: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Int {
        var emitidos = 0
        val yaVistos = mutableSetOf<String>()
        for (mirror in mirrors) {
            val idioma = mirror.idioma
            val host = SoloLatinoMarkup.hostOf(mirror.url).lowercase()
            val etiqueta = "[$idioma] ${mirror.servidor}"
            if (host.contains("voe")) {
                SoloLatinoLog.log("embed69: $etiqueta -> voe ${mirror.url.take(80)}")
                SoloLatinoExtractorDispatcher.extract(
                    url = mirror.url,
                    refererPageUrl = pagina,
                    serverLabel = mirror.servidor,
                    lang = if (idioma == "Subtitulada") "sub" else "mx",
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                )
                emitidos++
                continue
            }
            val streams = streamsDePagina(mirror.url, pagina)
            SoloLatinoLog.log(
                "embed69: $etiqueta host=$host streams=${streams.size}",
            )
            if (streams.isEmpty()) {
                // Sin suerte con el desempaquetado: que lo intente el extractor genérico.
                SoloLatinoExtractorDispatcher.extract(
                    url = mirror.url,
                    refererPageUrl = pagina,
                    serverLabel = mirror.servidor,
                    lang = if (idioma == "Subtitulada") "sub" else "mx",
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                )
                continue
            }
            val propio = "https://" + SoloLatinoMarkup.hostOf(mirror.url) + "/"
            val cabeceras = mapOf("Referer" to propio, "Origin" to propio.trimEnd('/'))
            var n = 0
            for (stream in streams) {
                if (!yaVistos.add(SoloLatinoMarkup.claveStream(stream) + "#$idioma")) continue
                n++
                emitidos++
                val nombre = if (n == 1) etiqueta else "$etiqueta $n"
                SoloLatinoLog.log("embed69: $nombre stream=${stream.take(90)}")
                if (esHls(stream)) {
                    SoloLatinoHls.emitHlsSafely(name, nombre, stream, propio, cabeceras, callback = callback)
                } else {
                    callback(
                        newExtractorLink(name, nombre, stream, ExtractorLinkType.VIDEO) {
                            this.referer = propio
                            this.headers = cabeceras
                        },
                    )
                }
            }
        }
        return emitidos
    }

    /** Pide la página del mirror, la desempaqueta y devuelve sus HLS. */
    private suspend fun streamsDePagina(url: String, referer: String): List<String> {
        val res = runCatching {
            app.get(
                url,
                referer = referer,
                headers = mapOf("User-Agent" to SoloLatinoHttpDefaults.UA),
                timeout = 12L,
            )
        }.getOrNull() ?: return emptyList()
        if (!res.isSuccessful || res.text.length < 500) return emptyList()
        val texto = SoloLatinoCifrado.desempaquetar(res.text) ?: res.text
        return URL_EN_TEXTO.findAll(texto)
            .map { it.value.trim().trimEnd('\\', '"', '\'', ',', ')') }
            .filter { esHls(it) }
            .distinct()
            .take(3)
            .toList()
    }

    /**
     * Camino del WebView: el reproductor sólo se deja ver dentro de un iframe propio, así que se
     * pulsa cada botón de mirror y se escucha la red. Se usa cuando la página no trae iframe y
     * también cuando el `GET` no devuelve nada (Cloudflare corta la petición directa).
     */
    private suspend fun porWebView(
        url: String,
        base: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        // 1) Se pulsan TODOS los botones de servidor del reproductor enmarcado (vidhide, voe,
        //    mirrors…). Cada uno monta su propio iframe; así no nos quedamos con el primero.
        val servidores = SoloLatinoWebView.probeServers(url)
        if (servidores.isNotEmpty()) {
            val vistos = mutableSetOf<String>()
            var repartidos = 0
            for (srv in servidores) {
                val idioma = SoloLatinoMarkup.nombreIdioma(SoloLatinoRuntime.langActual)
                // El nombre del enlace es el del mirror, no el del agregador, y el idioma lo pone
                // `etiquetar` como prefijo: «[Latino] Earnvids».
                val etiqueta = srv.label.take(16)
                for (stream in sinVariantes(srv.streams)) {
                    if (!streamUtil(stream, srv.frames)) continue
                    if (!vistos.add(stream.substringBefore('?'))) continue
                    repartidos++
                    SoloLatinoLog.log("embed69: ${srv.label} stream=${stream.take(90)}")
                    val cabeceras = mapOf("Referer" to "$base/", "Origin" to base)
                    if (esHls(stream)) {
                        SoloLatinoHls.emitHlsSafely(name, etiqueta, stream, "$base/", cabeceras, callback = callback)
                    } else {
                        callback(
                            newExtractorLink(name, etiqueta, stream, ExtractorLinkType.VIDEO) {
                                this.referer = "$base/"
                                this.headers = cabeceras
                            },
                        )
                    }
                }
                // Si este mirror ya soltó su stream, no se gasta medio minuto en volver a
                // pedírselo a su extractor (VOE/morencius responde sin payload y da 0).
                if (srv.streams.isNotEmpty()) continue
                for (frame in srv.frames) {
                    if (!vistos.add(frame)) continue
                    repartidos++
                    SoloLatinoExtractorDispatcher.extract(
                        url = SoloLatinoHttpDefaults.absolutize(base, frame),
                        refererPageUrl = url,
                        serverLabel = srv.label,
                        lang = "mx",
                        subtitleCallback = subtitleCallback,
                        callback = callback,
                    )
                }
            }
            if (repartidos > 0) return
        }

        // 2) Respaldo: sonda simple del documento enmarcado.
        // embed69 es un *frame-buster*: como página principal machaca el documento
        // (`window.self === window.top`), así que se carga dentro de un iframe propio.
        val probe = SoloLatinoWebView.probe(
            url,
            SoloLatinoMarkup.DEFAULT_MAIN_URL,
            framed = true,
        ) ?: SoloLatinoWebView.probe(url, SoloLatinoMarkup.DEFAULT_MAIN_URL)
        if (probe != null) {
            // Lo primero: ¿el reproductor pidió el stream por red? Es la respuesta más directa.
            val medios = probe.capturadas.filter { MEDIA_REGEX.containsMatchIn(it) && streamUtil(it, probe.iframes) }
            if (medios.isNotEmpty()) {
                SoloLatinoLog.log("embed69: medios en la red=${medios.size}")
                for ((index, medio) in sinVariantes(medios.distinct()).take(3).withIndex()) {
                    val headers = mapOf("Referer" to "$base/", "Origin" to base)
                    val fuente = nombreDeHost(medio) ?: name
                    val etiqueta = if (index == 0) fuente else "$fuente ${index + 1}"
                    if (esHls(medio)) {
                        SoloLatinoHls.emitHlsSafely(name, etiqueta, medio, "$base/", headers, callback = callback)
                    } else {
                        callback(
                            newExtractorLink(name, etiqueta, medio, ExtractorLinkType.VIDEO) {
                                this.referer = "$base/"
                                this.headers = headers
                            },
                        )
                    }
                }
                return
            }

            if (probe.streams.isNotEmpty()) {
                val headers = mapOf("Referer" to "$base/", "Origin" to base)
                for ((index, stream) in sinVariantes(probe.streams).withIndex()) {
                    val fuente = nombreDeHost(stream) ?: name
                    SoloLatinoHls.emitHlsSafely(
                        name,
                        if (index == 0) fuente else "$fuente ${index + 1}",
                        stream,
                        "$base/",
                        headers,
                        callback = callback,
                    )
                }
                return
            }
            // El iframe exterior es el propio embed69 (lo pusimos nosotros): se ignora.
            val ajenos = probe.iframes.filterNot { SoloLatinoMarkup.hostOf(it) == "embed69.org" }
            SoloLatinoLog.log("embed69: frames ajenos=${ajenos.size} ${ajenos.take(2)}")
            // Red de seguridad: si el reproductor no dejó el stream en el DOM, se carga cada
            // iframe ajeno por separado y se le escucha la red (así salió morencius en v16).
            if (ajenos.isNotEmpty()) {
                val sueltos = mutableListOf<String>()
                for (frame in ajenos.take(2)) {
                    val destino = SoloLatinoHttpDefaults.absolutize(base, frame)
                    val sub = SoloLatinoWebView.probe(destino, url, framed = true) ?: continue
                    val hallados = sub.capturadas.filter {
                        MEDIA_REGEX.containsMatchIn(it) && streamUtil(it, listOf(destino))
                    }
                    SoloLatinoLog.log("embed69: sonda ${destino.take(70)} red=${sub.capturadas.size} medios=${hallados.size}")
                    sueltos += hallados
                }
                val limpios = sinVariantes(sueltos.distinct().filter { it.isNotBlank() })
                if (limpios.isNotEmpty()) {
                    val headers = mapOf("Referer" to "$base/", "Origin" to base)
                    for ((index, medio) in limpios.take(3).withIndex()) {
                        val fuente = nombreDeHost(medio) ?: name
                        val etiqueta = if (index == 0) fuente else "$fuente ${index + 1}"
                        SoloLatinoLog.log("embed69: sonda stream=${medio.take(90)}")
                        if (esHls(medio)) {
                            SoloLatinoHls.emitHlsSafely(name, etiqueta, medio, "$base/", headers, callback = callback)
                        } else {
                            callback(
                                newExtractorLink(name, etiqueta, medio, ExtractorLinkType.VIDEO) {
                                    this.referer = "$base/"
                                    this.headers = headers
                                },
                            )
                        }
                    }
                    return
                }
            }
            for (frame in ajenos) {
                SoloLatinoExtractorDispatcher.extract(
                    url = SoloLatinoHttpDefaults.absolutize(base, frame),
                    refererPageUrl = url,
                    serverLabel = name,
                    lang = "mx",
                    subtitleCallback = subtitleCallback,
                    callback = callback,
                )
            }
            if (ajenos.isEmpty()) {
                // Último recurso: los hosts que pidió el reproductor (su API, su CDN…).
                val candidatos = candidatosDeRed(probe.capturadas)
                SoloLatinoLog.log("embed69: candidatos=${candidatos.joinToString(" | ").take(500)}")
                for (candidato in candidatos.take(2)) {
                    SoloLatinoExtractorDispatcher.extract(
                        url = candidato,
                        refererPageUrl = url,
                        serverLabel = name,
                        lang = "mx",
                        subtitleCallback = subtitleCallback,
                        callback = callback,
                    )
                }
                if (candidatos.isEmpty()) {
                    SoloLatinoLog.log("embed69: webview excerpt=${probe.excerpt}")
                    SoloLatinoDump.log(probe.body, "embed69 body")
                }
            }
        }
    }
}

/**
 * Descarta lo que no es el stream de la película: los reproductores cargan anuncios en vídeo
 * (`v.quickcore.fun/media/....mp4`) además del HLS real. Se acepta HLS y las rutas de stream; un
 * `.mp4` sólo vale si lo sirve el mismo host del iframe del reproductor.
 */
/** Cualquier URL dentro de un JS (desempaquetado o no). */
private val URL_EN_TEXTO = Regex("""https?://[^"'\s<>\\]+""")

/** Mirrors conocidos por su host, para nombrar el enlace con la fuente real. */
private val HOSTS_MIRROR = listOf(
    "morencius", "earnvids", "vidhide", "voe", "streamwish", "filemoon", "doodstream",
    "streamtape", "okru", "ok.ru", "mixdrop", "vidsrc",
)

/** Nombre presentable a partir del host del stream (`morencius.com` → «Earnvids»). */
private fun nombreDeHost(url: String): String? {
    val host = SoloLatinoMarkup.hostOf(url).lowercase()
    for (clave in HOSTS_MIRROR) if (host.contains(clave)) return SoloLatinoMarkup.nombreServidor(clave)
    return null
}

/**
 * Un master y sus variantes (`…/master.m3u8` y `…/index-v1-a1.m3u8`) son el mismo vídeo: se deja
 * uno por carpeta y gana el `master`.
 */
private fun sinVariantes(urls: List<String>): List<String> {
    val porCarpeta = LinkedHashMap<String, String>()
    for (url in urls) {
        val clave = url.substringBefore('?').substringBeforeLast('/')
        val previa = porCarpeta[clave]
        if (previa == null) {
            porCarpeta[clave] = url
        } else if (!esMaster(previa) && esMaster(url)) {
            porCarpeta[clave] = url
        }
    }
    return porCarpeta.values.toList()
}

private fun esMaster(url: String): Boolean {
    val bajo = url.substringBefore('?').lowercase()
    return bajo.endsWith("/master.m3u8") || bajo.endsWith("/master")
}

/** ¿La URL es un HLS? No siempre acaba en `.m3u8` (`/stream/…/master`). */
private fun esHls(url: String): Boolean {
    val bajo = url.substringBefore('?').lowercase()
    // Algunos mirrors sirven el master como `master.txt` o bajo `/hls2/`, `/hls3/`…
    return bajo.contains(".m3u8") || bajo.contains("/stream/") || bajo.endsWith("/master") ||
        bajo.contains("/hls") || bajo.endsWith("/master.txt")
}

private fun streamUtil(url: String, frames: List<String>): Boolean {
    val host = SoloLatinoMarkup.hostOf(url).lowercase()
    if (host.isBlank()) return false
    val ruido = listOf(
        "quickcore", "doubleclick", "googlesyndication", "adservice", "popads",
        "propeller", "onclickads", "adsterra", "exoclick", "juicyads",
    )
    if (ruido.any { host.contains(it) }) return false
    val path = url.substringBefore('?').lowercase()
    if (path.endsWith(".m3u8") || path.contains("/stream/") || path.endsWith("/master") ||
        path.contains("/hls") || path.endsWith("/master.txt") || path.endsWith("/index.m3u8")
    ) return true
    if (path.endsWith(".mp4") || path.endsWith(".webm")) {
        return frames.any { SoloLatinoMarkup.hostOf(it).equals(host, ignoreCase = true) }
    }
    return false
}

/** Un stream visto en la red del WebView (con o sin extensión: `/stream/…/master`). */
private val MEDIA_REGEX = Regex(
    """\.m3u8|/stream/|/master|/hls/|/index\.m3u8|\.mp4(\?|$)""",
    RegexOption.IGNORE_CASE,
)

/** Hosts que nunca son el reproductor (anuncios, fuentes, imágenes, librerías). */
private val HOSTS_RUIDO = listOf(
    "embed69.org", "franecki", "google", "gstatic", "googleapis", "tmdb", "cloudflare",
    "jsdelivr", "jquery", "fontawesome", "bootstrap", "facebook", "doubleclick", "adsterra",
    "histats", "cloudfront.net/cf-fonts", "schema.org", "w3.org",
)

/** URLs de la red que podrían ser la API o el CDN del reproductor. */
private fun candidatosDeRed(urls: List<String>): List<String> = urls.filter { u ->
    val host = SoloLatinoMarkup.hostOf(u)
    host.isNotEmpty() && HOSTS_RUIDO.none { host.contains(it, ignoreCase = true) } &&
        Regex("""/api/|/ajax|/embed|/player|/e/|/v/|/f/|get|token|source""", RegexOption.IGNORE_CASE)
            .containsMatchIn(u)
}.distinct().take(3)

/**
 * Emite los enlaces de una configuración descifrada (`source`, `file`, `direct_access_url`…).
 * La usan embed69 y los espejos de VOE cuando el JSON trae el stream directamente.
 */
internal suspend fun emitirPayload(
    node: JsonNode,
    base: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit,
    nombre: String = "Server",
) {
    for (cap in node.path("captions")) {
        val capUrl = cap.path("file").asText("").trim()
        val label = cap.path("label").asText("Español").trim()
        if (capUrl.startsWith("http")) subtitleCallback(newSubtitleFile(lang = label, url = capUrl))
    }
    val hls = listOf("source", "file", "hls", "src")
        .firstNotNullOfOrNull { k -> node.path(k).asText("").trim().takeIf { it.startsWith("http") } }
    val mp4 = listOf("direct_access_url", "mp4", "url")
        .firstNotNullOfOrNull { k -> node.path(k).asText("").trim().takeIf { it.startsWith("http") } }
        ?.takeIf { it != hls }
    SoloLatinoLog.log("payload: hls=${hls?.take(90)} mp4=${mp4?.take(90)}")
    val headers = mapOf("Referer" to "$base/", "Origin" to base, "User-Agent" to SoloLatinoHttpDefaults.UA)
    if (hls != null) {
        SoloLatinoHls.emitHlsSafely(nombre, nombre, hls, "$base/", headers, callback = callback)
    }
    if (mp4 != null) {
        callback(
            newExtractorLink(nombre, "$nombre MP4", mp4, ExtractorLinkType.VIDEO) {
                this.referer = "$base/"
                this.headers = headers
            },
        )
    }
}

/** Reparte cada URL de reproductor al extractor que le corresponde. */
internal object SoloLatinoExtractorDispatcher {
    private val pelisPlayerExtractor = SoloLatinoPelisPlayerExtractor()
    private val embed69Extractor = SoloLatinoEmbed69Extractor()
    private val voeExtractor = SoloLatinoVoeExtractor()

    /** URLs ya entregadas en esta sesión, para no repetir el mismo enlace con nombres distintos. */
    private val yaEmitidos = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun resetEmision() {
        yaEmitidos.clear()
    }

    /** URLs que ya se están procesando: evita bucles cuando un player se contiene a sí mismo. */
    private val enCurso = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>(),
    )

    suspend fun extract(
        url: String,
        refererPageUrl: String,
        serverLabel: String,
        lang: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val cleanUrl = url.trim()
        val host = SoloLatinoMarkup.hostOf(cleanUrl).removePrefix("www.")
        if (host.isEmpty()) return
        if (!enCurso.add(cleanUrl)) {
            SoloLatinoLog.log("extractor host=$host ya en curso, se evita el bucle")
            return
        }
        try {
            repartir(cleanUrl, host, refererPageUrl, lang, subtitleCallback, callback)
        } finally {
            enCurso.remove(cleanUrl)
        }
    }

    private suspend fun repartir(
        cleanUrl: String,
        host: String,
        refererPageUrl: String,
        lang: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val extractor: ExtractorApi? = when {
            host == "player.pelisserieshoy.com" -> pelisPlayerExtractor
            host == "embed69.org" -> embed69Extractor
            host.contains("voe") || host.contains("avoid") || host.contains("morencius") -> voeExtractor
            else -> null
        }

        SoloLatinoLog.log(
            "extractor host=$host tipo=${extractor?.javaClass?.simpleName ?: "loadExtractor"} " +
                "url=${cleanUrl.take(110)}",
        )
        SoloLatinoRuntime.langActual = lang

        // Los enlaces se acumulan y se emiten al final: renombrarlos exige `newExtractorLink`, que
        // es suspend, y el callback de los extractores no lo es.
        val acumulados = java.util.Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val contar: (ExtractorLink) -> Unit = { link -> acumulados.add(link) }

        withTimeoutOrNull(45_000L) {
            try {
                when (extractor) {
                    null -> loadExtractor(cleanUrl, refererPageUrl, subtitleCallback, contar)
                    else -> extractor.getUrl(cleanUrl, refererPageUrl, subtitleCallback, contar)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Un servidor caído no debe tumbar el resto de opciones.
                SoloLatinoLog.log("extractor host=$host error=${e::class.java.simpleName}: ${e.message?.take(120)}")
            }
        } ?: SoloLatinoLog.log("extractor host=$host agotó el tiempo")

        val idioma = SoloLatinoMarkup.nombreIdioma(lang)
        var emitidos = 0
        for (link in acumulados.toList()) {
            // La misma película con token nuevo es el mismo enlace: se compara la clave del vídeo
            // más la calidad, para no repetir seis veces el mismo mirror.
            val clave = "${SoloLatinoMarkup.claveStream(link.url)}#${link.quality}"
            if (!yaEmitidos.add(clave)) continue
            emitidos++
            callback(etiquetar(link, idioma))
        }
        SoloLatinoLog.log("extractor host=$host terminado enlaces=$emitidos")
    }

    /**
     * Nombre normalizado para la lista: `[Latino] Earnvids · Vidhide · 720p`.
     * Reconstruye el enlace porque `ExtractorLink.name` es de sólo lectura.
     */
    private suspend fun etiquetar(link: ExtractorLink, idioma: String): ExtractorLink {
        var base = link.name.ifBlank { link.source }.trim()
        // La calidad ya la muestra CloudStream en su propia columna: meterla aquí la duplicaba
        // («… · 720p 720p»).
        base = base.replace(Regex("""\s*[·\-]?\s*\d{3,4}p\s*$""", RegexOption.IGNORE_CASE), "").trim()
        // Los enlaces de cada mirror ya vienen con su idioma («[Subtitulada] Vidhide»).
        if (!base.startsWith("[")) {
            if (!base.contains(idioma, ignoreCase = true)) base = "$base · $idioma"
            base = "[$idioma] $base"
        }
        val final = base
        return newExtractorLink(link.source, final, link.url, link.type) {
            referer = link.referer
            quality = link.quality
            headers = link.headers
            extractorData = link.extractorData
            audioTracks = link.audioTracks
        }
    }
}
