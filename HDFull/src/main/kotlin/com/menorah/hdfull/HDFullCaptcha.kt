package com.menorah.hdfull

import android.util.Base64
import com.lagradost.cloudstream3.APIHolder.getCaptchaToken
import com.lagradost.cloudstream3.app
import com.lagradost.nicehttp.cookies
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.URI

/**
 * Token de reCAPTCHA para los reproductores de la familia PowVideo.
 *
 * CloudStream lo pide con `reason=q`, que sirve para las claves «invisibles» y
 * de puntuación (v3) pero **devuelve `["rresp",null]` con las claves v2** como
 * la de powvideo/streamplay. Con `reason=fi` Google sí entrega el token.
 *
 * Flujo comprobado (12-13 sobre powwideo.org):
 *  - `api.js?render=<clave>` responde **HTTP 400** con claves v2, así que la
 *    versión se saca del `api.js` normal.
 *  - `anchor` con `size=invisible` no trae reto; con **`size=normal` sí**.
 *  - `reload` con `reason=fi` → token de ~3000 caracteres.
 */
/**
 * Respuesta de `api2/reload`: `)]}' ["rresp","<token>",...]` o `)]}' ["rresp",null,...]`
 * cuando Google no entrega token.
 */
internal fun tokenDeRecarga(cuerpo: String): String =
    cuerpo.substringAfter("rresp\",\"", "").substringBefore("\"", "")

internal object HDFullCaptcha {

    private const val API_JS = "https://www.google.com/recaptcha/api.js"
    private const val ANCHOR = "https://www.google.com/recaptcha/api2/anchor"
    private const val RELOAD = "https://www.google.com/recaptcha/api2/reload"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Safari/537.36"

    private val cabecerasGoogle = mapOf(
        "User-Agent" to UA,
        "Accept-Language" to "es-ES,es;q=0.9,en;q=0.8",
    )

    /** Google corta el grifo si se le piden diez tokens a la vez. */
    private val puerta = Semaphore(2)

    suspend fun token(url: String, siteKey: String, referer: String?): String =
        puerta.withPermit { tokenSinPuerta(url, siteKey, referer) }

    private suspend fun tokenSinPuerta(url: String, siteKey: String, referer: String?): String {
        val propio = runCatching { tokenPropio(url, siteKey, referer) }
            .onFailure { HDFullLog.w("captcha: fallo propio → ${it::class.java.simpleName}: ${it.message}") }
            .getOrNull()
            .orEmpty()
        if (propio.isNotBlank()) {
            HDFullLog.d("captcha: token propio OK (${propio.length} car.)")
            return propio
        }
        // Respaldo: el ayudante del app (razonable para claves v3/invisibles).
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

        val version = versionApiJs(siteKey) ?: return ""

        for (tamano in listOf("normal", "invisible")) {
            val consultaAnchor = buildString {
                append(ANCHOR).append("?ar=1&hl=en&size=").append(tamano)
                append("&cb=cs3&k=").append(siteKey)
                append("&co=").append(dominio)
                append("&v=").append(version)
            }
            val anchorResp = runCatching {
                app.get(
                    consultaAnchor,
                    headers = cabecerasGoogle + mapOf("Referer" to (referer ?: "$esquema://$host/")),
                    cookies = mapOf("CONSENT" to "YES+cb"),
                    cacheTime = 0,
                )
            }.getOrNull() ?: continue

            val reto = anchorResp.document.selectFirst("#recaptcha-token")?.attr("value")
            if (reto.isNullOrBlank()) {
                HDFullLog.d("captcha: anchor $tamano sin reto (HTTP ${anchorResp.code})")
                continue
            }
            val cookies = anchorResp.cookies.filterValues { it.isNotBlank() } + mapOf("CONSENT" to "YES+cb")

            // `fi` es el motivo que sí entrega token con claves v2; `q` queda de respaldo.
            for (razon in listOf("fi", "q")) {
                val respuesta = runCatching {
                    app.post(
                        "$RELOAD?k=$siteKey",
                        data = mapOf(
                            "v" to version,
                            "reason" to razon,
                            "c" to reto,
                            "k" to siteKey,
                            "co" to dominio,
                            "sa" to "",
                            "hl" to "en",
                        ),
                        headers = cabecerasGoogle + mapOf(
                            "Referer" to ANCHOR,
                            "Origin" to "https://www.google.com",
                            "Content-Type" to "application/x-www-form-urlencoded",
                        ),
                        cookies = cookies,
                        cacheTime = 0,
                    )
                }.getOrNull() ?: continue

                val token = tokenDeRecarga(respuesta.text)
                if (token.isNotBlank()) {
                    HDFullLog.d("captcha: token con anchor=$tamano reason=$razon (${token.length} car.)")
                    return token
                }
                HDFullLog.d(
                    "captcha: reload anchor=$tamano reason=$razon sin token · " +
                        extractoRespuesta(respuesta.text, 160),
                )
            }
        }
        return ""
    }

    /** Versión del script de Google: primero el `api.js` normal (v2), luego el de `render` (v3). */
    private suspend fun versionApiJs(siteKey: String): String? {
        val plano = runCatching {
            app.get(
                "$API_JS?hl=en",
                headers = cabecerasGoogle,
                cacheTime = 0,
            )
        }.getOrNull()
        plano?.text?.let { texto ->
            Regex("releases/([^/]+)/").find(texto)?.groupValues?.getOrNull(1)?.let { return it }
        }
        HDFullLog.d("captcha: api.js normal sin versión (HTTP ${plano?.code ?: "?"}), probando render")

        val conRender = runCatching {
            app.get(
                "$API_JS?render=$siteKey",
                headers = cabecerasGoogle,
                cacheTime = 0,
            )
        }.getOrNull()
        val version = conRender?.text?.let { texto ->
            Regex("releases/([^/]+)/").find(texto)?.groupValues?.getOrNull(1)
        }
        if (version == null) {
            HDFullLog.w("captcha: api.js sin versión (HTTP ${conRender?.code ?: "?"})")
        }
        return version
    }
}
