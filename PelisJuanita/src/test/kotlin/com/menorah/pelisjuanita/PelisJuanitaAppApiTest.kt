package com.menorah.pelisjuanita

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests del mecanismo pj_token y del descifrado AES de servidores replicados de la
 * APK oficial (com.pelisjuanita.app v1.9, AndroidBridge.getSecurityToken / bundle JS).
 */
class PelisJuanitaAppApiTest {

    private val cert = "9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d"
    private val pkg = "com.pelisjuanita.app"
    private val seed = "pj_seed_TestSeedABC123"
    private val minute = 29_944_959L

    private fun token(rule: String, payload: String = "") =
        PelisJuanitaAppApiCore.computeToken(seed, rule, payload, cert, pkg, minute)

    @Test
    fun `token r1 replica el material certSha256-package-payload-seed-minuto`() {
        assertEquals("26bb5591cde609e950d3f986e079ffc18ce8990fa6e04a0988b48f1aac562f78.$minute", token("r1"))
    }

    @Test
    fun `token r2 alterna el orden seed-minuto-cert-payload-package`() {
        assertEquals("aeb1082b69ba02ac86a176489eb26824babf9d7625446490acce844ffdb851cf.$minute", token("r2"))
    }

    @Test
    fun `token r3 alterna el orden package-payload-minuto-seed-cert`() {
        assertEquals("e149124a12168cc419129c5e880e1808f770066c5fd75d2b9c0827d9db68c32d.$minute", token("r3"))
    }

    @Test
    fun `token r4 une el material con almohadillas`() {
        assertEquals("9bc6021ffa7d931d49df04c87d943ffe0f9d21420c73e8d4242a89d86bcdc222.$minute", token("r4"))
    }

    @Test
    fun `token con payload no vacio cambia el digest y respeta la regla activa r1`() {
        assertEquals("3ff5f5da9abc6175ce3fb550905a88d2d10319a88ce4a6be26be818b22a8f891.$minute", token("r1", "movies.php"))
    }

    @Test
    fun `regla desconocida cae en r1 y reglas son insensibles a mayusculas`() {
        assertEquals(token("r1"), token("R1"))
        assertEquals(token("r1"), token("desconocida"))
    }

    @Test
    fun `defaults de configuracion replican los valores del binario oficial v1_9`() {
        val config = PelisJuanitaAppApiConfig()
        assertEquals(PelisJuanitaAppApiMode.AUTO, config.mode)
        assertEquals(cert, config.certSha256)
        assertEquals(pkg, config.packageName)
        assertEquals("9", config.appVersion)
        assertEquals("TuClaveSecretaSuperSeguraParaSer", config.aesKey)
        assertEquals("1234567890123456", config.aesIv)
        assertEquals(32, config.aesKey.toByteArray(Charsets.UTF_8).size)
        assertEquals(16, config.aesIv.toByteArray(Charsets.UTF_8).size)
        assertEquals(true, config.usesToken)
        assertEquals(true, config.isAuto)
    }

    @Test
    fun `decryptServers revierte doble base64 mas AES-256-CBC con clave e IV de la app`() {
        // Generado con la clave "TuClaveSecretaSuperSeguraParaServidores2026!#".slice(0,32) e IV "1234567890123456",
        // idéntico al flujo ib()/w_() del bundle JS index-CwuNeo_u.js.
        val blob = (
            "WTZuekhSaEV5eUU5aXhwMjBvWmVNSXExb2NldWRXUzh2ZUcvQmlMU2FSTzlKQlI2Qk56WURFUGU2RXlvWUNNY3prTmFuMk00NDV6WTVsRGhzRzZBNG9SV2YvalZFdyt6VXFNWXZmL1k5OHh0eVIxSHNYVG4wTFFqMDFhbVRTWVR6OFBPSVJIa1UvTzlkZW82RTJCUGVvNGt5MkdNeUxIdVVTMktSTW5xcUZmbHpyU0dtTlZOSjQyNVowa2IzOHNSdm1MYjJYczBTYUF4UllzSTJtaWtoeW1CUG1uMlQ2ZG5sR3hScS9LdHB1SzFJcVcvNWRSNnZHTkhRTGYzampHejExWjNUOXdIUThQRWs0TjB6eDNmVzUzemo2aGZwU1FtazNNTzhuYXF1SWR6TTJ4SjA2Mk50Wlkvdk9lRnVLQTlJQjBzeW5JY1BVQlVkVGd0a01tYnRWWGsxZEtEaDJ4dHdkamlvdERzWG1mY0RsSzVrR1JnSE5xQVNyaTJiaWRSZUVBeWhuLytwRWtRQ0R3WWNvcGszQVBlL092MksrSXVTWms0R2I3MmxyTU9rbktlN3NzeEJIckU4NlBYMkdWYw=="
            )
        val servers = PelisJuanitaAppApiCore.decryptServers(
            blob,
            PelisJuanitaAppApi.DEFAULT_AES_KEY,
            PelisJuanitaAppApi.DEFAULT_AES_IV,
        )
        assertEquals(2, servers.size)
        assertEquals("https://voe.sx/e/vmx1lbdlj2os", servers[0].url)
        assertEquals("SUBTITULADA", servers[0].languageLabel)
        assertEquals("HD", servers[0].qualityLabel)
        assertEquals("voesx", servers[0].serverName)
        assertEquals("https://vidara.to/e/bWfZo3GyFdPsJ", servers[1].url)
        assertEquals("LATINO", servers[1].languageLabel)
        assertEquals("vidara", servers[1].serverName)
    }

