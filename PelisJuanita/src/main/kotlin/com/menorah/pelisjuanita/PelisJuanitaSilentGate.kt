package com.menorah.pelisjuanita

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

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
 * - **Cooldown**: tras un intento no se repite en [COOLDOWN_MS], ni con éxito ni con fallo.
 * - **Timeout**: pasado [GATE_TIMEOUT_MS] se abandona y el llamador decide (mensaje o diálogo).
 */
internal object PelisJuanitaSilentGate {

    private const val VERIFY_URL = "${PelisJuanitaMarkup.MAIN_URL}/inicio.php?redirect=%2Fmovies%2F"
    private const val GATE_TIMEOUT_MS = 25_000L
    private const val POLL_MS = 500L
    private const val COOLDOWN_MS = 45_000L
    private const val MAX_CAPTCHA_SUBMITS = 3

    private val mutex = Mutex()

    @Volatile
    private var lastAttemptAtMs = 0L

    @Volatile
    private var lastOutcome = false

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
        if (now - lastAttemptAtMs < COOLDOWN_MS) return lastOutcome
        return withTimeoutOrNull(GATE_TIMEOUT_MS + 8_000L) {
            mutex.withLock {
                // Otro hilo pudo verificar mientras esperábamos el candado.
                val inner = System.currentTimeMillis()
                if (inner - lastAttemptAtMs < COOLDOWN_MS) return@withLock lastOutcome
                lastAttemptAtMs = inner
                attempts++
                val ok = runCatching { runGate(context, sessionStore) }.getOrDefault(false)
                lastOutcome = ok
                PelisJuanitaVidsrcDiag.log(
                    "puerta: verificación silenciosa ${if (ok) "OK" else "sin éxito"} (intento #$attempts)",
                )
                ok
            }
        } ?: false
    }

    /** Descarta el cooldown (por ejemplo al limpiar la sesión desde Ajustes). */
    fun reset() {
        lastAttemptAtMs = 0L
        lastOutcome = false
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun runGate(
        context: Context,
        sessionStore: PelisJuanitaSessionStore,
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        val finished = AtomicBoolean(false)
        val deferred = CompletableDeferred<Boolean>()
        val handler = Handler(Looper.getMainLooper())
        val webView = WebView(context.applicationContext)
        var submits = 0

        fun finish(ok: Boolean) {
            if (!finished.compareAndSet(false, true)) return
            handler.removeCallbacksAndMessages(null)
            runCatching { CookieManager.getInstance().flush() }
            runCatching {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.destroy()
            }
            deferred.complete(ok)
        }

        fun persistIfVerified(url: String?) {
            if (finished.get()) return
            val current = url ?: runCatching { webView.url }.getOrNull().orEmpty()
            if (current.isBlank() || !PelisJuanitaMarkup.isSiteUrl(current)) return
            if (current.contains("/inicio.php", ignoreCase = true)) return
            val cookie = runCatching { PelisJuanitaVerificationDialog.collectSiteCookies(current) }
                .getOrNull().orEmpty()
            if (cookie.isBlank()) return
            val hasSession = PelisJuanitaSessionHelper.parseCookieHeader(cookie)
                .keys.any { it.equals("PHPSESSID", ignoreCase = true) }
            if (!hasSession) return
            val ua = runCatching { webView.settings.userAgentString }.getOrNull().orEmpty()
            sessionStore.save(
                PelisJuanitaSessionData(
                    cookieHeader = cookie,
                    userAgent = ua,
                    verifiedAtMs = System.currentTimeMillis(),
                ),
            )
            finish(true)
        }

        runCatching {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(webView, true)
            PelisJuanitaSessionHelper.syncMissingCookiesToWebView(sessionStore.read().cookieHeader)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = false
            allowContentAccess = false
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                if (finished.get()) return null
                val url = request.url?.toString().orEmpty()
                if (!PelisJuanitaCaptchaGate.isCaptchaImageUrl(url)) return null
                if (submits >= MAX_CAPTCHA_SUBMITS) return null
                val cookie = runCatching {
                    PelisJuanitaVerificationDialog.collectSiteCookies(url)
                }.getOrNull().orEmpty()
                val ua = runCatching { view.settings.userAgentString }.getOrNull().orEmpty()
                return PelisJuanitaCaptchaGate.fetchAndSolve(url, cookie, ua, VERIFY_URL) { code ->
                    submits++
                    view.post { view.evaluateJavascript(PelisJuanitaCaptchaGate.buildFillJs(code), null) }
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                persistIfVerified(url)
            }
        }

        lateinit var poll: Runnable
        poll = Runnable {
            if (finished.get()) return@Runnable
            persistIfVerified(null)
            if (!finished.get()) handler.postDelayed(poll, POLL_MS)
        }

        handler.postDelayed(poll, 800L)
        handler.postDelayed({ finish(false) }, GATE_TIMEOUT_MS)
        runCatching { webView.loadUrl(VERIFY_URL) }
            .onFailure { finish(false) }

        deferred.await()
    }
}
