package com.menorah.hdfull

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.GamoVideo
import com.lagradost.cloudstream3.extractors.Streamplay
import com.lagradost.cloudstream3.extractors.UpstreamExtractor
import com.lagradost.cloudstream3.extractors.Vidmoly
import com.lagradost.cloudstream3.extractors.Vidoza
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.cookies
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.jsoup.Jsoup
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.util.Collections
import java.util.Locale

internal data class HDFullParsedSource(
    val url: String,
    val label: String = "",
    val isM3u8: Boolean = false,
)

/** Un intento de resolución contra un reproductor de la familia PowVideo. */
internal data class HDFullIntento(
    val etiqueta: String,
    val destino: String,
    val campos: Map<String, String>,
)

/** Primer trozo legible de una respuesta, para diagnosticar desde el registro. */
internal fun extractoRespuesta(html: String, maximo: Int = 700): String {
    val sinScripts = html.replace(Regex("""(?is)<script.*?</script>"""), " ")
        .replace(Regex("""(?is)<style.*?</style>"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()
    val base = sinScripts.ifBlank { html.replace(Regex("""\s+"""), " ") }
    return if (base.length <= maximo) base else base.take(maximo) + "…"
}

internal object HDFullHostParsers {
    private val SITEKEY_REGEX = Regex("""sitekey\s*:\s*['"]([A-Za-z0-9_-]{20,})['"]""")
    private val SOURCE_PAIR_REGEX = Regex(
        """\{\s*['"]?file['"]?\s*:\s*['"](https?://[^'"]+)['"](?:\s*,\s*['"]?label['"]?\s*:\s*['"]([^'"]*)['"])?""",
        RegexOption.IGNORE_CASE,
    )
    private val FILE_PROP_REGEX = Regex("""['"]?file['"]?\s*:\s*['"](https?://[^'"]+)['"]""", RegexOption.IGNORE_CASE)
    private val SRC_TAG_REGEX = Regex("""<source[^>]+src=['"](https?://[^'"]+)['"]""", RegexOption.IGNORE_CASE)
    private val M3U8_ANY_REGEX = Regex("""https?://[^\s'"<>\\]+\.m3u8[^\s'"<>\\]*""", RegexOption.IGNORE_CASE)
    private val MP4_ANY_REGEX = Regex("""https?://[^\s'"<>\\]+\.mp4[^\s'"<>\\]*""", RegexOption.IGNORE_CASE)

    private val MIXDROP_WURL_REGEX = Regex("""MDCore\.wurl\s*=\s*['"]([^'"]+)['"]""")
    private val STREAMTAPE_TOKEN_REGEX =
        Regex("""getElementById\(['"](?:robot|bot)link['"]\)\.innerHTML\s*=\s*([^;\n]+);""")
    private val STR_CONCAT_REGEX = Regex("""['"]([^'"]*)['"]""")
    private val SUBSTRING_CALL_REGEX = Regex("""\.substring\(\s*(\d+)\s*\)""")

    fun hostBaseUrl(rawUrl: String, fallback: String): String {
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return fallback
        val scheme = uri.scheme?.takeIf { it.isNotBlank() } ?: "https"
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return fallback
        return "$scheme://$host"
    }

    fun extractRecaptchaSiteKey(html: String): String? =
        SITEKEY_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()

    /** Formulario POST de una página (acción absoluta + campos ocultos con su valor). */
    data class FormData(val action: String, val fields: LinkedHashMap<String, String>)

    /**
     * Primer formulario POST de la página. Los reproductores de la familia
     * PowVideo publican la siguiente petición como un `<form>` con campos
     * ocultos (`op`, `token`, `id`…), así que lo más fiable es **enviar
     * exactamente ese formulario** en vez de adivinar la URL.
     */
    fun firstPostForm(html: String, baseUrl: String): FormData? {
        val doc = runCatching { Jsoup.parse(html, baseUrl) }.getOrNull() ?: return null
        val form = doc.selectFirst("form") ?: return null
        val action = form.attr("abs:action").ifBlank { form.attr("action") }
            .ifBlank { baseUrl }
        val fields = LinkedHashMap<String, String>()
        for (input in form.select("input[name]")) {
            val nombre = input.attr("name").trim()
            if (nombre.isEmpty()) continue
            fields[nombre] = input.attr("value")
        }
        if (fields.isEmpty()) return null
        return FormData(action, fields)
    }

    /** ¿El formulario parece el paso siguiente del reproductor (`op=download1`, `id`, `referer`…)? */
    fun esFormularioDeReproductor(form: FormData): Boolean {
        val claves = form.fields.keys.map { it.lowercase(Locale.ROOT) }
        return claves.any { it == "op" || it == "id" || it == "referer" || it == "hash" }
    }

    fun resolvePowVideoPostUrl(embedUrl: String, replacementSegment: String = "/video-"): String {
        val uri = runCatching { URI(embedUrl) }.getOrNull() ?: return embedUrl.replace("/embed-", replacementSegment)
        val path = uri.rawPath.orEmpty()
        val hasDimensions = Regex("""\w{8,}-\d+x\d+""").containsMatchIn(path)
        val replaced = if (hasDimensions) {
            path.replace(Regex("""/embed-"""), replacementSegment)
        } else {
            val idMatch = Regex("""/(?:embed-)?([A-Za-z0-9]{8,})""").find(path)
            if (idMatch != null) {
                val id = idMatch.groupValues[1]
                "${replacementSegment}$id-920x560.html"
            } else {
                path.replace("/embed-", replacementSegment)
            }
        }
        return "${uri.scheme}://${uri.host}$replaced"
    }

    fun extractMediaSourcesFromScript(rawHtml: String): List<HDFullParsedSource> {
        val expanded = buildString {
            append(rawHtml)
            val unpacked = HDFullJsUnpacker.unpackAll(rawHtml)
            if (unpacked != rawHtml) {
                append('\n').append(unpacked)
            }
        }
        val found = linkedMapOf<String, HDFullParsedSource>()

        for (m in SOURCE_PAIR_REGEX.findAll(expanded)) {
            val url = m.groupValues[1].trim().replace("\\/", "/")
            val label = m.groupValues[2].trim()
            if (url.startsWith("http")) {
                found.putIfAbsent(url, HDFullParsedSource(url, label, ".m3u8" in url.lowercase(Locale.ROOT)))
            }
        }
        for (m in FILE_PROP_REGEX.findAll(expanded)) {
            val url = m.groupValues[1].trim().replace("\\/", "/")
            if (url.startsWith("http")) {
                found.putIfAbsent(url, HDFullParsedSource(url, "", ".m3u8" in url.lowercase(Locale.ROOT)))
            }
        }
        for (m in SRC_TAG_REGEX.findAll(expanded)) {
            val url = m.groupValues[1].trim().replace("\\/", "/")
            if (url.startsWith("http")) {
                found.putIfAbsent(url, HDFullParsedSource(url, "", ".m3u8" in url.lowercase(Locale.ROOT)))
            }
        }
        for (m in M3U8_ANY_REGEX.findAll(expanded)) {
            val url = m.value.trim().replace("\\/", "/")
            found.putIfAbsent(url, HDFullParsedSource(url, "", isM3u8 = true))
        }
        for (m in MP4_ANY_REGEX.findAll(expanded)) {
            val url = m.value.trim().replace("\\/", "/")
            found.putIfAbsent(url, HDFullParsedSource(url, "", isM3u8 = false))
        }

        // Prefer non-sample/non-ad URLs
        return found.values.filterNot {
            val lower = it.url.lowercase(Locale.ROOT)
            "blank.mp4" in lower || "teaser" in lower || "doubleclick" in lower
        }
    }

    fun extractMixDropStream(html: String): String? {
        val expanded = buildString {
            append(html)
            val unpacked = HDFullJsUnpacker.unpackAll(html)
            if (unpacked != html) append('\n').append(unpacked)
        }
        val raw = MIXDROP_WURL_REGEX.find(expanded)?.groupValues?.getOrNull(1)?.trim() ?: return null
        return when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("http") -> raw
            else -> null
        }
    }

    fun extractStreamTapeUrl(html: String): String? {
        val matches = STREAMTAPE_TOKEN_REGEX.findAll(html)
        for (match in matches) {
            val expr = match.groupValues[1]
            val literals = STR_CONCAT_REGEX.findAll(expr).map { it.groupValues[1] }.toList()
            if (literals.isEmpty()) continue
            val joined = buildString {
                for (part in expr.split('+')) {
                    val lit = STR_CONCAT_REGEX.find(part)?.groupValues?.getOrNull(1) ?: continue
                    val subIdx = SUBSTRING_CALL_REGEX.find(part)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    if (subIdx != null && subIdx in 0..lit.length) {
                        append(lit.substring(subIdx))
                    } else {
                        append(lit)
                    }
                }
            }
            val normalized = when {
                joined.startsWith("//") -> "https:$joined"
                joined.startsWith("/") -> "https://streamtape.com$joined"
                joined.startsWith("http") -> joined
                else -> "https://$joined"
            }
            if ("get_video?" in normalized && "id=" in normalized) {
                return normalized
            }
        }
        return null
    }
}

internal suspend fun emitParsedSources(
    sourceName: String,
    sources: List<HDFullParsedSource>,
    referer: String,
    headers: Map<String, String>,
    callback: (ExtractorLink) -> Unit,
) {
    for (src in sources) {
        if (src.isM3u8) {
            val generated = withTimeoutOrNull(5_000L) {
                runCatching {
                    M3u8Helper.generateM3u8(
                        source = sourceName,
                        streamUrl = src.url,
                        referer = referer,
                        headers = headers,
                        name = sourceName,
                    )
                }.getOrElse { emptyList() }
            }.orEmpty()
            if (generated.isNotEmpty()) {
                generated.forEach(callback)
            } else {
                callback(
                    newExtractorLink(sourceName, sourceName, src.url, ExtractorLinkType.M3U8) {
                        this.referer = referer
                        this.headers = headers
                        this.quality = getQualityFromName(src.label)
                    },
                )
            }
        } else {
            callback(
                newExtractorLink(sourceName, sourceName, src.url, ExtractorLinkType.VIDEO) {
                    this.referer = referer
                    this.headers = headers
                    this.quality = getQualityFromName(src.label)
                },
            )
        }
    }
}

internal data class HDFullRespuesta(val code: Int, val texto: String)

/**
 * PowVideo contesta «Retry later..» cuando se le piden demasiados reproductores
 * desde la misma IP. Se recuerda el host unos minutos para no insistir.
 */
internal object HDFullPowderThrottle {
    private const val ESPERA_MS = 15 * 60_000L
    private val limitados = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun estaLimitado(host: String): Boolean {
        val hasta = limitados[host] ?: return false
        if (hasta <= System.currentTimeMillis()) {
            limitados.remove(host)
            return false
        }
        return true
    }

    fun limitar(host: String) {
        limitados[host] = System.currentTimeMillis() + ESPERA_MS
    }
}

open class HDFullPowVideoExtractor : ExtractorApi() {
    override var name = "PowVideo"
    override var mainUrl = "https://powwideo.org"
    override val requiresReferer = true

    protected open val actionReplacement = "/video-"

    /** Clave que publica el propio sitio cuando la página no trae `sitekey`. */
    protected open val fallbackSiteKey = "6LfsXx4TAAAAAG7fRIpL2LpS_NLxj1HBlotEDhT7"

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        for (candidata in variantesDeHost(url)) {
            if (procesar(candidata, referer, subtitleCallback, callback)) return
        }
        loadExtractor(url, referer, subtitleCallback, callback)
    }

    /** PowVideo publica en dos dominios; si uno falla se prueba el otro con el mismo código. */
    private fun variantesDeHost(url: String): List<String> {
        val espejo = when {
            "powwideo" in url -> url.replace("powwideo.org", "powvideo.org")
            "powvideo" in url -> url.replace("powvideo.org", "powwideo.org")
            else -> null
        }
        return listOfNotNull(url, espejo?.takeIf { it != url }).distinct()
    }

    private suspend fun procesar(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val intentoGet = runCatching {
            app.get(
                url,
                referer = referer ?: "${HDFullAuthHelper.DEFAULT_MAIN_URL}/",
                headers = mapOf("User-Agent" to HDFullAuthHelper.DEFAULT_USER_AGENT),
                timeout = 16L,
            )
        }
        val getResp = intentoGet.getOrNull()
        if (getResp == null || !getResp.isSuccessful || getResp.text.isBlank()) {
            val detalle = intentoGet.exceptionOrNull()?.let { "${it::class.java.simpleName}: ${it.message}" }
                ?: "HTTP ${getResp?.code ?: "?"}"
            HDFullLog.w("$name: la página del reproductor no cargó ($url) → $detalle")
            return false
        }

        val resolvedUrl = getResp.url.ifBlank { url }
        val baseHost = HDFullHostParsers.hostBaseUrl(resolvedUrl, mainUrl)
        if (HDFullPowderThrottle.estaLimitado(baseHost)) {
            HDFullLog.w("$name: $baseHost está limitando (Retry later); se omite un rato")
            return false
        }

        val siteKey = HDFullHostParsers.extractRecaptchaSiteKey(getResp.text) ?: fallbackSiteKey
        // La página deja preparadas dos cookies antes de enviar el formulario:
        //   ref_adbl=1                     (publicidad bloqueada)
        //   ref_url=<página que lo incrusta>  (getCalcReferrer())
        // Sin ellas el servidor responde «Retry later».
        val deLaPagina = getResp.cookies.filterValues { it.isNotBlank() }
        val cookiesSitio = LinkedHashMap(deLaPagina).apply {
            put("ref_adbl", "1")
            put("ref_url", codificarComoJs(referer ?: resolvedUrl))
        }
        HDFullLog.d(
            "$name: página OK (${getResp.text.length} B) · cookies=${deLaPagina.keys} · " +
                "ref_url=${cookiesSitio["ref_url"]}",
        )

        val token = HDFullCaptcha.token(resolvedUrl, siteKey, "$baseHost/")
        HDFullLog.d("$name: token=${token.length} car.")
        if (token.isBlank()) {
            HDFullLog.w("$name: sin token de captcha")
            return false
        }

        val headers = mapOf(
            "User-Agent" to HDFullAuthHelper.DEFAULT_USER_AGENT,
            "Referer" to resolvedUrl,
            "Origin" to baseHost,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
            "Accept-Language" to "es-ES,es;q=0.9,en;q=0.8",
            "Cache-Control" to "max-age=0",
            "Upgrade-Insecure-Requests" to "1",
            "Sec-Fetch-Dest" to "document",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "same-origin",
            "Sec-Fetch-User" to "?1",
        )

        // El JS de la página reescribe la acción del formulario:
        //   /embed-<code>-920x560.html  ->  /video-<code>-920x560.html
        // (conserva las dimensiones de la URL, o usa las de la ventana si no las hay).
        val codigo = Regex("""(?:embed|video|player)-([A-Za-z0-9]+)""").find(resolvedUrl)
            ?.groupValues?.getOrNull(1).orEmpty()
        val dimensiones = Regex("""(\d{2,4})x(\d{2,4})""").find(resolvedUrl)
        val ancho = dimensiones?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 920
        val alto = dimensiones?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 560
        val accionReal = if (codigo.isEmpty()) {
            null
        } else {
            "$baseHost$actionReplacement$codigo-${ancho}x$alto.html"
        }

        val formulario = HDFullHostParsers.firstPostForm(getResp.text, resolvedUrl)
        val camposBase = formulario?.fields ?: linkedMapOf("op" to "embed", "token" to "")
        val campos = LinkedHashMap(camposBase).apply {
            put("op", camposBase["op"] ?: "embed")
            put("token", token)
            // Algunos verificadores leen el campo estándar aunque el formulario use `token`.
            put("g-recaptcha-response", token)
        }

        // Dos intentos como mucho: la acción real del formulario y, si falla, la estática.
        val intentos = buildList {
            if (accionReal != null) add(HDFullIntento("acción JS ($accionReal)", accionReal, campos))
            val estatica = formulario?.action?.takeIf { it.startsWith("http") && it != accionReal }
            if (estatica != null) add(HDFullIntento("formulario estático", estatica, campos))
        }

        for (intento in intentos) {
            val respuesta = enviar(intento.destino, resolvedUrl, headers, cookiesSitio, intento.campos)
            if (respuesta == null) continue
            val fuentes = HDFullHostParsers.extractMediaSourcesFromScript(respuesta.texto)
            if (fuentes.isNotEmpty()) {
                HDFullLog.i("$name: ${intento.etiqueta} → ${fuentes.size} fuente(s)")
                emitParsedSources(name, fuentes, "$baseHost/", headers, callback)
                return true
            }
            if (respuesta.texto.contains("Retry later", ignoreCase = true)) {
                HDFullLog.w(
                    "$name: el sitio responde «Retry later» (bloqueo temporal por IP); " +
                        "se deja de intentar con $baseHost 15 minutos",
                )
                HDFullPowderThrottle.limitar(baseHost)
                return false
            }
            HDFullLog.w("$name: ${intento.etiqueta} sin fuentes (HTTP ${respuesta.code}, ${respuesta.texto.length} B)")
            HDFullLog.d("$name: respuesta [${intento.etiqueta}] → ${extractoRespuesta(respuesta.texto)}")
        }

        HDFullLog.w("$name: no se pudo extraer de $url")
        return false
    }

    /** Equivale a `encodeURIComponent`, que es lo que usa jQuery.cookie. */
    private fun codificarComoJs(valor: String): String = buildString {
        for (c in valor) {
            val seguro = c.isLetterOrDigit() || c in "-_.!~*'()"
            if (seguro) append(c) else append("%%%02X".format(c.code))
        }
    }

    private suspend fun enviar(
        destino: String,
        referer: String,
        headers: Map<String, String>,
        cookies: Map<String, String>,
        campos: Map<String, String>,
    ): HDFullRespuesta? {
        val resp = runCatching {
            app.post(
                destino,
                referer = referer,
                headers = headers,
                cookies = cookies,
                data = campos,
                timeout = 16L,
            )
        }.getOrNull()
        if (resp == null || resp.text.isBlank()) {
            HDFullLog.w("$name: POST $destino → ${resp?.code ?: "sin respuesta"}")
            return null
        }
        return HDFullRespuesta(resp.code, resp.text)
    }
}

