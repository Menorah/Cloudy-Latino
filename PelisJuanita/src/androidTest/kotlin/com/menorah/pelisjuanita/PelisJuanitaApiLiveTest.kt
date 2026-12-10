package com.menorah.pelisjuanita

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fasterxml.jackson.databind.JsonNode
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * Verifica en el emulador el canal de la app oficial (`/tv/app` con `pj_token`): semilla,
 * catálogo, detalle, servidores de película y de episodio, y control negativo del token.
 *
 * Usa OkHttp a propósito: el cliente del complemento (`PelisJuanitaAppApi`) depende de las clases
 * de CloudStream (`com.lagradost.cloudstream3.app`), que no existen en el APK de pruebas. Aquí se
 * replica el mismo protocolo con la lógica pura de `PelisJuanitaAppApiCore`.
 * Se ejecuta solo con `-e live true`, igual que el resto de pruebas en vivo.
 */
@RunWith(AndroidJUnit4::class)
class PelisJuanitaApiLiveTest {

    private val http = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val appBase = "${PelisJuanitaMarkup.MAIN_URL}/tv/app"
    private val cert = PelisJuanitaAppApi.DEFAULT_CERT_SHA256
    private val pkg = PelisJuanitaAppApi.DEFAULT_PACKAGE_NAME
    private val appVersion = PelisJuanitaAppApi.DEFAULT_APP_VERSION

    private var seed: String = ""
    private var rule: String = "r1"