    @Test
    fun `decryptServers rechaza claves e IV con longitud incorrecta`() {
        val blob = "QUFBQUFBQUFBQQ=="
        assertThrows(PelisJuanitaAppApiException::class.java) {
            PelisJuanitaAppApiCore.decryptServers(blob, "corta", "1234567890123456")
        }
        assertThrows(PelisJuanitaAppApiException::class.java) {
            PelisJuanitaAppApiCore.decryptServers(blob, PelisJuanitaAppApi.DEFAULT_AES_KEY, "iv-corto")
        }
    }

    @Test
    fun `normalizeLanguage mapea los idiomas de la app a las etiquetas de prioridad del provider`() {
        assertEquals("Latino", PelisJuanitaAppApiCore.normalizeLanguage(""))
        assertEquals("Latino", PelisJuanitaAppApiCore.normalizeLanguage("LATINO"))
        assertEquals("Latino", PelisJuanitaAppApiCore.normalizeLanguage("Doblado"))
        assertEquals("Español", PelisJuanitaAppApiCore.normalizeLanguage("ESPAÑOL"))
        assertEquals("Español", PelisJuanitaAppApiCore.normalizeLanguage("Castellano"))
        assertEquals("Subtitulado", PelisJuanitaAppApiCore.normalizeLanguage("SUBTITULADA"))
        assertEquals("Original", PelisJuanitaAppApiCore.normalizeLanguage("original"))
    }

    // ------------------------------------------------------------------ caché de la app

    private val cacheTtlMs = 6 * 60 * 60_000L

    @Test
    fun `cache codec empaqueta y recupera el detalle de serie con su marca de tiempo`() {
        val node = PelisJuanitaMarkup.jsonMapper.readTree(
            """{"nombre":"Los Simpson","temporadas":"38","slug":"los-simpson"}""",
        )
        val storedAt = 1_000_000L
        val raw = PelisJuanitaAppApiCore.encodeCacheNode(node, storedAt)
        val decoded = PelisJuanitaAppApiCore.decodeCacheNode(raw, storedAt + 60_000L, cacheTtlMs)
        assertNotNull(decoded)
        assertEquals(storedAt, decoded!!.second)
        assertTrue(decoded.first.isObject)
        assertEquals("Los Simpson", decoded.first.get("nombre").asText())
        assertEquals("38", decoded.first.get("temporadas").asText())
    }

    @Test
    fun `cache codec preserva arrays de episodios vacios y con elementos`() {
        val empty = PelisJuanitaMarkup.jsonMapper.createArrayNode()
        val rawEmpty = PelisJuanitaAppApiCore.encodeCacheNode(empty, 5L)
        val decodedEmpty = PelisJuanitaAppApiCore.decodeCacheNode(rawEmpty, 6L, cacheTtlMs)
        assertNotNull(decodedEmpty)
        assertTrue(decodedEmpty!!.first.isArray)
        assertEquals(0, decodedEmpty.first.size())

        val withEpisodes = PelisJuanitaMarkup.jsonMapper.readTree(
            """[{"enum":"1","snum":"2","titulo":"Bart el genio"},{"enum":"2","snum":"2"}]""",
        )
        val raw = PelisJuanitaAppApiCore.encodeCacheNode(withEpisodes, 5L)
        val decoded = PelisJuanitaAppApiCore.decodeCacheNode(raw, 10L, cacheTtlMs)
        assertNotNull(decoded)
        assertEquals(2, decoded!!.first.size())
        assertEquals("Bart el genio", decoded.first.get(0).get("titulo").asText())
    }