class HDFullPowVideoOrgExtractor : HDFullPowVideoExtractor() {
    override var name = "PowVideo"
    override var mainUrl = "https://powvideo.org"
}

class HDFullStreamplayExtractor : HDFullPowVideoExtractor() {
    override var name = "Streamplay"
    override var mainUrl = "https://streamplay.to"
    override val actionReplacement = "/player-"
}

open class HDFullVidmolyExtractor : ExtractorApi() {
    override var name = "Vidmoly"
    override var mainUrl = "https://vidmoly.biz"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val fixedUrl = url.replace("/embed-", "/w/").let { candidate ->
            // Vidmoly serves /embed-CODE-WxH.html cleanly too; try original URL first
            url
        }
        val base = HDFullHostParsers.hostBaseUrl(fixedUrl, mainUrl)
        val headers = mapOf(
            "User-Agent" to HDFullAuthHelper.DEFAULT_USER_AGENT,
            "Referer" to (referer ?: "$base/"),
            "Sec-Fetch-Dest" to "iframe",
        )
        val resp = runCatching {
            app.get(fixedUrl, headers = headers, timeout = 15L)
        }.getOrNull() ?: return
        if (!resp.isSuccessful) return
        val parsed = HDFullHostParsers.extractMediaSourcesFromScript(resp.text)
        if (parsed.isNotEmpty()) {
            val streamHeaders = mapOf(
                "User-Agent" to HDFullAuthHelper.DEFAULT_USER_AGENT,
                "Referer" to "$base/",
                "Origin" to base,
            )
            emitParsedSources(name, parsed, "$base/", streamHeaders, callback)
        }
    }
}

