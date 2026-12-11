package com.menorah.sololatino

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

/**
 * Pruebas offline de la extensión SoloLatino.
 *
 * Los fragmentos HTML provienen de páginas reales de sololatino.net (guardadas con el
 * navegador) y los vectores del escudo `X-SL-Render` se calcularon con el mismo
 * algoritmo que publica el app.js del sitio: SHA-256 de `<token>:<minuto>:<sal>`
 * truncado a 16 caracteres hexadecimales sobre la hora del servidor.
 */
class SoloLatinoParsingTest {

    private fun doc(html: String) = Jsoup.parse(html, SoloLatinoMarkup.DEFAULT_MAIN_URL)

    // ------------------------------------------------------------ escudo X-SL-Render

    @Test
    fun `el escudo X-SL-Render reproduce el algoritmo del appjs del sitio`() {
        assertEquals("3b61ec634a04a4f6", SoloLatinoMarkup.renderShieldHeader("abc123", 12_345_678L))
        assertEquals(
            "3befe5e0ab83783a",
            SoloLatinoMarkup.renderShieldHeader("eyJpdiI6ImpsV2hLeXYxSkg2ZXFZcTJUZStuTUE9PSI", 30_000_123L),
        )
        // El resultado es siempre un prefijo del hex digest completo de 64 caracteres.
        val full = SoloLatinoMarkup.sha256Hex("abc123:12345678:sololatino_render_shield_2026")
        assertEquals(64, full.length)
        assertEquals(full.take(16), SoloLatinoMarkup.renderShieldHeader("abc123", 12_345_678L))
    }

    @Test
    fun `el minuto del escudo usa la hora del servidor`() {
        assertEquals(29_930_464L, SoloLatinoMarkup.epochMinute(1_795_827_861_000L))
        // Con un reloj local 60 s atrasado, el offset del servidor corrige el minuto.
        assertEquals(29_930_463L, SoloLatinoMarkup.epochMinute(1_795_827_861_000L, serverOffsetMs = -60_000L))
    }

    @Test
    fun `la cabecera Date produce un offset utilizable`() {
        val offset = SoloLatinoMarkup.serverOffsetMs("Tue, 08 Dec 2026 17:29:18 GMT", nowMs = 1_796_750_957_000L)
        assertNotNull(offset)
        assertEquals(1_000L, offset)
        assertNull(SoloLatinoMarkup.serverOffsetMs(null))
        assertNull(SoloLatinoMarkup.serverOffsetMs("fecha-invalida"))
    }

    @Test
    fun `el token XSRF se decodifica como Laravel`() {
        assertEquals("eyJhIjoxfQ==", SoloLatinoMarkup.decodeXsrfCookie("eyJhIjoxfQ%3D%3D"))
        assertEquals("sin-encoding", SoloLatinoMarkup.decodeXsrfCookie("sin-encoding"))
        assertNull(SoloLatinoMarkup.decodeXsrfCookie(null))
    }

    // --------------------------------------------------------------------- tarjetas

    private val listingHtml = """
        <html><body>
        <div class="card">
          <a href="https://sololatino.net/pelicula/street-fighter">
            <div class="card__poster-wrap">
              <img alt="Street Fighter" class="card__poster" src="https://image.tmdb.org/t/p/w500/rmTVgrYx06UuXirxQgDYYvJ8pwq.jpg"/>
              <span class="badge card__badge badge-movie">Película</span>
              <span class="card__rating">★ 6.2</span>
            </div>
          </a>
          <div class="card__info"><p class="card__title">Street Fighter</p><span class="card__year">2026</span></div>
        </div>
        <div class="card">
          <a href="https://sololatino.net/serie/hotaru-no-yomeiri">
            <div class="card__poster-wrap">
              <img alt="Boda de Luciérnagas" class="card__poster" src="https://image.tmdb.org/t/p/w500/1RXEvHmis1oKTAWtKOrzJqenpb6.jpg"/>
              <span class="badge card__badge badge-anime">Anime</span>
              <span class="card__rating">★ 8.9</span>
            </div>
          </a>
          <div class="card__info"><p class="card__title">Boda de Luciérnagas</p></div>
        </div>
        <div class="card">
          <a href="/serie/yellowjackets">
            <div class="card__poster-wrap">
              <img alt="Yellowjackets" class="card__poster" src="https://image.tmdb.org/t/p/w500/xRnGrn7Z7SC0KIBodocoU1QgDZF.jpg"/>
              <span class="badge card__badge badge-dorama">Dorama</span>
            </div>
          </a>
          <div class="card__info"><p class="card__title">Yellowjackets</p></div>
        </div>
        </body></html>
    """.trimIndent()

    @Test
    fun `las tarjetas de listado parsean titulo tipo rating y anyo`() {
        val cards = SoloLatinoMarkup.parseCards(doc(listingHtml))
        assertEquals(3, cards.size)

        val movie = cards[0]
        assertEquals(SoloLatinoMarkup.SoloCardKind.MOVIE, movie.kind)
        assertEquals("Street Fighter", movie.title)
        assertEquals("https://sololatino.net/pelicula/street-fighter", movie.url)
        assertEquals(2026, movie.year)
        assertEquals(6200, movie.rating)
        assertEquals("https://image.tmdb.org/t/p/w500/rmTVgrYx06UuXirxQgDYYvJ8pwq.jpg", movie.posterUrl)

        assertEquals(SoloLatinoMarkup.SoloCardKind.ANIME, cards[1].kind)
        assertNull(cards[1].year)
        assertEquals(8900, cards[1].rating)

        // Tarjeta con href relativo: se resuelve contra la URL base.
        val dorama = cards[2]
        assertEquals(SoloLatinoMarkup.SoloCardKind.DORAMA, dorama.kind)
        assertEquals("https://sololatino.net/serie/yellowjackets", dorama.url)
    }

    // -------------------------------------------------------------- home episodios