    private fun rawGet(url: String): Pair<Int, String> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", PelisJuanitaSessionHelper.DEFAULT_USER_AGENT)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "es-MX,es;q=0.9,en;q=0.8")
            .header("Referer", "${PelisJuanitaMarkup.MAIN_URL}/")
            .build()
        http.newCall(request).execute().use { response ->
            return response.code to (response.body?.string().orEmpty())
        }
    }

    /** GET firmado como lo hace la app oficial (payload vacío en todos los endpoints). */
    private fun appGet(endpoint: String): JsonNode {
        val minute = System.currentTimeMillis() / 60_000L
        val token = PelisJuanitaAppApiCore.computeToken(
            seed = seed,
            rule = rule,
            payload = "",
            certSha256 = cert,
            packageName = pkg,
            minuteEpoch = minute,
        )
        val url = "$appBase/$endpoint&app_version=$appVersion&pj_token=$token"
        val (code, body) = rawGet(url)
        assertEquals("HTTP $code en $endpoint: ${body.take(120)}", 200, code)
        return PelisJuanitaMarkup.jsonMapper.readTree(body)
    }

    private fun loadSeed() {
        val (code, body) = rawGet("$appBase/version.php")
        assertEquals("version.php HTTP $code", 200, code)
        val root = PelisJuanitaMarkup.jsonMapper.readTree(body)
        seed = root.get("sec_seed")?.asText("").orEmpty().trim()
        rule = root.get("sec_rule")?.asText("").orEmpty().trim().ifBlank { "r1" }
        println("PJAPI version code=$code seedLen=${seed.length} rule=$rule")
        assertTrue("version.php no devolvió sec_seed", seed.isNotEmpty())
    }

    private fun decrypt(blob: String): List<PelisJuanitaAppServer> = PelisJuanitaAppApiCore.decryptServers(
        blob,
        PelisJuanitaAppApi.DEFAULT_AES_KEY,
        PelisJuanitaAppApi.DEFAULT_AES_IV,
    )

    @Test
    fun liveAppChannelServesCatalogDetailAndServersWithoutCaptcha() {
        assumeTrue(
            "Pass -e live true to run live network tests",
            InstrumentationRegistry.getArguments().getString("live") == "true",
        )
        loadSeed()

        // 1. Catálogo (orden=recientes) y comprobación de que `orden` sí cambia el contenido.
        val recientes = appGet("movies.php?orden=recientes&pagina=1")
        val items = recientes.get("datos")?.toList().orEmpty()
        assertTrue("catálogo vacío", items.isNotEmpty())
        val firstSlug = items.first().get("slug")?.asText("").orEmpty()
        assertTrue("primer título sin slug", firstSlug.isNotEmpty())
        val totalPages = recientes.get("total_paginas")?.asInt(1) ?: 1
        assertTrue("el catálogo debería paginar", totalPages > 1)
        println("PJAPI catalog items=${items.size} first=$firstSlug totalPages=$totalPages")

        val estrenos = appGet("movies.php?orden=estrenos&pagina=1")
        val firstEstreno = estrenos.get("datos")?.firstOrNull()?.get("slug")?.asText("").orEmpty()
        assertTrue("estrenos vacío", firstEstreno.isNotEmpty())
        assertTrue(
            "orden=estrenos devolvió el mismo primer título que recientes ($firstSlug)",
            firstEstreno != firstSlug,
        )
        println("PJAPI estrenos first=$firstEstreno")

        // 2. Detalle + servidores de película (descifrado AES de `servidores`).
        var checkedSlug = ""
        var servers = emptyList<PelisJuanitaAppServer>()
        for (candidate in items.take(5)) {
            val slug = candidate.get("slug")?.asText("").orEmpty()
            if (slug.isBlank()) continue
            checkedSlug = slug
            val detail = appGet("movies.php?slug=$slug").get("datos")
            assertTrue("detalle vacío para $slug", detail != null && detail.isObject)
            val blob = detail.get("servidores")?.asText("").orEmpty()
            if (blob.isBlank()) continue
            servers = decrypt(blob)
            if (servers.isNotEmpty()) break
        }
        assertTrue("sin servidores de película en los primeros títulos", servers.isNotEmpty())
        assertTrue("servidor sin url", servers.all { it.url.startsWith("http") })
        println(
            "PJAPI movie=$checkedSlug servers=${servers.size} " +
                "names=${servers.joinToString(",") { it.serverName }}",
        )

        // 3. Serie: episodios y servidores del primer episodio (llegan como ARRAY de blobs).
        val serieSlug = "el-don"
        val season = appGet("series.php?slug=$serieSlug&t=1")
        val episodes = season.get("episodios")?.toList().orEmpty()
        assertTrue("serie sin episodios", episodes.isNotEmpty())
        val ep = appGet("series.php?slug=$serieSlug&t=1&e=1")
        val node = ep.get("servidores")
        assertTrue("episodio 1x1 sin campo servidores", node != null)
        val blobs = if (node!!.isArray) node.toList().map { it.asText("") } else listOf(node.asText(""))
        val epServers = blobs.filter { it.isNotBlank() }.flatMap { blob ->
            runCatching { decrypt(blob) }.getOrDefault(emptyList())
        }
        assertTrue("episodio 1x1 sin servidores descifrados", epServers.isNotEmpty())
        println(
            "PJAPI series=$serieSlug episodes=${episodes.size} blobs=${blobs.size} " +
                "episodeServers=${epServers.size}",
        )

        // 4. Búsqueda firmada.
        val search = appGet("buscar.php?q=dune&pagina=1").get("datos")?.toList().orEmpty()
        assertTrue("buscar.php sin resultados", search.isNotEmpty())
        println("PJAPI search=${search.size}")

        // 5. Control negativo: token inválido debe ser rechazado.
        val (badCode, _) = rawGet("$appBase/movies.php?orden=recientes&pagina=1&app_version=9&pj_token=deadbeef.1")
        assertEquals("token inválido debería ser 403", 403, badCode)
        println("PJAPI negative badToken=$badCode")
    }

    /**
     * Series Populares con muchas temporadas (Los Simpson, 38): reproducción en vivo del flujo del
     * provider (`buildSeriesLoadResponseFromApp`): detalle + todas las temporadas en paralelo
     * (4 simultáneas, como `seasonGate`). Antes cada temporada iba serializada y `load()` vencía a
     * los 45 s; ahora el conjunto debe quedar muy por debajo del presupuesto de 30 s.
     */
    @Test
    fun livePopularSeriesWithManySeasonsLoadWithinBudget() {
        assumeTrue(
            "Pass -e live true to run live network tests",
            InstrumentationRegistry.getArguments().getString("live") == "true",
        )
        loadSeed()

        val detail = appGet("series.php?slug=los-simpson").get("datos")
        assertNotNull("detalle de los-simpson vacío", detail)
        val seasons = detail?.get("temporadas")?.asText("")?.trim()?.toIntOrNull() ?: 1
        assertTrue("Se esperaba una serie larga (>= 20 temporadas), hay $seasons", seasons >= 20)
        println("PJAPI los-simpson temporadas=$seasons")

        val startedAt = System.currentTimeMillis()
        val ok = java.util.concurrent.atomic.AtomicInteger(0)
        val totalEpisodes = java.util.concurrent.atomic.AtomicInteger(0)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val futures = (1..seasons).map { season ->
                pool.submit<Int> {
                    runCatching {
                        val root = appGet("series.php?slug=los-simpson&t=$season")
                        root.get("episodios")?.size() ?: 0
                    }.getOrElse { -1 }
                }
            }
            for (future in futures) {
                val count = future.get()
                if (count >= 0) ok.incrementAndGet()
                if (count > 0) totalEpisodes.addAndGet(count)
            }
        } finally {
            pool.shutdown()
        }
        val elapsedMs = System.currentTimeMillis() - startedAt
        println("PJAPI los-simpson seasonsOk=${ok.get()}/${seasons} episodios=${totalEpisodes.get()} elapsed=${elapsedMs}ms")

        // La temporada aún por estrenarse responde 404: se tolera una, como hace el provider.
        assertTrue("Demasiadas temporadas fallidas (${seasons - ok.get()})", ok.get() >= seasons - 1)
        assertTrue("La serie debería traer cientos de episodios, trajo ${totalEpisodes.get()}", totalEpisodes.get() >= 300)
        assertTrue(
            "Carga de $seasons temporadas tardó ${elapsedMs}ms (presupuesto 20 s)",
            elapsedMs < 20_000,
        )
    }
}
