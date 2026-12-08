package com.menorah.pelisjuanita

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * Verifica en el emulador el canal APK (endpoints /tv/app con pj_token) usando la misma
 * lógica del complemento: token, endpoints JSON y descifrado AES de `servidores`.
 * Se ejecuta solo con `-e live true`, igual que el resto de pruebas en vivo.
 */
@RunWith(AndroidJUnit4::class)
class PelisJuanitaApiLiveTest {

    private val http = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun get(url: String): Pair<Int, String> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", PelisJuanitaSessionHelper.DEFAULT_USER_AGENT)
            .header("Accept", "application/json")
            .header("Accept-Language", "es-MX,es;q=0.9,en;q=0.8")
            .header("Referer", "${PelisJuanitaMarkup.MAIN_URL}/")
            .build()
        http.newCall(request).execute().use { response ->
            return response.code to (response.body?.string().orEmpty())
        }
    }

    private fun configWithServerSeed(): PelisJuanitaApi.TokenConfig {
        val (code, body) = get(PelisJuanitaApi.versionUrl())
        val info = if (code == 200) PelisJuanitaApi.parseSeedInfo(body) else PelisJuanitaApi.SeedInfo()
        println("PJAPI version http=$code rule=${info.secRule} seedLen=${info.secSeed.length}")
        return PelisJuanitaApi.TokenConfig(rule = info.secRule, seed = info.secSeed)
    }

    @Test
    fun liveApkChannelServesCatalogDetailAndServersWithoutCaptcha() {
        assumeTrue(
            "Pass -e live true to run live network tests",
            InstrumentationRegistry.getArguments().getString("live") == "true",
        )
        val config = configWithServerSeed()

        // 1. Catálogo
        val catalogUrl = PelisJuanitaApi.buildUrl("movies.php", mapOf("pagina" to "1"), config)
        val (catalogCode, catalogBody) = get(catalogUrl)
        assertEquals("movies.php debe responder 200", 200, catalogCode)
        val catalog = PelisJuanitaApi.parseCatalog(catalogBody)
        assertTrue("movies.php sin títulos (${catalog.items.size})", catalog.items.isNotEmpty())
        assertTrue("movies.php debería paginar", catalog.hasNext)
        println("PJAPI catalog items=${catalog.items.size} first=${catalog.items.first().slug}")

        // 2. Detalle + servidores descifrados (película). Algunos títulos recién agregados aún no
        // tienen servidores, así que se prueban los primeros hasta encontrar uno con enlaces.
        var checkedSlug = ""
        var movieServers = emptyList<PelisJuanitaApi.ServerEntry>()
        for (candidate in catalog.items.take(4)) {
            checkedSlug = candidate.slug
            val (movieCode, movieBody) = get(
                PelisJuanitaApi.buildUrl("movies.php", mapOf("slug" to candidate.slug), config),
            )
            assertEquals("movies.php?slug debe responder 200", 200, movieCode)
            if (candidate === catalog.items.first()) {
                assertTrue("detalle sin título", PelisJuanitaApi.parseMovieDetail(movieBody) != null)
            }
            movieServers = PelisJuanitaApi.parseServers(movieBody)
            if (movieServers.isNotEmpty()) break
        }
        assertTrue("sin servidores descifrados en ${catalog.items.take(4).map { it.slug }}", movieServers.isNotEmpty())
        assertTrue("server sin url", movieServers.all { it.url.startsWith("http") })
        println("PJAPI movie=$checkedSlug servers=${movieServers.size} names=${movieServers.joinToString(",") { it.serverName }}")

        // 3. Serie: episodios y servidores del primer episodio
        val (seriesCode, seriesBody) = get(
            PelisJuanitaApi.buildUrl("series.php", mapOf("slug" to "el-don", "t" to "1"), config),
        )
        assertEquals("series.php?slug&t debe responder 200", 200, seriesCode)
        val episodes = PelisJuanitaApi.parseEpisodePage(seriesBody, 1).episodes
        assertTrue("serie sin episodios", episodes.isNotEmpty())
        println("PJAPI series=el-don episodes=${episodes.size}")

        val (episodeCode, episodeBody) = get(
            PelisJuanitaApi.buildUrl(
                "series.php",
                mapOf("slug" to "el-don", "t" to "1", "e" to "1"),
                config,
            ),
        )
        assertEquals("series.php?slug&t&e debe responder 200", 200, episodeCode)
        val episodeServers = PelisJuanitaApi.parseServers(episodeBody)
        assertTrue("episodio 1x1 sin servidores descifrados", episodeServers.isNotEmpty())
        println("PJAPI episode=el-don-1x1 servers=${episodeServers.size}")

        // 4. Búsqueda y control negativo del token
        val (searchCode, searchBody) = get("${PelisJuanitaApi.BASE_URL}/buscar.php?q=dune")
        assertEquals("buscar.php debe responder 200", 200, searchCode)
        assertTrue("buscar.php sin resultados", PelisJuanitaMarkup.parseSearchJson(searchBody)?.items.orEmpty().isNotEmpty())

        val (badCode, _) = get("${PelisJuanitaApi.BASE_URL}/movies.php?app_version=9&pj_token=deadbeef.1")
        assertTrue("token inválido debería ser 401/403 (fue $badCode)", badCode == 401 || badCode == 403)
        println("PJAPI negative badToken=$badCode")
    }
}
