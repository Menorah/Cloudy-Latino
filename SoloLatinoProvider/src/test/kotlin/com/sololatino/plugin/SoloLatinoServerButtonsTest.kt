package com.sololatino.plugin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Formas en que el sitio publica los reproductores. La versión integrada del
 * zip solo entendía la primera, y en producción los botones llegaron **sin**
 * `data-resolved-url`: sin el canje del token (y sin las dos redes de
 * seguridad) la ficha acababa en «Enlaces no encontrados».
 */
class SoloLatinoServerButtonsTest {

    @Test
    fun `boton con token y sin url resuelta se conserva para canjearlo`() {
        val html = """
            <div data-lang-group="mx">
              <button class="server-btn" data-server-btn data-player-token="tok-1">⭐ Principal</button>
              <button class="server-btn" data-server-btn data-player-token="tok-2">Servidor 2</button>
            </div>
            <div data-lang-group="sub">
              <button class="server-btn" data-server-btn data-player-token="tok-3">Servidor 3</button>
            </div>
        """.trimIndent()
        val botones = SoloLatinoParser.parseServerButtons(html)
        assertEquals(3, botones.size)
        assertEquals("tok-1", botones[0].token)
        assertEquals("mx", botones[0].lang)
        assertEquals("sub", botones[2].lang)
        assertTrue(botones.all { it.resolvedUrl.isBlank() })
        assertTrue(botones.all { it.endpoint == ServerButton.ENDPOINT_TOKEN })
    }

    @Test
    fun `url resuelta se respeta sin tocar el token`() {
        val html = """
            <div data-lang-group="mx">
              <button class="server-btn" data-server-btn
                      data-resolved-url="https://player.pelisserieshoy.com/f/tt1-1?et=v1.x"
                      data-resolved-type="iframe">⭐ Principal</button>
            </div>
        """.trimIndent()
        val boton = SoloLatinoParser.parseServerButtons(html).single()
        assertEquals("https://player.pelisserieshoy.com/f/tt1-1?et=v1.x", boton.resolvedUrl)
        assertEquals("iframe", boton.resolvedType)
    }

    @Test
    fun `reproductor perezoso usa el endpoint de embed`() {
        val html = """<div id="player" data-lazy-embed="tok-lazy"></div>"""
        val boton = SoloLatinoParser.parseServerButtons(html).single()
        assertEquals("tok-lazy", boton.token)
        assertEquals(ServerButton.ENDPOINT_EMBED, boton.endpoint)
    }

    @Test
    fun `iframe de reproductor conocido sirve de red de seguridad`() {
        val html = """<div id="player-frame"><iframe src="https://embed69.org/e/abc123"></iframe></div>"""
        val boton = SoloLatinoParser.parseServerButtons(html, "https://sololatino.net/pelicula/x").single()
        assertEquals("https://embed69.org/e/abc123", boton.resolvedUrl)
        assertEquals("iframe", boton.resolvedType)
    }

    @Test
    fun `los trailers se descartan`() {
        val html = """
            <div data-lang-group="mx">
              <button class="server-btn" data-server-btn data-player-token="tok-t">Trailer oficial</button>
              <button class="server-btn" data-server-btn data-player-token="tok-p">⭐ Principal</button>
            </div>
        """.trimIndent()
        val botones = SoloLatinoParser.parseServerButtons(html)
        assertEquals(1, botones.size)
        assertEquals("tok-p", botones.single().token)
    }
}