    @Test
    fun `los ultimos episodios del home apuntan a la serie y aplanan el titulo`() {
        val html = """
            <html><body>
            <a class="ep-card ep-card--carousel" href="https://sololatino.net/serie/yellowjackets/temporada-4/episodio-2">
              <div class="ep-card__thumb">
                <img alt="Yellowjackets" src="https://image.tmdb.org/t/p/w500/vaGyVn9uTp7A6f3xzMZZehU0KWN.jpg"/>
                <span class="badge-nuevo">NUEVO</span>
              </div>
              <div class="ep-card__info">
                <p class="ep-card__series truncate">Yellowjackets</p>
                <p class="ep-card__ep truncate">T4E2 — Human Interest</p>
              </div>
            </a>
            </body></html>
        """.trimIndent()
        val episodes = SoloLatinoMarkup.parseHomeEpisodes(doc(html))
        assertEquals(1, episodes.size)
        val ep = episodes.first()
        assertEquals("Yellowjackets", ep.seriesTitle)
        assertEquals("Human Interest", ep.episodeName)
        assertEquals("https://sololatino.net/serie/yellowjackets/temporada-4/episodio-2", ep.url)
        assertEquals("https://sololatino.net/serie/yellowjackets", ep.seriesUrl)
        assertEquals(4, ep.season)
        assertEquals(2, ep.episode)
    }

    // -------------------------------------------------------------- episodios serie

    @Test
    fun `los episodios de una serie parsean temporada numero fecha y descripcion`() {
        val html = """
            <html><body>
            <a class="ep-item border-b last:border-0" href="https://sololatino.net/serie/the-boys-2019/temporada-1/episodio-1">
              <img alt="E1" class="ep-thumb" src="https://image.tmdb.org/t/p/w500/83vFYTHtCqWwaDtZluSU8bmnFYG.jpg"/>
              <div class="flex-1 min-w-0">
                <p class="ep-num">E1</p>
                <p class="text-sm font-semibold text-white leading-tight">Las reglas del juego</p>
                <p class="text-xs mt-1 line-clamp-2">Hughie Campbell, vendedor en una tienda, se junta con Billy Carnicero.</p>
                <p class="text-xs mt-1">25/07/2019</p>
              </div>
              <button class="ep-watch-btn btn-icon" data-episode-id="356" title="Marcar como visto"></button>
            </a>
            <a class="ep-item" href="https://sololatino.net/serie/the-boys-2019/temporada-2/episodio-8">
              <div class="flex-1 min-w-0">
                <p class="ep-num">E8</p>
                <p class="text-sm font-semibold text-white leading-tight">Lo que yo sé</p>
                <p class="text-xs mt-1">01/10/2020</p>
              </div>
            </a>
            </body></html>
        """.trimIndent()
        val episodes = SoloLatinoMarkup.parseEpisodes(doc(html))
        assertEquals(2, episodes.size)

        val first = episodes[0]
        assertEquals("https://sololatino.net/serie/the-boys-2019/temporada-1/episodio-1", first.url)
        assertEquals(1, first.season)
        assertEquals(1, first.episode)
        assertEquals("Las reglas del juego", first.name)
        assertEquals("25/07/2019", first.date)
        assertEquals("Hughie Campbell, vendedor en una tienda, se junta con Billy Carnicero.", first.description)

        val second = episodes[1]
        assertEquals(2, second.season)
        assertEquals(8, second.episode)
        assertNull(second.posterUrl)
        assertNull(second.description)
    }

    // ---------------------------------------------------------------- reproductores

    @Test
    fun `los botones de servidor se agrupan por idioma y excluyen trailers`() {
        val html = """
            <html><body>
            <button class="player-tab active" data-lang-tab="mx">Latino</button>
            <div class="mb-3" data-lang-group="mx">
              <div class="flex gap-2 flex-wrap">
                <button class="server-btn active" data-server-btn=""
                  data-player-token="eyJpdiI6ImpsV2hLeXYxSkg2ZXFZcTJUZStuTUE9PSI"
                  data-resolved-url="https://player.pelisserieshoy.com/f/tt1190634-5x08?et=v1.abc">⭐ Principal</button>
                <button class="server-btn" data-server-btn=""
                  data-player-token="eyJpdiI6Im1kQUFQc1g0SExrUTJqUzVVYXd1Vnc9PSI"
                  data-resolved-url="https://embed69.org/f/tt1190634-5x08">Servidor 2</button>
                <button class="server-btn" data-server-btn=""
                  data-player-token="tok-trailer">Ver Trailer</button>
                <button class="server-btn" data-server-btn=""
                  data-player-token="tok-proximo">Próximamente</button>
              </div>
            </div>
            </body></html>
        """.trimIndent()
        val servers = SoloLatinoMarkup.parsePlayerServers(doc(html))

        assertEquals(2, servers.size)
        assertEquals("mx", servers[0].lang)
        assertEquals("⭐ Principal", servers[0].label)
        assertEquals("eyJpdiI6ImpsV2hLeXYxSkg2ZXFZcTJUZStuTUE9PSI", servers[0].token)
        assertEquals("https://player.pelisserieshoy.com/f/tt1190634-5x08?et=v1.abc", servers[0].resolvedUrl)
        assertEquals("/api/player-url", servers[0].endpoint)

        assertEquals("Servidor 2", servers[1].label)
        assertEquals("https://embed69.org/f/tt1190634-5x08", servers[1].resolvedUrl)

        assertTrue(servers.none { "trailer".equals(it.label, ignoreCase = true) })
    }

    @Test
    fun `el reproductor perezoso data-lazy-embed se registra con su endpoint`() {
        val html = """
            <html><body>
            <div id="player" data-lazy-embed="tok-lazy-123"></div>
            </body></html>
        """.trimIndent()
        val servers = SoloLatinoMarkup.parsePlayerServers(doc(html))
        assertEquals(1, servers.size)
        assertEquals("tok-lazy-123", servers[0].token)
        assertEquals("/api/player-embed", servers[0].endpoint)
    }

    // ------------------------------------------------------------------ breadcrumb

