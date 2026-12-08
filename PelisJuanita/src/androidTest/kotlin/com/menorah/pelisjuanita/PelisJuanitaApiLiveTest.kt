package com.menorah.pelisjuanita

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * Verifica en el emulador el canal de la app oficial (`/tv/app` con `pj_token`) usando el
 * cliente real del complemento (`PelisJuanitaAppApi`): semilla, catálogo, detalle, servidores
 * de película y de episodio, y control negativo con un token inválido.
 * Se ejecuta solo con `-e live true`, igual que el resto de pruebas en vivo.
 */
@RunWith(AndroidJUnit4::class)
class PelisJuanitaApiLiveTest {

    private val http = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun rawGet(url: String): Pair<Int, String> {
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

    private fun newApi(): PelisJuanitaAppApi {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = PelisJuanitaAppApiStore(context)
        store.resetToDefaults() // modo AUTO con las constantes del APK
        return PelisJuanitaAppApi(store)
    }

    @Test
    fun liveAppChannelServesCatalogDetailAndServersWithoutCaptcha() {
        assumeTrue(
            "Pass -e live true to run live network tests",
            InstrumentationRegistry.getArguments().getString("live") == "true",
        )
        runBlocking {
        val api = newApi()

        // 0. Diagnóstico: version.php + token + endpoints firmados.
        val diag = api.runDiagnostic()
        println("PJAPI diag=${diag.joinToString(" | ")}")
        assertTrue("el diagnóstico debe empezar por el modo", diag.first().startsWith("Modo:"))
        assertFalse(
            "el canal de la app falló: ${diag.joinToString(" | ")}",
            diag.any { it.startsWith("ERROR") },
        )

        // 1. Catálogo (orden=recientes)
        val catalog = api.fetchMoviesCatalog("recientes", 1)
        assertTrue("catálogo vacío", catalog.items.isNotEmpty())
        assertTrue("el catálogo debería paginar", catalog.hasNext)
        println("PJAPI catalog items=${catalog.items.size} first=${catalog.items.first().slug}")

        // 1b. El orden debe cambiar el contenido (el backend ignora `filtro=`).
        val estrenos = api.fetchMoviesCatalog("estrenos", 1)
        assertTrue("estrenos vacío", estrenos.items.isNotEmpty())
        assertTrue(
            "orden=estrenos devolvió el mismo primer título que recientes (${catalog.items.first().slug})",
            estrenos.items.first().slug != catalog.items.first().slug,
        )
        println("PJAPI estrenos first=${estrenos.items.first().slug}")

        // 2. Detalle + servidores de película (los recién agregados pueden no tener).
        var checkedSlug = ""
        var movieServers = emptyList<PelisJuanitaStreamSource>()
        for (candidate in catalog.items.take(4)) {
            checkedSlug = candidate.slug
            val detail = api.fetchMovieDetail(candidate.slug)
            assertTrue("detalle vacío para ${candidate.slug}", detail != null)
            movieServers = api.fetchMovieServers(candidate.slug)
            if (movieServers.isNotEmpty()) break
        }
        assertTrue("sin servidores de película en los primeros títulos", movieServers.isNotEmpty())
        assertTrue("servidor sin url", movieServers.all { it.url.startsWith("http") })
        println(
            "PJAPI movie=$checkedSlug servers=${movieServers.size} " +
                "names=${movieServers.joinToString(",") { it.serverName }}",
        )

        // 3. Serie: episodios y servidores del primer episodio (llegan como array de blobs).
        val episodes = runBlocking { api.fetchSeasonEpisodes("el-don", 1) }
        assertTrue("serie sin episodios", episodes.isNotEmpty())
        val episodeServers = runBlocking { api.fetchEpisodeServers("el-don", 1, 1) }
        assertTrue("episodio 1x1 sin servidores descifrados", episodeServers.isNotEmpty())
        println("PJAPI series=el-don episodes=${episodes.size} episodeServers=${episodeServers.size}")

        // 4. Búsqueda firmada y control negativo del token.
        val search = runBlocking { api.search("dune", 1) }
        assertTrue("buscar.php sin resultados", search.items.isNotEmpty())
        println("PJAPI search=${search.items.size}")

        val (badCode, _) = rawGet(
            "${PelisJuanitaMarkup.MAIN_URL}/tv/app/movies.php?app_version=9&pj_token=deadbeef.1",
        )
        assertEquals("token inválido debería ser 403", 403, badCode)
        println("PJAPI negative badToken=$badCode")
        }
    }
}
