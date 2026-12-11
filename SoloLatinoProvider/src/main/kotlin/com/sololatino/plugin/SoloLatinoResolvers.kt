package com.sololatino.plugin

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.FormBody
import org.jsoup.Jsoup
import java.net.URI

/**
 * Capa de red de la extensión: convierte los enlaces intermedios del sitio
 * (tokens, players, embeds) en enlaces reproducibles concretos.
 *
 * Todas las peticiones pasan por [CloudflareKiller], que resuelve el reto
 * "Just a moment..." de Cloudflare en un WebView real cuando el servidor
 * responde 403/503. Las cookies `cf_clearance` se guardan por dominio.
 */
object SoloLatinoResolvers {

    const val PLAYER_HOST = "https://player.pelisserieshoy.com"

    private val VIDEHIDE_HOSTS = listOf(
        "morencius.com", "minochinos.com", "mivalyo.com", "dinisglows.com",
        "dhtpre.com", "vidhide.com", "vidhidepro.com", "vidhidevip.com",
        "vidhidefs.com", "linevid.com", "vidhideplayer.com",
    )
    private val STREAMWISH_HOSTS = listOf(
        "hglink.to", "swdyu.com", "cybervynx.com", "dumbalag.com",
        "streamwish.to", "swhoi.com", "awish.pro", "streamwishx.net",
    )
    private val FILEMOON_HOSTS = listOf(
        "filemoon.link", "filemoon.sx", "moonplayer.sbs", "kerapoxy.cc",
    )

    /** ¿Es un embed de la familia VidHide/Streamwish/Filemoon (JS empaquetado)? */
    fun isPackedJsHost(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host in VIDEHIDE_HOSTS || host in STREAMWISH_HOSTS || host in FILEMOON_HOSTS
    }

    /** Familia de reproductores gestionada por los extractores internos de la app. */
    fun isBuiltInExtractorHost(url: String): Boolean {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return false
        return host.contains("voe") || host.contains("dood") || host.contains("streamtape") ||
            host.contains("watchsb") || host.contains("lulustream") || host.contains("uqload")
    }

    // -------------------------------------------------------------- /api/player-url

    /** Respuesta de la API de reproductores del sitio. */
    private data class RespuestaApi(
        val url: String?,
        val tipo: String,
        val codigo: Int,
        val cuerpo: String,
    )

    /**
     * Canjea el token de un botón sin URL resuelta contra `POST /api/player-url`
     * (o `/api/player-embed` para el reproductor perezoso).
     *
     * La API exige JSON en el cuerpo (`{"t": ...}`), las cabeceras de un `fetch`
     * del navegador (`Origin`, `Referer`, `X-Requested-With`, `Sec-Fetch-*`), el
     * CSRF de la página (`meta[name=csrf-token]`) **y las cookies de la sesión**
     * (es una ruta de Sanctum), además del escudo `X-SL-Render`
     * (`SHA-256(token + ":" + minuto + ":" + sal)`, 16 hex, ver [SoloLatinoShield]).
     *
     * El minuto del escudo es el del **servidor**: si el móvil va desfasado o el
     * minuto cambia entre la ficha y el POST, la API contesta 404 con
     * `{"message":""}`. Por eso, ante 404 se reintenta con el minuto anterior y
     * el siguiente, y ante 419/401 se olvida el CSRF y se prueba el otro endpoint.
     */
    suspend fun resolvePlayerToken(
        token: String,
        pageUrl: String,
        csrf: String,
        interceptor: CloudflareKiller,
        endpoint: String = ServerButton.ENDPOINT_TOKEN,
    ): Pair<String, String>? {
        val base = SoloLatinoSesion.minutoActual()
        val endpoints = listOf(endpoint, ServerButton.ENDPOINT_EMBED).distinct()
        for (actual in endpoints) {
            for (minuto in longArrayOf(base - 1, base, base + 1)) {
                val respuesta = postPlayerApi(actual, token, pageUrl, csrf, minuto, interceptor)
                    ?: continue
                val url = respuesta.url
                if (url != null) {
                    SoloLatinoLog.i("api $actual -> ${respuesta.codigo} url=${url.take(120)}")
                    return url to respuesta.tipo
                }
                if (respuesta.codigo == 419 || respuesta.codigo == 401) {
                    SoloLatinoLog.w("api $actual -> ${respuesta.codigo} (CSRF/sesión); se olvida el CSRF y se prueba otro endpoint")
                    SoloLatinoSesion.olvidaCsrf()
                    break
                }
            }
        }
        return null
    }