class HDFullVidmolyMeExtractor : HDFullVidmolyExtractor() {
    override var mainUrl = "https://vidmoly.me"
}

class HDFullVidmolyToExtractor : HDFullVidmolyExtractor() {
    override var mainUrl = "https://vidmoly.to"
}

open class HDFullMixDropExtractor : ExtractorApi() {
    override var name = "MixDrop"
    override var mainUrl = "https://mixdrop.bz"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val norm = url.replaceFirst("/f/", "/e/")
        val resp = runCatching {
            app.get(
                norm,
                referer = referer,
                headers = mapOf("User-Agent" to HDFullAuthHelper.DEFAULT_USER_AGENT),
                timeout = 15L,
            )
        }.getOrNull() ?: return
        if (!resp.isSuccessful) return
        val base = HDFullHostParsers.hostBaseUrl(resp.url, mainUrl)
        val streamUrl = HDFullHostParsers.extractMixDropStream(resp.text) ?: return
        callback(
            newExtractorLink(name, name, streamUrl, ExtractorLinkType.VIDEO) {
                this.referer = "$base/"
                this.headers = mapOf("Referer" to "$base/")
            },
        )
    }
}

class HDFullMixDropCoExtractor : HDFullMixDropExtractor() {
    override var mainUrl = "https://mixdrop.co"
}

