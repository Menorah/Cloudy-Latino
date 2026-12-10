package com.menorah.pelisjuanita

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Verificación de la puerta **sin abrir nada**: un WebView offscreen carga `inicio.php`, el
 * interceptor resuelve el captcha numérico y lo rellena, y al capturar `PHPSESSID` se guarda la
 * sesión y se le devuelve el control al provider, que reintenta la petición que falló.
 *
 * Reglas de diseño (a propósito, para no provocar marcados ni fugas):
 * - Sólo se crea un WebView **cuando hay un disparador real** (respuesta con la puerta) y vive
 *   únicamente lo que dura el intento: se destruye siempre al terminar.
 * - **Single-flight**: como mucho una verificación a la vez; quien llega mientras hay otra en
 *   curso recibe el mismo resultado en vez de abrir un segundo WebView.
 * - **Cooldown**: entre intentos se espera [COOLDOWN_MS] (8 s) para que recargar o reabrir un
 *   título reintente enseguida; cada fallo seguido duplica la espera hasta [COOLDOWN_MAX_MS].
 * - **Timeout**: pasado [GATE_TIMEOUT_MS] se abandona y el llamador decide (mensaje o diálogo).
 *
 * No usa `Dispatchers.Main`: el WebView se crea y se maneja con un [Handler] del hilo principal y
 * la corrutina espera con `suspendCancellableCoroutine`, para no depender del dispatcher de Android
 * dentro del cargador de plugins de CloudStream.
 */
internal object PelisJuanitaSilentGate {

    private const val VERIFY_URL = "${PelisJuanitaMarkup.MAIN_URL}/inicio.php?redirect=%2Fmovies%2F"
    private const val GATE_TIMEOUT_MS = 25_000L
    private const val POLL_MS = 500L
    /**
     * Espera mínima entre intentos. Corta a propósito: al recargar o reabrir un título el usuario
     * espera que se reintente ya. Si los intentos fallan seguidos se duplica la espera (8, 16, 32…)
     * hasta [COOLDOWN_MAX_MS], para no martillear la puerta cuando algo va mal de verdad.
     */
    private const val COOLDOWN_MS = 8_000L
    private const val COOLDOWN_MAX_MS = 60_000L
    private const val MAX_CAPTCHA_SUBMITS = 3

    private val mutex = Mutex()

    @Volatile
    private var lastAttemptAtMs = 0L

    @Volatile
    private var lastOutcome = false

    /** Fallos consecutivos: espacian los reintentos sin castigar el caso normal. */
    @Volatile
    private var consecutiveFailures = 0

    /** Intentos de verificación silenciosa desde que arrancó el proceso (para diagnóstico). */
    @Volatile
    var attempts = 0
        private set

    /**
     * Intenta verificar la puerta sin intervención. Devuelve `true` sólo si se guardó una sesión
     * con `PHPSESSID`. Nunca lanza: en el peor caso devuelve `false`.
     */
    suspend fun verify(context: Context, sessionStore: PelisJuanitaSessionStore): Boolean {
        val now = System.currentTimeMillis()
        val wait = cooldownMs()
        if (now - lastAttemptAtMs < wait) {
            val missing = ((wait - (now - lastAttemptAtMs)) / 1000L) + 1L
            PelisJuanitaVidsrcDiag.log("puerta: en espera (faltan ${missing}s)")
            return lastOutcome
        }
        return withTimeoutOrNull(GATE_TIMEOUT_MS + 8_000L) {
            mutex.withLock {
                // Otro hilo pudo verificar mientras esperábamos el candado.
                val inner = System.currentTimeMillis()
                if (inner - lastAttemptAtMs < cooldownMs()) return@withLock lastOutcome
                lastAttemptAtMs = inner
                attempts++
                val ok = try {
                    runGate(context, sessionStore)
                } catch (t: Throwable) {
                    PelisJuanitaVidsrcDiag.log(
                        "puerta: error ${t::class.java.simpleName}: ${t.message?.take(120)}",
                    )
                    false
                }
                lastOutcome = ok
                consecutiveFailures = if (ok) 0 else (consecutiveFailures + 1).coerceAtMost(4)
                PelisJuanitaVidsrcDiag.log(
                    "puerta: verificación silenciosa ${if (ok) "OK" else "sin éxito"} (intento #$attempts)",
                )
                ok
            }
        } ?: false
    }

