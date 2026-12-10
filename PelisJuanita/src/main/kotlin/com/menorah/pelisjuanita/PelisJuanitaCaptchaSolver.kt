package com.menorah.pelisjuanita

/**
 * Reconocedor del captcha numérico de la puerta de acceso (`/inicio.php`).
 *
 * El captcha es una imagen GD de 140×48 con 4 dígitos dibujados en una fuente bitmap fija y un
 * color fijo por posición sobre un fondo fijo. El ruido (líneas y puntos) usa colores oscuros
 * distintos. Por eso no hace falta OCR genérico: se separa cada dígito por color modelando la
 * mezcla alfa sobre el fondo, se descartan los restos por forma y tamaño, y se compara cada
 * recorte con 10 plantillas binarias (IoU con tolerancia de desplazamiento).
 *
 * Núcleo puro (sin Android ni red) para poder probarlo en JVM con imágenes sintéticas: la capa
 * que lo usa decodifica el PNG y le pasa los píxeles ARGB.
 *
 * Origen: port del userscript «PelisJuanita — Verificación automática» del usuario, que validó
 * las plantillas contra 12/12 captchas reales.
 */
internal object PelisJuanitaCaptchaSolver {

    /** Similitud mínima con la plantilla ganadora. */
    const val MIN_SCORE = 0.75

    /** Ventaja mínima sobre la segunda plantilla: si están cerca, no se arriesga. */
    const val MIN_MARGIN = 0.10

    private const val BACKGROUND_R = 20
    private const val BACKGROUND_G = 24
    private const val BACKGROUND_B = 32

    private const val ALPHA_MIN = 0.75
    private const val ALPHA_MAX = 1.15
    private const val MAX_RESIDUE = 45.0
    private const val MIN_AREA = 25
    private const val MAX_DIGIT_WIDTH = 24
    private const val MIN_DIGIT_HEIGHT = 10
    private const val MAX_DIGIT_HEIGHT = 24
    private const val SHIFT = 2
    private const val SIZE_TOLERANCE = 3

    /** Colores de los dígitos 1..4, en el orden en que aparecen de izquierda a derecha. */
    private val DIGIT_COLORS = arrayOf(
        doubleArrayOf(255.0, 255.0, 255.0), // blanco
        doubleArrayOf(255.0, 105.0, 105.0), // rosa
        doubleArrayOf(105.0, 215.0, 255.0), // cian
        doubleArrayOf(255.0, 225.0, 90.0), // amarillo
    )

    data class Result(val code: String, val score: Double, val margin: Double)

    private class Template(val width: Int, val height: Int, val bits: BooleanArray)

    /** Plantillas binarias de la fuente real del sitio, extraídas de captchas reales. */
    private val TEMPLATES: Map<Char, Template> = run {
        val raw = mapOf(
            '0' to Triple(13, 16, "07003807f03f878e701f80fc07e03f01f80fc0778e0fe07f00e0"),
            '1' to Triple(10, 16, "0e0383e0f8fe0380e0380e0380e0380e0380e3ff"),
            '2' to Triple(13, 16, "1fc0fe1e38f1ce03801c00e01c03c01e01c00e01c03c01e01fff"),
            '3' to Triple(13, 16, "7fc3fe3839c1c00380700380f800e007000e007003f073838ff8"),
            '4' to Triple(13, 16, "00e00700f807c07e0e70738f1ce0e7073ffffff00e007003801c"),
            '5' to Triple(13, 16, "ffe7ff3801c00e0073e39f1f1c003801c00e007e03bc71e383f8"),
            '6' to Triple(13, 16, "1fc0fe1e38f1ce027003801cf8f8e7c7380fc07e03bc71e383f8"),
            '7' to Triple(13, 16, "ffffffc00e007003807003807807003807003807807003801c00"),
            '8' to Triple(13, 16, "1fc0fe1e38f1ce03bc71e383f878e3c7380fc07e03bc71e383f8"),
            '9' to Triple(13, 16, "1fc0fe1e38f1ce03f01f80ef1f1f38f9c00e007603bc71e383f8"),
        )
        raw.mapValues { (_, v) ->
            val (w, h, hex) = v
            Template(w, h, hexToBits(hex, w * h))
        }
    }

    /**
     * Devuelve el código de 4 dígitos o `null` si no se pudo leer con confianza suficiente.
     * [pixels] son colores ARGB empaquetados como los devuelve `Bitmap.getPixels`.
     */
    fun solve(pixels: IntArray, width: Int, height: Int): Result? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        val comps = ArrayList<Component>(4)
        for (color in DIGIT_COLORS) {
            val mask = colorMask(pixels, width, height, color)
            for (component in components(mask, width, height)) comps.add(component)
        }
        if (comps.size != 4) return null
        comps.sortBy { it.minX }