    @Test
    fun `el breadcrumb de un episodio revela la serie padre`() {
        val html = """
            <html><body>
            <nav aria-label="breadcrumb" class="text-xs mb-5 flex items-center gap-1.5 flex-wrap">
              <a href="https://sololatino.net/">Inicio</a>
              <a href="https://sololatino.net/serie/the-boys-2019">The Boys</a>
              <a href="https://sololatino.net/serie/the-boys-2019">T5</a>
            </nav>
            </body></html>
        """.trimIndent()
        val episodeUrl = "https://sololatino.net/serie/the-boys-2019/temporada-5/episodio-8"
        assertEquals("https://sololatino.net/serie/the-boys-2019", SoloLatinoMarkup.parentSeriesUrl(doc(html), episodeUrl))
    }

    @Test
    fun `la deteccion de anime usa el breadcrumb y no el badge de genero`() {
        // «The Boys» tiene fichas de anime en recomendaciones (badge-anime) pero su
        // sección es Series: la extensión anterior se equivocaba con esto.
        val seriesHtml = """
            <html><body>
            <nav aria-label="breadcrumb">
              <a href="https://sololatino.net/">Inicio</a>
              <a href="https://sololatino.net/series">Series</a>
            </nav>
            <div class="flex flex-wrap gap-2 mb-3 items-center">
              <span class="badge badge-series">Serie</span><span class="badge">TV-MA</span>
            </div>
            <div class="card"><span class="badge card__badge badge-anime">Anime</span></div>
            </body></html>
        """.trimIndent()
        assertEquals(
            SoloLatinoMarkup.SoloCardKind.SERIES,
            SoloLatinoMarkup.kindFromDocument(doc(seriesHtml), "https://sololatino.net/serie/the-boys-2019", null),
        )

        val animeHtml = """
            <html><body>
            <nav aria-label="breadcrumb">
              <a href="https://sololatino.net/">Inicio</a>
              <a href="https://sololatino.net/animes">Animes</a>
            </nav>
            </body></html>
        """.trimIndent()
        assertEquals(
            SoloLatinoMarkup.SoloCardKind.ANIME,
            SoloLatinoMarkup.kindFromDocument(doc(animeHtml), "https://sololatino.net/serie/hotaru-no-yomeiri", null),
        )
    }

    @Test
    fun `sin breadcrumb se usa el badge de tipo del encabezado`() {
        val html = """
            <html><body>
            <div class="flex flex-wrap gap-2 mb-3 items-center">
              <span class="badge badge-dorama">Dorama</span><span class="badge">TV-14</span>
            </div>
            </body></html>
        """.trimIndent()
        assertEquals(
            SoloLatinoMarkup.SoloCardKind.DORAMA,
            SoloLatinoMarkup.kindFromDocument(doc(html), "https://sololatino.net/serie/x", null),
        )
    }

    // ------------------------------------------------------------------ paginación

    @Test
    fun `hasNextPage depende del enlace rel=next`() {
        val withNext = """
            <html><body><nav class="pagination mt-8">
              <a href="https://sololatino.net/peliculas?page=2" rel="next">Siguiente</a>
            </nav></body></html>
        """.trimIndent()
        assertTrue(SoloLatinoMarkup.hasNextPage(doc(withNext)))

        val lastPage = """
            <html><body><nav class="pagination mt-8">
              <a href="https://sololatino.net/peliculas?page=428">428</a>
              <span class="pagination__current">429</span>
            </nav></body></html>
        """.trimIndent()
        assertFalse(SoloLatinoMarkup.hasNextPage(doc(lastPage)))
    }

    // -------------------------------------------------------------------- detalle

    @Test
    fun `el detalle de pelicula se toma del JSON-LD`() {
        val html = """
            <html><head>
            <title>Ver Puedes verlo todo (2026) Online Latino HD — SoloLatino.Net</title>
            <meta property="og:title" content="Ver Puedes verlo todo (2026) Online Latino | SoloLatino.Net"/>
            <meta property="og:description" content="Ver Puedes verlo todo (2026) en español latino online. Treinta y cuatro días antes..."/>
            <meta property="og:image" content="https://image.tmdb.org/t/p/w1280/fnIcdPVaO4JAzfLhv8OVEqFK6a7.jpg"/>
            <script type="application/ld+json">{"@context":"https://schema.org","@graph":[
              {"@type":"WebSite","@id":"https://sololatino.net/#website","name":"SoloLatino.Net"},
              {"@type":"Movie","@id":"https://sololatino.net/pelicula/puedes-verlo-todo",
               "name":"Puedes verlo todo",
               "url":"https://sololatino.net/pelicula/puedes-verlo-todo",
               "description":"Treinta y cuatro días antes de ser enviada a prisión.",
               "image":"https://image.tmdb.org/t/p/w500/hcuFuAlGeQy1yKhd3I0hZ5sgCzl.jpg",
               "datePublished":"2026-10-16",
               "duration":"PT175M",
               "contentRating":"R",
               "genre":["Documental"],
               "actor":[{"@type":"Person","name":"Elizabeth Holmes"},{"@type":"Person","name":"Nathan Fielder"}],
               "aggregateRating":{"@type":"AggregateRating","ratingValue":7.1,"ratingCount":41}}
            ]}</script>
            </head><body><h1>Puedes verlo todo</h1></body></html>
        """.trimIndent()

        val detail = SoloLatinoMarkup.parseDetail(doc(html), "https://sololatino.net/pelicula/puedes-verlo-todo", null)
        assertNotNull(detail)
        detail!!
        assertEquals(SoloLatinoMarkup.SoloCardKind.MOVIE, detail.kind)
        assertEquals("Puedes verlo todo", detail.title)
        assertEquals(2026, detail.year)
        assertEquals(listOf("Documental"), detail.tags)
        assertEquals(listOf("Elizabeth Holmes", "Nathan Fielder"), detail.cast)
        assertEquals(7100, detail.rating)
        assertEquals("2h 55m", detail.duration)
        assertEquals("R", detail.contentRating)
        assertEquals("https://image.tmdb.org/t/p/w500/hcuFuAlGeQy1yKhd3I0hZ5sgCzl.jpg", detail.posterUrl)
        assertEquals("https://image.tmdb.org/t/p/w1280/fnIcdPVaO4JAzfLhv8OVEqFK6a7.jpg", detail.backgroundUrl)
        assertTrue(detail.plot!!.startsWith("Treinta y cuatro días"))
        assertTrue(detail.episodes.isEmpty())
    }