    @Test
    fun `cache codec expira entradas al vencer el ttl`() {
        val node = PelisJuanitaMarkup.jsonMapper.readTree("""{"a":1}""")
        val storedAt = 2_000_000L
        val raw = PelisJuanitaAppApiCore.encodeCacheNode(node, storedAt)
        // Justo en el límite: vencido.
        assertNull(PelisJuanitaAppApiCore.decodeCacheNode(raw, storedAt + cacheTtlMs, cacheTtlMs))
        // Un ms antes del límite: válido.
        assertNotNull(PelisJuanitaAppApiCore.decodeCacheNode(raw, storedAt + cacheTtlMs - 1, cacheTtlMs))
    }

    @Test
    fun `cache codec ignora payloads corruptos o sin nodo`() {
        assertNull(PelisJuanitaAppApiCore.decodeCacheNode("no-es-json{", 1_000L, cacheTtlMs))
        assertNull(PelisJuanitaAppApiCore.decodeCacheNode("""{"ts":900}""", 1_000L, cacheTtlMs))
    }

    // ------------------------------------------------------------------ señuelo (soft-ban)

    @Test
    fun `normalizeServerUrl quita esquema, barra final, espacios y mayusculas`() {
        assertEquals(
            "voe.sx/e/nga3xb4enf37",
            PelisJuanitaAppApiCore.normalizeServerUrl("https://voe.sx/e/nga3xb4enf37/"),
        )
        assertEquals(
            "voe.sx/e/abc",
            PelisJuanitaAppApiCore.normalizeServerUrl("  http://VOE.sx/e/abc "),
        )
        assertEquals("", PelisJuanitaAppApiCore.normalizeServerUrl(""))
    }

    @Test
    fun `el filtro descarta siempre el video de castigo conocido`() {
        val filter = PelisJuanitaPunishmentFilter()
        assertTrue(
            filter.filter("clayface", listOf("https://voe.sx/e/nga3xb4enf37")).isEmpty(),
        )
        assertTrue(
            filter.filter("los-simpson", listOf("http://voe.sx/e/nga3xb4enf37/")).isEmpty(),
        )
    }

    @Test
    fun `el filtro aprende un senuelo nuevo que se repite en dos titulos distintos`() {
        val filter = PelisJuanitaPunishmentFilter()
        val senuelo = listOf("https://voe.sx/e/nuevoCastigo")
        // Primera aparición: aún es indistinguible de un servidor único legítimo.
        assertEquals(1, filter.filter("titulo-a", senuelo).size)
        // Segundo título distinto (otro slug) con la misma url única: queda señalado.
        assertTrue(filter.filter("titulo-b", senuelo).isEmpty())
        // Y a partir de entonces se descarta siempre, incluso en el título original.
        assertTrue(filter.filter("titulo-a", senuelo).isEmpty())
    }

    @Test
    fun `servidores legitimos y distintos entre titulos nunca se descartan`() {
        val filter = PelisJuanitaPunishmentFilter()
        assertEquals(
            listOf("https://voe.sx/e/pelicula-a"),
            filter.filter("pelicula-a", listOf("https://voe.sx/e/pelicula-a")),
        )
        assertEquals(
            listOf("https://voe.sx/e/pelicula-b"),
            filter.filter("pelicula-b", listOf("https://voe.sx/e/pelicula-b")),
        )
        // Listas con varios servidores pasan intactas (el señuelo siempre llega solo).
        val multiples = listOf("https://voe.sx/e/x1", "https://filemoon.sx/e/x2")
        assertEquals(2, filter.filter("pelicula-c", multiples).size)
        assertEquals(2, filter.filter("pelicula-d", multiples).size)
    }

    @Test
    fun `episodios de la misma serie con el mismo fichero no se marcan como senuelo`() {
        val filter = PelisJuanitaPunishmentFilter()
        val fichero = listOf("https://filemoon.sx/e/unico-legitimo")
        // Un mismo fichero en dos episodios (mismo slug) es legítimo (episodios dobles).
        assertEquals(1, filter.filter("serie-x", fichero).size)
        assertEquals(1, filter.filter("serie-x", fichero).size)
    }

    @Test
    fun `el UA del canal app replica el agente del sistema Dalvik y admite override`() {
        // En JVM http.agent es "Java/…": debe caer al UA Dalvik de respaldo.
        assertEquals(PelisJuanitaAppApi.DEFAULT_APP_USER_AGENT, PelisJuanitaAppApi.appChannelUserAgent())
        assertEquals(
            PelisJuanitaAppApi.DEFAULT_APP_USER_AGENT,
            PelisJuanitaAppApi.appChannelUserAgent("   "),
        )
        assertEquals(
            "Dalvik/2.1.0 (Linux; U; Android 15; SM-S928B)",
            PelisJuanitaAppApi.appChannelUserAgent("Dalvik/2.1.0 (Linux; U; Android 15; SM-S928B)"),
        )
        assertTrue(PelisJuanitaAppApi.DEFAULT_APP_USER_AGENT.startsWith("Dalvik/"))
    }
}
