package com.sololatino.plugin

import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addDuration
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * Proveedor de sololatino.net para CloudStream.
 *
 * Películas, series, animes y doramas en español latino. El sitio está
 * protegido por Cloudflare (reto "Just a moment..." para huellas no
 * navegadoras), de modo que todas las peticiones usan [CloudflareKiller],
 * que resuelve el reto en un WebView real la primera vez y reutiliza la
 * cookie `cf_clearance` por dominio.
 *
 * Flujo de enlaces (loadLinks):
 *
 *  1. La página del episodio/película trae botones `button.server-btn` por
 *     grupo de idioma (`div[data-lang-group]`): "mx" (latino) y "sub".
 *  2. Cada botón trae la URL resuelta en `data-resolved-url` o un token
 *     Laravel (`data-player-token`) que se canjea en `POST /api/player-url`
 *     con las cabeceras `Origin`, `X-CSRF-TOKEN` y `X-SL-Render`.
 *  3. Servidor principal: player.pelisserieshoy.com (m3u8 por su proxy
 *     `/p.php?url=...&sig=...`). Servidor 2: embed69.org (AES + Anubis)
 *     con los reproductores externos VidHide/Voe/Streamwish/Filemoon.
 */
class SoloLatinoProvider : MainAPI() {

    override var mainUrl = "https://sololatino.net"
    // Nombre distinto al de la extensión original (`SoloLatino`) para poder tener las dos
    // instaladas y comparar sin confundirlas en la lista de proveedores.
    override var name = "SoloLatino 2"
    override var lang = "es"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true

    private val cfKiller = CloudflareKiller()

    /** Páginas principales: listados del sitio + géneros y plataformas. */
    override val mainPage = mainPageOf(
        "peliculas" to "Películas",
        "series" to "Series",
        "animes" to "Animes",
        "doramas" to "Doramas",
        "genero/accion" to "Acción",
        "genero/ciencia-ficcion" to "Ciencia Ficción",
        "genero/terror" to "Terror",
        "genero/animacion" to "Animación",
        "genero/drama" to "Drama",
        "genero/comedia" to "Comedia",
        "red/netflix" to "Netflix",
        "red/disney" to "Disney+",
        "red/hbo-max" to "HBO Max",
        "red/amazon-prime-video" to "Amazon Prime Video",
    )


    // ------------------------------------------------------------------------ red

    /**
     * Descarga una página con las cabeceras de un navegador real y reutiliza la
     * sesión (cookies + desfase de reloj del servidor).
     *
     * Si el WAF devuelve el intersticio «Navegador no compatible detectado»
     * (página de ~8 KB sin tarjetas), se reintenta una vez con UA de Chrome en
     * Android. Ese intersticio era la causa de las secciones del home con 0
     * tarjetas y de las fichas con el título equivocado.
     */
    private suspend fun fetchPagina(url: String): String? {
        val primera = runCatching {
            app.get(
                url,
                headers = SoloLatinoHttp.pageHeaders(),
                interceptor = cfKiller,
                timeout = 30L,
            )
        }.getOrNull() ?: run {
            SoloLatinoLog.w("GET $url: sin respuesta")
            return null
        }
        SoloLatinoSesion.absorb(primera.cookies)
        SoloLatinoSesion.notaFecha(primera.headers["Date"])
        var html = primera.text
        if (!SoloLatinoHttp.esIntersticio(html)) {
            SoloLatinoLog.d("GET $url -> ${primera.code}, ${html.length} B")
            return html
        }

        SoloLatinoLog.w("GET $url: intersticio anti-bot (${html.length} B), reintento con UA de Android")
        val segunda = runCatching {
            app.get(
                url,
                headers = SoloLatinoHttp.pageHeaders(SoloLatinoHttp.UA_ANDROID),
                interceptor = cfKiller,
                timeout = 30L,
            )
        }.getOrNull()
        if (segunda != null) {
            SoloLatinoSesion.absorb(segunda.cookies)
            SoloLatinoSesion.notaFecha(segunda.headers["Date"])
            if (!SoloLatinoHttp.esIntersticio(segunda.text)) html = segunda.text
            else SoloLatinoLog.w("GET $url: el intersticio persiste (${segunda.text.length} B)")
        }
        return html
    }