    @Test
    fun `las urls de episodio se normalizan`() {
        val episodeUrl = "https://sololatino.net/serie/the-boys-2019/temporada-5/episodio-8"
        assertTrue(SoloLatinoMarkup.isEpisodeUrl(episodeUrl))
        assertFalse(SoloLatinoMarkup.isEpisodeUrl("https://sololatino.net/serie/the-boys-2019"))
        assertEquals(
            "https://sololatino.net/serie/the-boys-2019",
            SoloLatinoMarkup.seriesUrlFromEpisodeUrl(episodeUrl),
        )
    }

    // --------------------------------------------------------- player pelisserieshoy

    @Test
    fun `el token del player pelisserieshoy se extrae del html`() {
        val html = """<script>(function(){ const _t = '3dcf189b8329390d8fab86ebeae50198'; })();</script>"""
        assertEquals("3dcf189b8329390d8fab86ebeae50198", SoloLatinoMarkup.extractPelisToken(html))
        assertNull(SoloLatinoMarkup.extractPelisToken("<script>var otra_cosa = 1;</script>"))
    }

    @Test
    fun `el escaneo del player parsea servidores y errores`() {
        val scan = """{"s":[["Principal","https://srv-a.example/master.m3u8"],["Copia","https://srv-b.example/video.mp4"]],"src":"db"}"""
        val servers = SoloLatinoMarkup.parsePelisScanServers(scan)
        assertEquals(2, servers.size)
        assertEquals("Principal" to "https://srv-a.example/master.m3u8", servers[0])
        assertEquals("Copia" to "https://srv-b.example/video.mp4", servers[1])

        assertEquals(emptyList<Pair<String, String>>(), SoloLatinoMarkup.parsePelisScanServers("""{"error":"rate_limited"}"""))
        assertEquals(emptyList<Pair<String, String>>(), SoloLatinoMarkup.parsePelisScanServers("no-json"))
    }

    @Test
    fun `la resolucion del player devuelve stream y firma`() {
        val pair = SoloLatinoMarkup.parsePelisResolveResponse("""{"u":"https://cdn.example/hls/master.m3u8","sig":"abc123=="}""")
        assertNotNull(pair)
        assertEquals("https://cdn.example/hls/master.m3u8", pair!!.first)
        assertEquals("abc123==", pair.second)

        assertNull(SoloLatinoMarkup.parsePelisResolveResponse("""{"error":"not_found"}"""))
        assertNull(SoloLatinoMarkup.parsePelisResolveResponse("""{"u":"ruta-relativa"}"""))
    }

    @Test
    fun `la url del proxy pphp se construye como el js del player`() {
        val url = SoloLatinoMarkup.buildPelisProxyUrl(
            "https://player.pelisserieshoy.com",
            "https://cdn.example/hls/a b/master.m3u8?x=1&y=2",
            "sig con espacio==",
        )
        assertEquals(
            "https://player.pelisserieshoy.com/p.php?url=https%3A%2F%2Fcdn.example%2Fhls%2Fa%20b%2Fmaster.m3u8%3Fx%3D1%26y%3D2&sig=sig%20con%20espacio%3D%3D",
            url,
        )
        // encodeURIComponent de JS: espacio como %20 (no '+') y sin tocar !'()~
        assertEquals("a%20b", SoloLatinoMarkup.encodeURIComponent("a b"))
        assertEquals("!~*'()", SoloLatinoMarkup.encodeURIComponent("!~*'()"))
        // Sin firma, no se añade el parámetro.
        assertEquals(
            "https://player.pelisserieshoy.com/p.php?url=https%3A%2F%2Fcdn.example%2Fx.m3u8",
            SoloLatinoMarkup.buildPelisProxyUrl("https://player.pelisserieshoy.com/", "https://cdn.example/x.m3u8", ""),
        )
    }

    // ------------------------------------------------------------------------ VOE F7

    @Test
    fun `el descifrador F7 de voe recupera el json original`() {
        val rawJson = """{"source":"https://cdn.voe/master.m3u8","direct_access_url":"https://cdn.voe/ep1.mp4"}"""
        val b2 = Base64.getEncoder().encodeToString(rawJson.toByteArray(StandardCharsets.UTF_8))
        val rev = b2.reversed()
        val shifted = buildString { for (c in rev) append((c.code + 3).toChar()) }
        val b1 = Base64.getEncoder().encodeToString(shifted.toByteArray(StandardCharsets.UTF_8))
        // En los payloads reales de VOE los tokens (@$, ^^, ~@, %?, *~, !!, #&) se
        // INSERTAN como separadores entre los caracteres base64; decodificar es
        // quitarlos, no sustituir letras por ellos.
        val withNoise = buildString {
            val tokens = listOf("@\$", "^^", "~@", "%?", "*~", "!!", "#&")
            b1.forEachIndexed { i, c ->
                append(c)
                if (i % 9 == 0) append(tokens[(i / 9) % tokens.size])
            }
        }
        val rot = buildString {
            for (c in withNoise) {
                when (c) {
                    in 'a'..'z' -> append('a' + (c - 'a' + 13) % 26)
                    in 'A'..'Z' -> append('A' + (c - 'A' + 13) % 26)
                    else -> append(c)
                }
            }
        }
        val html = """<script type="application/json">["$rot"]</script>"""

        val decoded = SoloLatinoVoeDecoder.extractPayloadFromHtml(html)
        assertNotNull(decoded)
        assertEquals("https://cdn.voe/master.m3u8", decoded!!.path("source").asText())
        assertEquals("https://cdn.voe/ep1.mp4", decoded.path("direct_access_url").asText())
    }

