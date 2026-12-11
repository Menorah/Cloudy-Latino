package com.sololatino.plugin

import org.json.JSONArray
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Locale

/**
 * Capa de parseo de sololatino.net (100% Jsoup + org.json, sin CloudStream).
 *
 * Todos los selectores están verificados contra HTML reales del sitio
 * (diciembre de 2026): listados, búsqueda, detalles de película y serie,
 * temporadas/episodios, botones de servidor y API de sugerencias.
 */
object SoloLatinoParser {

    private val YEAR_REGEX = Regex("""\b((?:19|20)\d{2})\b""")
    private val DURATION_REGEX = Regex("""^(?:\d+\s*(?:h|m|min)\s*)+$""")
    private val EPISODE_URL_REGEX = Regex("""/temporada-(\d+)/episodio-(\d+)""")
    private val EP_NUM_REGEX = Regex("""E(\d+)""")
    private val BACKDROP_URL_REGEX = Regex("""url\(['"]?(.*?)['"]?\)""")

    // ------------------------------------------------------------------ cards

    /**
     * Convierte un `div.card` en una tarjeta.
     *
     * Estructura (verificada):
     * ```html
     * <div class="card">
     *   <a href="https://sololatino.net/pelicula/klara-y-el-sol">
     *     <div class="card__poster-wrap">
     *       <img class="card__poster" src="..." alt="Klara y el sol"/>
     *       <span class="badge card__badge badge-movie">Película</span>
     *       <span class="card__rating">★ 6.1</span>
     *     </div>
     *   </a>
     *   <div class="card__info"><p class="card__title">Klara y el sol</p><span>2026</span></div>
     * </div>
     * ```
     */
    fun Element.toMediaCard(): MediaCard? {
        val link = selectFirst("a[href]") ?: return null
        val url = link.attr("abs:href").ifBlank { link.attr("href") }
        if (!url.contains("/pelicula/") && !url.contains("/serie/")) return null
        val title = (selectFirst("p.card__title")?.text()
            ?: selectFirst("img.card__poster")?.attr("alt")
            ?: link.selectFirst("img")?.attr("alt")
            ?: return null).trim()
        val poster = selectFirst("img.card__poster")?.let { firstAttr(it, "src", "data-src") }
        val infoText = selectFirst(".card__info")?.text() ?: text()
        return MediaCard(
            url = url,
            title = title,
            poster = poster,
            isMovie = url.contains("/pelicula/"),
            year = selectFirst("span.card__year")?.text()?.trim()?.toIntOrNull()
                ?: YEAR_REGEX.find(infoText)?.groupValues?.get(1)?.toIntOrNull(),
            rating = selectFirst(".card__rating")?.text()
                ?.replace("★", "")?.trim()?.toDoubleOrNull(),
        )
    }

    /** Tarjetas de una página de listado, búsqueda o recomendados. */
    fun parseCards(html: String): List<MediaCard> =
        Jsoup.parse(html).select("div.card").mapNotNull { it.toMediaCard() }

    /**
     * ¿Hay página siguiente en un listado? El paginador del sitio enlaza
     * `?page=N` y marca el salto con "›" (`/peliculas?page=2`...).
     */
    fun parseHasNext(html: String): Boolean {
        val doc = Jsoup.parse(html)
        return doc.selectFirst("a[href*='page=']:contains(›)") != null ||
            doc.selectFirst("a[rel='next']") != null
    }

    // ---------------------------------------------------------------- details