class HDFullMixDropAgExtractor : HDFullMixDropExtractor() {
    override var mainUrl = "https://mixdrop.ag"
}

open class HDFullStreamTapeExtractor : ExtractorApi() {
    override var name = "StreamTape"
    override var mainUrl = "https://streamtape.com"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val resp = runCatching {
            app.get(
                url,
                referer = referer,
                headers = mapOf("User-Agent" to HDFullAuthHelper.DEFAULT_USER_AGENT),
                timeout = 15L,
            )
        }.getOrNull() ?: return
        if (!resp.isSuccessful) return
        val base = HDFullHostParsers.hostBaseUrl(resp.url, mainUrl)
        val streamUrl = HDFullHostParsers.extractStreamTapeUrl(resp.text) ?: return
        callback(
            newExtractorLink(name, name, streamUrl, INFER_TYPE) {
                this.referer = "$base/"
                this.headers = mapOf("Referer" to "$base/", "User-Agent" to HDFullAuthHelper.DEFAULT_USER_AGENT)
            },
        )
    }
}

class HDFullStreamTapeToExtractor : HDFullStreamTapeExtractor() {
    override var mainUrl = "https://streamtape.to"
}

open class HDFullGenericUnpackedExtractor(
    override var name: String,
    override var mainUrl: String,
) : ExtractorApi() {
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val base = HDFullHostParsers.hostBaseUrl(url, mainUrl)
        val resp = runCatching {
            app.get(
                url,
                referer = referer,
                headers = mapOf("User-Agent" to HDFullAuthHelper.DEFAULT_USER_AGENT),
                timeout = 15L,
            )
        }.getOrNull() ?: return
        if (!resp.isSuccessful) return
        val sources = HDFullHostParsers.extractMediaSourcesFromScript(resp.text)
        if (sources.isNotEmpty()) {
            val streamHeaders = mapOf("Referer" to "$base/", "User-Agent" to HDFullAuthHelper.DEFAULT_USER_AGENT)
            emitParsedSources(name, sources, "$base/", streamHeaders, callback)
        }
    }
}