    @Test
    fun `el descifrador f7 resuelve un payload real de voe`() {
        // Payload capturado de un espejo real de VOE (dic 2026); decodifica a un JSON
        // con "source" (m3u8 firmado) y metadatos del reproductor.
        val payload = "DQAk@\$GUp8~@AIk4%?IScx*~rI1o!!KUqM^^Jy19~@o1gq#&sHx1@\$KTkl~@oHki#&AScp^^rQkM^^KGAi^^AJMf~@rzkZ#&rwqT~@HUuV%?oHj5#&GTky*~rJ81~@MakM!!pTqc~@q0cq~@sH1T~@G2kV^^I1Ah!!KHME@\$rwEj~@G29a*~E1Oh#&JK1E^^Z1En^^KQMH%?FyO8~@KRqq@\$AyOX!!HzgA%?oIR3!!GSqp%?sTcU#&KKcZ*~pSO7!!ISqG@\$rS1T#&HGIR^^oIN2#&GSqG~@rSSo#&KUOR#&E1W9!!Z0qz@\$sI1f*~HU1Z*~oH97*~nyqD~@CT5j*~GGkV#&FIx3!!IT5J%?H2gL#&IRqq#&J2H1*~HGAz~@EJp1!!HKSM*~FTqB@\$M1cH~@oHH0%?G2Me%?J1t4!!M3On^^JSSi%?M29A~@ASIG*~JKOD@\$q3fm#&IQkL!!Fy15!!BUOA!!AIOU%?HwIV!!I1Vm@\$oyqG^^pS1T@\$HUcH^^E1S7#&Z1qq!!pSOg^^HKcz^^oIN3#&JSqF#&AxuK%?H31q*~IyqI@\$BScI%?r281!!MUMq*~J1kC@\$M3OE^^rxIY~@MmEE!!Jx93@\$paSy!!EI02~@KJf4*~FTqp#&KHya%?Az9n!!JKSm#&JSuc^^FHga~@FJ9W%?HwkH#&AyZm#&ESgy%?rQp1%?J3Wm^^pIj4~@A3Ob^^oyyn#&MJ9I!!E1W5^^rwED~@A25U^^Haf7#&Eyg7^^EU1C@\$MyIn!!KUy7@\$pTH2@\$CRcq!!rKcM#&KKui!!AI14~@JGIC~@MwD1*~MJ04%?Iy0m@\$JGMy%?sQE8~@M3yI%?pTIm~@M0gq%?AQkX%?MJ04*~EyWe@\$BUOz@\$oI1k~@nQyM#&FzEf!!IIqa#&oII9*~MU03~@Jx9k%?BScx%?pySn@\$KT00^^oTIh*~HIcC^^oJqn%?M3y6*~AR9z%?p31z#&ryIY@\$M3WA~@oSWf*~raOz%?AQj0!!Ma1M~@AIkg@\$FGIo~@Z1Sn*~KKki!!Fy1f!!ryMq!!sKgn@\$KUOm^^oHkh^^JGIa@\$rKgX@\$MJf8~@ATM9%?JGIp^^oHx1*~JmAE@\$Jy18^^o0cq~@oUcf~@GUMI!!JJuI~@GJ9D#&MT9U^^MmE6!!JTqi#&omMD%?MT99*~M3cz@\$sIR4@\$IScM#&oH1g*~HGD8~@AI1K%?JIuy^^BQuh~@I3WS^^F1yG!!GJkF!!oSD2!!Mz9M!!J2Mi~@GKSZ*~qwAM^^nJkd%?AJMm*~rmIq%?rSyh!!GQyZ%?Iy1k@\$FIca^^pGun#&KUMA#&Ex9f*~A1cq~@oUWg^^GT9I!!AJIU#&o3Sz*~Zmun*~M3yE#&pRj6#&q29F~@oSOo%?KKSW^^Jzqk%?BScp!!qwj0%?MKAI*~Jzqe@\$GHMC*~oRkf~@HzkL^^AI1e%?JGMq^^rRyX*~MJx8~@JzEh%?JIgp%?nIIY@\$MGEW#&pS1i~@IKOZ@\$qyt1%?MaMW^^pS05~@GUky%?p1In*~M2f8^^JJDm^^r1ca%?q01T!!G29E#&F2Ie^^KKOF@\$oSt1^^KJgM~@Ay14@\$FHcy%?nISk^^MKyi%?Fzq6#&FGIp%?nIIY@\$MGEW~@pS1i*~IKOZ@\$qwZ0@\$JwyZ#&sTM4@\$CScx!!Z0Io#&KT1A%?Ex9a~@q29F%?oUL1@\$KTgA#&FzI2*~FKOq~@oUcf^^GUMI#&JJuI#&GJ9D*~MT9U~@MmE6*~JTqi!!omMD%?MT99*~M3cz%?sIR4^^IScM!!oH1g@\$HGD8@\$AI1K%?JIuy@\$BQuh%?I3WS@\$F1yG%?ASqz^^sS1f%?MGkV^^pH0m~@KRqD*~sTMg!!HQj3#&AJMe*~KHMD%?ryug%?HQkR~@AzMj!!GU1D%?sQqJ!!HQqV!!I1Am~@KIMG@\$IIIW*~Hxum%?Z1qZ^^FGAH*~AGEj~@M0qE!!J1Ek*~M31q!!FIIk@\$IaSW!!Z1kH#&CRMo!!A0yM^^nUSm#&FIyK*~KIgq#&Izpm~@I29A%?I2ID#&HIuG*~o1H1^^MKuq@\$oSS9*~nz1E#&r25U#&HGtm@\$oI1j^^ERqD*~Z1EK*~HQkL!!pR19%?KRqD~@AxkU%?HwEh^^sIS7*~Z31z*~pSuh^^HQML@\$oyL2#&nxyz#&Imj1*~HKOq~@AyIS@\$FJ9p@\$G3Ak~@HGqE*~AIgG^^M1qC^^r01L#&MaOi^^E11g%?KIcq#&oR1M%?JGyE#&J1E6%?M1yG#&ZmkU^^HwEE#&I2I4~@GSgq!!Z1So~@KUp8!!Eyfm%?JGIz~@qx1o%?M3u6%?oTI2@\$B0yx#&BH1n~@Haum@\$F11i~@AScq!!Z2c9!!G2ME^^E1V4*~nyqD#&rKcM@\$HUb7^^Eygg^^ATkD#&sKgX%?MUy6@\$JI14~@omIq%?rSx1*~G2L0%?AJIg#&BSMq@\$Z1x2%?MKj0@\$sTq5^^IKOy~@p2qY!!KGD8%?FzIg#&BUkq#&sKZ1%?HKSS*~F2Ee#&HIqx*~pS1o*~HQIe*~AzI9~@A1cC%?pGun#&MUWE#&Jykg#&ATky^^oySn@\$G21a@\$Jzq5*~rwEC#&MaA9!!MacI#&F2ql*~GJkF#&oSt1~@KUkM!!AzI9#&GHMC~@oSEU@\$Map4%?Iy02*~ERqq@\$ATMU^^HJ5W^^AISh%?EJ1D~@AID1!!HJ1e@\$I1k8~@KRqF!!sRuj@\$HQqH~@FyOf*~GIqD~@Z0kf!!HzkL~@FzHm~@o0ca*~oUcJ!!KK17~@Jykj%?p21Z^^sSyX@\$KKA7*~AJMi^^AScx~@ZmkM~@KKMA%?Jyk9~@o0cq!!oUcT~@HUcR#&E1O6*~ERqD%?AUWg~@GT9m#&J2E9@\$CT9z!!o11j!!KGEA^^pRk2#&ERqF#&r3Wg^^GUWI*~Ay14%?JHcy^^nH1o*~KKOq*~Jzqf%?GHMC#&oSuj#&MKx4~@pRj5^^GRMq@\$nmkX*~MJ9A*~F2Mc@\$FHca%?n1In^^KQAM#&JzIf*~rzkZ~@paAk#&KQt3!!pTuh~@JIcy*~o1IU@\$Hzkl%?oHki!!IGIy@\$oGkM@\$KKMi#&pS1f#&ryMq@\$sKgn@\$KUOm~@oHk1!!HIcq!!pySj^^GUML@\$Jzq8%?IKSF!!oT5o*~KUMS!!pJMm!!FKOZ!!qyt1*~MaMW#&pS05#&GSMq@\$qyIo#&MQZ8^^ATq5~@nmIz%?oUcf#&GUSS!!pJE4@\$GRqK%?nIIj%?Mzf8^^pSj4#&GGMy%?Z1R2*~J3Wm^^pIj4^^A3Ob~@oyyn%?MJ9I^^E1W5*~ryyq*~pySn~@KT08%?Eyg3^^CQIp^^rSEn@\$MUyq%?J1k3%?JIcq^^sJ9o@\$KK1W!!AIk5@\$rwEC*~MaA9@\$MacI*~F2ql@\$GJkF~@oUcn%?MTf4#&pSk3^^JHgx!!Z01T^^G2kH%?F2Ek@\$o3Oz%?qmZ1@\$MGAI#&AzIf^^GJkF~@oQp1^^MKAI*~J2E9%?CRcz@\$nGj1@\$KKy7^^pRk2#&GTkZ~@BHkT%?MKkM%?Ayg5!!MmIy!!qx1T~@G2kZ*~oSWf#&nxca^^n0H2~@J3ya%?AJI2#&GHMC*~o1SY@\$MJgq*~pSWf~@IScq^^qx1n#&KUuM!!AIg5@\$MmIy#&qx1T~@G29M^^pJLm~@p21Z*~pGun@\$MUkW%?FzE9@\$GHMC#&oRkj%?IwyE*~AR9z#&qmAB!!ASSV#&IwIH%?J1D1*~KU1E*~AyOg@\$JSOm*~o1ql@\$pmAE^^sRuW@\$HaEW@\$pJL4~@oxyL%?AyOM*~IGId#&pIqS@\$pmMI@\$pT82^^IayM%?oJu2#&GJ9I#&FH1o~@I253~@Z115^^rxyJ^^ozgh^^JKyA!!oSWf~@oygq^^qH18!!nN==!!"
        val decoded = SoloLatinoVoeDecoder.decryptF7Payload(payload)
        assertNotNull("el payload real de VOE no decodific\u00f3", decoded)
        val source = decoded!!.path("source").asText()
        assertTrue("source no es un m3u8: \$source", source.contains(".m3u8"))
        assertTrue("file_code vac\u00edo", decoded.path("file_code").asText().isNotBlank())
    }

