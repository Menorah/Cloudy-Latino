package com.menorah.hdfull

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HDFullTests {
    @Test
    fun `decrypts var ad payload using exact substrings 14 cipher`() {
        val sampleAd =
            "aQswd3IwSDBBQkFERz8/MDowAAJ9BndycwIwSDA/MDowcX1yczBIMEZxcUUAQQFEPkQ+fTA6MHpvfHUw" +
                "SDBTYV4wOjABBW96dwQJMEgwdnI/PkY+MA06CzB3cjBIMENCQD9EPj4wOjAAAn0Gd3JzAjBIMEI+MDow" +
                "cX1yczBIMG9wcT9AQQZ3cjA6MHpvfHUwSDBaT2IwOjABBW96dwQJMEgwdnJFQD4wDToLMHdyMEgwQ0JA" +
                "P0Q+PzA6MAACfQZ3cnMCMEgwP0MwOjBxfXJzMEgwe3cIR0dGRjA6MHpvfHUwSDBTYV5hY1AwOjABBW96" +
                "dwQJMEgwdnIEBjANOgswd3IwSDBDQkA/RD5AMDowAAJ9BndycwIwSDBAQTA6MHF9cnMwSDB0d3F2R0dH" +
                "MDowem98dTBIMFpPYjA6MAEFb3p3BAkwSDB2cj8+Rj4wDWs="
        val html = """
            <script>
                var hayFutbol = 1;
                var ad = '$sampleAd';
            </script>
        """.trimIndent()

        val doc = Jsoup.parse(html, "https://hdfull.org/pelicula/test")
        val mirrors = HDFullMarkup.parsePlayableMirrors(html, doc, preferredAudio = "LAT")

        // 3 streaming links (PowVideo, Vidmoly, MixDrop); 1Fichier download link filtered out
        assertEquals(3, mirrors.size)
        // LAT prioritized first, then ESPSUB, then ESP
        assertEquals("LAT", mirrors[0].langCode)
        assertEquals("Vidmoly", mirrors[0].serverName)
        assertEquals("https://vidmoly.biz/embed-abc123vid-920x560.html", mirrors[0].embedUrl)
        assertEquals("HD720", mirrors[0].quality)

        assertEquals("ESPSUB", mirrors[1].langCode)
        assertEquals("https://mixdrop.bz/e/mix9988", mirrors[1].embedUrl)

        assertEquals("ESP", mirrors[2].langCode)
        assertEquals("https://powwideo.org/embed-8cc7p3q6060o-920x560.html", mirrors[2].embedUrl)

        // With hayFutbol = 0, PowVideo falls back to powvideo.org
        val noFutbolHtml = html.replace("var hayFutbol = 1;", "var hayFutbol = 0;")
        val noFutbolMirrors = HDFullMarkup.parsePlayableMirrors(noFutbolHtml, doc, preferredAudio = "ALL")
        val pow = noFutbolMirrors.first { it.providerId == "1" }
        assertEquals("https://powvideo.org/embed-8cc7p3q6060o-920x560.html", pow.embedUrl)
    }

    @Test
    fun `parses home sections including main-wrapper-alt and shared popular container without cross-bleeding`() {
        val html = """
            <html><body>
            <div class="main-wrapper-alt recommended-wrapper">
              <div class="container"><div class="span-24">
                <h3 class="section-title clear">Recomendadas HDFull</h3>
                <div class="flickr item left home-thumb-item">
                  <a href="https://ggpick.com/redirect?offer=123" target="_blank">
                    <img src="https://hdfullcdn.cc/ads/promo.jpg" alt="Sponsor">
                  </a>
                </div>
                <div class="flickr left home-thumb-item item" itemscope itemtype="http://schema.org/Movie">
                  <a href="https://hdfull.org/pelicula/anora" rel="bookmark" itemprop="url">
                    <meta itemprop="name" content="Anora">
                    <img class="tooltip" original-title="Anora" alt="" src="./HDFull_files/movie_1483c200.jpg">
                  </a>
                </div>
              </div></div>
            </div>
            <div class="main-wrapper-alt">
              <div class="container"><div class="span-24">
                <h3 class="section-title clear">Películas mas vistas</h3>
                <div class="flickr left home-thumb-item item" itemscope itemtype="http://schema.org/Movie">
                  <a href="https://hdfull.org/pelicula/street-fighter-2026" rel="bookmark" itemprop="url">
                    <meta itemprop="name" content="Street Fighter">
                    <img class="tooltip" original-title="Street Fighter" alt="" src="https://hdfullcdn.cc/tthumb/130x190/movie_sf.jpg">
                  </a>
                </div>
                <h3 class="section-title clear">Series mas vistas</h3>
                <div class="flickr left home-thumb-item item" itemscope itemtype="http://schema.org/TVSeries">
                  <meta itemprop="name" content="Percy Jackson y los dioses del Olimpo">
                  <a href="https://hdfull.org/serie/percy-jackson-and-the-olympians" rel="bookmark" itemprop="url">
                    <img class="tooltip" original-title="Percy Jackson y los dioses del Olimpo" alt="" src="https://hdfullcdn.cc/tthumb/130x190/show_pj.jpg">
                  </a>
                </div>
              </div></div>
            </div>
            </body></html>
        """.trimIndent()

        val doc = Jsoup.parse(html, "https://hdfull.org/")
        val rec = HDFullMarkup.parseHomeSection(doc, "home:recommended", "https://hdfull.org")
        assertEquals(1, rec.size)
        assertEquals("Anora", rec[0].title)
        assertEquals(HDFullMediaKind.MOVIE, rec[0].kind)
        assertEquals("https://hdfullcdn.cc/tthumb/130x190/movie_1483c200.jpg", rec[0].posterUrl)

        val popMovies = HDFullMarkup.parseHomeSection(doc, "home:popular-movies", "https://hdfull.org")
        assertEquals(1, popMovies.size)
        assertEquals("Street Fighter", popMovies[0].title)
        assertEquals(HDFullMediaKind.MOVIE, popMovies[0].kind)

        val popShows = HDFullMarkup.parseHomeSection(doc, "home:popular-shows", "https://hdfull.org")
        assertEquals(1, popShows.size)
        assertEquals("Percy Jackson y los dioses del Olimpo", popShows[0].title)
        assertEquals(HDFullMediaKind.SERIES, popShows[0].kind)

        val sectionTitles = HDFullMarkup.MAIN_PAGE_ENTRIES.map { it.second }
        assertFalse("Episodios Estreno" in sectionTitles)
        assertFalse("Últimos Episodios" in sectionTitles)
        assertFalse("Episodios Actualizados" in sectionTitles)
        assertFalse("Anime Estreno" in sectionTitles)
        assertFalse("Novelas Estreno" in sectionTitles)
        assertFalse("Continuar Viendo" in sectionTitles)
        assertTrue("Recomendadas HDFull" in sectionTitles)
        assertTrue("Películas Más Vistas" in sectionTitles)
        assertTrue("Series Más Vistas" in sectionTitles)
    }

    @Test
    fun `parses catalog cards, ratings, and next page link`() {
        val html = """
            <html><body>
            <div class="span-6 inner-6 tt view">
              <div class="item">
                <a class="spec-border-ie" href="https://hdfull.org/pelicula/dune-part-two">
                  <img class="img-preview" src="https://hdfullcdn.cc/tthumb/130x190/movie_dune2.jpg" alt="Dune: Parte Dos">
                </a>
              </div>
              <div class="rating-pod">
                <div class="left">
                  <div class="item-flag item-flag-lat"></div>
                  <div class="item-flag item-flag-sub"></div>
                </div>
                <div class="right"><div class="rating">4<b class="dec">7</b></div></div>
              </div>
              <h5><a class="link" href="https://hdfull.org/pelicula/dune-part-two" title="Dune: Parte Dos">Dune: Parte Dos</a></h5>
            </div>
            <div id="row-pages-wrapper">
              <ul class="pagination">
                <li class="active"><a href="https://hdfull.org/peliculas/date/1">1</a></li>
                <li><a href="https://hdfull.org/peliculas/date/2">2</a></li>
                <li><a href="https://hdfull.org/peliculas/date/2">»</a></li>
              </ul>
            </div>
            </body></html>
        """.trimIndent()

        val parsed = HDFullMarkup.parseCatalogPage(Jsoup.parse(html, "https://hdfull.org/peliculas/date/1"), "https://hdfull.org", 1)
        assertEquals(1, parsed.items.size)
        assertEquals("Dune: Parte Dos", parsed.items[0].title)
        assertEquals(9.4, parsed.items[0].rating10 ?: 0.0, 0.01)
        assertEquals(listOf("LAT", "ESPSUB"), parsed.items[0].languages)
        assertTrue(parsed.hasNext)
        assertEquals("https://hdfull.org/peliculas/date/2", parsed.nextPageUrl)
    }

    @Test
    fun `parses ajax a episodes json in both spanish and english`() {
        val json = """
            [
              {
                "id": "590112",
                "season": "2",
                "episode": "1",
                "permalink": "mobland",
                "thumbnail": "ethumb_tt31510819_2_1.jpg",
                "languages": ["LAT", "ESP", "ESPSUB", "ENG"],
                "title": {"es": "Ajuste de cuentas", "en": "Reckoning"},
                "show": {
                  "id": "9981",
                  "permalink": "mobland",
                  "title": {"es": "Tierra de mafiosos", "en": "MobLand"},
                  "thumbnail": "show_2e59629d12760f796cacb7511d8c5fb1.jpg"
                }
              }
            ]
        """.trimIndent()

        val esList = HDFullMarkup.parseEpisodesJson(json, "https://hdfull.org", "es")
        assertEquals(1, esList.size)
        assertEquals("Tierra de mafiosos", esList[0].showTitle)
        assertEquals("Ajuste de cuentas", esList[0].episodeTitle)
        assertEquals("https://hdfull.org/serie/mobland/temporada-2/episodio-1", esList[0].episodeUrl)
        assertEquals("https://hdfullcdn.cc/tthumb/220x124/ethumb_tt31510819_2_1.jpg", esList[0].thumbUrl)
        assertEquals(listOf("LAT", "ESP", "ESPSUB", "ENG"), esList[0].languages)

        val enList = HDFullMarkup.parseEpisodesJson(json, "https://hdfull.sbs", "en")
        assertEquals("MobLand", enList[0].showTitle)
        assertEquals("Reckoning", enList[0].episodeTitle)
        assertEquals("https://hdfull.sbs/show/mobland/season-2/episode-1", enList[0].episodeUrl)
    }

    @Test
    fun `parses movie, series, and episode details accurately`() {
        val movieHtml = """
            <html><body>
            <div id="summary-fanart-wrapper" style="background-image:url('https://hdfullcdn.cc/fanart/odyssey.jpg')">
              <div class="summary-overlay-wrapper" itemscope itemtype="http://schema.org/Movie">
                <div id="summary-title" itemprop="name">La odisea</div>
                <div class="show-details">
                  <p><span>Año: </span><a href="https://hdfull.org/buscar/year/2026">2026</a></p>
                  <p><a href="https://www.imdb.com/title/tt33764258">8.8</a><meta itemprop="ratingValue" content="8.8"></p>
                  <p><a href="https://hdfull.org/tags-peliculas/action" itemprop="genre">Acción</a></p>
                  <p><a href="https://hdfull.org/buscar/director/Christopher%20Nolan" itemprop="director"><span itemprop="name">Christopher Nolan</span></a></p>
                </div>
                <div class="show-poster"><img class="video-page-thumbnail" src="https://hdfullcdn.cc/tthumb/130x190/movie_odyssey.jpg"></div>
                <div class="show-overview-text" itemprop="description">
                  Odiseo emprende un largo viaje de regreso a Ítaca.<br>
                  <span>Elenco:</span>
                  <a href="https://hdfull.org/buscar/actor/Matt%20Damon" itemprop="actor"><span itemprop="name">Matt Damon</span></a>,
                  <a href="https://hdfull.org/buscar/actor/Tom%20Holland" itemprop="actor"><span itemprop="name">Tom Holland</span></a>,
                  <a href="https://hdfull.org/buscar/actor/Anne%20Hathaway" itemprop="actor"><span itemprop="name">Anne Hathaway</span></a>, , ,
                </div>
              </div>
            </div>
            </body></html>
        """.trimIndent()
        val movie = HDFullMarkup.parseDetail(Jsoup.parse(movieHtml, "https://hdfull.org/pelicula/the-odyssey-2026"), "https://hdfull.org/pelicula/the-odyssey-2026")
        assertEquals(HDFullMediaKind.MOVIE, movie.kind)
        assertEquals("La odisea", movie.title)
        assertEquals(2026, movie.year)
        assertEquals(8.8, movie.rating10 ?: 0.0, 0.01)
        assertEquals("Odiseo emprende un largo viaje de regreso a Ítaca.", movie.plot)
        assertFalse(movie.plot!!.endsWith(","))
        assertEquals(listOf("Matt Damon", "Tom Holland", "Anne Hathaway"), movie.actors)
        assertEquals("Christopher Nolan", movie.director)
        assertEquals("https://www.imdb.com/title/tt33764258", movie.imdbUrl)

        // Single-season / empty #season-list show still preserves showId and showPermalink for AJAX fallback
        val sinGlutenHtml = """
            <html><body>
            <script>var sid = '99112';</script>
            <div class="summary-overlay-wrapper" itemscope itemtype="http://schema.org/TVSeries">
              <div id="summary-title" itemprop="name">Sin gluten</div>
              <div class="show-overview-text" itemprop="description">
                Un chef con problemas debe reinventarse.<br>
                <span>Elenco:</span>
                <a href="https://hdfull.org/buscar/actor/Diego%20Martin" itemprop="actor"><span itemprop="name">Diego Martín</span></a>, , ,
              </div>
            </div>
            <ul id="season-list">
              <li class="noleftmargin current"><a href="https://hdfull.org/serie/sin-gluten">Todas las temporadas</a></li>
            </ul>
            </body></html>
        """.trimIndent()
        val sinGluten = HDFullMarkup.parseDetail(Jsoup.parse(sinGlutenHtml, "https://hdfull.org/serie/sin-gluten"), "https://hdfull.org/serie/sin-gluten")
        assertEquals("99112", sinGluten.showId)
        assertEquals("sin-gluten", sinGluten.showPermalink)
        assertEquals("Un chef con problemas debe reinventarse.", sinGluten.plot)
        assertTrue(sinGluten.seasons.isEmpty())

        // Episodes returned by action=season even without permalink/show nested object resolve cleanly via fallbacks
        val seasonJsonWithoutShow = """
            [{"id":"7771","season":"1","episode":"1","thumbnail":"ethumb_sg_1.jpg","languages":["ESP"],"title":{"es":"Piloto"}}]
        """.trimIndent()
        val parsedFallback = HDFullMarkup.parseEpisodesJson(
            jsonText = seasonJsonWithoutShow,
            baseUrl = "https://hdfull.org",
            uiLanguage = "es",
            fallbackPermalink = "sin-gluten",
            fallbackShowTitle = "Sin gluten",
        )
        assertEquals(1, parsedFallback.size)
        assertEquals("https://hdfull.org/serie/sin-gluten/temporada-1/episodio-1", parsedFallback[0].episodeUrl)
        assertEquals("Piloto", parsedFallback[0].episodeTitle)
        assertEquals("Sin gluten", parsedFallback[0].showTitle)

        val seriesHtml = """
            <html><body>
            <div class="summary-overlay-wrapper" itemscope itemtype="http://schema.org/TVSeries">
              <div id="summary-title" itemprop="name">Tierra de mafiosos</div>
              <div class="show-details">
                <p><span>Estado: </span><a>Emitiendo actualmente</a></p>
                <p><span>Año: </span><a href="https://hdfull.org/buscar/year/2025">2025</a></p>
              </div>
            </div>
            <ul id="season-list">
              <li><a href="https://hdfull.org/serie/mobland">Todas</a></li>
              <li><a href="https://hdfull.org/serie/mobland/temporada-1">1</a></li>
              <li><a href="https://hdfull.org/serie/mobland/temporada-2">2</a></li>
            </ul>
            </body></html>
        """.trimIndent()
        val series = HDFullMarkup.parseDetail(Jsoup.parse(seriesHtml, "https://hdfull.org/serie/mobland"), "https://hdfull.org/serie/mobland")
        assertEquals(HDFullMediaKind.SERIES, series.kind)
        assertEquals(true, series.isOngoing)
        assertEquals(2, series.seasons.size)
        assertEquals(1, series.seasons[0].seasonNumber)
        assertEquals("https://hdfull.org/serie/mobland/temporada-2", series.seasons[1].url)

        val epDetail = HDFullMarkup.parseDetail(
            Jsoup.parse("<html><body><div class='summary-overlay-wrapper' itemtype='http://schema.org/TVEpisode'></div></body></html>", "https://hdfull.org/serie/mobland/temporada-2/episodio-1"),
            "https://hdfull.org/serie/mobland/temporada-2/episodio-1",
        )
        assertEquals(HDFullMediaKind.EPISODE, epDetail.kind)
        assertEquals("https://hdfull.org/serie/mobland", epDetail.parentSeriesUrl)
    }

    @Test
    fun `extracts season context, unpacker, and host streams`() {
        val seasonHtml = "<script>var sid = '44123'; var ssid = '8812';</script>"
        val ctx = HDFullMarkup.parseSeasonContext(seasonHtml)
        assertNotNull(ctx)
        assertEquals("44123" to "8812", ctx)

        val packed = "eval(function(p,a,c,k,e,d){while(c--)if(k[c])p=p.replace(new RegExp('\\\\b'+c.toString(a)+'\\\\b','g'),k[c]);return p}('0.1=\"//2.3/4/5/6.7\";',8,8,'MDCore|wurl|mxdrop|bz|v|xyz99|video|mp4'.split('|'),0,{}))"
        val unpacked = HDFullJsUnpacker.unpackAll(packed)
        assertTrue(unpacked.contains("//mxdrop.bz/v/xyz99/video.mp4"))
        assertEquals("https://mxdrop.bz/v/xyz99/video.mp4", HDFullHostParsers.extractMixDropStream(packed))

        val powHtml = """
            <script>
            grecaptcha.render(gcon, {sitekey: '6LfsXx4TAAAAAG7fRIpL2LpS_NLxj1HBlotEDhT7', callback: fn});
            </script>
        """.trimIndent()
        assertEquals("6LfsXx4TAAAAAG7fRIpL2LpS_NLxj1HBlotEDhT7", HDFullHostParsers.extractRecaptchaSiteKey(powHtml))
        assertEquals(
            "https://powwideo.org/video-5714q9t44w77-920x560.html",
            HDFullHostParsers.resolvePowVideoPostUrl("https://powwideo.org/embed-5714q9t44w77-920x560.html"),
        )
    }

    @Test
    fun `handles auth detection, csrf parsing, and session store`() {
        val store = InMemoryHDFullSessionStore()
        val data = HDFullSessionData(
            cookieHeader = "PHPSESSID=abc123; remember=tok",
            username = "testuser",
            password = "secret",
            uiLanguage = "en",
            baseUrl = "hdfull.sbs/",
        )
        store.save(data)
        val saved = store.read()
        assertTrue(saved.hasPhpSession())
        assertTrue(saved.hasCredentials())
        assertEquals("https://hdfull.sbs", saved.normalizedBaseUrl())

        val cookieHeader = HDFullAuthHelper.buildEffectiveCookieHeader(saved)
        assertTrue(cookieHeader.contains("PHPSESSID=abc123"))
        assertTrue(cookieHeader.contains("language=en"))

        assertTrue(HDFullAuthHelper.looksLikeLoginPage(302, "https://hdfull.org/login", ""))
        assertTrue(HDFullAuthHelper.looksLikeLoginPage(200, "https://hdfull.org/", "<form id=\"popup_login_form\"></form>"))
        assertFalse(HDFullAuthHelper.looksLikeLoginPage(200, "https://hdfull.org/", "<script>var uid = '9812';</script><form id=\"popup_login_form\"></form>"))
        assertNull(HDFullAuthHelper.extractLoggedUid("<script>var uid = '0';</script>"))
        assertEquals("9812", HDFullAuthHelper.extractLoggedUid("<script>var uid = '9812';</script>"))

        val csrfHtml = "<input type='hidden' name='__csrf_magic' value='sid:deadbeef,12345' />"
        assertEquals("sid:deadbeef,12345", HDFullAuthHelper.extractCsrfToken(csrfHtml))
        assertEquals("Contraseña incorrecta.", HDFullAuthHelper.translateLoginError("invalid_credentials"))
    }

    @Test
    fun `decrypts a real episode var ad from the site into every streaming mirror`() {
        // `var ad` real de «Tulsa King» 3x1 (página de episodio de hdfull.org).
        // Contiene 19 entradas: 15 de streaming y 4 de descarga (Rapidgator).
        val adReal =
            "aQswd3IwSDBBR0NDQEJDRjA6MAACfQZ3cnMCMEgwPzA6MHF9cnMwSDADP3h4QkYBenh5c3IwOjB6b3x1MEgwU2FeMDowAQVv" +
            "encECTBIMHZyRUA+MA06CzB3cjBIMEFHQkZCPkVHMDowAAJ9BndycwIwSDA/MDowcX1yczBIMApxQ3JvAwp0c3lyQDA6MHpv" +
            "fHUwSDBTYV4wOjABBW96dwQJMEgwdnI/PkY+MA06CzB3cjBIMEFHQkZBPj9GMDowAAJ9BndycwIwSDA/MDowcX1yczBIMAF0" +
            "RER1b3FCBgh3QzA6MHpvfHUwSDBTYV4wOjABBW96dwQJMEgwdnI/PkY+MA06CzB3cjBIMEFHQkY/Rj5FMDowAAJ9BndycwIw" +
            "SDA/MDowcX1yczBIMHoKRn1DRkFFdD8DeTA6MHpvfHUwSDBTYV4wOjABBW96dwQJMEgwdnI/PkY+MA06CzB3cjBIMEFHQkY/" +
            "RkBEMDowAAJ9BndycwIwSDA/MDowcX1yczBIMD9FAHpDfHF5CQpxejA6MHpvfHUwSDBTYV4wOjABBW96dwQJMEgwdnJFQD4w" +
            "DToLMHdyMEgwQUdDQ0BCQ0cwOjAAAn0Gd3JzAjBIMEAwOjBxfXJzMEgwRXhFcEI+dAN6QHNHMDowem98dTBIMFNhXjA6MAEF" +
            "b3p3BAkwSDB2ckVAPjANOgswd3IwSDBBR0JGP0Y+RjA6MAACfQZ3cnMCMEgwQDA6MHF9cnMwSDB6ewpxP29yb30HQHYwOjB6" +
            "b3x1MEgwU2FeMDowAQVvencECTBIMHZyPz5GPjANOgswd3IwSDBBR0JGQj9BQjA6MAACfQZ3cnMCMEgwPz4wOjBxfXJzMEgw" +
            "b3RBRnNEPkB0P0I/QkI/cHI+Q3I+RHFwb0VHR0VEQ3IwOjB6b3x1MEgwU2FeMDowAQVvencECTBIMHZyPz5GPjANOgswd3Iw" +
            "SDBBR0JGQj5FQzA6MAACfQZ3cnMCMEgwPz4wOjBxfXJzMEgwP0ZGcUVwP0VBdD5HcUFxQ3JDcUBGR3FEQUFvQ0RGPkUwOjB6" +
            "b3x1MEgwU2FeMDowAQVvencECTBIMHZyPz5GPjANOgswd3IwSDBBR0JGQT4/RzA6MAACfQZ3cnMCMEgwPz4wOjBxfXJzMEgw" +
            "cD9yQ3RvRkJ0QEU+QkVGQURBRj5Hc3JEPj5HRkF0cj8wOjB6b3x1MEgwU2FeMDowAQVvencECTBIMHZyPz5GPjANOgswd3Iw" +
            "SDBBR0JGQj9BQTA6MAACfQZ3cnMCMEgwPz4wOjBxfXJzMEgwcUZEQD8+dEdEcj8+R0U+QnBHc0BzcUNxcT9vcXBwcnIwOjB6" +
            "b3x1MEgwU2FeMDowAQVvencECTBIMHZyPz5GPjANOgswd3IwSDBBR0JGQT5APjA6MAACfQZ3cnMCMEgwQj4wOjBxfXJzMEgw" +
            "cnl5BXUARQEHQHo/MDowem98dTBIMFNhXjA6MAEFb3p3BAkwSDB2cj8+Rj4wDToLMHdyMEgwQUdDQ0FCR0MwOjAAAn0Gd3Jz" +
            "AjBIMD8wOjBxfXJzMEgwfQhGd3h5PncDb3ZDMDowem98dTBIMFpPYjA6MAEFb3p3BAkwSDB2ckVAPjANOgswd3IwSDBBR0ND" +
            "QUJHRjA6MAACfQZ3cnMCMEgwQDA6MHF9cnMwSDB9AW8DAQZ9BAd2b3YwOjB6b3x1MEgwWk9iMDowAQVvencECTBIMHZyRUA+" +
            "MA06CzB3cjBIMEFHQ0NBQz5EMDowAAJ9BndycwIwSDA/MDowcX1yczBIMAUIB3MCRwYIQHVzQTA6MHpvfHUwSDBTYV5hY1Aw" +
            "OjABBW96dwQJMEgwdnJFQD4wDToLMHdyMEgwQUdCQkJAQj4wOjAAAn0Gd3JzAjBIMD8wOjBxfXJzMEgwCABCBgdwRz5EPj97" +
            "MDowem98dTBIMFNhXmFjUDA6MAEFb3p3BAkwSDB2cj8+Rj4wDToLMHdyMEgwQUdDQ0FDPkIwOjAAAn0Gd3JzAjBIMEAwOjBx" +
            "fXJzMEgwAnoACXAEewM+dXNCMDowem98dTBIMFNhXmFjUDA6MAEFb3p3BAkwSDB2ckVAPjANOgswd3IwSDBBR0JCQT4+QDA6" +
            "MAACfQZ3cnMCMEgwPzA6MHF9cnMwSDB7P3oCekcERnt9RQgwOjB6b3x1MEgwU1xVMDowAQVvencECTBIMHZyBAYwDToLMHdy" +
            "MEgwQUdCQkE+Pj8wOjAAAn0Gd3JzAjBIMEAwOjBxfXJzMEgweQp9BHsDAHM/dQIAMDowem98dTBIMFNcVTA6MAEFb3p3BAkw" +
            "SDB2cgQGMA1r"

        val html = """
            <script>
                var ad = '$adReal';
            </script>
        """.trimIndent()

        val doc = Jsoup.parse(html, "https://hdfull.org/serie/tulsa-king/3/1")
        val mirrors = HDFullMarkup.parsePlayableMirrors(html, doc, preferredAudio = "ALL")

        assertEquals(15, mirrors.size)
        val porIdioma = mirrors.groupingBy { it.langCode }.eachCount()
        assertEquals(mapOf("LAT" to 2, "ESPSUB" to 3, "ESP" to 8, "ENG" to 2), porIdioma)
        // Los espejos de descarga (Rapidgator, 10) nunca se listan como reproducibles.
        assertTrue(mirrors.none { it.providerId == "10" })
        // Los dos espejos latinos son PowVideo y Streamplay.
        val latinos = mirrors.filter { it.langCode == "LAT" }.map { it.embedUrl }.sorted()
        assertEquals(
            listOf(
                "https://powwideo.org/embed-ox8ijk0isah5-920x560.html",
                "https://streamplay.to/embed-oqasqvotwhah-920x560.html",
            ),
            latinos,
        )
    }

    @Test
    fun `reads the player post form published by powvideo pages`() {
        val html = """
            <html><body>
              <div class="play-box"></div>
              <form method="POST" action="https://powwideo.org/embed-m3azrtq8o6o4-920x560.html">
                  <input type="hidden" name="op" value="embed">
                  <input type="hidden" name="token" value="">
              </form>
            </body></html>
        """.trimIndent()

        val form = HDFullHostParsers.firstPostForm(html, "https://powwideo.org/embed-m3azrtq8o6o4-920x560.html")
        assertNotNull(form)
        assertEquals("https://powwideo.org/embed-m3azrtq8o6o4-920x560.html", form!!.action)
        assertEquals("embed", form.fields["op"])
        assertEquals("", form.fields["token"])
        assertTrue(HDFullHostParsers.esFormularioDeReproductor(form))
    }

    @Test
    fun `builds the aShellYou command that dumps logcat and the plugin log to Downloads`() {
        val comando = HDFullLog.comandoAShellYou()
        assertTrue(comando.contains("logcat -d -s HDFull"))
        assertTrue(comando.contains("/storage/emulated/0/Download/hdfull.txt"))
        assertFalse(comando.contains(";"))
        assertTrue(HDFullLog.rutaRegistro().contains("hdfull.log"))
    }

    @Test
    fun `builds a short readable excerpt of a player response for the log`() {
        val html = """
            <html><head><script>var secreto = 1;</script></head>
            <body><form method="POST" action="https://powwideo.org/x"><input name="op" value="embed"></form></body></html>
        """.trimIndent()

        val extracto = extractoRespuesta(html, 60)
        assertFalse(extracto.contains("secreto"))
        assertTrue(extracto.contains("form"))
        assertTrue(extracto.length <= 61)
    }

    @Test
    fun `reads the recaptcha reload token and detects the null answer`() {
        val conToken = ")]}'\n[\"rresp\",\"0cAFcWeA7LpYY0Q01NgeXPlUU_EDmwNY3DWcOsbZru4\",null,null,null,null,0]"
        assertEquals("0cAFcWeA7LpYY0Q01NgeXPlUU_EDmwNY3DWcOsbZru4", tokenDeRecarga(conToken))
        val sinToken = ")]}'\n[\"rresp\",null,null,null,null,null,0]"
        assertEquals("", tokenDeRecarga(sinToken))
        assertEquals("", tokenDeRecarga(""))
    }
}
