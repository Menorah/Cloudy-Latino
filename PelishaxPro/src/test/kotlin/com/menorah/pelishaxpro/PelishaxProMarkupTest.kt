package com.menorah.pelishaxpro

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.interfaces.ECPublicKey
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class PelishaxProMarkupTest {

    @Test
    fun `paged and search url builders construct expected pelishax urls`() {
        assertEquals("https://pelishaxpro.com/movies", PelishaxProMarkup.buildPagedUrl("/movies", 1))
        assertEquals("https://pelishaxpro.com/movies?search=&page=2", PelishaxProMarkup.buildPagedUrl("/movies", 2))
        assertEquals("https://pelishaxpro.com/series?search=&page=3", PelishaxProMarkup.buildPagedUrl("/series", 3))
        assertEquals("https://pelishaxpro.com/animes?search=&page=4", PelishaxProMarkup.buildPagedUrl("/animes", 4))
        assertEquals("https://pelishaxpro.com/genres/28", PelishaxProMarkup.buildPagedUrl("/genres/28", 1))
        assertEquals("https://pelishaxpro.com/genres/28?page=5", PelishaxProMarkup.buildPagedUrl("/genres/28", 5))
        assertEquals("https://pelishaxpro.com/network/213?page=2", PelishaxProMarkup.buildPagedUrl("/network/213", 2))
        assertEquals("https://pelishaxpro.com/movies?search=matrix+reloaded", PelishaxProMarkup.buildSearchUrl("/movies", "matrix reloaded"))
        assertEquals("https://pelishaxpro.com/animes?search=dragon&page=2", PelishaxProMarkup.buildSearchUrl("/animes", "dragon", 2))
    }

    @Test
    fun `poster normalizer fixes double tmdb urls and ignores placeholders`() {
        assertEquals(
            "https://image.tmdb.org/t/p/w500/qK76PKQLd6zlMn0u83Ej9YQOqPL.jpg",
            PelishaxProMarkup.normalizePosterUrl(
                raw = "http://image.tmdb.org/t/p/w500/https://image.tmdb.org/t/p/w500/qK76PKQLd6zlMn0u83Ej9YQOqPL.jpg",
            ),
        )
        assertEquals(
            "https://image.tmdb.org/t/p/original/abc.jpg",
            PelishaxProMarkup.normalizePosterUrl(raw = "http://image.tmdb.org/t/p/original/abc.jpg"),
        )
        assertNull(PelishaxProMarkup.normalizePosterUrl(raw = "/assets/img/media_placeholder.png"))
        assertNull(PelishaxProMarkup.normalizePosterUrl(raw = "/assets/img/placehoder_episodes.png"))
        assertNull(PelishaxProMarkup.normalizePosterUrl(raw = "data:image/png;base64,AAA"))

        val lazyImg = Jsoup.parse(
            """<img src="/assets/img/media_placeholder.png" data-src="https://image.tmdb.org/t/p/w500/poster.jpg" alt="Test">""",
        ).selectFirst("img")
        assertEquals("https://image.tmdb.org/t/p/w500/poster.jpg", PelishaxProMarkup.extractImageAttr(lazyImg))
    }

    @Test
    fun `catalog parser reads movies series search genres networks tv and proximo`() {
        val moviesHtml = """
            <html><body><main>
              <div class="movie-grid">
                <div class="card movie-card-link">
                  <a href="/movies/1477317" class="movie-card">
                    <img src="../assets/img/media_placeholder.png" data-src="https://image.tmdb.org/t/p/w500/culpa.jpg" alt="Culpa Tuya: Londres">
                    <span class="movie-date-home">2026</span>
                  </a>
                  <div class="card card__content"><h3 class="card__title"><a href="/movies/5178">Culpa Tuya: Londres</a></h3></div>
                </div>
              </div>
              <div class="pagination">
                <span class="page-link current-page">1</span>
                <a href="/movies?search=&amp;page=2" class="page-link">2</a>
                <a href="/movies?search=&amp;page=2" class="page-link">Siguiente »</a>
              </div>
            </main></body></html>
        """.trimIndent()
        val mPage = PelishaxProMarkup.parseCatalogPage(Jsoup.parse(moviesHtml, "https://pelishaxpro.com/movies"), 1)
        assertEquals(1, mPage.items.size)
        assertEquals("Culpa Tuya: Londres", mPage.items[0].title)
        assertEquals("https://pelishaxpro.com/movies/1477317", mPage.items[0].url)
        assertEquals("https://image.tmdb.org/t/p/w500/culpa.jpg", mPage.items[0].posterUrl)
        assertEquals(2026, mPage.items[0].year)
        assertEquals(PelishaxMediaKind.MOVIE, mPage.items[0].kind)
        assertTrue(mPage.hasNext)

        val genreHtml = """
            <html><body><main><div class="movie-grid">
              <div class="movie-card">
                <a href="/series/247718">
                  <img src="/assets/img/media_placeholder.png" data-src="http://image.tmdb.org/t/p/w500/https://image.tmdb.org/t/p/w500/mob.jpg" alt="Tierra de Mafia">
                </a>
                <div class="type">Series</div>
              </div>
            </div></main></body></html>
        """.trimIndent()
        val gPage = PelishaxProMarkup.parseCatalogPage(Jsoup.parse(genreHtml, "https://pelishaxpro.com/genres/18"), 1)
        assertEquals(1, gPage.items.size)
        assertEquals("Tierra de Mafia", gPage.items[0].title)
        assertEquals("https://image.tmdb.org/t/p/w500/mob.jpg", gPage.items[0].posterUrl)
        assertEquals(PelishaxMediaKind.SERIES, gPage.items[0].kind)
        assertFalse(gPage.hasNext)

        val tvHtml = """
            <html><body><main><div class="movie-grid-ep">
              <div><a href="/tv/73223/2/8" class="episode-link">
                <div class="episodes-image">
                  <img src="/assets/img/placehoder_episodes.png" data-src="https://image.tmdb.org/t/p/w500/bc.jpg" alt="Cargando...">
                  <span class="name-info">Anime</span>
                  <span class="episode-info">Temp. 2 - Ep. 8</span>
                </div>
                <h3>Black Clover</h3>
              </a></div>
            </div></main></body></html>
        """.trimIndent()
        val tvPage = PelishaxProMarkup.parseCatalogPage(Jsoup.parse(tvHtml, "https://pelishaxpro.com/tv"), 1)
        assertEquals(1, tvPage.items.size)
        assertEquals("Black Clover · T2 E8", tvPage.items[0].title)
        assertEquals("https://pelishaxpro.com/tv/73223/2/8", tvPage.items[0].url)
        assertEquals(PelishaxMediaKind.ANIME, tvPage.items[0].kind)

        val proximoHtml = """
            <html><body>
              <div class="shows-grid" id="showsGrid"></div>
              <script>
                const CURRENT_TYPE = "animes";
                const shows = [
                  {"id":10,"name":"Black Clover","poster_path":"https:\/\/image.tmdb.org\/t\/p\/original\/bc.jpg","tmdb_id":73223},
                  {"id":7,"name":"SPY\u00d7FAMILY","poster_path":"http:\/\/image.tmdb.org\/t\/p\/w500\/https:\/\/image.tmdb.org\/t\/p\/original\/spy.jpg","tmdb_id":120089}
                ];
              </script>
            </body></html>
        """.trimIndent()
        val proxPage = PelishaxProMarkup.parseCatalogPage(Jsoup.parse(proximoHtml, "https://pelishaxpro.com/proximo?type=animes"), 1)
        assertEquals(2, proxPage.items.size)
        assertEquals("https://pelishaxpro.com/animes/73223", proxPage.items[0].url)
        assertEquals(PelishaxMediaKind.ANIME, proxPage.items[0].kind)
        assertEquals("SPY×FAMILY", proxPage.items[1].title)
        assertEquals("https://image.tmdb.org/t/p/original/spy.jpg", proxPage.items[1].posterUrl)
    }

    @Test
    fun `home popular parser skips loading placeholders and merges hero highlights`() {
        val homeHtml = """
            <html><body>
              <div class="carousel-slide"><div class="slide-item">
                <img src="https://image.tmdb.org/t/p/original/hero.jpg" class="slide-image">
                <div class="slide-content"><a href="/movies/5084">
                  <h1 class="movie-title-slide">Hope</h1>
                  <div class="movie-meta"><span class="meta-item">Movie</span><span class="meta-item">★ 7.8</span><span class="meta-item">2026</span></div>
                </a></div>
              </div></div>
              <div class="home-cont"><h2>Tendencias</h2></div>
              <div class="movie-slide" data-type="top10">
                <a href="/movies/999" class="movie-card-slide"><img data-src="https://image.tmdb.org/t/p/w500/x.jpg" alt="Cargando..."></a>
              </div>
              <div class="home-cont"><h2>POPULAR EN PELISHAX</h2></div>
              <div class="movie-slide" data-type="movies">
                <a href="/series/299167" class="movie-card-slide">
                  <img src="/assets/img/media_placeholder.png" data-src="https://image.tmdb.org/t/p/w500/dutton.jpg" alt="Rancho Dutton">
                  <span class="movie-date-home">2026</span>
                </a>
              </div>
            </body></html>
        """.trimIndent()
        val items = PelishaxProMarkup.parseHomePopular(Jsoup.parse(homeHtml, "https://pelishaxpro.com/"))
        assertEquals(2, items.size)
        assertEquals("Rancho Dutton", items[0].title)
        assertEquals(PelishaxMediaKind.SERIES, items[0].kind)
        assertEquals("Hope", items[1].title)
        assertEquals(7.8, items[1].rating!!, 0.01)
    }

    @Test
    fun `detail parser handles movie servers deduplication invalid links series seasons and episode pages`() {
        val movieHtml = """
            <html><body>
              <div class="backdrop" style="background-image: url('https://image.tmdb.org/t/p/original/bg.jpg');"></div>
              <div class="imagen-poster"><img src="https://image.tmdb.org/t/p/w500/allen.jpg"></div>
              <div class="details">
                <h1>Allen</h1>
                <p>Alen</p>
                <a href="https://www.themoviedb.org/movie/1253172">TMDB</a>
                <p><span class="rating">8.1</span><span class="release-date">2025</span><span class="runtime">98 min</span></p>
                <p class="movie-genres"><a href="/genres/28">Acción</a><a href="/genres/53">Suspense</a></p>
              </div>
              <div class="text-content"><p>Sinopsis de prueba.</p></div>
              <ul id="server-list">
                <li class="server-item" data-link="https://streamwish.to/e/81xmw1ffstbp" data-lang="Español Latino">FWISH - ESP</li>
                <li class="server-item" data-link="https://streamwish.to/e/81xmw1ffstbp" data-lang="Español Latino">FWISH - ESP</li>
                <li class="server-item" data-link="tt10326928" data-lang="Español Castellano">FWISH - ESP</li>
                <li class="server-item" data-link="https://vidhidevip.com/v/uk5ay7y828d9" data-lang="English Sub 🇲🇽">FHIDE - ENG</li>
                <li class="server-item" data-link="https://vidmoly.biz/embed-i5h82uzxkt0k.html" data-lang="Japonés">VIDMOLY ⚡ - JAP</li>
              </ul>
              <div class="related-movies-grid">
                <div class="related-movie-card"><a href="/movies/603"><img data-src="http://image.tmdb.org/t/p/w500/https://image.tmdb.org/t/p/w500/matrix.jpg" alt="Matrix"></a></div>
              </div>
            </body></html>
        """.trimIndent()
        val mDetail = PelishaxProMarkup.parseDetail(Jsoup.parse(movieHtml, "https://pelishaxpro.com/movies/1253172"), "https://pelishaxpro.com/movies/1253172")
        assertNotNull(mDetail)
        mDetail!!
        assertEquals(PelishaxMediaKind.MOVIE, mDetail.kind)
        assertEquals("Allen", mDetail.title)
        assertEquals("https://image.tmdb.org/t/p/original/bg.jpg", mDetail.backdropUrl)
        assertEquals(2025, mDetail.year)
        assertEquals(98, mDetail.durationMinutes)
        assertEquals("1253172", mDetail.tmdbId)
        assertEquals(3, mDetail.servers.size)
        assertEquals("Latino", mDetail.servers[0].langTag)
        assertEquals("Subtitulado", mDetail.servers[1].langTag)
        assertEquals("Japonés", mDetail.servers[2].langTag)
        assertEquals(1, mDetail.recommendations.size)
        assertEquals("https://image.tmdb.org/t/p/w500/matrix.jpg", mDetail.recommendations[0].posterUrl)

        val animeHtml = """
            <html><body>
              <div class="imagen-poster"><img data-src="https://image.tmdb.org/t/p/original/bc.jpg"></div>
              <div class="details">
                <h1 id="serieTitle">Black Clover</h1>
                <a href="https://www.themoviedb.org/tv/73223">TMDB</a>
                <p><span class="rating">8.5</span><span class="release-date">2017</span></p>
                <p class="movie-genres"><a href="/genres/16">Animación</a></p>
              </div>
              <div class="text-content"><p>Asta sin magia.</p></div>
              <select class="form-control"><option value="43">Temporada 1</option><option value="398">Temporada 2</option></select>
              <div class="episode-list" id="season-398">
                <a href="/tv/73223/2/8"><div class="episode-item"><img src="https://image.tmdb.org/t/p/original/ep28.jpg" alt="Poster de Batalla"><div class="episode-info-detalle"><strong>Temporada 2 Episodio 8</strong><p class="two-lines">Resumen T2E8</p></div></div></a>
              </div>
              <div class="episode-list" id="season-43">
                <a href="/tv/73223/1/1"><div class="episode-item"><img src="https://image.tmdb.org/t/p/original/ep11.jpg" alt="Imagen del episodio 1"><div class="episode-info-detalle"><strong>Temporada 1 Episodio 1</strong><p class="two-lines">Resumen T1E1</p></div></div></a>
              </div>
            </body></html>
        """.trimIndent()
        val aDetail = PelishaxProMarkup.parseDetail(Jsoup.parse(animeHtml, "https://pelishaxpro.com/animes/73223"), "https://pelishaxpro.com/animes/73223")!!
        assertEquals(PelishaxMediaKind.ANIME, aDetail.kind)
        assertEquals(listOf(1, 2), aDetail.seasonNumbers)
        assertEquals(2, aDetail.episodes.size)
        assertEquals(1, aDetail.episodes[0].season)
        assertEquals(1, aDetail.episodes[0].episode)
        assertNull(aDetail.episodes[0].title)
        assertEquals(2, aDetail.episodes[1].season)
        assertEquals(8, aDetail.episodes[1].episode)
        assertEquals("Batalla", aDetail.episodes[1].title)

        val epHtml = """
            <html><body>
              <div class="movie-descriptionc"><div class="details">
                <div class="poster"><img src="https://image.tmdb.org/t/p/w500/mob.jpg"></div>
                <div class="info"><h1>Tierra de Mafia</h1><span class="name-s-a">Serie</span><span class="rating">8.6</span><span class="release-date">2025</span></div>
              </div></div>
              <div class="navigation-buttons"><a href="/series/247718" class="nav-button center-button">Ver serie</a></div>
              <ul id="server-list"><li class="server-item" data-link="https://ok.ru/video/447207705330" data-lang="Español Castellano">OK-SERVER - ESP</li></ul>
            </body></html>
        """.trimIndent()
        val epDetail = PelishaxProMarkup.parseDetail(Jsoup.parse(epHtml, "https://pelishaxpro.com/tv/247718/2/3"), "https://pelishaxpro.com/tv/247718/2/3")!!
        assertEquals(PelishaxMediaKind.EPISODE, epDetail.kind)
        assertEquals("https://pelishaxpro.com/series/247718", epDetail.parentSeriesUrl)
        assertEquals("Castellano", epDetail.servers[0].langTag)
    }

    @Test
    fun `packed parser vsembed okru byse crypto and hls helpers behave accurately`() {
        val vidmolyHtml = """
            <html><body><script>
              jwplayer("vplayer").setup({
                sources: [{file:"https://cdn.vidmoly.biz/hls/master.m3u8"}],
                tracks: [{file:"https://cdn.vidmoly.biz/subs/es.vtt", label:"Español", kind:"captions"}]
              });
            </script></body></html>
        """.trimIndent()
        val parsed = PelishaxPackedParser.parse(vidmolyHtml, "https://vidmoly.biz/embed-abc.html")
        assertEquals(1, parsed.streams.size)
        assertEquals("https://cdn.vidmoly.biz/hls/master.m3u8", parsed.streams[0].url)
        assertEquals(1, parsed.subtitles.size)
        assertEquals("https://cdn.vidmoly.biz/subs/es.vtt", parsed.subtitles[0].url)

        val encrypted = PelishaxVsembedCrypto.encryptHex("8q5dv", "vsembed.com")
        assertEquals("8q5dv", PelishaxVsembedCrypto.decryptHex(encrypted, "vsembed.com"))

        assertEquals("https://ok.ru/videoembed/447207705330", PelishaxProMarkup.normalizeOkRuEmbedUrl("https://ok.ru/video/447207705330"))
        assertEquals("https://ok.ru/videoembed/447207705330", PelishaxProMarkup.normalizeOkRuEmbedUrl("https://ok.ru/videoembed/447207705330"))

        val sol = PelishaxBysePow.solveBlocking("test-nonce", 6)
        assertNotNull(sol)
        assertTrue(PelishaxBysePow.countLeadingZeroBits(PelishaxBysePow.hashNonce("test-nonce:$sol".toByteArray(StandardCharsets.UTF_8))) >= 6)

        val kp = PelishaxByseCrypto.ecKeyPairP256()
        val jwk = PelishaxByseCrypto.toJwkPublicKey(kp.public as ECPublicKey)
        assertEquals("EC", jwk["kty"])
        assertEquals("P-256", jwk["crv"])
        assertEquals(64, Base64.getUrlDecoder().decode(PelishaxByseCrypto.signChallengeNonce("nonce1", kp)).size)

        val k1 = ByteArray(16) { (it + 1).toByte() }
        val k2 = ByteArray(16) { (it + 17).toByte() }
        val iv = ByteArray(12) { (it + 33).toByte() }
        val fullKey = k1 + k2
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(fullKey, "AES"), GCMParameterSpec(128, iv))
        val payload = cipher.doFinal("""{"sources":[{"url":"https://cdn.byse.sx/master.m3u8","height":1080,"label":"1080p"}]}""".toByteArray(StandardCharsets.UTF_8))
        val pb = PelishaxByseCrypto.decryptPlaybackDetails(
            PelishaxByseCrypto.base64UrlNoPad(iv),
            PelishaxByseCrypto.base64UrlNoPad(payload),
            listOf(PelishaxByseCrypto.base64UrlNoPad(k1), PelishaxByseCrypto.base64UrlNoPad(k2)),
            null,
        )
        assertNotNull(pb)
        assertEquals("https://cdn.byse.sx/master.m3u8", pb!!.sources[0].url)

        val target = PelishaxLoadTarget("https://pelishaxpro.com/movies/5084", listOf(PelishaxServerItem("VIDARA", "https://vidara.to/e/abc", "Latino")))
        val decoded = PelishaxProMarkup.parseLoadTarget(PelishaxProMarkup.encodeLoadTarget(target))!!
        assertEquals("https://pelishaxpro.com/movies/5084", decoded.pageUrl)
        assertEquals(1, decoded.servers.size)

        assertTrue(PelishaxHlsParser.hasDemuxedAudio("#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a1\""))
        assertEquals(1080, PelishaxHlsParser.parseMaxResolutionHeight("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000,RESOLUTION=1920x1080\nv.m3u8"))
    }

    @Test
    fun rejectsAnalyticsScriptsAndKeepsRealStreams() {
        // El player de streamwish/vsembed incluye el beacon de Cloudflare; antes se entregaba a
        // ExoPlayer como si fuera un stream y fallaba con ERROR_CODE_IO_NETWORK_CONNECTION_FAILED.
        val beacon = "https://static.cloudflareinsights.com/beacon.min.js/vce701823e78c4301a35b7e07294d87301792088814092"
        assertTrue(PelishaxMediaUrl.isJunk(beacon))
        assertFalse(PelishaxMediaUrl.looksLikeMedia(beacon))
        assertTrue(PelishaxMediaUrl.isJunk("https://cdn.example.com/app.js"))
        assertTrue(PelishaxMediaUrl.isJunk("https://www.hcaptcha.com/1/api.js"))
        assertFalse(PelishaxMediaUrl.isJunk("https://hgplaycdn.com/hls/abc/master.m3u8"))
        assertTrue(PelishaxMediaUrl.looksLikeMedia("https://hgplaycdn.com/hls/abc/master.m3u8"))
        assertTrue(PelishaxMediaUrl.looksLikeMedia("https://cdn.example.com/video.mp4?token=1"))

        val html = """
            <html><body><script type="text/javascript">
              var player = jwplayer("v").setup({
                sources: [{"file": "$beacon"}, {"file": "https://hgplaycdn.com/hls/master.m3u8?token=1"}]
              });
            </script></body></html>
        """.trimIndent()
        val parsed = PelishaxPackedParser.parse(html, "https://vsembed.example/e/abc")
        assertEquals(
            listOf("https://hgplaycdn.com/hls/master.m3u8?token=1"),
            parsed.streams.map { it.url },
        )
    }
}
