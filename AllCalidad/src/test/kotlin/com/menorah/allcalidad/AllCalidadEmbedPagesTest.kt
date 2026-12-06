package com.menorah.allcalidad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas contra las páginas reales del reproductor guardadas desde allcalidad.re
 * (`vimeos_movie_embed.html`, `vimeos_episode_embed.html`) y las fichas que las montan.
 */
class AllCalidadEmbedPagesTest {

    private fun fixture(name: String): String =
        checkNotNull(AllCalidadEmbedPagesTest::class.java.getResourceAsStream("/$name")) {
            "No se encontró el recurso de prueba $name"
        }.use { it.readBytes().decodeToString() }

    @Test
    fun unpacksRealMoviePlayer() {
        val html = fixture("vimeos_movie_embed.html")
        val unpacked = AllCalidadPacker.unpackAll(html)
        assertEquals(1, unpacked.size)
        assertTrue("el payload real ronda 6 KB, fue ${unpacked.first().length}", unpacked.first().length > 5000)
        assertTrue(unpacked.first().contains("sources:"))
        assertTrue(unpacked.first().contains("tracks:"))
    }

    @Test
    fun parsesRealMovieStreamAndSubtitles() {
        val parsed = AllCalidadVimeosParser.parse(
            fixture("vimeos_movie_embed.html"),
            "https://vimeos.net/embed-oal7xdj7st0c.html",
        )
        assertEquals(1, parsed.streams.size)
        val stream = parsed.streams.first()
        assertTrue("host del master: $stream", stream.startsWith("https://p8.vimeos.zip/hls2/"))
        assertTrue("conserva el token y el espejo: $stream", stream.contains("srv=s1") && stream.contains("t="))
        assertEquals(listOf("English", "Spanish"), parsed.subtitles.map { it.first })
        assertTrue(parsed.subtitles.all { it.second.startsWith("https://s1.vimeos.net/vtt/") })
        assertFalse(parsed.subtitles.any { it.second.contains("empty.srt") })
        assertTrue(isHlsUrl(stream))
    }

    @Test
    fun parsesRealEpisodeStreamAndPortugueseSubtitles() {
        val parsed = AllCalidadVimeosParser.parse(
            fixture("vimeos_episode_embed.html"),
            "https://vimeos.net/embed-9s3o8zxwad89.html",
        )
        assertEquals(1, parsed.streams.size)
        assertTrue("host del master: ${parsed.streams.first()}", parsed.streams.first().startsWith("https://s11.vimeos.net/hls2/"))
        assertEquals(listOf("Spanish", "English", "Portuguese"), parsed.subtitles.map { it.first })
    }

    @Test
    fun readsPlayersFromRealDetailPages() {
        val movieEmbeds = AllCalidadApi.parseEmbedUrlsFromHtml(fixture("detail_movie_page.html"))
        assertTrue("ficha de película: $movieEmbeds", movieEmbeds.contains("https://vimeos.net/embed-oal7xdj7st0c.html"))

        val episodeEmbeds = AllCalidadApi.parseEmbedUrlsFromHtml(fixture("detail_episode_page.html"))
        assertTrue("ficha de episodio: $episodeEmbeds", episodeEmbeds.contains("https://vimeos.net/embed-9s3o8zxwad89.html"))
        assertTrue(episodeEmbeds.none { it.contains(".m3u8") || it.contains(".vtt") })
    }

    @Test
    fun normalizesSubtitleLabelsToSpanish() {
        assertEquals("Inglés", AllCalidadApi.formatSubtitleLabel("English"))
        assertEquals("Español", AllCalidadApi.formatSubtitleLabel("Spanish"))
        assertEquals("Portugués", AllCalidadApi.formatSubtitleLabel("Portuguese"))
        assertEquals("Español", AllCalidadApi.formatSubtitleLabel("es"))
        assertEquals("Subtítulos", AllCalidadApi.formatSubtitleLabel("  "))
        assertEquals("Forzados", AllCalidadApi.formatSubtitleLabel("forzados"))
    }

    @Test
    fun supportsDirectMp4Players() {
        val html = """<script>player.setup({sources:[{file:"https://cdn.goodstream.one/v/abc/master.mp4?token=1"}],
            tracks:[{file:"https://cdn.goodstream.one/v/abc/es.vtt",label:"Spanish",kind:"captions"}]});</script>"""
        val parsed = AllCalidadVimeosParser.parse(html, "https://goodstream.one/e/abc")
        assertEquals(1, parsed.streams.size)
        assertEquals("https://cdn.goodstream.one/v/abc/master.mp4?token=1", parsed.streams.first())
        assertFalse(isHlsUrl(parsed.streams.first()))
        assertEquals(listOf("Spanish"), parsed.subtitles.map { it.first })
        assertNotNull(AllCalidadApi.formatSubtitleLabel(parsed.subtitles.first().first))
    }