    private suspend fun postPlayerApi(
        endpoint: String,
        token: String,
        pageUrl: String,
        csrf: String,
        minuto: Long,
        interceptor: CloudflareKiller,
    ): RespuestaApi? {
        val cabeceras = SoloLatinoHttp.apiHeaders + buildMap {
            put("Origin", "https://sololatino.net")
            put("Referer", pageUrl)
            put("X-SL-Render", SoloLatinoShield.render(token, minuto * 60_000L))
            if (csrf.isNotBlank()) put("X-CSRF-TOKEN", csrf)
        }
        val sesion = SoloLatinoSesion.cookies()
        val respuesta = runCatching {
            app.post(
                "https://sololatino.net$endpoint",
                headers = cabeceras,
                cookies = sesion,
                referer = pageUrl,
                // JSON y no form-data: los tokens base64 llevan '+' y '=' y la
                // codificación de formulario los corrompería.
                json = mapOf("t" to token),
                interceptor = interceptor,
                timeout = 20L,
            )
        }.getOrNull() ?: run {
            SoloLatinoLog.w("api $endpoint minuto=$minuto: sin respuesta (red)")
            return null
        }

        SoloLatinoSesion.notaFecha(respuesta.headers["Date"])
        SoloLatinoSesion.absorb(respuesta.cookies)
        val cuerpo = respuesta.text
        SoloLatinoLog.d(
            "api $endpoint minuto=$minuto -> ${respuesta.code} cookies=${sesion.size} " +
                "body=${cuerpo.take(160).replace("\n", " ")}",
        )
        if (!respuesta.isSuccessful) return RespuestaApi(null, "", respuesta.code, cuerpo)

        val json = runCatching { org.json.JSONObject(cuerpo) }.getOrNull()
            ?: return RespuestaApi(null, "", respuesta.code, cuerpo)
        val url = listOf("url", "player_url", "embed_url", "src")
            .map { json.optString(it) }
            .firstOrNull { it.startsWith("http") }
        return RespuestaApi(url, json.optString("type"), respuesta.code, cuerpo)
    }

    // --------------------------------------------------------------- pelisserieshoy