    /** Espera actual entre intentos: 8 s y se duplica con cada fallo seguido, tope 60 s. */
    private fun cooldownMs(): Long =
        (COOLDOWN_MS shl consecutiveFailures.coerceIn(0, 4)).coerceAtMost(COOLDOWN_MAX_MS)

    /** `true` si el cooldown permite un nuevo intento ahora mismo. */
    fun canAttempt(): Boolean = System.currentTimeMillis() - lastAttemptAtMs >= cooldownMs()

    /** Descarta el cooldown (por ejemplo al limpiar la sesión desde Ajustes). */
    fun reset() {
        lastAttemptAtMs = 0L
        lastOutcome = false
        consecutiveFailures = 0
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun runGate(
        context: Context,
        sessionStore: PelisJuanitaSessionStore,
    ): Boolean {
        val handler = Handler(Looper.getMainLooper())
        // Un WebView con el contexto de aplicación funciona en la mayoría de equipos, pero algunos
        // fabricantes exigen un contexto con tema: se usa la Activity viva si la hay.
        val viewContext: Context = PelisJuanitaAppContextHolder.getCurrentActivity()
            ?.takeIf { !it.isFinishing && !it.isDestroyed }
            ?: context.applicationContext

        return suspendCancellableCoroutine { continuation ->
            val finished = AtomicBoolean(false)
            var webView: WebView? = null
            var submits = 0

            fun finish(ok: Boolean) {
                if (!finished.compareAndSet(false, true)) return
                handler.removeCallbacksAndMessages(null)
                runCatching { CookieManager.getInstance().flush() }
                runCatching {
                    webView?.apply {
                        stopLoading()
                        loadUrl("about:blank")
                        destroy()
                    }
                }
                webView = null
                if (continuation.isActive) continuation.resume(ok)
            }

            handler.post {
                try {
                    val view = WebView(viewContext)
                    webView = view

                    fun persistIfVerified(url: String?) {
                        if (finished.get()) return
                        val current = url ?: runCatching { view.url }.getOrNull().orEmpty()
                        if (current.isBlank() || !PelisJuanitaMarkup.isSiteUrl(current)) return
                        if (current.contains("/inicio.php", ignoreCase = true)) return
                        val cookie = runCatching {
                            PelisJuanitaVerificationDialog.collectSiteCookies(current)
                        }.getOrNull().orEmpty()
                        if (cookie.isBlank()) return
                        val hasSession = PelisJuanitaSessionHelper.parseCookieHeader(cookie)
                            .keys.any { it.equals("PHPSESSID", ignoreCase = true) }
                        if (!hasSession) return
                        val ua = runCatching { view.settings.userAgentString }.getOrNull().orEmpty()
                        sessionStore.save(
                            PelisJuanitaSessionData(
                                cookieHeader = cookie,
                                userAgent = ua,
                                verifiedAtMs = System.currentTimeMillis(),
                            ),
                        )
                        PelisJuanitaVidsrcDiag.log("puerta: sesión capturada en $current")
                        finish(true)
                    }

                    fun submitWhenReady(v: WebView, code: String) {
                        val js = PelisJuanitaCaptchaGate.buildFillJs(code)
                        fun attempt(tries: Int) {
                            if (finished.get() || tries > 8) return
                            // Ojo: `View.post` de un WebView que nunca se engancha a una ventana
                            // (el nuestro es offscreen) no se ejecuta jamás; hay que usar el Handler
                            // del hilo principal. Era la razón de que el captcha se leyera pero
                            // nunca se rellenara.
                            handler.post {
                                v.evaluateJavascript(js) { raw ->
                                    val state = raw?.trim()?.trim('"').orEmpty()
                                    PelisJuanitaVidsrcDiag.log(
                                        "puerta: relleno $state (intento ${tries + 1})",
                                    )
                                    if (state != "sent" && state != "skip") {
                                        if (tries >= 8) {
                                            PelisJuanitaVidsrcDiag.log(
                                                "puerta: el formulario del captcha no aparece ($state)",
                                            )
                                        }
                                        handler.postDelayed({ attempt(tries + 1) }, 400L)
                                    }
                                }
                            }
                        }
                        attempt(0)
                    }

                    runCatching {
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(view, true)
                        PelisJuanitaSessionHelper.syncMissingCookiesToWebView(
                            sessionStore.read().cookieHeader,
                        )
                    }

                    view.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        javaScriptCanOpenWindowsAutomatically = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        allowFileAccess = false
                        allowContentAccess = false
                    }

                    view.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            v: WebView,
                            request: WebResourceRequest,
                        ): WebResourceResponse? {
                            if (finished.get()) return null
                            val url = request.url?.toString().orEmpty()
                            if (!PelisJuanitaCaptchaGate.isCaptchaImageUrl(url)) return null
                            if (submits >= MAX_CAPTCHA_SUBMITS) return null
                            val cookie = runCatching {
                                PelisJuanitaVerificationDialog.collectSiteCookies(url)
                            }.getOrNull().orEmpty()
                            val ua = runCatching { v.settings.userAgentString }
                                .getOrNull().orEmpty()
                            return PelisJuanitaCaptchaGate.fetchAndSolve(
                                url,
                                cookie,
                                ua,
                                VERIFY_URL,
                            ) { code ->
                                submits++
                                submitWhenReady(v, code)
                            }
                        }

                        override fun onPageFinished(v: WebView, url: String?) {
                            PelisJuanitaVidsrcDiag.log("puerta: página lista en ${url?.take(90)}")
                            persistIfVerified(url)
                        }

                        override fun onPageStarted(v: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                            PelisJuanitaVidsrcDiag.log("puerta: cargando ${url?.take(90)}")
                        }

                        override fun onReceivedHttpError(
                            v: WebView,
                            request: WebResourceRequest,
                            errorResponse: WebResourceResponse,
                        ) {
                            if (!request.isForMainFrame) return
                            val status = errorResponse.statusCode
                            PelisJuanitaVidsrcDiag.log("puerta: HTTP $status en ${request.url}")
                            // 403/429/503: el origen rechaza la IP; esperar aquí sólo retrasa el aviso.
                            if (status == 403 || status == 429 || status == 503) {
                                PelisJuanitaVidsrcDiag.log("puerta: el origen rechaza la petición, se abandona")
                                handler.post { finish(false) }
                            }
                        }

                        override fun onReceivedError(
                            v: WebView,
                            request: WebResourceRequest,
                            error: android.webkit.WebResourceError,
                        ) {
                            if (request.isForMainFrame) {
                                PelisJuanitaVidsrcDiag.log(
                                    "puerta: error de red ${error.errorCode} en ${request.url}",
                                )
                            }
                        }
                    }

                    lateinit var poll: Runnable
                    poll = Runnable {
                        if (finished.get()) return@Runnable
                        persistIfVerified(null)
                        if (!finished.get()) handler.postDelayed(poll, POLL_MS)
                    }

                    handler.postDelayed(poll, 800L)
                    handler.postDelayed({
                        val cookies = runCatching {
                            PelisJuanitaVerificationDialog.collectSiteCookies(VERIFY_URL)
                        }.getOrNull().orEmpty()
                        PelisJuanitaVidsrcDiag.log(
                            "puerta: timeout sin sesión (cookies=${cookies.take(90)}, " +
                                "url=${runCatching { view.url }.getOrNull()?.take(80)})",
                        )
                        finish(false)
                    }, GATE_TIMEOUT_MS)

                    PelisJuanitaVidsrcDiag.log(
                        "puerta: abriendo $VERIFY_URL " +
                            "(contexto ${viewContext::class.java.simpleName})",
                    )
                    view.loadUrl(VERIFY_URL)
                } catch (t: Throwable) {
                    PelisJuanitaVidsrcDiag.log(
                        "puerta: no se pudo abrir el WebView (${t::class.java.simpleName}: " +
                            "${t.message?.take(120)})",
                    )
                    finish(false)
                }
            }

            continuation.invokeOnCancellation { finish(false) }
        }
    }
}