    @Test
    fun readsFlatPlayerListWithEveryServer() {
        // Respuesta real de /api/rest/player?post_id=77258 (El corazón de la bestia, 2026):
        // `data` llega como lista plana, no como objeto con `embeds`.
        val embeds = AllCalidadApi.parsePlayer(fixture("player_movie_list.json"))
        assertEquals(
            listOf(
                "https://vimeos.net/embed-1yw8z6t2l5zo.html",
                "https://videoapp.zip/e/movie/1263337",
                "https://voe.sx/e/h9kazyyrnncp",
            ),
            embeds.map { it.url },
        )
        assertEquals(listOf("vimeos.net", "videoapp.zip", "voe.sx"), embeds.map { it.server })
        assertTrue(embeds.all { it.languageTag == "Latino + Inglés" })
        assertTrue(embeds.all { it.qualityTag == "Dual 1080p" })
    }

    @Test
    fun readsPlayerObjectShape() {
        val embeds = AllCalidadApi.parsePlayer(fixture("player_movie.json"))
        assertEquals(2, embeds.size)
        assertEquals("https://vimeos.net/embed-oal7xdj7st0c.html", embeds.first().url)
        assertEquals("https://videoapp.zip/e/movie/1368337", embeds.last().url)
        assertTrue(embeds.all { it.languageTag == "Latino + Inglés + Portugués" })
    }

    @Test
    fun ignoresPlayerErrorsForSeriesIds() {
        // Un id de serie/anime contesta {"error":true,"message":"Wrong post type"}.
        assertTrue(AllCalidadApi.parsePlayer(fixture("player_error.json")).isEmpty())
    }

    @Test
    fun readsVimeosPlaybackGateForm() {
        // Desde 2026-12 Vimeos entrega una antesala «Loading video…» con un formulario que el
        // propio sitio autoenvía por POST antes de mostrar el reproductor.
        val html = fixture("vimeos_guard_interstitial.html")
        val gate = AllCalidadVimeosParser.playbackGate(html)
        assertNotNull("la antesala debe exponer el formulario de reproducción", gate)
        assertEquals("/embed-1yw8z6t2l5zo.html", gate!!.action)
        assertEquals("embed", gate.fields["op"])
        assertEquals("1yw8z6t2l5zo", gate.fields["file_code"])
        assertTrue(gate.fields["pg_challenge"].orEmpty().startsWith("pg1."))
        assertNotNull(gate.fields["pg_credential"])
        assertNotNull(gate.fields["pg_context"])
        assertTrue(gate.fields.containsKey("pg_retry_ticket"))
        assertTrue(
            "la antesala no contiene todavía ningún stream",
            AllCalidadVimeosParser.parse(html, "https://vimeos.net/embed-1yw8z6t2l5zo.html").streams.isEmpty(),
        )
    }

    @Test
    fun parsesVimeosPlaybackGuardResponse() {
        val html = fixture("vimeos_guard_player.html")
        val guard = AllCalidadVimeosParser.guardStream(html)
        assertNotNull("XVSPlaybackGuard.create debe exponer el master", guard)
        assertTrue("master inesperado: $guard", guard!!.contains("master.m3u8") && guard.contains("pt="))
        val parsed = AllCalidadVimeosParser.parse(html, "https://vimeos.net/embed-1yw8z6t2l5zo.html")
        assertTrue("streams: ${parsed.streams}", parsed.streams.any { it.contains("master.m3u8") })
        assertTrue(parsed.streams.all { isHlsUrl(it) })
    }

    @Test
    fun carriesVimeosPlaybackCredential() {
        // El CDN de Vimeos responde 403 al master salvo que se envíe `X-XVS-Playback: <credential>`.
        val html = fixture("vimeos_guard_player.html")
        val credential = AllCalidadVimeosParser.guardCredential(html)
        assertNotNull("el guard debe publicar credential", credential)
        assertEquals(64, credential!!.length)
        val parsed = AllCalidadVimeosParser.parse(html, "https://vimeos.net/embed-1yw8z6t2l5zo.html")
        assertEquals(credential, parsed.playbackHeaders["X-XVS-Playback"])
    }
}
