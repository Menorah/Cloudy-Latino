package com.sololatino.plugin

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * Cabeceras y sesión que exige sololatino.net.
 *
 * El sitio está detrás de un WAF que distingue una navegación de un cliente
 * automatizado por las cabeceras `Sec-Fetch-*`, `sec-ch-ua` y `Accept-Language`.
 * Sin ellas responde con una página de 8 KB («Navegador no compatible
 * detectado») en lugar del listado: eso era lo que dejaba secciones del home a
 * 0 tarjetas y fichas sin botones.
 *
 * Además, `POST /api/player-url` es una ruta de Sanctum: valida el CSRF contra
 * **la sesión**, así que el POST tiene que llevar las cookies de la página
 * (`laravel_session`, `XSRF-TOKEN`, `cf_clearance`…).
 */
object SoloLatinoHttp {

    /** Chrome de escritorio: la forma que muestra el sitio en su propio JS. */
    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Safari/537.36"

    const val UA_ANDROID =
        "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Mobile Safari/537.36"

    private const val ACCEPT_LANGUAGE = "es-419,es;q=0.9,en;q=0.8"

    /** Cabeceras de navegación normal (fichas, listados, búsqueda). */
    fun pageHeaders(userAgent: String = UA, crossSite: Boolean = false): Map<String, String> = mapOf(
        "User-Agent" to userAgent,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to ACCEPT_LANGUAGE,
        "Upgrade-Insecure-Requests" to "1",
        "sec-ch-ua" to "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\", \"Google Chrome\";v=\"131\"",
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        "Sec-Fetch-Site" to if (crossSite) "cross-site" else "none",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-User" to "?1",
        "Sec-Fetch-Dest" to "document",
    )

    /**
     * Cabeceras del `fetch` del sitio (`app.js`): `same-origin` + `cors` + `empty`
     * son lo que distingue su XHR de una petición automatizada.
     */
    val apiHeaders: Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to ACCEPT_LANGUAGE,
        "Content-Type" to "application/json",
        "X-Requested-With" to "XMLHttpRequest",
        "Priority" to "u=1, i",
        "sec-ch-ua" to "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\", \"Google Chrome\";v=\"131\"",
        "sec-ch-ua-mobile" to "?0",
        "sec-ch-ua-platform" to "\"Windows\"",
        "Sec-Fetch-Site" to "same-origin",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Dest" to "empty",
    )

    /**
     * Indica si la respuesta es el intersticio anti-bot en lugar del contenido
     * real (página de ~8 KB con «Navegador no compatible»).
     */
    fun esIntersticio(html: String): Boolean {
        if (html.length > 40_000) return false
        val minusculas = html.lowercase()
        return minusculas.contains("navegador no compatible") ||
            minusculas.contains("browser not supported") ||
            minusculas.contains("unsupported browser") ||
            (html.length < 12_000 && !minusculas.contains("card__title"))
    }

    /** Offset (ms) del reloj del servidor respecto al local, a partir de la cabecera `Date`. */
    fun serverOffsetMs(dateHeader: String?, nowMs: Long = System.currentTimeMillis()): Long? {
        if (dateHeader.isNullOrBlank()) return null
        return runCatching {
            val formato = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            formato.timeZone = TimeZone.getTimeZone("GMT")
            formato.parse(dateHeader.trim())?.time?.let { serverDate -> serverDate - nowMs }
        }.getOrNull()
    }
}

/**
 * Sesión mínima del sitio: cookies, CSRF y desfase de reloj.
 *
 * El escudo `X-SL-Render` lleva el minuto del **servidor**; si el móvil va unos
 * segundos adelantado o el minuto cambia entre la ficha y el POST, la API
 * contesta 404 con `{"message":""}`. Por eso se aprende el desfase de la
 * cabecera `Date` y se reintenta con el minuto anterior y el siguiente.
 */
object SoloLatinoSesion {

    @Volatile
    var serverOffsetMs: Long = 0L

    private val jar = ConcurrentHashMap<String, String>()

    fun absorb(cookies: Map<String, String>?) {
        cookies?.forEach { (nombre, valor) ->
            if (nombre.isNotBlank() && valor.isNotBlank()) jar[nombre] = valor
        }
    }

    fun cookies(): Map<String, String> = jar.toMap()

    fun olvidaCsrf() {
        jar.remove("XSRF-TOKEN")
    }

    fun notaFecha(dateHeader: String?) {
        SoloLatinoHttp.serverOffsetMs(dateHeader)?.let { serverOffsetMs = it }
    }

    fun minutoActual(): Long = (System.currentTimeMillis() + serverOffsetMs) / 60_000L

    fun reinicia() {
        jar.clear()
        serverOffsetMs = 0L
    }
}