    @Test
    fun `voe encuentra redirecciones javascript y meta refresh`() {
        assertEquals(
            "https://caseyseemavoid.com/e/9bb05eump8bb",
            SoloLatinoVoeDecoder.findRedirectUrl(
                """<script>window.location.href = 'https://caseyseemavoid.com/e/9bb05eump8bb';</script>""",
            ),
        )
        assertEquals(
            "https://voe.example/e/xyz",
            SoloLatinoVoeDecoder.findRedirectUrl(
                """<meta http-equiv="refresh" content="0;url=https://voe.example/e/xyz">""",
            ),
        )
        assertNull(SoloLatinoVoeDecoder.findRedirectUrl("<html><body>sin redirección</body></html>"))
    }

    @Test
    fun `altcha resuelve el proof of work sha256`() {
        // challenge = SHA-256("sal7") → la solución es n = 7.
        val digest = MessageDigest.getInstance("SHA-256").digest("sal7".toByteArray(StandardCharsets.UTF_8))
        val challenge = digest.joinToString("") { "%02x".format(it) }
        val challengeJson = """{"algorithm":"SHA-256","challenge":"$challenge","salt":"sal","signature":"firma","maxnumber":100}"""

        val solved = SoloLatinoVoeDecoder.solveAltchaPayload(challengeJson)
        assertNotNull(solved)
        val decoded = String(Base64.getDecoder().decode(solved!!), StandardCharsets.UTF_8)
        assertTrue(decoded.contains("\"number\":7"))
        assertTrue(decoded.contains("\"salt\":\"sal\""))
    }

    // -------------------------------------------------------------------- varios

    @Test
    fun `isCloudflareChallenge detecta retos y baneos`() {
        assertTrue(SoloLatinoMarkup.isCloudflareChallenge(403, "<html>hola</html>", "challenge"))
        assertTrue(SoloLatinoMarkup.isCloudflareChallenge(503, "Just a moment...", null))
        assertTrue(SoloLatinoMarkup.isCloudflareChallenge(403, "Attention Required! | Cloudflare Ray ID", null))
        assertFalse(SoloLatinoMarkup.isCloudflareChallenge(200, "<html>ok</html>", null))
        assertFalse(SoloLatinoMarkup.isCloudflareChallenge(404, "no encontrado", null))
    }

