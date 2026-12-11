package com.sololatino.plugin

import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pruebas del reproductor EMBED69: descifrado AES-256-CBC de `dataLink`
 * contra HTML real del sitio, reto Anubis y normalización de dominios.
 */
class Embed69SolverTest {

    @Test
    fun `dataLink real se descifra a URLs conocidas`() {
        val html = TestFixtures.read("embed69.html")
        val links = Embed69Solver.parseLinks(html)

        assertEquals(6, links.size, "2 idiomas (LAT, SUB) x 3 servidores (vidhide, voe, streamwish)")

        val latino = links.filter { it.lang == "LAT" }
        assertEquals(3, latino.size)
        assertEquals("VidHide", latino.first { it.server == "VidHide" }.server)
        assertEquals(
            "https://morencius.com/embed/a0o75os10bqe",
            latino.first { it.server == "VidHide" }.url,
            "El enlace LAT vidhide descifrado debe ser morencius",
        )
        assertTrue(
            links.all { it.url.startsWith("http") },
            "Todos los enlaces descifrados deben ser absolutos",
        )
        assertTrue(links.any { it.lang == "SUB" }, "Hay grupo subtitulado")
    }

    @Test
    fun `con fixHosts los dominios rotados se normalizan`() {
        val html = TestFixtures.read("embed69.html")
        val raw = Embed69Solver.parseLinks(html, fixHosts = false)
        val fixed = Embed69Solver.parseLinks(html, fixHosts = true)
        assertEquals(raw.size, fixed.size)
        assertEquals(
            "https://vidhidepro.com/embed/a0o75os10bqe",
            fixed.first { it.lang == "LAT" && it.server == "VidHide" }.url,
        )
    }

    @Test
    fun `desencriptado AES con IV de 16 bytes es reversible`() {
        // AES-256-CBC con la misma primitiva que usa el sitio.
        val key = MessageDigest.getInstance("SHA-256").digest("llave-de-prueba".toByteArray())
        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(key.copyOfRange(0, 32), "AES"),
            javax.crypto.spec.IvParameterSpec(ByteArray(16) { it.toByte() }),
        )
        val encrypted = cipher.doFinal("https://ejemplo.com/embed/xyz".toByteArray())
        val ivAndCipher = cipher.iv + encrypted
        val base64 = java.util.Base64.getEncoder().encodeToString(ivAndCipher)

        assertEquals("https://ejemplo.com/embed/xyz", Embed69Solver.decryptAesCbc(base64, key))
    }

    @Test
    fun `reto anubis se detecta y su proof of work es verificable`() {
        val synthetic = """
            <script id="anubis_challenge">
            {"challenge":{"randomData":"dato-aleatorio-123","difficulty":8,"id":"abc-123"}}
            </script>
        """.trimIndent()
        val challenge = Embed69Solver.parseAnubisChallenge(synthetic)
        assertNotNull(challenge, "El reto debe detectarse")
        assertEquals("dato-aleatorio-123", challenge.randomData)
        assertEquals(8, challenge.difficulty)
        assertEquals("abc-123", challenge.id)

        val (hash, nonce) = Embed69Solver.solveAnubis(challenge.randomData, challenge.difficulty)
        // Verificación externa del PoW: sha256(randomData + nonce) con 8 bits a cero.
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((challenge.randomData + nonce).toByteArray())
        assertTrue(digest[0].toInt() == 0, "El primer byte del hash debe ser 0 (8 bits de dificultad)")
        assertEquals(
            digest.joinToString("") { "%02x".format(it) },
            hash,
            "El hash devuelto debe ser el SHA-256 del dato + nonce",
        )
    }

    @Test
    fun `pagina sin reto anubis devuelve null`() {
        assertNull(Embed69Solver.parseAnubisChallenge("<html><body>Nada especial</body></html>"))
        assertNull(Embed69Solver.parseAnubisChallenge("<script id=\"anubis_challenge\">{no-json}</script>"))
    }

    @Test
    fun `fixHost reescribe dominios rotados conocidos`() {
        assertEquals(
            "https://streamwish.to/e/1z75n5yk14df",
            Embed69Solver.fixHost("https://hglink.to/e/1z75n5yk14df"),
        )
        assertEquals(
            "https://watchsb.com/e/abc",
            Embed69Solver.fixHost("https://sblona.com/e/abc"),
        )
        assertEquals(
            "https://desconocido.org/e/abc",
            Embed69Solver.fixHost("https://desconocido.org/e/abc"),
            "Los dominios desconocidos se dejan tal cual",
        )
    }

    @Test
    fun `html sin dataLink devuelve lista vacia`() {
        assertTrue(Embed69Solver.parseLinks("<html></html>").isEmpty())
        assertTrue(
            Embed69Solver.parseLinks("<script>let dataLink = [esto-no-es-json];</script>").isEmpty(),
        )
    }
}
