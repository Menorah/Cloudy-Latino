package com.sololatino.plugin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Pruebas del parseo de tarjetas (`div.card`) contra HTML real guardado
 * del sitio: listado de películas, series, animes, doramas, género y
 * plataforma.
 */
class SoloLatinoParserCardsTest {

    @Test
    fun `listado de peliculas parsea 36 tarjetas con metadatos`() {
        val cards = SoloLatinoParser.parseCards(TestFixtures.read("peliculas.html"))
        assertEquals(36, cards.size, "El listado de películas debe tener 36 tarjetas")

        val first = cards.first()
        assertEquals("https://sololatino.net/pelicula/klara-y-el-sol", first.url)
        assertEquals("Klara y el sol", first.title)
        assertTrue(first.isMovie, "klara-y-el-sol debe ser película (/pelicula/)")
        assertEquals(2026, first.year, "El año debe salir de span.card__year")
        assertEquals(6.1, first.rating, "La valoración '★ 6.1' debe ser 6.1")
        assertNotNull(first.poster, "La tarjeta debe tener póster")
    }

    @Test
    fun `listado de series apunta a rutas de serie`() {
        val cards = SoloLatinoParser.parseCards(TestFixtures.read("series.html"))
        assertEquals(36, cards.size)
        assertTrue(cards.all { !it.isMovie }, "Las series apuntan a /serie/, no a /pelicula/")
        assertTrue(cards.all { it.url.startsWith("https://sololatino.net/serie/") })
    }

    @Test
    fun `listado de animes y doramas apuntan a rutas de serie`() {
        val animes = SoloLatinoParser.parseCards(TestFixtures.read("animes.html"))
        val doramas = SoloLatinoParser.parseCards(TestFixtures.read("doramas.html"))
        assertEquals(36, animes.size)
        assertEquals(36, doramas.size)
        assertTrue(animes.all { !it.isMovie })
        assertTrue(doramas.all { !it.isMovie })
    }

    @Test
    fun `listado por genero y plataforma parsean`() {
        val genero = SoloLatinoParser.parseCards(TestFixtures.read("genero.html"))
        val plataforma = SoloLatinoParser.parseCards(TestFixtures.read("netflix.html"))
        assertEquals(24, genero.size, "Género Acción: 24 tarjetas")
        assertEquals(24, plataforma.size, "Plataforma Netflix: 24 tarjetas")
        assertFalse(genero.isEmpty())
        assertFalse(plataforma.isEmpty())
    }

    @Test
    fun `paginacion detecta siguiente pagina`() {
        val peliculas = TestFixtures.read("peliculas.html")
        assertTrue(SoloLatinoParser.parseHasNext(peliculas), "Las películas (431 páginas) tienen siguiente")
    }

    @Test
    fun `tarjetas mixtas conservan el tipo por URL`() {
        // El listado de películas solo contiene /pelicula/.
        val movies = SoloLatinoParser.parseCards(TestFixtures.read("peliculas.html"))
        assertTrue(movies.all { it.isMovie })
    }
}
