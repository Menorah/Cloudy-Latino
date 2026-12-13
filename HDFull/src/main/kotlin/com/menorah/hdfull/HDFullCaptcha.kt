package com.menorah.hdfull

import android.util.Base64
import com.lagradost.cloudstream3.APIHolder.getCaptchaToken
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.URI

/**
 * Obtención del token de reCAPTCHA que piden PowVideo y Streamplay antes de
 * entregar el vídeo.
 *
 * Se hace por HTTP, igual que `APIHolder.getCaptchaToken` de CloudStream, pero
 * probando también el widget normal cuando el invisible no devuelve reto, y
 * dejando rastro de cada paso en el registro: sin eso es imposible distinguir
 * «Google no da token» de «el reproductor rechaza la petición».
 */
internal object HDFullCaptcha {

    private const val API_JS = "https://www.google.com/recaptcha/api.js?render="
    private const val ANCHOR = "https://www.google.com/recaptcha/api2/anchor"
    private const val RELOAD = "https://www.google.com/recaptcha/api2/reload"

    /**
     * Google corta el grifo si se le piden diez tokens a la vez: como mucho dos
     * peticiones simultáneas por reproductor.
     */
    private val puerta = Semaphore(2)

    /** Devuelve el token, o cadena vacía si no se pudo obtener. */
    suspend fun token(url: String, siteKey: String, referer: String?): String = puerta.withPermit {
        tokenSinPuerta(url, siteKey, referer)
    }

    private suspend fun tokenSinPuerta(url: String, siteKey: String, referer: String?): String {
        val propio = runCatching { tokenPropio(url, siteKey, referer) }
            .onFailure { HDFullLog.w("captcha: fallo propio → ${it::class.java.simpleName}: ${it.message}") }
            .getOrNull()
            .orEmpty()
        if (propio.isNotBlank()) {
            HDFullLog.d("captcha: token propio OK (${propio.length} car.)")
            return propio
        }
        val delApp = runCatching { getCaptchaToken(url, siteKey, referer) }
            .onFailure { HDFullLog.w("captcha: fallo del app → ${it::class.java.simpleName}: ${it.message}") }
            .getOrNull()
            .orEmpty()
        HDFullLog.d("captcha: propio=${propio.length} car. · app=${delApp.length} car.")
        return delApp
    }

    private suspend fun tokenPropio(url: String, siteKey: String, referer: String?): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return ""
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return ""
        val esquema = uri.scheme?.takeIf { it.isNotBlank() } ?: "https"
        val dominio = Base64.encodeToString(
            "$esquema://$host:443".toByteArray(),
            Base64.NO_WRAP,
        ).replace("=", ".")

        val apiJs = app.get("$API_JS$siteKey", referer = referer, cacheTime = 0)
        val version = apiJs.text.substringAfter("releases/", "").substringBefore("/", "")
        if (version.isBlank()) {
            HDFullLog.w("captcha: api.js sin versión (HTTP ${apiJs.code})")
            return ""
        }

        for (tamano in listOf("invisible", "")) {
            val consulta = buildString {
                append(ANCHOR).append("?ar=1&hl=en&cb=cs3")
                if (tamano.isNotEmpty()) append("&size=").append(tamano)
                append("&k=").append(siteKey)
                append("&co=").append(dominio)
                append("&v=").append(version)
            }
            val pagina = runCatching { app.get(consulta, referer = referer, cacheTime = 0) }.getOrNull()
            val reto = pagina?.document?.selectFirst("#recaptcha-token")?.attr("value")
            if (reto.isNullOrBlank()) {
                HDFullLog.d("captcha: anchor (${tamano.ifEmpty { "normal" }}) sin reto, HTTP ${pagina?.code ?: "?"}")
                continue
            }
            val respuesta = app.post(
                "$RELOAD?k=$siteKey",
                data = mapOf(
                    "v" to version,
                    "k" to siteKey,
                    "c" to reto,
                    "co" to dominio,
                    "sa" to "",
                    "reason" to "q",
                ),
                cacheTime = 0,
            )
            val token = respuesta.text.substringAfter("rresp\",\"", "").substringBefore("\"", "")
            if (token.isNotBlank()) return token
            HDFullLog.w(
                "captcha: reload (${tamano.ifEmpty { "normal" }}) sin token, HTTP ${respuesta.code} · " +
                    extractoRespuesta(respuesta.text, 200),
            )
        }
        return ""
    }
}
