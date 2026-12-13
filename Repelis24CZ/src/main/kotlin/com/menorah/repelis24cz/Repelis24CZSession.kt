package com.menorah.repelis24cz

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Capa de red de repelis24.cz.
 *
 * El sitio está detrás de Cloudflare, así que todas las peticiones pasan por
 * [CloudflareKiller] (el WebView de la propia app, con sus cookies por dominio).
 *
 * Además el servidor **corta conexiones cuando recibe demasiadas en paralelo**
 * (CloudStream pide todas las secciones del home a la vez): en el registro se
 * veían `sin respuesta de red` en `?get=movies` y en fichas sueltas. Por eso:
 *
 *  - como mucho [MAX_CONCURRENTES] peticiones simultáneas nuestras,
 *  - hasta [INTENTOS] intentos con espera creciente,
 *  - sin `WebView` propio: se probó y **siempre** agotaba su tope de 30 s
 *    (un `evaluateJavascript` sobre un WebView sin ventana nunca responde),
 *    que era lo que hacía que el home tardara más de un minuto.
 */
internal object Repelis24CZSession {

    private const val MAX_CONCURRENTES = 3
    private const val INTENTOS = 3
    private const val TIMEOUT_MS = 15_000L

    private const val UA_DEFAULT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Safari/537.36"

    private val cfKiller = CloudflareKiller()

    /** Tope de peticiones simultáneas contra el sitio. */
    private val semaforo = Semaphore(MAX_CONCURRENTES)

    @Volatile
    var cookieHeader: String = ""
        private set

    @Volatile
    var userAgent: String = UA_DEFAULT
        private set

    fun buildHeaders(referer: String): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["user-agent"] = userAgent
        h["Referer"] = referer
        h["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        h["Accept-Language"] = "es-ES,es;q=0.9,en;q=0.8"
        h["Upgrade-Insecure-Requests"] = "1"
        h["sec-ch-ua"] = "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\", \"Google Chrome\";v=\"131\""
        h["sec-ch-ua-mobile"] = "?0"
        h["sec-ch-ua-platform"] = "\"Windows\""
        h["Sec-Fetch-Site"] = "none"
        h["Sec-Fetch-Mode"] = "navigate"
        h["Sec-Fetch-User"] = "?1"
        h["Sec-Fetch-Dest"] = "document"
        if (cookieHeader.isNotBlank()) {
            h["Cookie"] = cookieHeader
        }
        return h
    }

    /** Descarga una página del sitio con reintentos y tope de concurrencia. */
    suspend fun fetchHtml(url: String, referer: String = "${Repelis24CZMarkup.DEFAULT_MAIN_URL}/"): String? {
        val headers = buildHeaders(referer)
        for (intento in 0 until INTENTOS) {
            if (intento > 0) delay(300L * intento)
            val resultado = conPermiso {
                app.get(url, headers = headers, interceptor = cfKiller, timeout = TIMEOUT_MS)
            }
            val respuesta = resultado.getOrNull()
            if (respuesta == null) {
                Repelis24CZLog.w("GET $url intento ${intento + 1}/$INTENTOS: ${describe(resultado)}")
                continue
            }
            val reto = Repelis24CZMarkup.isChallengePage(respuesta.code, respuesta.text)
            if (respuesta.isSuccessful && !reto) {
                Repelis24CZLog.d("GET $url -> ${respuesta.code}, ${respuesta.text.length} B (intento ${intento + 1})")
                return respuesta.text
            }
            Repelis24CZLog.w(
                "GET $url intento ${intento + 1}/$INTENTOS -> ${respuesta.code}, " +
                    "${respuesta.text.length} B, reto=$reto",
            )
        }
        Repelis24CZLog.w("GET $url: sin HTML tras $INTENTOS intentos")
        return null
    }

    /** POST AJAX del sitio (listas de reproductores), con los mismos reintentos. */
    suspend fun postAjax(
        ajaxUrl: String,
        referer: String,
        params: Map<String, String>,
    ): String? {
        val headers = LinkedHashMap<String, String>()
        headers["user-agent"] = userAgent
        headers["Referer"] = referer
        headers["Origin"] = Repelis24CZMarkup.DEFAULT_MAIN_URL
        headers["Accept"] = "application/json, text/html, */*; q=0.01"
        headers["X-Requested-With"] = "XMLHttpRequest"
        headers["Sec-Fetch-Site"] = "same-origin"
        headers["Sec-Fetch-Mode"] = "cors"
        headers["Sec-Fetch-Dest"] = "empty"
        if (cookieHeader.isNotBlank()) headers["Cookie"] = cookieHeader

        for (intento in 0 until INTENTOS) {
            if (intento > 0) delay(300L * intento)
            val resultado = conPermiso {
                app.post(ajaxUrl, headers = headers, data = params, interceptor = cfKiller, timeout = TIMEOUT_MS)
            }
            val respuesta = resultado.getOrNull()
            if (respuesta == null) {
                Repelis24CZLog.w("POST $ajaxUrl intento ${intento + 1}/$INTENTOS: ${describe(resultado)}")
                continue
            }
            val reto = Repelis24CZMarkup.isChallengePage(respuesta.code, respuesta.text)
            if (respuesta.isSuccessful && !reto) {
                Repelis24CZLog.d("POST $ajaxUrl -> ${respuesta.code}, ${respuesta.text.length} B (intento ${intento + 1})")
                return respuesta.text
            }
            Repelis24CZLog.w(
                "POST $ajaxUrl intento ${intento + 1}/$INTENTOS -> ${respuesta.code}, reto=$reto",
            )
        }
        Repelis24CZLog.w("POST $ajaxUrl: sin respuesta útil tras $INTENTOS intentos")
        return null
    }

    private suspend fun <T> conPermiso(peticion: suspend () -> T): Result<T> =
        semaforo.withPermit { runCatching { peticion() } }

    private fun describe(resultado: Result<*>): String =
        resultado.exceptionOrNull()?.let { "${it::class.java.simpleName}: ${it.message}" } ?: "sin respuesta"
}
