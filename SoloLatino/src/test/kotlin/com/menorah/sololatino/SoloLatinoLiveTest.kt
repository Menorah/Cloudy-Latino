package com.menorah.sololatino

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Pruebas en vivo de sololatino.net. Se activan con `-Dsololatino.live=true` o
 * `SOLOLATINO_LIVE=true` (el canal beta las ejecuta y tolera fallos de red).
 *
 * IMPORTANTE: el sitio bloquea IPs de datacenter con reto de Cloudflare; estas pruebas
 * deben ejecutarse desde una IP residencial (máquina local del desarrollador).
 */
class SoloLatinoLiveTest {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val cookieStore = mutableMapOf<String, List<Cookie>>()

    private val cookieClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                cookieStore[url.host] = (cookieStore[url.host].orEmpty() + cookies)
                    .distinctBy { it.name }
            }

            override fun loadForRequest(url: HttpUrl): List<Cookie> =
                cookieStore[url.host].orEmpty()
        })
        .build()

    @Before
    fun checkEnabled() {
        val enabled = System.getProperty("sololatino.live") == "true" || System.getenv("SOLOLATINO_LIVE") == "true"
        assumeTrue("Set SOLOLATINO_LIVE=true para ejecutar las pruebas en vivo de SoloLatino", enabled)
    }

    private fun fetchDoc(url: String, referer: String = "https://sololatino.net/"): Pair<String, String> {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", SoloLatinoMarkup.UA)
            .header("Referer", referer)
            .header("Accept-Language", "es-419,es;q=0.9,en;q=0.8")
            .build()
        cookieClient.newCall(req).execute().use { res ->
            assertTrue("HTTP ${res.code} para $url", res.isSuccessful)
            val body = res.body.string()
            assertTrue(
                "Cloudflare retó la petición a $url; ejecuta desde una IP residencial",
                !SoloLatinoMarkup.isCloudflareChallenge(res.code, body, res.header("cf-mitigated")),
            )
            return (res.header("Date") ?: "") to body
        }
    }

    @Test
    fun `live catalogos busqueda y paginacion parsean`() {
        val (_, peliculasHtml) = fetchDoc("https://sololatino.net/peliculas")
        val peliculasDoc = org.jsoup.Jsoup.parse(peliculasHtml, "https://sololatino.net/")
        val peliculas = SoloLatinoMarkup.parseCards(peliculasDoc)
        assertTrue("Películas vacías", peliculas.isNotEmpty())
        assertTrue("La primera película no tiene título", peliculas.first().title.isNotBlank())
        assertTrue("Debería haber página 2 en películas", SoloLatinoMarkup.hasNextPage(peliculasDoc))
        println("LIVE_PELICULAS: count=${peliculas.size}, primera=${peliculas.first().title}")

        val (_, animesHtml) = fetchDoc("https://sololatino.net/animes")
        val animes = SoloLatinoMarkup.parseCards(org.jsoup.Jsoup.parse(animesHtml, "https://sololatino.net/"))
        assertTrue("Animes vacíos", animes.isNotEmpty())
        assertTrue("Los animes deberían clasificarse como ANIME", animes.any { it.kind == SoloLatinoMarkup.SoloCardKind.ANIME })
        println("LIVE_ANIMES: count=${animes.size}")

        val (_, busquedaHtml) = fetchDoc("https://sololatino.net/buscar?q=dragon")
        val busqueda = SoloLatinoMarkup.parseCards(org.jsoup.Jsoup.parse(busquedaHtml, "https://sololatino.net/"))
        assertTrue("Búsqueda sin resultados", busqueda.isNotEmpty())
        println("LIVE_BUSQUEDA[dragon]: count=${busqueda.size}, primera=${busqueda.first().title}")
    }

    @Test
    fun `live detalle de serie y episodios`() {
        val (_, html) = fetchDoc("https://sololatino.net/serie/the-boys-2019")
        val detail = SoloLatinoMarkup.parseDetail(
            org.jsoup.Jsoup.parse(html, "https://sololatino.net/serie/the-boys-2019"),
            "https://sololatino.net/serie/the-boys-2019",
            null,
        )
        assertNotNull("Detalle de The Boys nulo", detail)
        detail!!
        assertEquals("The Boys", detail.title)
        assertTrue("The Boys tiene 40 episodios, recibidos ${detail.episodes.size}", detail.episodes.size >= 40)
        assertEquals(SoloLatinoMarkup.SoloCardKind.SERIES, detail.kind)
        assertEquals(2019, detail.year)
        println("LIVE_SERIE: eps=${detail.episodes.size}, year=${detail.year}, firstEp=${detail.episodes.first().name}")
    }

    @Test
    fun `live la api de reproductores resuelve con el escudo x-sl-render`() {
        val pageUrl = "https://sololatino.net/pelicula/puedes-verlo-todo"
        val (dateHeader, html) = fetchDoc(pageUrl)
        val doc = org.jsoup.Jsoup.parse(html, pageUrl)
        val servers = SoloLatinoMarkup.parsePlayerServers(doc)
        assertTrue("La película no exponía servidores", servers.isNotEmpty())
        println("LIVE_SERVERS: ${servers.map { it.label + (if (it.resolvedUrl != null) "*" else "") }}")

        val token = servers.firstNotNullOfOrNull { it.token }
        assertNotNull("Ningún servidor con data-player-token", token)

        // El minuto se calcula con la hora del SERVIDOR (cabecera Date), como hace _slP().
        val offset = SoloLatinoMarkup.serverOffsetMs(dateHeader)
        val minute = SoloLatinoMarkup.epochMinute(System.currentTimeMillis(), offset ?: 0L)
        val shield = SoloLatinoMarkup.renderShieldHeader(token!!, minute)
        println("LIVE_SHIELD: minute=$minute shield=$shield")

        val rawXsrf = cookieStore["sololatino.net"].orEmpty().firstOrNull { it.name == "XSRF-TOKEN" }?.value
        val xsrfHeader = SoloLatinoMarkup.decodeXsrfCookie(rawXsrf)
        assertNotNull("Sin cookie XSRF-TOKEN; el sitio la sirve con cualquier página", xsrfHeader)

        val body = """{"t":"$token"}"""
            .toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url("https://sololatino.net/api/player-url")
            .post(body)
            .header("User-Agent", SoloLatinoMarkup.UA)
            .header("Accept", "application/json")
            .header("Origin", "https://sololatino.net")
            .header("Referer", pageUrl)
            .header("X-Requested-With", "XMLHttpRequest")
            .header("X-XSRF-TOKEN", xsrfHeader!!)
            .header("X-SL-Render", shield)
            .build()

        cookieClient.newCall(request).execute().use { res ->
            assertEquals("HTTP ${res.code} en /api/player-url", 200, res.code)
            val payload = res.body.string()
            val resolved = SoloLatinoMarkup.JSON.readTree(payload).get("url")?.asText().orEmpty()
            assertTrue("Respuesta sin url: $payload", resolved.startsWith("http"))
            val host = SoloLatinoMarkup.hostOf(resolved)
            assertTrue("Host de reproductor inesperado: $resolved", host == "player.pelisserieshoy.com" || host == "embed69.org")
            println("LIVE_PLAYER_URL: $resolved")
        }
    }

    @Test
    fun `live el player pelisserieshoy entrega un stream via sphp y pphp`() {
        // Resolvemos primero un episodio con contenido público (The Boys T1E1).
        val pageUrl = "https://sololatino.net/serie/the-boys-2019/temporada-1/episodio-1"
        val (dateHeader, html) = fetchDoc(pageUrl)
        val servers = SoloLatinoMarkup.parsePlayerServers(org.jsoup.Jsoup.parse(html, pageUrl))
        assertTrue("El episodio no exponía servidores", servers.isNotEmpty())
        val server = servers.first { it.resolvedUrl != null || it.token != null }

        val resolvedUrl = server.resolvedUrl ?: run {
            val token = server.token!!
            val offset = SoloLatinoMarkup.serverOffsetMs(dateHeader)
            val minute = SoloLatinoMarkup.epochMinute(System.currentTimeMillis(), offset ?: 0L)
            val shield = SoloLatinoMarkup.renderShieldHeader(token, minute)
            val rawXsrf = cookieStore["sololatino.net"].orEmpty().firstOrNull { it.name == "XSRF-TOKEN" }?.value
            val body = """{"t":"$token"}"""
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            val request = Request.Builder()
                .url("https://sololatino.net/api/player-url")
                .post(body)
                .header("User-Agent", SoloLatinoMarkup.UA)
                .header("Accept", "application/json")
                .header("Origin", "https://sololatino.net")
                .header("Referer", pageUrl)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("X-XSRF-TOKEN", SoloLatinoMarkup.decodeXsrfCookie(rawXsrf).orEmpty())
                .header("X-SL-Render", shield)
                .build()
            cookieClient.newCall(request).execute().use { res ->
                assertEquals("HTTP ${res.code} en /api/player-url", 200, res.code)
                SoloLatinoMarkup.JSON.readTree(res.body.string()).get("url")?.asText().orEmpty()
            }
        }
        assertTrue("Sin URL de reproductor", resolvedUrl.startsWith("http"))
        println("LIVE_RESOLVED: $resolvedUrl")

        // El reproductor propio habla con /s.php.
        if (SoloLatinoMarkup.hostOf(resolvedUrl) == "player.pelisserieshoy.com") {
            val playerHtml = client.newCall(
                Request.Builder().url(resolvedUrl)
                    .header("User-Agent", SoloLatinoMarkup.UA)
                    .header("Referer", "https://sololatino.net/")
                    .build(),
            ).execute().use { res ->
                assertTrue("HTTP ${res.code} en el player", res.isSuccessful)
                res.body.string()
            }
            val token = SoloLatinoMarkup.extractPelisToken(playerHtml)
            assertNotNull("Player sin token _t", token)

            val scanJson = client.newCall(
                Request.Builder()
                    .url("https://player.pelisserieshoy.com/s.php")
                    .post(
                        FormBody.Builder()
                            .add("a", "1")
                            .add("tok", token!!)
                            .build(),
                    )
                    .header("User-Agent", SoloLatinoMarkup.UA)
                    .header("Referer", resolvedUrl)
                    .build(),
            ).execute().use { it.body.string() }

            val serversPelis = SoloLatinoMarkup.parsePelisScanServers(scanJson)
            assertTrue("El scan de /s.php no devolvió servidores: $scanJson", serversPelis.isNotEmpty())
            println("LIVE_PELIS_SCAN: ${serversPelis.map { it.first }}")

            // Registrar clic y resolver el primer servidor.
            client.newCall(
                Request.Builder()
                    .url("https://player.pelisserieshoy.com/s.php")
                    .post(
                        FormBody.Builder()
                            .add("a", "click")
                            .add("tok", token)
                            .add("ts", "0")
                            .build(),
                    )
                    .header("User-Agent", SoloLatinoMarkup.UA)
                    .header("Referer", resolvedUrl)
                    .build(),
            ).execute().close()

            val resolveJson = client.newCall(
                Request.Builder()
                    .url("https://player.pelisserieshoy.com/s.php")
                    .post(
                        FormBody.Builder()
                            .add("a", "2")
                            .add("v", serversPelis.first().second)
                            .add("tok", token)
                            .build(),
                    )
                    .header("User-Agent", SoloLatinoMarkup.UA)
                    .header("Referer", resolvedUrl)
                    .build(),
            ).execute().use { it.body.string() }

            val resolved = SoloLatinoMarkup.parsePelisResolveResponse(resolveJson)
            assertNotNull("El player no resolvió stream: $resolveJson", resolved)
            val proxyUrl = SoloLatinoMarkup.buildPelisProxyUrl(
                "https://player.pelisserieshoy.com",
                resolved!!.first,
                resolved.second,
            )
            assertTrue(proxyUrl.startsWith("https://player.pelisserieshoy.com/p.php?url="))
            println("LIVE_PELIS_STREAM: ${resolved.first.take(90)}...")
        } else {
            println("LIVE_PELIS_SKIPPED: el episodio usó ${SoloLatinoMarkup.hostOf(resolvedUrl)} (no pelisserieshoy)")
        }
    }
}
