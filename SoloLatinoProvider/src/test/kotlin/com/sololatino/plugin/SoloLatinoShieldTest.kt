package com.sololatino.plugin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Pruebas de las primitivas criptográficas que exige el sitio:
 * el "render shield" (SHA-256 truncado con el minuto actual) y el
 * hash FNV-1a de 32 bits del reproductor.
 */
class SoloLatinoShieldTest {

    @Test
    fun `render produce 16 caracteres hexadecimales`() {
        val value = SoloLatinoShield.render("token-cualquiera")
        assertEquals(16, value.length)
        assertTrue(value.matches(Regex("^[0-9a-f]{16}$")), "Debe ser hexadecimal minúscula")
    }

    @Test
    fun `render con minuto fijo coincide con SHA-256 externo`() {
        // sha256("abc:0:sololatino_render_shield_2026")[:16], calculado aparte.
        assertEquals("28cf924364762f5f", SoloLatinoShield.render("abc", nowMillis = 0L))
        // El minuto 1796969600 equivale al instante 1796969600 * 60000 ms.
        assertEquals(
            "c21d145497991765",
            SoloLatinoShield.render("token-fijo", nowMillis = 1796969600L * 60_000L),
        )
    }

    @Test
    fun `render cambia con el minuto`() {
        val a = SoloLatinoShield.render("tok", nowMillis = 0L)
        val b = SoloLatinoShield.render("tok", nowMillis = 60_000L)
        val c = SoloLatinoShield.render("tok", nowMillis = 60_001L)
        assertNotEquals(a, b, "El shield caduca cada minuto")
        assertEquals(b, c, "Dentro del mismo minuto es estable")
    }

    @Test
    fun `fnv1a coincide con vectores conocidos de FNV-1a 32 bits`() {
        assertEquals("811c9dc5", SoloLatinoShield.fnv1a(""), "offset basis")
        assertEquals("e40c292c", SoloLatinoShield.fnv1a("a"))
        assertEquals("bf9cf968", SoloLatinoShield.fnv1a("foobar"))
    }
}
