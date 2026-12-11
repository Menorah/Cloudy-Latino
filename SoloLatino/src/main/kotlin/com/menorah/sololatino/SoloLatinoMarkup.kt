package com.menorah.sololatino

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Utilidades de parseo y datos de sololatino.net.
 *
 * Toda la estructura aquí fue verificada contra páginas reales del sitio:
 * - Listados: `.card` con `.card__title`, `.card__year`, `.card__badge.badge-{movie,series,anime,dorama}`,
 *   `.card__rating`, `img.card__poster`.
 * - Episodios de una serie: `a.ep-item` con `img.ep-thumb`, `p.ep-num`, `p.font-semibold` (título),
 *   `p.line-clamp-2` (sinopsis) y un `p.text-xs` final con la fecha; todas las temporadas están en el DOM.
 * - Home: `a.ep-card` con `.ep-card__series` y `.ep-card__ep` («T4E2 — Título»).
 * - Reproductores: `[data-lang-group]` > `[data-server-btn]` con `data-player-token` (payload cifrado
 *   de Laravel) y, opcionalmente, `data-resolved-url` inyectado por el JS del sitio.
 * - Paginación: `a[rel=next]` dentro de `nav.pagination`.
 * - Metadatos: JSON-LD (`Movie`/`TVSeries`) en `script[type="application/ld+json"]`, breadcrumb
 *   `nav[aria-label=breadcrumb]` y badge de tipo en `.badge:not(.card__badge)`.
 */
internal object SoloLatinoMarkup {
    const val DEFAULT_MAIN_URL = "https://sololatino.net"

    /** Sal del escudo del render de la API de reproductores (app.js de sololatino.net, `_slP`). */
    const val RENDER_SHIELD_SALT = "sololatino_render_shield_2026"

    /** Marcador de la sección del home con los últimos episodios. */
    const val SECTION_HOME_EPISODES = "@home-episodes"

    val JSON = jacksonObjectMapper()

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** UA de Chrome en Android: la forma del propio dispositivo, para los reproductores. */
    const val UA_MOBILE =
        "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Mobile Safari/537.36"

    val defaultHeaders = mapOf(
        "User-Agent" to UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "es-419,es;q=0.9,en;q=0.8",
        "Upgrade-Insecure-Requests" to "1",
        "sec-ch-ua" to "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\", \"Google Chrome\";v=\"131\"",
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        // Chrome manda siempre `Sec-Fetch-*`; un WAF que las eche en falta responde 403/404.
        "Sec-Fetch-Site" to "none",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-User" to "?1",
        "Sec-Fetch-Dest" to "document",
    )

    /**
     * Cabeceras del `fetch` del sitio (`app.js`): `Sec-Fetch-Site: same-origin` + `Mode: cors` +
     * `Dest: empty` son lo que distingue su XHR de una petición automatizada.
     */
    val apiHeaders = mapOf(
        "Accept-Language" to "es-419,es;q=0.9,en;q=0.8",
        "Priority" to "u=1, i",
        "sec-ch-ua" to "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\", \"Google Chrome\";v=\"131\"",
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        "Sec-Fetch-Site" to "same-origin",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Dest" to "empty",
    )

    /** Cabeceras de una navegación del navegador (seguir un enlace desde la ficha). */
    fun navigationHeaders(crossSite: Boolean = true): Map<String, String> = defaultHeaders + mapOf(
        "Sec-Fetch-Site" to if (crossSite) "cross-site" else "same-origin",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-User" to "?1",
        "Sec-Fetch-Dest" to "document",
    )

    enum class SoloCardKind { MOVIE, SERIES, ANIME, DORAMA }

    data class SoloCard(
        val kind: SoloCardKind,
        val title: String,
        val url: String,
        val posterUrl: String?,
        val year: Int?,
        val rating: Int?,
    )

    data class SoloHomeEpisode(
        val seriesTitle: String,
        val episodeName: String?,
        val url: String,
        val seriesUrl: String,
        val season: Int?,
        val episode: Int?,
        val posterUrl: String?,
    )

    data class SoloEpisode(
        val url: String,
        val season: Int,
        val episode: Int,
        val name: String?,
        val description: String?,
        val posterUrl: String?,
        val date: String?,
    )

