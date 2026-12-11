package com.sololatino.plugin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Cabeceras de navegador y detección del intersticio anti-bot del sitio. */
class SoloLatinoHttpTest {

    @Test
    fun `las peticiones de pagina llevan cabeceras de navegador`() {
        val cabeceras = SoloLatinoHttp.pageHeaders()
        assertEquals(SoloLatinoHttp.UA, cabeceras["User-Agent"])
        assertEquals("navigate", cabeceras["Sec-Fetch-Mode"])
        assertNotNull(cabeceras["Sec-Fetch-Dest"])
        assertNotNull(cabeceras["sec-ch-ua"])
        assertNotNull(cabeceras["Accept-Language"])
    }

    @Test
    fun `las llamadas a la api se anuncian como xhr same-origin`() {
        assertEquals("same-origin", SoloLatinoHttp.apiHeaders["Sec-Fetch-Site"])
        assertEquals("cors", SoloLatinoHttp.apiHeaders["Sec-Fetch-Mode"])
        assertEquals("empty", SoloLatinoHttp.apiHeaders["Sec-Fetch-Dest"])
        assertEquals("application/json", SoloLatinoHttp.apiHeaders["Content-Type"])
    }

    @Test
    fun `el intersticio anti-bot se detecta`() {
        val intersticio = "<html><body><h1>Navegador no compatible detectado</h1></body></html>"
        assertTrue(SoloLatinoHttp.esIntersticio(intersticio))
    }

    @Test
    fun `una pagina con tarjetas no es un intersticio`() {
        val pagina = "<html><body>" + "<div class=\"card\"><p class=\"card__title\">X</p></div>".repeat(200) + "</body></html>"
        assertFalse(SoloLatinoHttp.esIntersticio(pagina))
    }

    @Test
    fun `el desfase de reloj se calcula desde la cabecera Date`() {
        val ahora = 1_800_000_000_000L
        val cabecera = "Thu, 01 Jan 2026 00:00:00 GMT"
        val offset = SoloLatinoHttp.serverOffsetMs(cabecera, ahora)
        assertNotNull(offset)
        // La cabecera es anterior a `ahora`, así que el desfase es negativo.
        assertTrue(offset < 0)
        assertEquals(null, SoloLatinoHttp.serverOffsetMs(null, ahora))
    }
}