internal object HDFullExtractorDispatcher {
    private val powVideo = HDFullPowVideoExtractor()
    private val streamplayCustom = HDFullStreamplayExtractor()
    private val streamplayUpstream by lazy { Streamplay() }
    private val vidmolyCustom = HDFullVidmolyExtractor()
    private val vidmolyUpstream by lazy { Vidmoly() }
    private val mixDrop = HDFullMixDropExtractor()
    private val streamTape = HDFullStreamTapeExtractor()
    private val vidozaUpstream by lazy { Vidoza() }
    private val gamoUpstream by lazy { GamoVideo() }
    private val upstreamExtractor by lazy { UpstreamExtractor() }
    private val vidozaFallback = HDFullGenericUnpackedExtractor("Vidoza", "https://vidoza.net")
    private val gamoFallback = HDFullGenericUnpackedExtractor("GamoVideo", "https://gamovideo.com")
    private val upstreamFallback = HDFullGenericUnpackedExtractor("Upstream", "https://upstream.to")
    private val cloudvideoFallback = HDFullGenericUnpackedExtractor("Cloudvideo", "https://cloudvideo.tv")

    /**
     * Powder-host (PowVideo/Streamplay) resuelve el enlace con un reto reCAPTCHA en WebView:
     * lanzar diez a la vez bloquea el WebView y todos acaban fallando. Como mucho tres en paralelo.
     */
    private val hostGate = Semaphore(1)