    data class SoloPlayerServer(
        val lang: String,
        val label: String,
        val token: String?,
        val resolvedUrl: String?,
        val endpoint: String,
    )

    data class SoloDetail(
        val kind: SoloCardKind,
        val title: String,
        val url: String,
        val posterUrl: String?,
        val backgroundUrl: String?,
        val plot: String?,
        val year: Int?,
        val tags: List<String>,
        val cast: List<String>,
        val rating: Int?,
        val duration: String?,
        val contentRating: String?,
        val showStatusText: String?,
        val episodes: List<SoloEpisode>,
    )

    private val SEASON_EPISODE_URL_REGEX = Regex("""/temporada-(\d+)/episodio-(\d+)""")
    private val BADGE_LABELS = listOf(
        "badge-movie" to SoloCardKind.MOVIE,
        "badge-series" to SoloCardKind.SERIES,
        "badge-anime" to SoloCardKind.ANIME,
        "badge-dorama" to SoloCardKind.DORAMA,
    )
    private val PLAYER_TOKEN_ENDPOINT = "/api/player-url"
    private val PLAYER_EMBED_ENDPOINT = "/api/player-embed"
    private val TRAILER_LABEL_REGEX = Regex("""(?i)trailer|preview|pr[óo]xim|coming""")

    // ------------------------------------------------------------------ URLs

    fun resolveUrl(base: String, url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return trimmed
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
        if (trimmed.startsWith("//")) return "https:$trimmed"
        val origin = Regex("""^(https?://[^/]+)""").find(base.trim())?.groupValues?.getOrNull(1)
        return when {
            trimmed.startsWith("/") && origin != null -> origin + trimmed
            origin != null -> "$origin/$trimmed"
            else -> trimmed
        }
    }

    fun hostOf(url: String): String = runCatching {
        Regex("""^https?://([^/]+)""").find(url.trim())?.groupValues?.getOrNull(1) ?: ""
    }.getOrDefault("")

    fun isEpisodeUrl(url: String): Boolean = SEASON_EPISODE_URL_REGEX.containsMatchIn(url)

    /** Convierte `/serie/x/temporada-1/episodio-2` en `/serie/x` para no repetir peticiones. */
    fun seriesUrlFromEpisodeUrl(url: String): String {
        val m = SEASON_EPISODE_URL_REGEX.find(url) ?: return url
        return url.substring(0, m.range.first)
    }

    private fun Element.absolutizedAttr(attr: String): String {
        val abs = absUrl(attr)
        return abs.ifBlank { attr(attr).orEmpty() }
    }

    // ------------------------------------------------------- Escudo X-SL-Render

    fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * Calcula la cabecera `X-SL-Render` que exige `POST /api/player-url`.
     * Reproduce `_slP(t)` del app.js del sitio: SHA-256 de
     * `<token>:<minuto-epoch>:<sal>` truncado a 16 caracteres hexadecimales,
     * con el minuto calculado sobre la hora del **servidor** (cabecera `Date`).
     */
    fun renderShieldHeader(token: String, epochMinute: Long): String =
        sha256Hex("$token:$epochMinute:$RENDER_SHIELD_SALT").take(16)

    fun epochMinute(nowMs: Long, serverOffsetMs: Long = 0L): Long = (nowMs + serverOffsetMs) / 60_000L

    /** Offset (ms) del reloj del servidor respecto al local, a partir de la cabecera `Date`. */
    fun serverOffsetMs(dateHeader: String?, nowMs: Long = System.currentTimeMillis()): Long? {
        if (dateHeader.isNullOrBlank()) return null
        return runCatching {
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("GMT")
            fmt.parse(dateHeader.trim())?.time?.let { serverDate -> serverDate - nowMs }
        }.getOrNull()
    }

