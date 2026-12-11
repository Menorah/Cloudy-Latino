package com.sololatino.plugin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pruebas del unpacker de JavaScript comprimido (p,a,c,k,e,d) usado por la
 * familia VidHide/Streamwish/Filemoon con los dominios rotados del sitio,
 * contra una página viva descargada y otra guardada en el zip.
 */
class VidHideUnpackerTest {

    private val embedUrl = "https://morencius.com/embed/a0o75os10bqe"

    @Test
    fun `unpack de la pagina viva de morencius funciona`() {
        val html = TestFixtures.read("vidhide_live.html")
        val unpacked = VidHideUnpacker.unpack(html)
        assertNotNull(unpacked, "La página viva tiene eval(function(p,a,c,k,e,d)")
        assertTrue(unpacked.contains("var links"), "Tras descomprimir aparece var links")
        assertTrue(unpacked.contains("jwplayer"), "Configura jwplayer")
    }

    @Test
    fun `extractHlsLinks obtiene hls2 y hls3 del JS descomprimido`() {
        val unpacked = VidHideUnpacker.unpack(TestFixtures.read("vidhide_live.html"))!!
        val links = VidHideUnpacker.extractHlsLinks(unpacked)

        assertTrue(links.isNotEmpty(), "Hay enlaces hls2/hls3/hls4")
        val hls2 = links.first { it.first == 2 }.second
        assertTrue(hls2.startsWith("https://"), "hls2 es absoluto (CDN con token)")
        assertTrue(".m3u8" in hls2, "hls2 es una playlist")
        val hls4 = links.first { it.first == 4 }.second
        assertTrue(hls4.startsWith("/stream/"), "hls4 es relativo al dominio del embed")
    }

    @Test
    fun `extractStreamUrl prefiere el m3u8 absoluto hls2`() {
        val stream = VidHideUnpacker.extractStreamUrl(TestFixtures.read("vidhide_live.html"), embedUrl)
        assertNotNull(stream)
        assertTrue(stream.startsWith("https://"), "El stream final debe ser absoluto")
        assertTrue(".m3u8" in stream)
        assertTrue(stream.startsWith("https://") && !stream.startsWith("https://morencius.com/stream/"))
    }

    @Test
    fun `extractStreamUrl absolutiza hls4 cuando no hay hls2`() {
        val soloHls4 = """
            <script>eval(function(p,a,c,k,e,d){while(c--)if(k[c])p=p.replace(new RegExp('\\b'+c.toString(a)+'\\b','g'),k[c]);return p}('var links={"hls4":"/stream/abc/def/master.m3u8"};',36,1,''.split('|')))</script>
        """.trimIndent()
        val stream = VidHideUnpacker.extractStreamUrl(soloHls4, embedUrl)
        assertEquals("https://morencius.com/stream/abc/def/master.m3u8", stream)
    }

    @Test
    fun `unpack tambien funciona con la pagina guardada del zip`() {
        val html = TestFixtures.read("vidhide_saved.html")
        val unpacked = VidHideUnpacker.unpack(html)
        assertNotNull(unpacked, "La versión guardada usa el formato ,0,{}) clásico")
        val links = VidHideUnpacker.extractHlsLinks(unpacked)
        assertTrue(links.isNotEmpty())
        val hls2 = links.first { it.first == 2 }.second
        assertTrue("acek-cdn.com" in hls2, "La versión del zip apunta al CDN acek")
    }

    @Test
    fun `paginas sin JS empaquetado devuelven null`() {
        assertNull(VidHideUnpacker.unpack("<html><body>Sin scripts</body></html>"))
        assertNull(VidHideUnpacker.extractStreamUrl("<html></html>", embedUrl))
    }
}