    /** Extrae los metadatos comunes de la página de una película o serie. */
    fun parseDetails(html: String, url: String): MediaDetails {
        val doc = Jsoup.parse(html)
        val info = doc.selectFirst("div.flex-1.min-w-0")
        val title = (doc.selectFirst("h1")?.text()
            ?: doc.selectFirst("img.w-44")?.attr("alt")
            ?: url.substringAfterLast("/")).trim()
        val poster = doc.selectFirst("img.w-44")?.let { firstAttr(it, "src", "data-src") }
        val backdrop = doc.selectFirst(".detail-hero__bg")?.attr("style")?.let { style ->
            BACKDROP_URL_REGEX.find(style)?.groupValues?.get(1)
        }
        val plot = doc.selectFirst("p.text-sm.leading-relaxed")?.text()?.trim()
        // El año es un <span> suelto del bloque de metadatos ("2026"); el
        // primer div.flex-wrap.items-center trae los logos de plataformas,
        // así que se busca cualquier span que sea exactamente un año.
        val year = info?.select("span")?.firstNotNullOfOrNull { span ->
            span.text().trim().takeIf { YEAR_REGEX.matches(it) }?.toIntOrNull()
        } ?: doc.selectFirst("span.card__year")?.text()?.trim()?.toIntOrNull()

        // Insignia de IMDb: las películas traen "7.5/10" y las series
        // "IMDb 7.2" (valor en span.rating-badge__val). Se normaliza a 0-10.
        val ratingBadge = info?.selectFirst(".rating-badge--imdb")
        val rating = ratingBadge?.text()
            ?.let { Regex("""(\d+(?:\.\d+)?)\s*/\s*10""").find(it)?.groupValues?.get(1)?.toDoubleOrNull() }
            ?: ratingBadge?.selectFirst(".rating-badge__val")?.text()?.trim()?.toDoubleOrNull()
            ?: info?.selectFirst(".rating-badge--tmdb")?.text()
                ?.let { Regex("""(\d+(?:\.\d+)?)""").find(it)?.groupValues?.get(1)?.toDoubleOrNull() }

        // Solo las píldoras de género del bloque de metadatos (el pie de
        // página también enlaza a /genero/, y no debe contaminar la lista).
        val tags = info?.select("a[href*='/genero/']")?.map { it.text().trim() }
            ?.filter { it.isNotBlank() } ?: emptyList()

        val cast = doc.select("a[href*='/persona/'] p.text-xs.font-semibold")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(15)

        val duration = info?.select("div.flex.flex-wrap.items-center span")
            ?.map { it.text().trim() }
            ?.firstOrNull { DURATION_REGEX.matches(it) }

        val related = doc.select("[id*='scroll-related'] div.card")
            .mapNotNull { it.toMediaCard() }

        return MediaDetails(
            url = url,
            title = title,
            poster = poster,
            backdrop = backdrop,
            plot = plot,
            year = year,
            rating = rating,
            tags = tags,
            cast = cast,
            duration = duration,
            related = related,
        )
    }

    /**
     * Episodios de una serie. El sitio publica TODAS las temporadas en la
     * misma página, dentro de paneles `div[data-season-panel]`:
     *
     * ```html
     * <div data-season-panel="2">
     *   <a class="ep-item" href=".../temporada-2/episodio-4">
     *     <img class="ep-thumb" src="..." alt="E4"/>
     *     <p class="ep-num">E4</p>
     *     <p class="text-sm font-semibold text-white leading-tight">Juego de suma cero</p>
     *     <p class="text-xs mt-1 line-clamp-2">Sinopsis...</p>
     *   </a>
     * </div>
     * ```
     */
    fun parseEpisodes(html: String): List<EpisodeCard> {
        val doc = Jsoup.parse(html)
        val episodes = ArrayList<EpisodeCard>()
        for (panel in doc.select("div[data-season-panel]")) {
            val season = panel.attr("data-season-panel").toIntOrNull() ?: continue
            for ((index, ep) in panel.select("a.ep-item").withIndex()) {
                val url = ep.attr("abs:href").ifBlank { ep.attr("href") }
                if (url.isBlank()) continue
                val fromUrl = EPISODE_URL_REGEX.find(url)
                val epNum = ep.selectFirst("p.ep-num")?.text()
                    ?.let { EP_NUM_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull() }
                    ?: fromUrl?.groupValues?.get(2)?.toIntOrNull()
                    ?: (index + 1)
                val seasonNum = fromUrl?.groupValues?.get(1)?.toIntOrNull() ?: season
                episodes.add(
                    EpisodeCard(
                        url = url,
                        season = seasonNum,
                        episode = epNum,
                        name = ep.selectFirst("p.text-sm.font-semibold")?.text()?.trim(),
                        description = ep.selectFirst("p.text-xs.mt-1")?.text()?.trim(),
                        poster = ep.selectFirst("img.ep-thumb")?.let { firstAttr(it, "src", "data-src") },
                    )
                )
            }
        }
        // Orden natural: temporada y episodio ascendentes.
        return episodes.sortedWith(compareBy({ it.season }, { it.episode }))
    }

    // --------------------------------------------------------- server buttons

    /**
     * Botones de servidor de una página de película o episodio, agrupados
     * por idioma. Los botones pueden traer la URL ya resuelta o solo el
     * token cifrado (que hay que canjear en `POST /api/player-url`).
     */
    fun parseServerButtons(html: String): List<ServerButton> {
        return parseServerButtons(html, baseUrl = null)
    }