    /**
     * Nombre legible del idioma a partir de los grupos del sitio (`mx`, `es`, `sub`, `en`…).
     * Se usa para que la lista de enlaces diga «Latino», «Subtitulada», etc. y no sólo el mirror.
     */
    fun nombreIdioma(lang: String?): String = when (lang?.trim()?.lowercase()) {
        "mx", "lat", "latino", "latinoamerica" -> "Latino"
        "es", "esp", "castellano", "espanol", "español" -> "Español"
        "sub", "subtitulado", "subtitulada", "vose" -> "Subtitulada"
        "en", "eng", "ingles", "inglés" -> "Inglés"
        "sub-es", "subtitulado-es" -> "Subtitulada"
        else -> lang?.trim()?.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() } ?: "Latino"
    }

    /** Un mirror de embed69 ya descifrado: idioma real, nombre del servidor y su enlace. */
    data class Mirror(val idioma: String, val servidor: String, val url: String)

    private val CHALLENGE_REGEX = Regex("""LINK_CHALLENGE\s*=\s*['"]([^'"]{6,120})['"]""")
    private val SALT_REGEX = Regex("""LINK_SALT\s*=\s*['"]([^'"]{6,120})['"]""")
    private val DATA_LINK_REGEX = Regex("""dataLink\s*=\s*(\[.*?\])\s*;""", RegexOption.DOT_MATCHES_ALL)

    /**
     * Los **todos** los mirrors de una página de embed69: la página lleva `dataLink` con un grupo
     * por idioma (`LAT`, `SUB`) y, dentro, un enlace cifrado por servidor (vidhide/Earnvids, voe,
     * streamwish…). La clave sale de `LINK_CHALLENGE` + `LINK_SALT`, ambas en la misma página.
     *
     * Esto es lo que faltaba: la lista **no** está en el DOM (ni en shadow roots), así que sólo se
     * podía pulsar el mirror que venía seleccionado.
     */
    fun mirrorsDeEmbed69(html: String): List<Mirror> {
        val challenge = CHALLENGE_REGEX.find(html)?.groupValues?.getOrNull(1) ?: return emptyList()
        val salt = SALT_REGEX.find(html)?.groupValues?.getOrNull(1) ?: return emptyList()
        val crudo = DATA_LINK_REGEX.find(html)?.groupValues?.getOrNull(1) ?: return emptyList()
        val clave = SoloLatinoCifrado.claveEmbed69(challenge, salt)
        val raiz = runCatching { JSON.readTree(crudo) }.getOrNull() ?: return emptyList()
        val mirrors = mutableListOf<Mirror>()
        for (grupo in raiz) {
            val idioma = nombreIdioma(grupo.path("video_language").asText(""))
            for (entrada in grupo.path("sortedEmbeds")) {
                if (!entrada.path("type").asText("").equals("video", ignoreCase = true)) continue
                val url = SoloLatinoCifrado.aesCbc(entrada.path("link").asText(""), clave) ?: continue
                if (!url.startsWith("http")) continue
                mirrors += Mirror(idioma, nombreServidor(entrada.path("servername").asText("")), url.trim())
            }
        }
        return mirrors
    }

    /**
     * Clave para reconocer el **mismo vídeo** aunque cambie la URL. Los mirrors dan una dirección
     * nueva en cada intento (token distinto) pero el identificador del archivo no cambia:
     * `…/stream/<token>/<x>/<ts>/<id>/master.m3u8` → `morencius.com/<id>`.
     */
    fun claveStream(url: String?): String {
        val limpia = url?.trim()?.substringBefore('?')?.takeIf { it.isNotBlank() } ?: return ""
        val host = hostOf(limpia).lowercase()
        val partes = limpia.split('/').filter { it.isNotEmpty() }
        val i = partes.indexOfFirst { it.equals("stream", ignoreCase = true) }
        if (i >= 0 && partes.size > i + 4) {
            val id = partes[partes.size - 2]
            if (id.length >= 4 && id.any { it.isDigit() }) return "$host/$id"
        }
        return "$host|${limpia.substringBeforeLast('/')}"
    }

    /**
     * Nombre presentable de un mirror a partir del icono del reproductor (`vidhide`, `voe`,
     * `earnvids`…). Se corrige la caja para que la lista no muestre «vidhide» en minúsculas.
     */
    fun nombreServidor(bruto: String?): String {
        val limpio = bruto?.trim()?.takeIf { it.isNotBlank() } ?: return "Servidor"
        when (limpio.lowercase()) {
            "voe" -> return "VOE"
            "vidhide" -> return "Vidhide"
            "earnvids", "morencius" -> return "Earnvids"
            "streamtape" -> return "Streamtape"
            "filemoon" -> return "Filemoon"
            "doodstream", "dood" -> return "Doodstream"
            "okru", "ok" -> return "OK.ru"
        }
        return limpio.split('-', '_', ' ').joinToString(" ") { parte ->
            parte.replaceFirstChar { it.uppercase() }
        }
    }

    /**
     * Resume una respuesta HTML para las trazas: longitud, `<title>` y si es un reto de Cloudflare.
     * Sirve para distinguir «la página llegó» de «llegó un reto o una página de error».
     */
    fun bodyHint(html: String): String {
        val title = TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)?.trim()?.take(70)
        // Ojo: Cloudflare inyecta `challenge-platform` en páginas normales cacheadas, así que el
        // reto se reconoce por el título o por un cuerpo diminuto, no por ese script.
        val reto = when {
            title != null && listOf("Just a moment", "Attention Required", "Access denied", "Error 10")
                .any { title.contains(it, ignoreCase = true) } -> " reto=cloudflare"
            html.length < 5_000 && html.contains("cf_chl", ignoreCase = true) -> " reto=cf-chl"
            html.length < 2_000 -> " cuerpo-corto"
            else -> ""
        }
        return "title=\"${title.orEmpty()}\"$reto"
    }

    private val TITLE_REGEX =
        Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    /** Laravel guarda el XSRF-TOKEN URL-encoded; la cabecera X-XSRF-TOKEN lleva el valor decodificado. */
    fun decodeXsrfCookie(raw: String?): String? = raw?.takeIf { it.isNotBlank() }?.let {
        runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
    }

    // ------------------------------------------------------------------- cards

    fun kindFromBadgeElement(badge: Element?): SoloCardKind? {
        val classes = badge?.classNames() ?: return null
        for ((cls, kind) in BADGE_LABELS) {
            if (cls in classes) return kind
        }
        return null
    }

    fun parseCards(doc: Document): List<SoloCard> {
        return doc.select(".card").mapNotNull { card ->
            val link = card.selectFirst("a[href]") ?: return@mapNotNull null
            val url = link.absolutizedAttr("href")
            if (url.isBlank()) return@mapNotNull null

            val img = card.selectFirst("img.card__poster") ?: card.selectFirst("img")
            val posterUrl = img?.absolutizedAttr("src")?.ifBlank { img.attr("data-src") }?.ifBlank { null }

            val title = card.selectFirst(".card__title")?.text()?.trim()
                ?: img?.attr("alt")?.trim()
                ?: return@mapNotNull null

            val year = card.selectFirst(".card__year")?.text()?.trim()?.take(4)?.toIntOrNull()
            val rating = card.selectFirst(".card__rating")?.text()
                ?.replace(Regex("""[^\d.,]"""), "")
                ?.replace(',', '.')
                ?.toDoubleOrNull()
                ?.let { (it * 1000).toInt() }

            val kind = kindFromBadgeElement(card.selectFirst(".card__badge"))
                ?: when {
                    "/pelicula/" in url -> SoloCardKind.MOVIE
                    "/serie/" in url -> SoloCardKind.SERIES
                    else -> return@mapNotNull null
                }

            SoloCard(kind, title, url, posterUrl, year, rating)
        }
    }

    fun parseHomeEpisodes(doc: Document): List<SoloHomeEpisode> {
        return doc.select("a.ep-card").mapNotNull { link ->
            val url = link.absolutizedAttr("href")
            val m = SEASON_EPISODE_URL_REGEX.find(url) ?: return@mapNotNull null
            val season = m.groupValues.getOrNull(1)?.toIntOrNull()
            val episode = m.groupValues.getOrNull(2)?.toIntOrNull()

            val seriesTitle = link.selectFirst(".ep-card__series")?.text()?.trim() ?: return@mapNotNull null
            val epText = link.selectFirst(".ep-card__ep")?.text()?.trim()
            val episodeName = epText
                ?.replace(Regex("""^T\d+E\d+\s*(?:—|-|–)?\s*"""), "")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: epText

            val posterUrl = link.selectFirst(".ep-card__thumb img")?.absolutizedAttr("src")?.ifBlank { null }

            SoloHomeEpisode(
                seriesTitle = seriesTitle,
                episodeName = episodeName,
                url = url,
                seriesUrl = seriesUrlFromEpisodeUrl(url),
                season = season,
                episode = episode,
                posterUrl = posterUrl,
            )
        }
    }

    // ---------------------------------------------------------------- detalle

    fun firstJsonLdNode(doc: Document, vararg types: String): JsonNode? {
        for (script in doc.select("""script[type="application/ld+json"]""")) {
            val node = runCatching { JSON.readTree(script.data()) }.getOrNull() ?: continue
            val graph: List<JsonNode> = when {
                node.isArray -> node.toList()
                else -> node.get("@graph")?.toList() ?: listOf(node)
            }
            for (n in graph) {
                val type = n?.get("@type")?.asText() ?: continue
                if (type in types) return n
            }
        }
        return null
    }

    private fun JsonNode.stringOrFirst(): String? = when {
        isNull -> null
        isTextual -> asText()
        isArray -> firstOrNull()?.asText()
        else -> null
    }

    private fun JsonNode.stringList(): List<String> = when {
        isNull -> emptyList()
        isTextual -> listOf(asText())
        isArray -> mapNotNull { runCatching { it.asText() }.getOrNull() }
        else -> emptyList()
    }

    fun kindFromDocument(doc: Document, url: String, cachedKind: SoloCardKind?): SoloCardKind {
        cachedKind?.let { return it }

        // 1) Breadcrumb: el segundo enlace apunta a la sección (Series/Animes/Doramas/Películas).
        val breadcrumbLinks = doc.select("nav[aria-label=breadcrumb] a[href]")
        for (link in breadcrumbLinks) {
            val href = link.absolutizedAttr("href")
            val section = Regex("""/(series|animes|doramas|peliculas)(?:[/?#]|$)""").find(href)?.groupValues?.getOrNull(1)
            when (section) {
                "series" -> return SoloCardKind.SERIES
                "animes" -> return SoloCardKind.ANIME
                "doramas" -> return SoloCardKind.DORAMA
                "peliculas" -> return SoloCardKind.MOVIE
            }
        }

        // 2) Badge de tipo del encabezado del detalle (`.badge` sin `.card__badge`, que es de fichas).
        val headerBadge = doc.selectFirst(".badge:not(.card__badge)")
        kindFromBadgeElement(headerBadge)?.let { return it }

        // 3) Por URL.
        return when {
            "/pelicula/" in url -> SoloCardKind.MOVIE
            else -> SoloCardKind.SERIES
        }
    }

    /** URL de la serie padre desde el breadcrumb de una página de episodio. */
    fun parentSeriesUrl(doc: Document, episodeUrl: String): String? {
        doc.select("nav[aria-label=breadcrumb] a[href]").forEach { link ->
            val href = link.absolutizedAttr("href")
            if ("/serie/" in href && !isEpisodeUrl(href)) return href
        }
        // Respaldo: enlace «Todos los episodios».
        val fallbackLink = doc.selectFirst("a[href*='/serie/']")
        if (fallbackLink != null) {
            val href = fallbackLink.absolutizedAttr("href")
            if ("/serie/" in href && !isEpisodeUrl(href)) return href
        }
        return seriesUrlFromEpisodeUrl(episodeUrl).takeIf { it != episodeUrl }
    }

    fun parseEpisodes(doc: Document): List<SoloEpisode> {
        return doc.select("a.ep-item").mapNotNull { link ->
            val url = link.absolutizedAttr("href")
            val m = SEASON_EPISODE_URL_REGEX.find(url) ?: return@mapNotNull null
            val season = m.groupValues.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
            val episode = m.groupValues.getOrNull(2)?.toIntOrNull()
                ?: link.selectFirst(".ep-num")?.text()?.removePrefix("E")?.trim()?.toIntOrNull()
                ?: return@mapNotNull null

            val name = link.selectFirst("p.font-semibold")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val description = link.selectFirst("p.line-clamp-2")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val date = link.selectFirst("p.text-xs:not(.line-clamp-2)")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val posterUrl = link.selectFirst("img.ep-thumb")?.absolutizedAttr("src")?.ifBlank { null }

            SoloEpisode(url, season, episode, name, description, posterUrl, date)
        }.sortedWith(compareBy({ it.season }, { it.episode }))
    }

    private fun ogContent(doc: Document, property: String): String? =
        doc.selectFirst("""meta[property="$property"]""")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }

    private fun metaContent(doc: Document, name: String): String? =
        doc.selectFirst("""meta[name="$name"]""")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }

    fun parseDetail(doc: Document, url: String, cachedKind: SoloCardKind?): SoloDetail? {
        val jsonLd = firstJsonLdNode(doc, "Movie", "TVSeries")

        val h1 = doc.selectFirst("h1")?.text()?.trim()
        val jsonLdName = jsonLd?.get("name")?.asText()?.trim()
        val ogTitle = ogContent(doc, "og:title")
            ?.replace(Regex("""\s*\|[^|]*$"""), "")
            ?.replace(Regex("""^Ver\s+""", RegexOption.IGNORE_CASE), "")
            ?.replace(Regex("""\s+Online.*$""", RegexOption.IGNORE_CASE), "")
            ?.trim()
        val title = h1?.takeIf { it.isNotEmpty() }
            ?: jsonLdName?.takeIf { it.isNotEmpty() }
            ?: ogTitle?.takeIf { it.isNotEmpty() }
            ?: return null

        val kind = kindFromDocument(doc, url, cachedKind)

        val posterUrl = jsonLd?.get("image")?.stringOrFirst()
            ?: ogContent(doc, "og:image")
            ?: doc.selectFirst("meta[property='og:image']")?.attr("content")
        val backgroundUrl = ogContent(doc, "og:image")

        val plot = jsonLd?.get("description")?.asText()?.trim()
            ?: ogContent(doc, "og:description")
            ?: metaContent(doc, "description")

        val year = jsonLd?.get("datePublished")?.asText()?.take(4)?.toIntOrNull()

        val tags = jsonLd?.get("genre")?.stringList().orEmpty().ifEmpty {
            doc.select(".badge:not(.card__badge)").mapNotNull { it.text().trim().takeIf { t -> t.isNotEmpty() } }
                .filterNot { it.equals("serie", true) || it.equals("película", true) || it.equals("anime", true) || it.equals("dorama", true) }
        }.distinct().take(10)

        val cast = jsonLd?.get("actor")?.mapNotNull { it?.get("name")?.asText() }.orEmpty()
            .filter { it.isNotBlank() }
            .take(10)

        val rating = jsonLd?.get("aggregateRating")?.get("ratingValue")?.asText()?.toDoubleOrNull()
            ?.let { (it * 1000).toInt() }

        val duration = jsonLd?.get("duration")?.asText()?.let { iso ->
            Regex("""PT(?:(\d+)H)?(?:(\d+)M)?""").find(iso)?.let { m ->
                val h = m.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
                val min = m.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
                val total = h * 60 + min
                val hours = total / 60
                val minutes = total % 60
                listOfNotNull(
                    hours.takeIf { it > 0 }?.let { "${it}h" },
                    minutes.takeIf { it > 0 }?.let { "${it}m" },
                ).joinToString(" ").ifEmpty { null }
            }
        } ?: doc.select(".detail-field").firstOrNull {
            it.text().startsWith("Duración", ignoreCase = true)
        }?.ownText()?.trim()

        val contentRating = jsonLd?.get("contentRating")?.asText()
            ?: doc.select(".detail-field").firstOrNull {
                it.text().startsWith("Certificación", ignoreCase = true)
            }?.ownText()?.trim()

        val showStatusText = doc.select(".detail-field").firstOrNull {
            it.text().startsWith("Estado", ignoreCase = true)
        }?.ownText()?.trim()

        val episodes = if (kind == SoloCardKind.MOVIE) {
            emptyList()
        } else {
            parseEpisodes(doc)
        }

        return SoloDetail(
            kind = kind,
            title = title,
            url = url,
            posterUrl = posterUrl,
            backgroundUrl = backgroundUrl,
            plot = plot,
            year = year,
            tags = tags,
            cast = cast,
            rating = rating,
            duration = duration,
            contentRating = contentRating,
            showStatusText = showStatusText,
            episodes = episodes,
        )
    }

    // -------------------------------------------------------------- reproductores

    /**
     * Botones de servidor agrupados por idioma. Cada botón lleva `data-player-token`
     * (payload cifrado) y resuelve con `POST /api/player-url`; el JS del sitio guarda el
     * resultado en `data-resolved-url`, que reutilizamos si el usuario ya resolvió ese
     * episodio en el navegador interno.
     */
    fun parsePlayerServers(doc: Document): List<SoloPlayerServer> {
        val out = mutableListOf<SoloPlayerServer>()

        for (group in doc.select("[data-lang-group]")) {
            val lang = group.attr("data-lang-group").ifBlank { "mx" }
            for (btn in group.select("[data-server-btn]")) {
                val label = btn.text().trim()
                if (label.isEmpty()) continue
                if (TRAILER_LABEL_REGEX.containsMatchIn(label)) continue

                val token = btn.attr("data-player-token").trim().takeIf { it.isNotEmpty() }
                val resolvedUrl = btn.attr("data-resolved-url").trim().takeIf { it.isNotEmpty() }
                if (token == null && resolvedUrl == null) continue

                out += SoloPlayerServer(
                    lang = lang,
                    label = label,
                    token = token,
                    resolvedUrl = resolvedUrl,
                    endpoint = PLAYER_TOKEN_ENDPOINT,
                )
            }
        }

        // Reproductor perezoso (`data-lazy-embed` resuelve con /api/player-embed).
        for (el in doc.select("[data-lazy-embed]")) {
            val token = el.attr("data-lazy-embed").trim()
            if (token.isEmpty()) continue
            out += SoloPlayerServer(
                lang = "mx",
                label = "Principal",
                token = token,
                resolvedUrl = null,
                endpoint = PLAYER_EMBED_ENDPOINT,
            )
        }

        // Red de seguridad: si el sitio ya dejó un reproductor montado en `#player-frame`
        // (o en cualquier iframe de reproductor conocido), se ofrece aunque la API falle.
        val playerHosts = listOf("player.pelisserieshoy.com", "embed69.org", "voe", "caseysee", "avoid")
        for (frame in doc.select("#player-frame iframe[src], iframe[src]")) {
            val src = frame.absolutizedAttr("src")
            if (src.isBlank() || !src.startsWith("http")) continue
            val host = hostOf(src).lowercase()
            if (!playerHosts.any { host.contains(it) }) continue
            if (out.any { it.resolvedUrl == src }) continue
            out += SoloPlayerServer(
                lang = "mx",
                label = "Principal",
                token = null,
                resolvedUrl = src,
                endpoint = PLAYER_EMBED_ENDPOINT,
            )
            break
        }

        return out.distinctBy { it.token ?: it.resolvedUrl ?: it.label }
    }

    // ------------------------------------------------------------------ varios

    /** Token CSRF que Blade deja en la página (`<meta name="csrf-token">`). */
    fun parseCsrfMeta(doc: Document): String? =
        doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.trim()?.ifBlank { null }

    fun hasNextPage(doc: Document): Boolean = doc.selectFirst("a[rel=next]") != null

    // ------------------------------------------------- player pelisserieshoy

    /**
     * El reproductor publica su token de varias formas según la versión del JS
     * (`const _t = '…'`, `window._t`, `data-tok`…). Se prueban todas antes de darse por vencido.
     */
    private val PELIS_TOKEN_REGEXES = listOf(
        Regex("""(?:const|let|var)\s+_t\s*=\s*['"]([^'"]{6,200})['"]"""),
        Regex("""window\._t\s*=\s*['"]([^'"]{6,200})['"]"""),
        Regex("""_t\s*=\s*['"]([^'"]{6,200})['"]"""),
        Regex("""data-tok(?:en)?\s*=\s*['"]([^'"]{6,200})['"]""", RegexOption.IGNORE_CASE),
        Regex("""['"]tok['"]\s*:\s*['"]([^'"]{6,200})['"]"""),
    )

    /** Extrae el token del reproductor de player.pelisserieshoy.com. */
    fun extractPelisToken(html: String): String? {
        for (regex in PELIS_TOKEN_REGEXES) {
            val value = regex.find(html)?.groupValues?.getOrNull(1)?.trim()
            if (!value.isNullOrBlank()) return value
        }
        return null
    }

    /** Parsea la respuesta de `POST /s.php` con `a=1`: `{"s": [["Etiqueta", "url"], ...]}`. */
    fun parsePelisScanServers(jsonText: String): List<Pair<String, String>> = runCatching {
        val node = JSON.readTree(jsonText)
        if (node.path("error").asText("").isNotBlank()) return emptyList()
        val list = when {
            node.path("s").isArray -> node.path("s")
            node.path("servers").isArray -> node.path("servers")
            node.isArray -> node
            else -> return emptyList()
        }
        list.mapNotNull { entry ->
            when {
                entry.isArray && entry.size() >= 2 -> {
                    val label = entry.get(0)?.asText("").orEmpty()
                    val serverUrl = entry.get(1)?.asText("").orEmpty()
                    serverUrl.takeIf { it.startsWith("http") }?.let { label to it }
                }
                entry.isObject -> {
                    val serverUrl = listOf("url", "u", "link", "src")
                        .firstNotNullOfOrNull { key -> entry.path(key).asText("").takeIf { it.startsWith("http") } }
                    val label = listOf("name", "label", "n")
                        .firstNotNullOfOrNull { key -> entry.path(key).asText("").takeIf { it.isNotBlank() } }
                        .orEmpty()
                    serverUrl?.let { label to it }
                }
                entry.isTextual -> entry.asText("").takeIf { it.startsWith("http") }?.let { "" to it }
                else -> null
            }
        }
    }.getOrDefault(emptyList())

    /** Parsea la respuesta de `POST /s.php` con `a=2`: `{"u": "<stream>", "sig": "..."}`. */
    fun parsePelisResolveResponse(jsonText: String): Pair<String, String>? = runCatching {
        val node = JSON.readTree(jsonText)
        if (node.path("error").asText("").isNotBlank()) return null
        val streamUrl = listOf("u", "url", "src", "stream")
            .firstNotNullOfOrNull { key -> node.path(key).asText("").trim().takeIf { it.startsWith("http") } }
            ?: return null
        val sig = listOf("sig", "signature", "s")
            .firstNotNullOfOrNull { key -> node.path(key).asText("").trim().takeIf { it.isNotBlank() } }
            .orEmpty()
        streamUrl to sig
    }.getOrNull()

    /** Construye la URL del proxy del player, tal como hace `playStream` en su JS. */
    fun buildPelisProxyUrl(base: String, streamUrl: String, sig: String): String = buildString {
        append(base.trimEnd('/'))
        append("/p.php?url=")
        append(encodeURIComponent(streamUrl))
        if (sig.isNotEmpty()) {
            append("&sig=")
            append(encodeURIComponent(sig))
        }
    }

    /**
     * Equivalente de `encodeURIComponent` de JavaScript (el player del sitio usa esa
     * función al montar `/p.php?url=...&sig=...`): espacio como `%20`, sin tocar
     * `! ~ * ' ( )`. `URLEncoder.encode` de Java produce `+` para los espacios y
     * escapa `!'()~`, así que se corrige aquí.
     */
    fun encodeURIComponent(input: String): String =
        java.net.URLEncoder.encode(input, "UTF-8")
            .replace("+", "%20")
            .replace("%21", "!")
            .replace("%27", "'")
            .replace("%28", "(")
            .replace("%29", ")")
            .replace("%7E", "~")

    fun isCloudflareChallenge(code: Int, body: String, cfMitigatedHeader: String?): Boolean {
        if (cfMitigatedHeader?.contains("challenge", ignoreCase = true) == true) return true
        if (code !in listOf(403, 429, 503)) return false
        return listOf(
            "just a moment",
            "challenge-platform",
            "cf-browser-verification",
            "attention required",
            "cloudflare ray id",
        ).any { body.contains(it, ignoreCase = true) }
    }
}