    // --------------------------------------------------------------- página principal

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val separator = if (request.data.contains('?')) "&" else "?"
        val url = "$mainUrl/${request.data}${separator}page=$page"
        val html = fetchPagina(url)
            ?: throw ErrorLoadingException(
                "No se pudo conectar con sololatino.net (Cloudflare). Si persiste, abre " +
                    "https://sololatino.net/ en el navegador integrado de la app y reintenta.",
            )
        val home = SoloLatinoParser.parseCards(html).map { it.toSearchResponse() }
        SoloLatinoLog.d("home «${request.name}» página $page: ${home.size} tarjetas")
        return newHomePageResponse(request.name, home, SoloLatinoParser.parseHasNext(html))
    }

    // ----------------------------------------------------------------------- búsqueda

    override suspend fun search(query: String): List<SearchResponse>? {
        val encoded = URLEncoder.encode(query, "UTF-8")

        // Ruta 1: página de resultados completa.
        val html = fetchPagina("$mainUrl/buscar?q=$encoded")
        val results = html?.let { SoloLatinoParser.parseCards(it) }.orEmpty()
        if (results.isNotEmpty()) return results.map { it.toSearchResponse() }

        // Ruta 2 (respaldo): API de sugerencias del buscador.
        val suggest = runCatching {
            app.get(
                "$mainUrl/api/search/suggest?q=$encoded",
                headers = mapOf("Accept" to "application/json"),
                interceptor = cfKiller,
            ).text
        }.getOrNull() ?: return emptyList()
        return SoloLatinoParser.parseSuggest(suggest)
            .map { item ->
                MediaCard(
                    url = item.url,
                    title = item.title,
                    poster = item.poster,
                    isMovie = item.url.contains("/pelicula/"),
                    year = item.year,
                )
            }
            .map { it.toSearchResponse() }
    }

    // -------------------------------------------------------------------------- detalle

    override suspend fun load(url: String): LoadResponse? {
        val html = fetchPagina(url)
            ?: throw ErrorLoadingException("No se pudo cargar la página de $url")
        val details = SoloLatinoParser.parseDetails(html, url)
        SoloLatinoLog.d("detalle «${details.title}» (${url.take(90)}) HTML ${html.length} B")

        if (url.contains("/pelicula/")) {
            return newMovieLoadResponse(
                name = details.title,
                url = url,
                type = TvType.Movie,
                dataUrl = url,
            ) {
                this.posterUrl = details.poster
                this.backgroundPosterUrl = details.backdrop ?: details.poster
                this.plot = details.plot
                this.year = details.year
                this.tags = details.tags
                this.score = Score.from10(details.rating)
                this.recommendations = details.related.map { it.toSearchResponse() }
                addActors(details.cast)
                addDuration(details.duration)
            }
        }

        val episodes = SoloLatinoParser.parseEpisodes(html)
        SoloLatinoLog.d("detalle: ${episodes.size} episodios")
        if (episodes.isEmpty()) {
            throw ErrorLoadingException("No se encontraron episodios en la serie")
        }
        return newTvSeriesLoadResponse(
            name = details.title,
            url = url,
            type = TvType.TvSeries,
            episodes = episodes.map { ep ->
                newEpisode(ep.url) {
                    this.name = ep.name
                    this.season = ep.season
                    this.episode = ep.episode
                    this.posterUrl = ep.poster
                    this.description = ep.description
                }
            },
        ) {
            this.posterUrl = details.poster
            this.backgroundPosterUrl = details.backdrop ?: details.poster
            this.plot = details.plot
            this.year = details.year
            this.tags = details.tags
            this.score = Score.from10(details.rating)
            this.recommendations = details.related.map { it.toSearchResponse() }
            addActors(details.cast)
            addDuration(details.duration)
        }
    }

    // --------------------------------------------------------------------- loadLinks

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        SoloLatinoLog.i("loadLinks INICIO $data")
        val html = fetchPagina(data)
        if (html == null) {
            SoloLatinoLog.e("loadLinks: no se pudo descargar la página")
            throw ErrorLoadingException("No se pudo cargar la página de $data")
        }
        SoloLatinoLog.d("loadLinks: HTML de ${html.length} B")
        val csrf = Jsoup.parse(html).selectFirst("meta[name='csrf-token']")?.attr("content")?.trim().orEmpty()
        SoloLatinoLog.d("loadLinks: csrf ${if (csrf.isBlank()) "AUSENTE" else "presente"}")
        val buttons = SoloLatinoParser.parseServerButtons(html, data)
        SoloLatinoLog.i("loadLinks: ${buttons.size} botones button.server-btn")
        if (buttons.isEmpty()) {
            SoloLatinoLog.e("loadLinks: la página no trae botones de servidor")
            throw ErrorLoadingException("La página no ofrece servidores (¿contenido no estrenado?)")
        }

        // Contador + traza de cada enlace publicado, para que el registro diga
        // exactamente cuántos salieron y de dónde.
        val publicados = AtomicInteger(0)
        val publicar: (ExtractorLink) -> Unit = { link ->
            publicados.incrementAndGet()
            SoloLatinoLog.i("enlace #${publicados.get()} «${link.name}» ${link.url.take(160)}")
            callback(link)
        }

        buttons.amap { button ->
            val lang = SoloLatinoParser.prettyLang(button.lang)
            SoloLatinoLog.d(
                "botón «${button.label}» lang=${button.lang} tipo=${button.resolvedType.ifBlank { "-" }} " +
                    "url=${button.resolvedUrl.take(100).ifBlank { "-" }} token=${if (button.token.isBlank()) "no" else "sí"}",
            )
            // 1) URL del servidor: resuelta en el HTML o canjeando el token.
            var serverUrl = button.resolvedUrl
            var serverType = button.resolvedType
            if (serverUrl.isBlank() && button.token.isNotBlank()) {
                runCatching {
                    SoloLatinoResolvers.resolvePlayerToken(
                        button.token, data, csrf, cfKiller, button.endpoint,
                    )
                }.getOrNull()?.let { (u, t) ->
                    serverUrl = u
                    serverType = t
                    SoloLatinoLog.d("token canjeado -> ${u.take(100)} (tipo=$t)")
                } ?: SoloLatinoLog.w("botón «${button.label}»: /api/player-url no devolvió URL")
            }
            if (serverUrl.isBlank()) {
                SoloLatinoLog.w("botón «${button.label}»: sin URL ni token utilizable, se omite")
                return@amap
            }

            when {
                // Reproductor propio del sitio: m3u8 vía su proxy firmado.
                serverUrl.contains("pelisserieshoy.com") -> {
                    val resueltos = runCatching {
                        SoloLatinoResolvers.resolvePelisSeriesHoy(serverUrl, data, cfKiller)
                    }.getOrDefault(emptyList())
                    SoloLatinoLog.i("pelisserieshoy «${button.label}»: ${resueltos.size} enlaces")
                    resueltos.forEach { link -> SoloLatinoResolvers.submitLink(link, publicar) }
                }

                // EMBED69: AES + Anubis, con Voe/VidHide/Streamwish dentro.
                serverUrl.contains("embed69.org") -> {
                    SoloLatinoLog.i("embed69 «${button.label}»: se descifra la lista")
                    resolveEmbed69Servers(serverUrl, data, lang, subtitleCallback, publicar)
                }

                // Enlaces directos que publica el propio sitio.
                serverType.equals("mp4", true) || serverUrl.endsWith(".mp4", true) ->
                    SoloLatinoResolvers.submitLink(
                        ResolvedVideoLink("$lang [${button.label}]", serverUrl, "mp4", referer = data),
                        publicar,
                    )

                serverType.equals("hls", true) || serverType.equals("m3u8", true) ||
                    serverUrl.endsWith(".m3u8", true) ->
                    SoloLatinoResolvers.submitLink(
                        ResolvedVideoLink("$lang [${button.label}]", serverUrl, "m3u8", referer = data),
                        publicar,
                    )

                // Embeds externos desconocidos: extractores de la app como red de seguridad.
                else -> {
                    SoloLatinoLog.d("«${button.label}»: embed externo, se prueban los extractores de la app")
                    SoloLatinoResolvers.submitWithAppExtractors(
                        serverUrl, data, "$lang [${button.label}]",
                        subtitleCallback, publicar,
                    )
                }
            }
        }

        // 2) Respaldo: si el recorrido previsto no publicó nada (markup nuevo,
        //    token caducado, reproductor caído…), se rastrea la página y cada
        //    reproductor en busca de m3u8/mp4 o de embeds reconocibles.
        if (publicados.get() == 0) {
            SoloLatinoLog.w("loadLinks: sin enlaces tras el recorrido principal, pasada de respaldo")
            runCatching {
                SoloLatinoResolvers.respaldoGenerico(
                    html, data, "SoloLatino 2", cfKiller, subtitleCallback, publicar,
                )
            }.onFailure { SoloLatinoLog.e("respaldo falló", it) }
        }

        SoloLatinoLog.i("loadLinks FIN: ${publicados.get()} enlaces publicados")
        return publicados.get() > 0
    }

    /**
     * Descifra la lista de EMBED69 y resuelve cada reproductor externo:
     * familia VidHide/Streamwish/Filemoon con el unpacker propio (los
     * dominios rotados del sitio no los conocen los extractores internos)
     * y el resto vía los extractores de la app.
     */
    private suspend fun resolveEmbed69Servers(
        embed69Url: String,
        pageUrl: String,
        lang: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val html = SoloLatinoResolvers.fetchEmbed69(embed69Url, pageUrl, cfKiller) ?: return
        val embeds = Embed69Solver.parseLinks(html)
        embeds.amap { embed ->
            val name = "$lang · ${SoloLatinoParser.prettyLang(embed.lang)} [${embed.server}]"
            if (SoloLatinoResolvers.isPackedJsHost(embed.url)) {
                // 1) Unpacker propio (funciona con los dominios rotados).
                val stream = runCatching {
                    SoloLatinoResolvers.resolvePackedJs(embed.url, embed69Url, cfKiller)
                }.getOrNull()
                if (stream != null) {
                    SoloLatinoResolvers.submitLink(
                        ResolvedVideoLink(
                            name = name,
                            url = stream,
                            kind = if (stream.substringBefore('?').endsWith(".mp4")) "mp4" else "m3u8",
                            referer = embed.url,
                        ),
                        callback,
                    )
                } else {
                    // 2) Respaldo: extractores internos con dominio canónico.
                    SoloLatinoResolvers.submitWithAppExtractors(
                        Embed69Solver.fixHost(embed.url), embed69Url, name, subtitleCallback, callback,
                    )
                }
            } else {
                // Voe, Dood, Streamtape...: primero el dominio tal cual (el
                // rotado es el válido) y luego el canónico como respaldo.
                val candidates = listOf(embed.url, Embed69Solver.fixHost(embed.url)).distinct()
                for (candidate in candidates) {
                    if (SoloLatinoResolvers.submitWithAppExtractors(
                            candidate, embed69Url, name, subtitleCallback, callback,
                        )
                    ) {
                        break
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------ helpers

    /** Convierte una tarjeta del sitio en respuesta de búsqueda de CloudStream. */
    private fun MediaCard.toSearchResponse(): SearchResponse {
        val type = if (isMovie) TvType.Movie else TvType.TvSeries
        return if (isMovie) {
            newMovieSearchResponse(name = title, url = url, type = type) {
                this.posterUrl = poster
                this.year = year
                this.score = Score.from10(rating)
            }
        } else {
            newTvSeriesSearchResponse(name = title, url = url, type = type) {
                this.posterUrl = poster
                this.year = year
                this.score = Score.from10(rating)
            }
        }
    }
}