    /**
     * Resuelve el reproductor propio del sitio y devuelve sus streams
     * (latino y subtitulado, según disponibilidad) a través del proxy
     * `/p.php?url=...&sig=...`, que es la única vía que acepta peticiones
     * externas de las URLs firmadas.
     */
    suspend fun resolvePelisSeriesHoy(
        playerUrl: String,
        pageUrl: String,
        interceptor: CloudflareKiller,
    ): List<ResolvedVideoLink> {
        // La página del reproductor solo se sirve si va embebida (Referer).
        val playerHtml = runCatching {
            app.get(
                playerUrl,
                referer = pageUrl,
                headers = mapOf(
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                ),
                interceptor = interceptor,
            ).text
        }.getOrNull() ?: run {
            SoloLatinoLog.w("pelisserieshoy: no se pudo descargar el reproductor")
            return emptyList()
        }
        SoloLatinoLog.d("pelisserieshoy: HTML del reproductor ${playerHtml.length} B")

        val plan = PlayerPlanSolver.parsePlan(playerHtml)
            ?: run {
                SoloLatinoLog.w("pelisserieshoy: no se encontró el plan (_t/_qc/_qk) en el HTML")
                return emptyList()
            }
        val common = plan.params("https://sololatino.net")
        val postHeaders = PlayerPlanSolver.postHeaders(playerUrl)

        // 1) Lista de servidores por idioma.
        val listJson = runCatching {
            app.post(
                "$PLAYER_HOST/s.php",
                headers = postHeaders,
                requestBody = formBody(common + mapOf("a" to "1")),
                interceptor = interceptor,
            ).text
        }.getOrNull() ?: return emptyList()
        val servers = PlayerPlanSolver.parseServerList(listJson)
        SoloLatinoLog.d("pelisserieshoy: /s.php a=1 -> ${servers.size} servidores (${listJson.take(120)})")
        if (servers.isEmpty()) return emptyList()

        // 2) Marca de reproducción (opcional: un fallo aquí no es grave).
        runCatching {
            app.post(
                "$PLAYER_HOST/s.php",
                headers = postHeaders,
                requestBody = formBody(common + mapOf("a" to "click", "ts" to "1")),
                interceptor = interceptor,
            )
        }

        val links = LinkedHashMap<String, ResolvedVideoLink>()
        for (server in servers) {
            // 3) Resuelve cada servidor. El reproductor limita el ritmo de
            //    peticiones, así que cada fallo solo descarta ese servidor.
            val resolvedJson = runCatching {
                app.post(
                    "$PLAYER_HOST/s.php",
                    headers = postHeaders,
                    requestBody = formBody(common + mapOf("a" to "2", "v" to server.id)),
                    interceptor = interceptor,
                ).text
            }.getOrNull() ?: continue
            val resolved = PlayerPlanSolver.parseResolved(resolvedJson)
            if (resolved == null) {
                SoloLatinoLog.w("pelisserieshoy: servidor ${server.id} sin resolver (${resolvedJson.take(100)})")
                continue
            }

            val lang = SoloLatinoParser.prettyLang(server.lang)
            val name = "$lang [${server.label}]"
            when {
                // Video mp4 directo.
                resolved.type.equals("mp4", true) || resolved.url.endsWith(".mp4", ignoreCase = true) ->
                    links.putIfAbsent(resolved.url, ResolvedVideoLink(name, resolved.url, "mp4", referer = playerUrl))

                // Iframe anidado (reproductor externo dentro del propio player).
                resolved.type.equals("iframe", true) && resolved.url.startsWith("http") ->
                    links.putIfAbsent(resolved.url, ResolvedVideoLink(name, resolved.url, "embed", referer = playerUrl))

                // m3u8 firmado: se reproduce por el proxy del reproductor
                // (/p.php?url=...&sig=...); la URL directa rechaza peticiones.
                resolved.url.startsWith("http") -> {
                    val playable = if (resolved.sig.isNotBlank()) {
                        PlayerPlanSolver.proxyUrl(PLAYER_HOST, resolved)
                    } else {
                        resolved.url
                    }
                    links.putIfAbsent(
                        playable,
                        ResolvedVideoLink(name, playable, "m3u8", referer = playerUrl),
                    )
                }
            }
        }
        SoloLatinoLog.d("pelisserieshoy: ${links.size} enlaces (contentId=${plan.contentId})")
        return links.values.toList()
    }

    // ------------------------------------------------------------------ embed69