    @Test
    fun `el iframe ya montado sirve de respaldo cuando la API falla`() {
        val html = """
            <div class="tab-panel" data-tab-panel="reproductores">
              <div data-lang-group="mx">
                <button data-server-btn data-player-token="tok-1">Principal</button>
              </div>
              <div class="player-wrap"><div id="player-frame">
                <iframe src="https://player.pelisserieshoy.com/f/tt2210463?et=v1.123.abc"></iframe>
              </div></div>
            </div>
        """.trimIndent()
        val servers = SoloLatinoMarkup.parsePlayerServers(doc(html))
        assertEquals(2, servers.size)
        assertTrue(servers.any { it.token == "tok-1" })
        assertTrue(servers.any { it.resolvedUrl == "https://player.pelisserieshoy.com/f/tt2210463?et=v1.123.abc" })
    }

    @Test
    fun `un iframe de publicidad no se toma por reproductor`() {
        val html = """
            <div id="player-frame"><iframe src="https://ads.ejemplo.com/banner.html"></iframe></div>
        """.trimIndent()
        assertTrue(SoloLatinoMarkup.parsePlayerServers(doc(html)).isEmpty())
    }

    // -------------------------------------------------------------- CSRF (Sanctum)

    @Test
    fun `el token CSRF se lee del meta de la pagina`() {
        val doc = doc(
            """<html><head><meta name="csrf-token" content="VCRewF8oLlSIhtx3UTKWbyerxlNHWiD5AuBgDQtJ">""" +
                "</head><body></body></html>",
        )
        assertEquals("VCRewF8oLlSIhtx3UTKWbyerxlNHWiD5AuBgDQtJ", SoloLatinoMarkup.parseCsrfMeta(doc))
    }

    @Test
    fun `sin meta CSRF no se inventa un token`() {
        assertNull(SoloLatinoMarkup.parseCsrfMeta(doc("<html><head></head><body></body></html>")))
        assertNull(SoloLatinoMarkup.parseCsrfMeta(doc("""<meta name="csrf-token" content="   ">""")))
    }

    @Test
    fun `la cookie XSRF de Laravel se decodifica para la cabecera`() {
        // Laravel guarda la cookie URL-encoded; la cabecera X-XSRF-TOKEN lleva el valor decodificado.
        val raw = "eyJpdiI6IjAifQ%3D%3D"
        assertEquals("eyJpdiI6IjAifQ==", SoloLatinoMarkup.decodeXsrfCookie(raw))
        assertNull(SoloLatinoMarkup.decodeXsrfCookie("  "))
    }

    // ------------------------------------------------------- reproductor pelisserieshoy

    @Test
    fun `el token del reproductor se lee en sus variantes`() {
        assertEquals("AbC123xyz", SoloLatinoMarkup.extractPelisToken("const _t = 'AbC123xyz';"))
        assertEquals("Tok_9-a", SoloLatinoMarkup.extractPelisToken("window._t=\"Tok_9-a\";"))
        assertEquals("zzz111", SoloLatinoMarkup.extractPelisToken("<div data-tok=\"zzz111\">"))
        assertNull(SoloLatinoMarkup.extractPelisToken("<html>sin token</html>"))
    }

    @Test
    fun `el escaneo de servidores acepta listas y objetos`() {
        val lista = SoloLatinoMarkup.parsePelisScanServers(
            """{"s":[["Principal","https://a.example/f/1"],["Servidor 2","https://b.example/f/1"]]}""",
        )
        assertEquals(2, lista.size)
        assertEquals("Principal" to "https://a.example/f/1", lista[0])

        val objetos = SoloLatinoMarkup.parsePelisScanServers(
            """{"servers":[{"name":"Latino","url":"https://c.example/f/1"},{"u":"https://d.example/f/1"}]}""",
        )
        assertEquals(2, objetos.size)
        assertEquals("Latino" to "https://c.example/f/1", objetos[0])

        assertTrue(SoloLatinoMarkup.parsePelisScanServers("""{"error":"token"}""").isEmpty())
    }

    @Test
    fun `la resolución acepta u o url y varias firmas`() {
        assertEquals(
            "https://cdn.example/x.m3u8" to "abc",
            SoloLatinoMarkup.parsePelisResolveResponse("""{"u":"https://cdn.example/x.m3u8","sig":"abc"}"""),
        )
        assertEquals(
            "https://cdn.example/x.mp4" to "f7",
            SoloLatinoMarkup.parsePelisResolveResponse("""{"url":"https://cdn.example/x.mp4","signature":"f7"}"""),
        )
        assertNull(SoloLatinoMarkup.parsePelisResolveResponse("""{"error":"expirado"}"""))
    }

    // ------------------------------------------------- escudo X-SL-Render (app.js)

    @Test
    fun `el escudo X-SL-Render reproduce el sha256 del app js`() {
        // Valores calculados con sha256("token:minuto:sololatino_render_shield_2026")[0..16],
        // tal como hace `_slP(t)` del bundle del sitio.
        assertEquals(
            "119bfc3413b48c56",
            SoloLatinoMarkup.renderShieldHeader("eyJpdiI6ImFiYyJ9", 29948858L),
        )
        assertEquals("b12905bc9ac6cf3d", SoloLatinoMarkup.renderShieldHeader("tok", 1L))
        assertEquals(16, SoloLatinoMarkup.renderShieldHeader("tok", 1L).length)
    }

    @Test
    fun `el reloj del servidor se aprende de la cabecera Date`() {
        // 2025-12-10T16:38:09Z en milisegundos, con el reloj local 1 s adelantado.
        val now = 1_765_384_689_000L
        assertEquals(now / 60_000L, SoloLatinoMarkup.epochMinute(now))
        assertEquals(
            (now - 914L) / 60_000L,
            SoloLatinoMarkup.epochMinute(now, serverOffsetMs = -914L),
        )
        assertEquals(
            -1_000L,
            SoloLatinoMarkup.serverOffsetMs("Wed, 10 Dec 2025 16:38:08 GMT", now),
        )
        assertNull(SoloLatinoMarkup.serverOffsetMs(null, now))
    }

