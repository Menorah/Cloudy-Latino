package com.sololatino.plugin

/**
 * Modelos de datos del sitio sololatino.net.
 *
 * Estructuras planas, sin dependencias de CloudStream, para que la capa de
 * parseo (Jsoup) sea probable con JUnit en la JVM y reutilizable desde el
 * proveedor.
 */

/** Tarjeta de película/serie tal y como aparece en listados, búsqueda y recomendados. */
data class MediaCard(
    val url: String,
    val title: String,
    val poster: String?,
    val isMovie: Boolean,
    val year: Int? = null,
    /** Valoración en escala 0-10 (6.1 -> 6.1). */
    val rating: Double? = null,
)

/** Episodio dentro de la página de detalle de una serie. */
data class EpisodeCard(
    val url: String,
    val season: Int,
    val episode: Int,
    val name: String?,
    val description: String?,
    val poster: String?,
)

/** Botón de servidor dentro de una página de película o episodio. */
data class ServerButton(
    /** Texto visible del botón ("⭐ Principal", "Servidor 2"...). */
    val label: String,
    /** Grupo de idioma en el que vive el botón ("mx", "sub"...). */
    val lang: String,
    /** Token cifrado de Laravel que hay que canjear en /api/player-url. */
    val token: String,
    /** URL ya resuelta, presente en la mayoría de botones. */
    val resolvedUrl: String,
    /** Tipo de recurso resuelto ("iframe", "mp4", "hls"...). */
    val resolvedType: String,
    /** Endpoint con el que se canjea el token: `/api/player-url` o `/api/player-embed`. */
    val endpoint: String = ENDPOINT_TOKEN,
) {
    companion object {
        const val ENDPOINT_TOKEN = "/api/player-url"
        const val ENDPOINT_EMBED = "/api/player-embed"
    }
}

/** Metadatos comunes de una película o serie. */
data class MediaDetails(
    val url: String,
    val title: String,
    val poster: String?,
    val backdrop: String?,
    val plot: String?,
    val year: Int?,
    /** Valoración en escala 0-10 (7.5/10 -> 7.5). */
    val rating: Double? = null,
    val tags: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val duration: String? = null,
    val related: List<MediaCard> = emptyList(),
)

/** Serie: metadatos + episodios de todas las temporadas. */
data class SeriesDetails(
    val details: MediaDetails,
    val episodes: List<EpisodeCard>,
)

/** Enlace de un reproductor externo descifrado de EMBED69. */
data class Embed69Link(
    /** Idioma del audio ("LAT", "SUB"...). */
    val lang: String,
    /** Nombre del servidor (vidhide, voe, streamwish...). */
    val server: String,
    /** URL del embed, ya descifrada y con el dominio canónico. */
    val url: String,
)

/** Tokens que exige el reproductor de pelisserieshoy.com. */
data class PlayerPlan(
    /** Token de sesión `_t`, caduca con la página. */
    val sessionToken: String,
    /** Identificador del contenido `_qc` (p.ej. "tt31710249-2x05"). */
    val contentId: String,
    /** Token firmado reconstruido a partir de los 4 fragmentos `_qk`. */
    val signedToken: String,
    /** Prueba FNV-1a del token firmado (parámetro `tk`). */
    val proof: String,
) {
    /** Parámetros comunes de toda petición POST /s.php. */
    fun params(origin: String): Map<String, String> = mapOf(
        "tok" to sessionToken,
        "rt" to signedToken,
        "tk" to proof,
        // Origen declarado del iframe: el reproductor se bloquea si no
        // cree estar embebido en sololatino.net.
        "ao" to origin,
    )
}

/** Servidor interno del reproductor pelisserieshoy, agrupado por idioma. */
data class PlayerServer(
    /** Idioma del grupo ("LAT", "SUB"...). */
    val lang: String,
    /** Etiqueta visible del servidor. */
    val label: String,
    /** Identificador que se pasa como parámetro `v` a /s.php. */
    val id: String,
)

/** Resultado de resolver un servidor interno con POST /s.php (a=2). */
data class PlayerResolved(
    /** URL directa del stream (m3u8/mp4) o de un iframe anidado. */
    val url: String,
    /** Firma de la URL, obligatoria para el proxy /p.php. */
    val sig: String,
    /** Tipo de recurso ("mp4", "hls", "iframe"...). */
    val type: String,
)

/** Resultado de la API de sugerencias /api/search/suggest. */
data class SuggestItem(
    val url: String,
    val title: String,
    val poster: String?,
    val year: Int?,
    /** "person" para actores/directores; el resto es contenido reproducible. */
    val type: String,
) {
    val isPerson: Boolean get() = type.equals("person", ignoreCase = true)
}

/** Un enlace de vídeo listo para entregar a CloudStream. */
data class ResolvedVideoLink(
    /** Etiqueta visible ("Latino [Principal]", "SUB [Vidhide]"...). */
    val name: String,
    val url: String,
    /** "mp4" o "m3u8". */
    val kind: String,
    /** Referer obligatorio para reproducir el recurso. */
    val referer: String?,
)