    /**
     * Descarga la página de EMBED69 resolviendo, si aparece, el reto de
     * Anubis (proof of work SHA-256). Devuelve el HTML crudo con
     * `dataLink` listo para [Embed69Solver.parseLinks].
     */
    suspend fun fetchEmbed69(url: String, referer: String?, interceptor: CloudflareKiller): String? {
        val first = runCatching {
            app.get(
                url,
                referer = referer,
                headers = mapOf(
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                ),
                interceptor = interceptor,
            )
        }.getOrNull() ?: return null
        var text = first.text
        var cookies = parseCookies(first.headers.values("Set-Cookie"))
        val challenge = Embed69Solver.parseAnubisChallenge(text) ?: return text

        // Resuelve el proof of work y repite con la cookie de Anubis.
        val solved = Embed69Solver.solveAnubis(challenge.randomData, challenge.difficulty)
        val origin = runCatching {
            val uri = URI(url)
            "${uri.scheme}://${uri.authority}"
        }.getOrDefault(url.substringBeforeLast('/'))
        val redirect = runCatching {
            val uri = URI(url)
            uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")
        }.getOrDefault("")
        val passUrl = Embed69Solver.anubisPassUrl(
            origin, challenge.id, solved.first, solved.second, redirect, elapsed = 1500,
        )
        val passed = runCatching {
            app.get(
                passUrl,
                referer = referer,
                cookies = cookies,
                allowRedirects = false,
                interceptor = interceptor,
            )
        }.getOrNull()
        val newCookies = parseCookies(passed?.headers?.values("Set-Cookie") ?: emptyList())
        if (newCookies.isEmpty()) return text
        cookies = cookies + newCookies
        val second = runCatching {
            app.get(
                url,
                referer = referer,
                cookies = cookies,
                headers = mapOf(
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                ),
                interceptor = interceptor,
            )
        }.getOrNull() ?: return text
        text = second.text
        return text
    }

    // ------------------------------------------------------------- packed JS (VidHide)

    /**
     * Extrae el stream de un reproductor de la familia VidHide/Streamwish/
     * Filemoon desempaquetando su JavaScript (`eval(function(p,a,c,k,e,d)`).
     *
     * Se prueban, en orden: `var links` (hls2/hls3/hls4), el patrón genérico
     * `file:"...m3u8"` y cualquier URL m3u8/mp4 del JS descomprimido.
     */
    suspend fun resolvePackedJs(
        embedUrl: String,
        referer: String?,
        interceptor: CloudflareKiller,
    ): String? {
        val html = runCatching {
            app.get(
                embedUrl,
                referer = referer ?: embedUrl,
                headers = mapOf(
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                ),
                interceptor = interceptor,
            ).text
        }.getOrNull() ?: return null

        // 1) Cadena propia de VidHide (hls2/hls3/hls4).
        SoloLatinoLog.d("packed-js: HTML de $embedUrl = ${html.length} B")
        VidHideUnpacker.extractStreamUrl(html, embedUrl)?.let { stream ->
            SoloLatinoLog.d("packed-js: stream propio -> ${stream.take(120)}")
            return stream
        }

        // 2) Patrón genérico en el JS descomprimido (Streamwish/Filemoon).
        val unpacked = VidHideUnpacker.unpack(html)
        if (unpacked == null) {
            SoloLatinoLog.w("packed-js: no se pudo desempaquetar el JS de $embedUrl")
            return null
        }
        Regex("""(?:file|src)\s*:\s*["']((?:https?:)?//[^"'\s]+\.(?:m3u8|mp4)[^"'\s]*)["']""")
            .find(unpacked)?.groupValues?.get(1)?.let { raw ->
                val absolute = when {
                    raw.startsWith("//") -> "https:$raw"
                    raw.startsWith("/") -> runCatching {
                        val uri = URI(embedUrl)
                        "${uri.scheme}://${uri.authority}$raw"
                    }.getOrDefault(raw)
                    else -> raw
                }
                return absolute
            }
        SoloLatinoLog.w("packed-js: JS desempaquetado sin m3u8/mp4 en $embedUrl")
        return null
    }

    // ------------------------------------------------------------------- respaldo

    private val MEDIA_URL = Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")