    @Test
    fun `bodyHint distingue un reto de cloudflare de una ficha`() {
        val reto = SoloLatinoMarkup.bodyHint(
            "<html><head><title>Just a moment...</title></head><body></body></html>",
        )
        assertTrue(reto.contains("reto=cloudflare"))
        assertTrue(reto.contains("Just a moment"))

        // Cloudflare mete `challenge-platform` en páginas normales: no debe parecer un reto.
        val ficha = SoloLatinoMarkup.bodyHint(
            "<html><head><title>Clayface - SoloLatino</title>" +
                "<script src=\"/cdn-cgi/challenge-platform/h/g/orchestrate/chl_page/v1\"></script>" +
                "</head><body>" + "x".repeat(3000) + "</body></html>",
        )
        assertTrue(ficha.contains("title=\"Clayface - SoloLatino\""))
        assertFalse(ficha.contains("reto="))
    }

    @Test
    fun `el host se extrae para el reparto de extractores`() {
        assertEquals("player.pelisserieshoy.com", SoloLatinoMarkup.hostOf("https://player.pelisserieshoy.com/f/tt45368240?et=1"))
        assertEquals("embed69.org", SoloLatinoMarkup.hostOf("https://embed69.org/f/tt45368240"))
        assertEquals("", SoloLatinoMarkup.hostOf("no-es-url"))
    }

    @Test
    fun `los idiomas y los mirrors se muestran con nombre legible`() {
        assertEquals("Latino", SoloLatinoMarkup.nombreIdioma("mx"))
        assertEquals("Español", SoloLatinoMarkup.nombreIdioma("castellano"))
        assertEquals("Subtitulada", SoloLatinoMarkup.nombreIdioma("vose"))
        assertEquals("Inglés", SoloLatinoMarkup.nombreIdioma("en"))
        assertEquals("Latino", SoloLatinoMarkup.nombreIdioma(null))

        assertEquals("VOE", SoloLatinoMarkup.nombreServidor("voe"))
        assertEquals("Vidhide", SoloLatinoMarkup.nombreServidor(" vidhide "))
        assertEquals("Earnvids", SoloLatinoMarkup.nombreServidor("morencius"))
        assertEquals("Filemoon", SoloLatinoMarkup.nombreServidor("filemoon"))
        assertEquals("Servidor 2", SoloLatinoMarkup.nombreServidor("servidor-2"))
        assertEquals("Servidor", SoloLatinoMarkup.nombreServidor("   "))
    }

    @Test
    fun `la clave del stream no cambia aunque cambie el token`() {
        val a = SoloLatinoMarkup.claveStream(
            "https://morencius.com/stream/wyTmOdTPc1SRyvu2JtLesQ/hjkrhuihghfvu/1796996540/44076115/master.m3u8",
        )
        val b = SoloLatinoMarkup.claveStream(
            "https://morencius.com/stream/bclQ_Q__co4oK8Y9EOiS-Q/hjkrhuihghfvu/1796996542/44076115/index-v1-a1.m3u8",
        )
        assertEquals("morencius.com/44076115", a)
        assertEquals(a, b)
        assertNotEquals(
            a,
            SoloLatinoMarkup.claveStream(
                "https://morencius.com/stream/x/y/1796996540/99999999/master.m3u8",
            ),
        )
        assertEquals("", SoloLatinoMarkup.claveStream(null))
    }

    @Test
    fun `los mirrors de embed69 se descifran todos`() {
        // Fragmento real de embed69.org/f/tt22084616-1 (Spider-Man), grupo LAT.
        val html = """
            <script>
            let dataLink = [{"file_id":131760,"video_language":"LAT","sortedEmbeds":[
              {"servername":"vidhide","link":"gG0WbHEXgectRSPmi/odIsH4f+zFmKKWGIp24i3wspTnX775P9HnNfg42oJLsbM30aMsJ6E4sHHaHg2HQis5Ew==","type":"video"},
              {"servername":"voe","link":"50n6GhLgP8FjnCl9ckCteXVODOjR+dGpFGMPeH5EsV7qAor2/ly1EQydPzPvl3vk","type":"video"},
              {"servername":"streamwish","link":"62sPykfiRUX6P/iUVDhva2krGlfOL4W9JELpXyyJVpXBz5CSQgWkHLfEQxHOgmw1emAcj5l80JBw3buPMotQzg==","type":"video"}],
              "downloadEmbeds":[{"servername":"vidhide","link":"jSO2YV7wZjX78C5RDbYtvITjjzO2Yac7Z5Lo47/R1JYtIB3oQS+ocCvpTRHQbTaLCN4iizfWzeHBGg1DiPK/MQ==","type":"download"}]}];
            const LINK_CHALLENGE = '665c8276026f255aca9fd9c1876a23b0';
            const LINK_SALT = '6d07665b9850a0db';
            </script>
        """.trimIndent()

        val mirrors = SoloLatinoMarkup.mirrorsDeEmbed69(html)
        assertEquals(3, mirrors.size)
        assertEquals(listOf("Vidhide", "VOE", "Streamwish"), mirrors.map { it.servidor })
        assertTrue(mirrors.all { it.idioma == "Latino" })
        assertEquals("https://morencius.com/embed/a0o75os10bqe", mirrors[0].url)
        assertEquals("https://voe.sx/e/pglplq7kvwoh", mirrors[1].url)
        assertEquals("https://hglink.to/e/1z75n5yk14df", mirrors[2].url)
        // El grupo de descargas no debe entrar como fuente de vídeo.
        assertTrue(mirrors.none { it.url.contains("/download/") })
    }

    @Test
    fun `el js empaquetado de los players se desempaqueta`() {
        val empaquetado =
            "eval(function(p,a,c,k,e,d){while(c--)if(k[c])p=p.replace(new RegExp('\\b'" +
                "+c.toString(a)+'\\b','g'),k[c]);return p}('0 1 2',10,3,'cero|uno|dos'.split('|'))"
        assertEquals("cero uno dos", SoloLatinoCifrado.desempaquetar(empaquetado))
        assertNull(SoloLatinoCifrado.desempaquetar("var a = 1;"))
    }
}
