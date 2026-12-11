package com.sololatino.plugin

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/**
 * Pruebas del "plan" del reproductor pelisserieshoy: tokens de la página
 * (_t, _qc, _qk), firma FNV-1a, lista de servidores por idioma y proxy
 * de streams firmados.
 */
class PlayerPlanSolverTest {

    @Test
    fun `plan del player real Stick T2E05 se reconstruye`() {
        val html = TestFixtures.read("player_pelisserieshoy.html")
        val plan = PlayerPlanSolver.parsePlan(html)

        assertNotNull(plan, "La página del player trae _t, _qc y _qk")
        assertEquals("198586951bd92a3d51b56dc583b6090c", plan.sessionToken)
        assertEquals("tt31710249-2x05", plan.contentId)

        // La prueba del token firmado es reproducible: FNV-1a del token
        // reconstruido con el orden de fragmentos del sitio.
        assertEquals(
            SoloLatinoShield.fnv1a("${plan.signedToken}|clk|${plan.contentId}"),
            plan.proof,
        )
        assertTrue(plan.signedToken.isNotBlank())
    }

    @Test
    fun `los parametros comunes llevan tok rt tk y ao`() {
        val plan = PlayerPlan(
            sessionToken = "tok-sesion",
            contentId = "tt123-1x01",
            signedToken = "firmado",
            proof = "cafe",
        )
        val params = plan.params("https://sololatino.net")
        assertEquals("tok-sesion", params["tok"])
        assertEquals("firmado", params["rt"])
        assertEquals("cafe", params["tk"])
        assertEquals("https://sololatino.net", params["ao"], "ao declara el origen del iframe")
    }

    @Test
    fun `lista de servidores agrupa por idioma (langs_s)`() {
        val json = """
            {
              "meta": {"langs": ["LAT", "SUB"]},
              "s": [["Principal", "id0"]],
              "langs_s": {
                "LAT": [["Principal", "id1"], ["Principal V2", "id2"]],
                "SUB": [["Sub", "id3"]]
              }
            }
        """.trimIndent()
        val servers = PlayerPlanSolver.parseServerList(json)
        assertEquals(3, servers.size, "Se usa langs_s cuando existe")
        val lat = servers.filter { it.lang == "LAT" }
        assertEquals(2, lat.size)
        assertEquals("Principal", lat.first().label)
        assertEquals("id1", lat.first().id)
        assertEquals(1, servers.count { it.lang == "SUB" })
    }

    @Test
    fun `lista de servidores con fallback a s`() {
        val json = """{"s": [["Principal", "id0"], ["Copia", "id1"]]}"""
        val servers = PlayerPlanSolver.parseServerList(json)
        assertEquals(2, servers.size)
        assertTrue(servers.all { it.lang == "LAT" }, "Sin langs_s se etiqueta LAT")
        assertEquals("id0", servers.first().id)
    }

    @Test
    fun `json invalido o vacio no revienta`() {
        assertTrue(PlayerPlanSolver.parseServerList("").isEmpty())
        assertTrue(PlayerPlanSolver.parseServerList("no-json").isEmpty())
        assertTrue(PlayerPlanSolver.parseServerList("{}").isEmpty())
    }

    @Test
    fun `resolucion a=2 con m3u8 firmado`() {
        val resolved = PlayerPlanSolver.parseResolved(
            """{"u":"https://cdn.ejemplo.com/master.m3u8","sig":"firma==","type":"hls"}""",
        )
        assertNotNull(resolved)
        assertEquals("https://cdn.ejemplo.com/master.m3u8", resolved.url)
        assertEquals("firma==", resolved.sig)
        assertEquals("hls", resolved.type)
    }

    @Test
    fun `resolucion a=2 con iframe anidado`() {
        val resolved = PlayerPlanSolver.parseResolved(
            """{"url":"https://otro.com/embed/x","type":"iframe","u":""}""",
        )
        assertNotNull(resolved)
        assertEquals("https://otro.com/embed/x", resolved.url)
        assertEquals("iframe", resolved.type)
    }

    @Test
    fun `resolucion vacia devuelve null`() {
        assertNull(PlayerPlanSolver.parseResolved("""{"error":"rate_limited"}"""))
        assertNull(PlayerPlanSolver.parseResolved("no-json"))
    }

    @Test
    fun `url del proxy codifica url y sig`() {
        val resolved = PlayerResolved(
            url = "https://cdn.ejemplo.com/master.m3u8?a=1&b=2",
            sig = "firma+con espacios==",
            type = "hls",
        )
        val proxy = PlayerPlanSolver.proxyUrl("https://player.pelisserieshoy.com", resolved)
        assertTrue(proxy.startsWith("https://player.pelisserieshoy.com/p.php?url="))
        assertTrue("a%3D1" in proxy, "Los parámetros de la URL van codificados")
        assertTrue("firma%2Bcon+espacios" in proxy, "El sig va codificado (URLEncoder: espacio a '+')")
    }

    @Test
    fun `cabeceras POST derivan Origin de la URI`() {
        val headers = PlayerPlanSolver.postHeaders(
            "https://player.pelisserieshoy.com/f/tt31710249-2x05?et=v1.xyz",
        )
        assertEquals("https://player.pelisserieshoy.com/", headers["Origin"])
        assertEquals(
            "https://player.pelisserieshoy.com/f/tt31710249-2x05?et=v1.xyz",
            headers["Referer"],
        )
        assertEquals(
            "application/x-www-form-urlencoded;charset=UTF-8",
            headers["Content-Type"],
        )
    }
}