    /**
     * Pasada de respaldo cuando el flujo previsto no publicó ningún enlace:
     * rastrea el HTML de la página (iframes, `<video>`/`<source>` y URLs sueltas
     * en el JS) y publica lo que encuentre, dejando que los extractores de la
     * app prueben con los embeds desconocidos.
     */
    suspend fun respaldoGenerico(
        pageHtml: String,
        pageUrl: String,
        name: String,
        interceptor: CloudflareKiller,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val candidatos = LinkedHashSet<String>()
        val doc = runCatching { Jsoup.parse(pageHtml, pageUrl) }.getOrNull()
        doc?.select("iframe[src], iframe[data-src]")?.forEach { frame ->
            val src = frame.attr("abs:src").ifBlank { frame.attr("abs:data-src") }
            if (src.startsWith("http")) candidatos.add(src)
        }
        doc?.select("video[src], source[src]")?.forEach { media ->
            val src = media.attr("abs:src")
            if (src.startsWith("http")) candidatos.add(src)
        }
        MEDIA_URL.findAll(pageHtml).forEach { candidatos.add(it.value) }
        SoloLatinoLog.i("respaldo: ${candidatos.size} candidatos (iframes, video/source y URLs sueltas)")

        for (candidato in candidatos) {
            val ruta = candidato.substringBefore('?')
            runCatching {
                when {
                    ruta.endsWith(".m3u8") -> {
                        SoloLatinoLog.d("respaldo: m3u8 $candidato")
                        submitLink(
                            ResolvedVideoLink("$name [respaldo]", candidato, "m3u8", referer = pageUrl),
                            callback,
                        )
                    }

                    ruta.endsWith(".mp4") -> {
                        SoloLatinoLog.d("respaldo: mp4 $candidato")
                        submitLink(
                            ResolvedVideoLink("$name [respaldo]", candidato, "mp4", referer = pageUrl),
                            callback,
                        )
                    }

                    else -> {
                        val extraido = submitWithAppExtractors(
                            candidato, pageUrl, "$name [respaldo]", subtitleCallback, callback,
                        )
                        SoloLatinoLog.d("respaldo: ${if (extraido) "OK" else "sin extractor"} para $candidato")
                    }
                }
            }.onFailure { SoloLatinoLog.e("respaldo: fallo con $candidato", it) }
        }
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Cuerpo `application/x-www-form-urlencoded` construido con
     * [FormBody.Builder.add], que codifica correctamente los valores (a
     * diferencia de `data`/`addEncoded`, que corrompería tokens con '+').
     */
    private fun formBody(data: Map<String, String>): okhttp3.RequestBody =
        FormBody.Builder().apply {
            data.forEach { (key, value) -> add(key, value) }
        }.build()

    private fun parseCookies(setCookies: List<String>): Map<String, String> =
        setCookies.mapNotNull { cookie ->
            val pair = cookie.substringBefore(";").trim()
            val index = pair.indexOf("=")
            if (index <= 0) null else pair.substring(0, index) to pair.substring(index + 1)
        }.toMap()

    /** Publica un enlace en CloudStream con el tipo correcto según la URL. */
    suspend fun submitLink(
        link: ResolvedVideoLink,
        callback: (ExtractorLink) -> Unit,
    ) {
        val type = when {
            link.kind == "mp4" || link.url.endsWith(".mp4", ignoreCase = true) ->
                ExtractorLinkType.VIDEO
            link.kind == "embed" -> null // INFER: que la app lo deduzca
            else -> ExtractorLinkType.M3U8
        }
        callback.invoke(
            newExtractorLink(
                source = "SoloLatino",
                name = link.name,
                url = link.url,
                type = type,
            ) {
                this.referer = link.referer ?: url
            }
        )
    }

    /** Publica un embed externo dejando que la app intente sus extractores. */
    suspend fun submitWithAppExtractors(
        url: String,
        referer: String?,
        name: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean =
        loadExtractor(url, referer, subtitleCallback) { extracted ->
            // El callback de loadExtractor no es suspend, así que el enlace
            // renombrado se construye con el constructor directo.
            // Renombra el enlace para conservar el idioma detectado en el sitio.
            val prettyName =
                if (extracted.name.isNullOrBlank()) name else "$name — ${extracted.name}"
            @Suppress("DEPRECATION_WARNING")
            callback.invoke(
                ExtractorLink(
                    source = extracted.source,
                    name = prettyName,
                    url = extracted.url,
                    referer = extracted.referer,
                    quality = extracted.quality,
                    headers = extracted.headers,
                    extractorData = extracted.extractorData,
                    type = extracted.type,
                )
            )
        }
}
