package com.sololatino.plugin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pruebas del parseo de páginas de detalle (película y serie), episodios
 * y botones de servidor contra HTML real del sitio.
 */
class SoloLatinoParserDetailsTest {

    @Test
    fun `detalle de pelicula Clayface extrae metadatos`() {
        val url = "https://sololatino.net/pelicula/clayface"
        val details = SoloLatinoParser.parseDetails(TestFixtures.read("movie_clayface.html"), url)

        assertEquals("Clayface", details.title)
        assertEquals(2026, details.year, "El año viene del bloque de metadatos")
        assertEquals(7.5, details.rating, "La insignia IMDb dice 7.5/10")
        assertEquals("1h 49m", details.duration, "La duración es '1h 49m'")
        assertTrue(details.plot.orEmpty().startsWith("Para mantener su relevancia"), "Sinopsis correcta")
        assertTrue(details.tags.isNotEmpty(), "Tiene géneros propios (no los del pie)")
        assertEquals(listOf("Terror", "Ciencia Ficción", "Suspense"), details.tags)
        assertNotNull(details.poster, "Póster en img.w-44")
        assertTrue(
            details.backdrop.orEmpty().startsWith("https://image.tmdb.org/"),
            "El fondo hero viene de .detail-hero__bg",
        )
        assertTrue(details.related.size >= 10, "Clayface tiene relacionadas")
        assertTrue(details.cast.isNotEmpty(), "Hay reparto en a[href*=/persona/]")
    }

    @Test
    fun `detalle de pelicula Spider-Man extrae metadatos`() {
        val details = SoloLatinoParser.parseDetails(
            TestFixtures.read("movie_spiderman.html"),
            "https://sololatino.net/pelicula/spider-man-un-nuevo-dia",
        )
        assertEquals("Spider-Man: Un nuevo día", details.title)
        assertEquals(2026, details.year)
        assertTrue(details.plot.orEmpty().isNotBlank())
    }

    @Test
    fun `detalle de serie Stick extrae metadatos y episodios`() {
        val html = TestFixtures.read("series_stick.html")
        val url = "https://sololatino.net/serie/stick-el-swing-perfecto"
        val details = SoloLatinoParser.parseDetails(html, url)

        assertEquals("Stick: El swing perfecto", details.title)
        assertEquals(2025, details.year)
        assertEquals(7.2, details.rating, "IMDb 7.2 (badge rating-badge__val) en la serie")

        val episodes = SoloLatinoParser.parseEpisodes(html)
        assertEquals(17, episodes.size, "T1 (10) + T2 (7) episodios")

        val first = episodes.first()
        assertEquals(1, first.season)
        assertEquals(1, first.episode)
        assertEquals("Piloto", first.name)
        assertEquals(
            "https://sololatino.net/serie/stick-el-swing-perfecto/temporada-1/episodio-1",
            first.url,
        )
        assertNotNull(first.description, "El episodio tiene sinopsis")
        assertNotNull(first.poster, "El episodio tiene miniatura ep-thumb")

        // T2 tiene 7 episodios y numeración consecutiva.
        val season2 = episodes.filter { it.season == 2 }
        assertEquals(7, season2.size)
        assertEquals((1..7).toList(), season2.map { it.episode })
        assertEquals("Sirens in Soft Spikes", season2.first().name)
    }

    @Test
    fun `botones de servidor del episodio Stick`() {
        val buttons = SoloLatinoParser.parseServerButtons(TestFixtures.read("episode_stick.html"))
        assertEquals(2, buttons.size, "Episodio con Principal y Servidor 2")

        val principal = buttons.first()
        assertEquals("mx", principal.lang, "El grupo de idioma es mx (latino)")
        assertTrue(principal.label.contains("Principal"), "El primer botón es el Principal")
        assertTrue(principal.resolvedUrl.startsWith("https://player.pelisserieshoy.com/f/tt31710249-2x05"))
        assertEquals("iframe", principal.resolvedType)
        assertTrue(principal.token.isNotBlank(), "Trae data-player-token")

        val second = buttons[1]
        assertEquals("https://embed69.org/f/tt31710249-2x05", second.resolvedUrl)
        assertTrue(second.label.contains("Servidor 2"))
    }

    @Test
    fun `botones de servidor de peliculas`() {
        // Clayface: Principal resuelto + Servidor 2 solo con token.
        val clayface = SoloLatinoParser.parseServerButtons(TestFixtures.read("movie_clayface.html"))
        assertTrue(clayface.isNotEmpty())
        assertTrue(clayface.any { it.resolvedUrl.contains("pelisserieshoy") })
        assertTrue(clayface.any { it.resolvedUrl.isBlank() && it.token.isNotBlank() }, "Servidor 2 solo con token")

        // Spider-Man: los dos botones traen URL resuelta.
        val spiderman = SoloLatinoParser.parseServerButtons(TestFixtures.read("movie_spiderman.html"))
        assertEquals(2, spiderman.size)
        assertTrue(spiderman.all { it.resolvedUrl.isNotBlank() })
        assertTrue(spiderman.any { it.resolvedUrl.contains("embed69.org") })
    }

    @Test
    fun `api de sugerencias filtra personas`() {
        val items = SoloLatinoParser.parseSuggest(TestFixtures.read("suggest.json"))
        assertEquals(2, items.size, "La persona (type=person) se descarta")
        assertTrue(items.none { it.isPerson })
        assertEquals("Spider-Man: Un nuevo día", items.first().title)
        assertEquals(2026, items.first().year)
        assertEquals(
            "https://sololatino.net/serie/stick-el-swing-perfecto",
            items[1].url,
        )
    }

    @Test
    fun `json de sugerencias invalido devuelve vacio`() {
        assertTrue(SoloLatinoParser.parseSuggest("no-es-json").isEmpty())
        assertTrue(SoloLatinoParser.parseSuggest("").isEmpty())
    }

    @Test
    fun `detalle sin bloque de metadatos no revienta`() {
        val minimal = "<html><body><h1>Solo título</h1></body></html>"
        val details = SoloLatinoParser.parseDetails(minimal, "https://sololatino.net/pelicula/x")
        assertEquals("Solo título", details.title)
        assertNull(details.year)
        assertNull(details.rating)
        assertTrue(details.tags.isEmpty())
    }
}
