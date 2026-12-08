package com.menorah.pelisjuanita

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Respaldo sin captcha para los servidores Vidsrc.
 *
 * El reproductor de Vidsrc abre un `multi.html` con ~25 mirrors. Uno de ellos,
 * [primesrc](https://primesrc.me), expone una API JSON abierta que devuelve los mismos
 * ficheros (Filemoon, Voe, Mixdrop, Dood, StreamWish…) con su `key`, sin Turnstile:
 *
 * ```
 * GET https://primesrc.me/api/v1/s?type=movie&tmdb=1629109
 * {"servers":[{"name":"Voe","key":"BVikU","audio_language":"en"}, …]}
 * ```
 *
 * Cada `key` se traduce a la URL del host y se resuelve con el extractor que ya usa la
 * extensión (o el del propio CloudStream). Si no devuelve nada se sigue con el WebView.
 */
internal object PelisJuanitaPrimesrcFallback {

    private const val API = "https://primesrc.me/api/v1/s"
    private const val REFERER = "https://primesrc.me/"

    /** Nombre del host en primesrc → plantilla de URL con la `key`. */
    private val HOSTS = mapOf(
        "filemoon" to "https://filemoon.sx/e/%s",
        "voe" to "https://voe.sx/e/%s",
        "mixdrop" to "https://mixdrop.top/e/%s",
        "streamwish" to "https://streamwish.to/e/%s",
        "streamwish.to" to "https://streamwish.to/e/%s",
        "byse" to "https://bysekoze.com/e/%s",
        "bysekoze" to "https://bysekoze.com/e/%s",
        "lulustream" to "https://luluvdo.com/e/%s",
        "lulu" to "https://luluvdo.com/e/%s",
        "vidhide" to "https://vidhidepro.com/v/%s",
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Mirror(
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("key") val key: String? = null,
        @JsonProperty("audio_language") val audioLanguage: String? = null,
        @JsonProperty("quality") val quality: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Payload(@JsonProperty("servers") val servers: List<Mirror>? = null)

    /** Consulta la API (películas). Devuelve los mirrors con `key` utilizable. */
    suspend fun mirrors(tmdbId: String?, imdbId: String?): List<Mirror> = withContext(Dispatchers.IO) {
        val query = when {
            !tmdbId.isNullOrBlank() -> "type=movie&tmdb=$tmdbId"
            !imdbId.isNullOrBlank() -> "type=movie&imdb=$imdbId"
            else -> return@withContext emptyList()
        }
        val body = runCatching {
            app.get(
                "$API?$query",
                headers = mapOf("Referer" to REFERER, "Origin" to "https://primesrc.me"),
                referer = REFERER,
            ).text
        }.getOrNull() ?: return@withContext emptyList()
        if (!body.contains("\"servers\"")) return@withContext emptyList()
        runCatching {
            PelisJuanitaMarkup.jsonMapper.readValue(body, Payload::class.java).servers.orEmpty()
        }.getOrDefault(emptyList())
            .filter { !it.key.isNullOrBlank() && HOSTS.containsKey(it.name?.lowercase().orEmpty()) }
    }

    /**
     * Intenta resolver los mirrors de primesrc. Devuelve `true` si emitió al menos un enlace.
     */
    suspend fun resolve(
        tmdbId: String?,
        imdbId: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val found = mirrors(tmdbId, imdbId)
        if (found.isEmpty()) {
            PelisJuanitaVidsrcDiag.log("primesrc: sin mirrors para tmdb=$tmdbId imdb=$imdbId")
            return@withContext false
        }
        PelisJuanitaVidsrcDiag.log("primesrc: mirrors=${found.map { it.name }}")
        var emitted = 0
        val sink: (ExtractorLink) -> Unit = { link ->
            emitted++
            callback(link)
        }
        // Presupuesto global corto: si los mirrors no responden, hay que dejar tiempo al WebView.
        val deadline = System.currentTimeMillis() + 18_000L
        for (mirror in found.distinctBy { it.name }) {
            if (emitted > 0) break
            if (System.currentTimeMillis() > deadline) {
                PelisJuanitaVidsrcDiag.log("primesrc: presupuesto agotado")
                break
            }
            val name = mirror.name.orEmpty()
            val key = mirror.key.orEmpty()
            val url = HOSTS[name.lowercase()]?.format(key) ?: continue
            val before = emitted
            withTimeoutOrNull(10_000L) {
                runCatching {
                    when (name.lowercase()) {
                        "filemoon" -> com.lagradost.cloudstream3.extractors.FilemoonV2()
                            .getUrl(url, REFERER, subtitleCallback, sink)
                        "voe" -> PelisJuanitaVoeExtractor
                            .extract(url, REFERER, "Voe", subtitleCallback, sink)
                        "mixdrop" -> PelisJuanitaMixDropTopExtractor()
                            .getUrl(url, REFERER, subtitleCallback, sink)
                        "streamwish", "streamwish.to" -> PelisJuanitaStreamWishExtractor
                            .extract(url, REFERER, "StreamWish", subtitleCallback, sink)
                        "byse", "bysekoze" -> com.lagradost.cloudstream3.extractors.ByseSX()
                            .getUrl(url, REFERER, subtitleCallback, sink)
                        "lulustream", "lulu" -> com.lagradost.cloudstream3.extractors.LuluStream()
                            .getUrl(url, REFERER, subtitleCallback, sink)
                        "vidhide" -> PelisJuanitaVidHideExtractor
                            .extract(url, REFERER, "Vidhide", subtitleCallback, sink)
                    }
                }.onFailure { error ->
                    PelisJuanitaVidsrcDiag.log("primesrc $name falló: ${error.message}")
                }
            }
            PelisJuanitaVidsrcDiag.log(
                "primesrc $name (${url.take(60)}) enlaces=${emitted - before}",
            )
        }
        PelisJuanitaVidsrcDiag.log("primesrc total enlaces=$emitted")
        emitted > 0
    }
}
