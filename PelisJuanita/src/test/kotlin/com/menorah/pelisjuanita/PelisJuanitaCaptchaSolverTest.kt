package com.menorah.pelisjuanita

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pruebas del reconocedor del captcha de la puerta de acceso.
 *
 * Se generan captchas sintéticos con las plantillas reales (cada dígito en el color de su
 * posición, sobre el mismo fondo del sitio) y se comprueba que el port en Kotlin devuelve el
 * mismo código que el userscript del que salió.
 */
class PelisJuanitaCaptchaSolverTest {

    private val width = 140
    private val height = 48
    private val background = argb(20, 24, 32)
    private val digitColors = intArrayOf(
        argb(255, 255, 255),
        argb(255, 105, 105),
        argb(105, 215, 255),
        argb(255, 225, 90),
    )

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private fun render(code: String, withNoise: Boolean = false): IntArray {
        val pixels = IntArray(width * height) { background }
        val xStarts = intArrayOf(12, 45, 78, 111)
        code.forEachIndexed { index, digit ->
            val template = PelisJuanitaCaptchaSolver.templateForTest(digit)
                ?: error("sin plantilla para $digit")
            val (tw, th, bits) = template
            val left = xStarts[index.coerceAtMost(3)]
            val top = 16
            val color = digitColors[index.coerceAtMost(3)]
            for (y in 0 until th) {
                for (x in 0 until tw) {
                    if (!bits[y * tw + x]) continue
                    val px = left + x
                    val py = top + y
                    if (px in 0 until width && py in 0 until height) {
                        pixels[py * width + px] = color
                    }
                }
            }
        }
        if (withNoise) {
            var seed = 20261210L
            fun next(bound: Int): Int {
                seed = (seed * 6364136223846793005L + 1442695040888963407L)
                return (((seed ushr 33).toInt() and 0x7FFFFFFF) % bound)
            }
            // El ruido del sitio se dibuja bajo los dígitos: no debe pisar los píxeles de la cifra.
            repeat(120) {
                val x = next(width)
                val y = next(height)
                if (pixels[y * width + x] == background) {
                    pixels[y * width + x] = argb(60 + next(40), 30 + next(25), 35 + next(20))
                }
            }
            repeat(4) {
                val y = next(height)
                for (x in 0 until width) {
                    if (next(3) == 0 && pixels[y * width + x] == background) {
                        pixels[y * width + x] = argb(90, 30, 40)
                    }
                }
            }
        }
        return pixels
    }

    @Test
    fun `lee un captcha limpio`() {
        val result = PelisJuanitaCaptchaSolver.solve(render("1234"), width, height)
        assertEquals("1234", result?.code)
        assertTrue("puntuación baja: ${result?.score}", (result?.score ?: 0.0) >= PelisJuanitaCaptchaSolver.MIN_SCORE)
    }

    @Test
    fun `lee un captcha con ruido de líneas y puntos`() {
        assertEquals("1234", PelisJuanitaCaptchaSolver.solve(render("1234", withNoise = true), width, height)?.code)
    }

    @Test
    fun `lee digitos repetidos`() {
        assertEquals("0000", PelisJuanitaCaptchaSolver.solve(render("0000"), width, height)?.code)
        assertEquals("7777", PelisJuanitaCaptchaSolver.solve(render("7777", withNoise = true), width, height)?.code)
    }

    @Test
    fun `lee todos los digitos en la posicion uno`() {
        assertEquals("0987", PelisJuanitaCaptchaSolver.solve(render("0987"), width, height)?.code)
        assertEquals("5643", PelisJuanitaCaptchaSolver.solve(render("5643"), width, height)?.code)
    }

    @Test
    fun `una imagen sin digitos no devuelve codigo`() {
        val vacio = IntArray(width * height) { background }
        assertNull(PelisJuanitaCaptchaSolver.solve(vacio, width, height))
    }

    @Test
    fun `con menos de cuatro digitos no se arriesga`() {
        val soloTres = render("1234").copyOf()
        // Se borra el cuarto dígito (columna 111..) para dejarlo en tres.
        for (y in 0 until height) {
            for (x in 108 until width) soloTres[y * width + x] = background
        }
        assertNull(PelisJuanitaCaptchaSolver.solve(soloTres, width, height))
    }

    @Test
    fun `con dimensiones invalidas no revienta`() {
        assertNull(PelisJuanitaCaptchaSolver.solve(IntArray(4), 0, 0))
        assertNull(PelisJuanitaCaptchaSolver.solve(IntArray(4), 10, 10))
    }
}