        var code = StringBuilder(4)
        var worstScore = 1.0
        var worstMargin = 1.0
        for (component in comps) {
            val cw = component.maxX - component.minX + 1
            val ch = component.maxY - component.minY + 1
            val bits = BooleanArray(cw * ch)
            for (y in 0 until ch) {
                for (x in 0 until cw) {
                    bits[y * cw + x] = component.mask[(component.minY + y) * width + component.minX + x]
                }
            }
            val match = identify(bits, cw, ch) ?: return null
            if (match.score < MIN_SCORE || match.margin < MIN_MARGIN) return null
            if (match.score < worstScore) worstScore = match.score
            if (match.margin < worstMargin) worstMargin = match.margin
            code.append(match.digit)
        }
        val text = code.toString()
        return if (text.length == 4 && text.all { it in '0'..'9' }) {
            Result(text, worstScore, worstMargin)
        } else {
            null
        }
    }

    /** Solo para pruebas: ancho, alto y bits de la plantilla de un dígito. */
    internal fun templateForTest(digit: Char): Triple<Int, Int, BooleanArray>? =
        TEMPLATES[digit]?.let { Triple(it.width, it.height, it.bits.copyOf()) }

    // ------------------------------------------------------------------ internos

    private class Component(
        val mask: BooleanArray,
        val minX: Int,
        val maxX: Int,
        val minY: Int,
        val maxY: Int,
    )

    private class Match(val digit: Char, val score: Double, val margin: Double)

    /**
     * Máscara de un color: modela cada píxel como mezcla alfa entre el fondo y el color del
     * dígito; descarta las líneas de ruido (alfa baja) y los píxeles que no son de ese tono.
     */
    private fun colorMask(pixels: IntArray, width: Int, height: Int, color: DoubleArray): BooleanArray {
        val dr = color[0] - BACKGROUND_R
        val dg = color[1] - BACKGROUND_G
        val db = color[2] - BACKGROUND_B
        val dd = dr * dr + dg * dg + db * db
        val mask = BooleanArray(width * height)
        if (dd <= 0.0) return mask
        for (p in 0 until width * height) {
            val argb = pixels[p]
            val v0 = ((argb shr 16) and 0xFF) - BACKGROUND_R
            val v1 = ((argb shr 8) and 0xFF) - BACKGROUND_G
            val v2 = (argb and 0xFF) - BACKGROUND_B
            val alpha = (v0 * dr + v1 * dg + v2 * db) / dd
            if (alpha < ALPHA_MIN || alpha > ALPHA_MAX) continue
            val r0 = v0 - alpha * dr
            val r1 = v1 - alpha * dg
            val r2 = v2 - alpha * db
            if (r0 * r0 + r1 * r1 + r2 * r2 <= MAX_RESIDUE * MAX_RESIDUE) mask[p] = true
        }
        return mask
    }

    /** Componentes conexas con forma de dígito (descarta puntos y restos de ruido). */
    private fun components(mask: BooleanArray, width: Int, height: Int): List<Component> {
        val seen = BooleanArray(mask.size)
        val out = ArrayList<Component>()
        val stack = IntArray(mask.size)
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            var top = 0
            stack[top++] = start
            seen[start] = true
            val own = BooleanArray(mask.size)
            var minX = width
            var maxX = -1
            var minY = height
            var maxY = -1
            var area = 0
            while (top > 0) {
                val p = stack[--top]
                own[p] = true
                area++
                val x = p % width
                val y = p / width
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                for (dy in -1..1) {
                    val yy = y + dy
                    if (yy < 0 || yy >= height) continue
                    for (dx in -1..1) {
                        val xx = x + dx
                        if (xx < 0 || xx >= width) continue
                        val q = yy * width + xx
                        if (mask[q] && !seen[q]) {
                            seen[q] = true
                            stack[top++] = q
                        }
                    }
                }
            }
            val cw = maxX - minX + 1
            val ch = maxY - minY + 1
            if (area >= MIN_AREA && cw <= MAX_DIGIT_WIDTH && ch in MIN_DIGIT_HEIGHT..MAX_DIGIT_HEIGHT) {
                out.add(Component(own, minX, maxX, minY, maxY))
            }
        }
        return out
    }

    private fun identify(bits: BooleanArray, width: Int, height: Int): Match? {
        var bestDigit: Char? = null
        var best = -1.0
        var second = -1.0
        for ((digit, template) in TEMPLATES) {
            val score = iou(bits, width, height, template)
            if (score > best) {
                second = best
                best = score
                bestDigit = digit
            } else if (score > second) {
                second = score
            }
        }
        val digit = bestDigit ?: return null
        val margin = if (second < 0.0) best else best - second
        return Match(digit, best, margin)
    }

    /** IoU entre el recorte y la plantilla, tolerando un desplazamiento de hasta ±2 px. */
    private fun iou(bits: BooleanArray, width: Int, height: Int, template: Template): Double {
        if (kotlin.math.abs(width - template.width) > SIZE_TOLERANCE) return 0.0
        if (kotlin.math.abs(height - template.height) > SIZE_TOLERANCE) return 0.0
        val w = maxOf(width, template.width) + 4
        val h = maxOf(height, template.height) + 4
        val a = BooleanArray(w * h)
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (bits[y * width + x]) a[(y + 2) * w + (x + 2)] = true
            }
        }
        val b = BooleanArray(w * h)
        var best = 0.0
        for (dy in -SHIFT..SHIFT) {
            for (dx in -SHIFT..SHIFT) {
                b.fill(false)
                for (y in 0 until template.height) {
                    val yy = y + 2 + dy
                    if (yy < 0 || yy >= h) continue
                    for (x in 0 until template.width) {
                        if (!template.bits[y * template.width + x]) continue
                        val xx = x + 2 + dx
                        if (xx < 0 || xx >= w) continue
                        b[yy * w + xx] = true
                    }
                }
                var inter = 0
                var union = 0
                for (i in a.indices) {
                    val va = a[i]
                    val vb = b[i]
                    if (va && vb) inter++
                    if (va || vb) union++
                }
                if (union > 0) {
                    val score = inter.toDouble() / union
                    if (score > best) best = score
                }
            }
        }
        return best
    }

    private fun hexToBits(hex: String, count: Int): BooleanArray {
        val out = BooleanArray(count)
        var index = 0
        var i = 0
        while (i + 1 < hex.length && index < count) {
            val high = Character.digit(hex[i], 16)
            val low = Character.digit(hex[i + 1], 16)
            if (high < 0 || low < 0) break
            val byte = (high shl 4) or low
            for (bit in 7 downTo 0) {
                if (index >= count) break
                out[index++] = ((byte shr bit) and 1) == 1
            }
            i += 2
        }
        return out
    }
}