    /**
     * Botones de servidor de una ficha o episodio.
     *
     * Se aceptan tres formas, porque el sitio las alterna:
     *
     *  1. `[data-lang-group] > [data-server-btn]` con `data-player-token` (se canjea en
     *     `POST /api/player-url`) o ya con `data-resolved-url`.
     *  2. Reproductor perezoso `[data-lazy-embed]`: su valor es el token de `POST /api/player-embed`.
     *  3. Un `iframe` de un reproductor conocido ya montado en la página (red de seguridad para
     *     que el usuario tenga algo aunque la API falle).
     */
    fun parseServerButtons(html: String, baseUrl: String?): List<ServerButton> {
        val doc = Jsoup.parse(html)
        val result = ArrayList<ServerButton>()

        fun add(btn: org.jsoup.nodes.Element, lang: String) {
            val label = btn.text().trim().ifBlank { "Principal" }
            if (TRAILER_REGEX.containsMatchIn(label)) return
            val token = btn.attr("data-player-token").trim()
            val resolvedUrl = btn.attr("data-resolved-url").trim()
            if (token.isBlank() && resolvedUrl.isBlank()) return
            result.add(
                ServerButton(
                    label = label,
                    lang = lang,
                    token = token,
                    resolvedUrl = resolvedUrl,
                    resolvedType = btn.attr("data-resolved-type").trim(),
                ),
            )
        }

        val grupos = doc.select("div[data-lang-group], [data-lang-group]")
        if (grupos.isNotEmpty()) {
            for (grupo in grupos) {
                val lang = grupo.attr("data-lang-group").ifBlank { "mx" }
                grupo.select("[data-server-btn], button.server-btn").forEach { add(it, lang) }
            }
        }
        // Sin grupos, o con botones sueltos fuera de ellos.
        if (result.isEmpty()) {
            doc.select("[data-server-btn], button.server-btn").forEach { add(it, "mx") }
        }

        // Reproductor perezoso: su token se canjea en /api/player-embed.
        for (el in doc.select("[data-lazy-embed]")) {
            val token = el.attr("data-lazy-embed").trim()
            if (token.isBlank()) continue
            result.add(
                ServerButton(
                    label = "Principal",
                    lang = "mx",
                    token = token,
                    resolvedUrl = "",
                    resolvedType = "",
                    endpoint = ServerButton.ENDPOINT_EMBED,
                ),
            )
        }

        // iframe de reproductor conocido ya presente en la página.
        if (result.isEmpty()) {
            for (frame in doc.select("iframe[src]")) {
                val src = frame.attr("abs:src").ifBlank { frame.attr("src") }
                if (!src.startsWith("http")) continue
                val host = runCatching { java.net.URI(src).host?.lowercase() }.getOrNull() ?: continue
                if (PLAYER_HOSTS.none { host.contains(it) }) continue
                result.add(
                    ServerButton(
                        label = "Principal",
                        lang = "mx",
                        token = "",
                        resolvedUrl = src,
                        resolvedType = "iframe",
                        endpoint = ServerButton.ENDPOINT_EMBED,
                    ),
                )
                break
            }
        }

        if (baseUrl != null) {
            // Nada que absolutizar: los botones no traen href, pero se deja el
            // parámetro para no romper llamadas con base.
        }
        return result
    }

    private val TRAILER_REGEX = Regex("""(?i)trailer|preview|pr[óo]xim|coming""")

    private val PLAYER_HOSTS = listOf(
        "player.pelisserieshoy.com", "embed69.org", "voe", "caseysee", "avoid", "streamwish",
        "filemoon", "vidhide",
    )

    // ------------------------------------------------------------- sugerencias

    /**
     * Respuesta de `/api/search/suggest?q=...`: array de objetos con
     * `url`, `title`, `poster`, `year` y `type` ("person" para reparto).
     * Se descartan las personas, que no son reproducibles.
     */
    fun parseSuggest(json: String): List<SuggestItem> {
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val result = ArrayList<SuggestItem>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val item = SuggestItem(
                url = obj.optString("url"),
                title = obj.optString("title"),
                poster = obj.optString("poster").ifBlank { null },
                year = obj.optString("year").takeIf { it.isNotBlank() }?.toIntOrNull(),
                type = obj.optString("type"),
            )
            if (item.url.isNotBlank() && item.title.isNotBlank() && !item.isPerson) {
                result.add(item)
            }
        }
        return result
    }

    // ---------------------------------------------------------------- helpers

    /** Primer atributo no vacío de la lista indicada. */
    private fun firstAttr(el: Element, vararg attrs: String): String? =
        attrs.firstNotNullOfOrNull { el.attr(it).trim().takeIf { v -> v.isNotEmpty() } }

    /** Normaliza un nombre de servidor de la API a algo legible. */
    fun prettyServerName(server: String): String = when (server.lowercase(Locale.ROOT)) {
        "voe" -> "Voe"
        "filemoon" -> "Filemoon"
        "doodstream", "dood" -> "Doodstream"
        "streamwish" -> "Streamwish"
        "vidhide" -> "VidHide"
        "rapidvideo" -> "Rapidvideo"
        "streamtape" -> "Streamtape"
        "streamingembed" -> "VIP"
        else -> server.replaceFirstChar { it.uppercase(Locale.ROOT) }
    }

    /** Etiqueta de idioma legible a partir del grupo del sitio. */
    fun prettyLang(lang: String): String = when (lang.lowercase(Locale.ROOT)) {
        "mx", "lat", "latino" -> "Latino"
        "sub", "subs" -> "Subtitulado"
        "cast" -> "Castellano"
        else -> lang.uppercase(Locale.ROOT)
    }
}
