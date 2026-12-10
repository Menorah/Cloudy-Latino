package com.menorah.pelisjuanita

import android.graphics.BitmapFactory
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Piezas compartidas entre el verificador visible ([PelisJuanitaVerificationDialog]) y el
 * silencioso ([PelisJuanitaSilentGate]): construir la URL de la imagen del captcha, resolverla y
 * rellenar el formulario desde la propia página.
 *
 * El envío siempre lo hace el WebView con un click real, nunca una petición fabricada: así la
 * puerta ve la huella y las cookies del navegador.
 */
internal object PelisJuanitaCaptchaGate {

    /** Imagen del captcha de la puerta (`captcha.php` / `captcha.png`, con o sin query). */
    fun isCaptchaImageUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.contains("captcha")) return false
        if (lower.contains(".js") || lower.contains(".css")) return false
        return true
    }

    /** Decodifica el PNG y le pasa los píxeles al reconocedor puro. */
    fun solvePng(bytes: ByteArray): PelisJuanitaCaptchaSolver.Result? = runCatching {
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@runCatching null
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        bitmap.recycle()
        PelisJuanitaCaptchaSolver.solve(pixels, width, height)
    }.getOrNull()

    fun isConfident(result: PelisJuanitaCaptchaSolver.Result?): Boolean =
        result != null &&
            result.score >= PelisJuanitaCaptchaSolver.MIN_SCORE &&
            result.margin >= PelisJuanitaCaptchaSolver.MIN_MARGIN

    /**
     * Rellena el captcha y pulsa el botón real del formulario, como haría una persona: setter
     * nativo + evento `input`, honeypot (`empresa_hp`) vacío y casilla de términos marcada.
     * Devuelve `"sent"`, `"skip"` (el usuario ya escribió), `"missing"` (aún no hay formulario)
     * o `"error"`.
     */
    fun buildFillJs(code: String): String {
        val digits = code.filter { it in '0'..'9' }.take(4)
        return """
            (function () {
              try {
                var input = document.querySelector('input#captcha[name="captcha"]') ||
                            document.querySelector('input[name="captcha"]');
                var form = input && input.closest('form');
                if (!input || !form) return 'missing';
                if (input.value && input.value.length > 0) return 'skip';
                var hp = form.querySelector('#empresa_hp, input[name="empresa_hp"]');
                var setter = Object.getOwnPropertyDescriptor(
                  HTMLInputElement.prototype, 'value').set;
                if (hp && hp.value !== '') {
                  setter.call(hp, '');
                  hp.dispatchEvent(new Event('input', { bubbles: true }));
                }
                var terminos = form.querySelector('input[name="terminos"]');
                if (terminos && !terminos.checked) terminos.click();
                setter.call(input, '$digits');
                input.dispatchEvent(new Event('input', { bubbles: true }));
                input.dispatchEvent(new Event('change', { bubbles: true }));
                var boton = form.querySelector('button[type="submit"], input[type="submit"], .btn-accept');
                if (boton) boton.click(); else form.submit();
                return 'sent';
              } catch (e) { return 'error'; }
            })()
        """.trimIndent()
    }

    /**
     * Pide la imagen del captcha **una sola vez** y devuelve al WebView exactamente esos bytes: si
     * la pidiera después el propio WebView, el servidor generaría un código nuevo y el leído
     * dejaría de valer. Llama a [onCode] con el código cuando la lectura es fiable.
     *
     * Pensado para ejecutarse en el hilo de red (`shouldInterceptRequest`).
     */
    fun fetchAndSolve(
        url: String,
        cookieHeader: String,
        userAgent: String,
        referer: String,
        onCode: (String) -> Unit,
    ): WebResourceResponse? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                instanceFollowRedirects = true
                if (cookieHeader.isNotBlank()) setRequestProperty("Cookie", cookieHeader)
                if (userAgent.isNotBlank()) setRequestProperty("User-Agent", userAgent)
                setRequestProperty(
                    "Accept",
                    "image/avif,image/webp,image/apng,image/*,*/*;q=0.8",
                )
                if (referer.isNotBlank()) setRequestProperty("Referer", referer)
            }
            if (connection.responseCode !in 200..299) return null
            val bytes = connection.inputStream.use { it.readBytes() }
            val mime = connection.contentType?.substringBefore(';')?.trim().orEmpty()
                .ifBlank { "image/png" }
            if (bytes.isEmpty()) return null

            val solved = solvePng(bytes)
            if (isConfident(solved)) {
                onCode(solved!!.code)
                PelisJuanitaVidsrcDiag.log(
                    "captcha: leído ${solved.code} " +
                        "(similitud ${"%.2f".format(solved.score)}, margen ${"%.2f".format(solved.margin)})",
                )
            } else {
                PelisJuanitaVidsrcDiag.log("captcha: no legible, se deja al usuario")
            }
            WebResourceResponse(mime, null, ByteArrayInputStream(bytes))
        } catch (t: Throwable) {
            PelisJuanitaVidsrcDiag.log("captcha: ${t.message?.take(80)}")
            null
        } finally {
            runCatching { connection?.disconnect() }
        }
    }
}