    private suspend fun resolver(
        mirror: HDFullPlayableMirror,
        pageReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        collected: MutableList<ExtractorLink>,
        host: String,
    ) {
        val esPowderHost = "powwideo" in host || "powvideo" in host || "streamplay" in host
        withTimeoutOrNull(if (esPowderHost) 14_000L else 18_000L) {
            try {
                when {
                    "powwideo" in host || "powvideo" in host -> {
                        powVideo.getUrl(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                    }
                    "streamplay" in host -> {
                        // El extractor oficial del app lanza excepción si no obtiene token de captcha:
                        // se aísla para que el nuestro (que prueba más rutas) sí llegue a ejecutarse.
                        runCatching {
                            streamplayUpstream.getUrl(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                        }.onFailure { HDFullLog.d("streamplay oficial: ${it::class.java.simpleName}: ${it.message}") }
                        if (collected.isEmpty()) {
                            streamplayCustom.getUrl(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                        }
                    }
                    "vidmoly" in host -> {
                        runCatching {
                            vidmolyCustom.getUrl(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                        }.onFailure { HDFullLog.d("vidmoly propio: ${it::class.java.simpleName}: ${it.message}") }
                        if (collected.isEmpty()) {
                            runCatching {
                                vidmolyUpstream.getUrl(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                            }
                        }
                    }
                    "mixdrop" in host || "mxdrop" in host -> {
                        mixDrop.getUrl(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                    }
                    "streamtape" in host -> {
                        streamTape.getUrl(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                    }
                    "vidoza" in host || "videzz" in host -> {
                        vidozaUpstream.getUrl(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                        if (collected.isEmpty()) {
                            vidozaFallback.getUrl(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                        }
                    }
                    "gamovideo" in host -> {
                        gamoUpstream.getUrl(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                        if (collected.isEmpty()) {
                            gamoFallback.getUrl(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                        }
                    }
                    "upstream" in host -> {
                        upstreamExtractor.getUrl(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                        if (collected.isEmpty()) {
                            upstreamFallback.getUrl(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                        }
                    }
                    "cloudvideo" in host -> {
                        cloudvideoFallback.getUrl(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                        if (collected.isEmpty()) {
                            loadExtractor(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                        }
                    }
                    else -> {
                        loadExtractor(mirror.embedUrl, pageReferer, subtitleCallback) { collected.add(it) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                HDFullLog.w("espejo $host falló: ${e::class.java.simpleName}: ${e.message}")
            }
        }
    }

    suspend fun extractMirror(
        mirror: HDFullPlayableMirror,
        pageReferer: String,
        deadlineMs: Long,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val host = runCatching { URI(mirror.embedUrl).host.orEmpty().lowercase(Locale.ROOT).removePrefix("www.") }
            .getOrDefault("")
        if (host.isEmpty()) return

        val collected = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val esPowder = "powwideo" in host || "powvideo" in host || "streamplay" in host
        if (esPowder) {
            hostGate.withPermit {
                // Los espejos con captcha se resuelven en serie: si el presupuesto de la
                // carga se agotó se corta aquí en vez de hacer esperar al usuario.
                if (System.currentTimeMillis() >= deadlineMs) {
                    HDFullLog.w("espejo $host omitido: sin presupuesto de tiempo")
                } else {
                    // De uno en uno y con pausa: el sitio corta si se le piden varios reproductores seguidos.
                    delay(1_500L)
                    resolver(mirror, pageReferer, subtitleCallback, collected, host)
                }
            }
        } else {
            resolver(mirror, pageReferer, subtitleCallback, collected, host)
        }

        val snapshotPrevio = synchronized(collected) { collected.size }
        HDFullLog.d(
            "espejo ${mirror.serverName} (${mirror.providerId}) ${mirror.langCode}/${mirror.quality} → $snapshotPrevio enlace(s)",
        )

        val badge = HDFullMarkup.displayLangBadge(mirror.langCode)
        val qSuffix = mirror.quality.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        val snapshot = synchronized(collected) { collected.toList() }
        for (link in snapshot) {
            val baseSource = link.source.ifBlank { mirror.serverName }
            val baseName = link.name.ifBlank { baseSource }
            val taggedName = if (baseName.contains("[$badge]", ignoreCase = true)) {
                baseName
            } else {
                "$baseName [$badge]$qSuffix"
            }
            callback(
                newExtractorLink(
                    source = baseSource,
                    name = taggedName,
                    url = link.url,
                    type = link.type,
                ) {
                    this.referer = link.referer
                    this.quality = link.quality
                    this.headers = link.headers
                    this.extractorData = link.extractorData
                },
            )
        }
    }
}
