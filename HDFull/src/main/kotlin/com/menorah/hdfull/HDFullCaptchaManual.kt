package com.menorah.hdfull

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONTokener

/**
 * Captcha de PowVideo/Streamplay resuelto a mano, igual que en el navegador.
 *
 * Los dos reproductores envuelven el formulario en un reCAPTCHA v2 de casilla
 * (`grecaptcha.render(..., {sitekey, callback})` → `$('form').submit()`). Un
 * token que no venga de un reto resuelto por una persona no vale: el sitio
 * contesta «Retry later..» aunque el token se acabe de generar. Por eso se abre
 * la propia página del reproductor en un WebView dentro de la app, el usuario
 * marca la casilla y el plugin lee las fuentes del reproductor ya cargado.
 *
 * La actividad se obtiene por reflexión porque `CommonActivity` vive en el
 * módulo de la aplicación y no en la biblioteca contra la que se compila.
 */
internal object HDFullCaptchaManual {

    private const val ESPERA_MS = 150_000L
    private const val SONDEO_MS = 2_000L

    /** Evita dos diálogos a la vez si se encadenan espejos. */
    private val enCurso = AtomicBoolean(false)

    /** El usuario cerró el diálogo: no tiene sentido abrir otro con el siguiente espejo. */
    @Volatile
    var cancelado: Boolean = false
        private set

    /** Quita los anuncios que tapan el captcha (puOverlay, capas de `gtent`). */
    private const val SCRIPT_LIMPIAR = """
        (function(){
            try {
                var f = document.querySelectorAll('iframe');
                for (var i = 0; i < f.length; i++) {
                    var s = f[i].src || '';
                    if (s.indexOf('google.com') < 0 && s.indexOf('recaptcha') < 0) {
                        f[i].style.display = 'none';
                    }
                }
                var capas = document.querySelectorAll('div');
                for (var j = 0; j < capas.length; j++) {
                    var z = capas[j].style && capas[j].style.zIndex;
                    if (z && parseInt(z, 10) > 999000) capas[j].style.display = 'none';
                }
            } catch (e) {}
        })()
    """

    /** El captcha no se pinta solo: lo dispara la publicidad o un toque. Se llama a mano. */
    private const val SCRIPT_CAPTCHA = """
        (function(){
            try {
                if (typeof letgo === 'function') { letgo(); return 'letgo'; }
                if (typeof delayGo === 'function') { delayGo(300); return 'delayGo'; }
            } catch (e) {}
            return '';
        })()
    """

    private const val SCRIPT_HTML = """
        (function(){ try { return document.documentElement.outerHTML } catch (e) { return '' } })()
    """

    fun actividad(): Activity? = runCatching {
        val clase = Class.forName("com.lagradost.cloudstream3.CommonActivity")
        val instancia = clase.getField("INSTANCE").get(null)
        clase.getMethod("getActivity").invoke(instancia) as? Activity
    }.getOrNull()

    fun disponible(): Boolean = actividad() != null

    /**
     * Abre la página del reproductor y espera a que aparezcan las fuentes.
     * Devuelve vacío si el usuario cancela, si tarda demasiado o si no hay actividad.
     */
    suspend fun resolver(embedUrl: String, referer: String?): List<HDFullParsedSource> {
        val actividad = actividad()
        if (actividad == null) {
            HDFullLog.w("captcha manual: no se encontró la actividad para abrir el diálogo")
            return emptyList()
        }
        cancelado = false
        if (!enCurso.compareAndSet(false, true)) {
            HDFullLog.d("captcha manual: ya hay un diálogo abierto")
            return emptyList()
        }
        return try {
            withContext(Dispatchers.Main) { mostrar(actividad, embedUrl, referer) }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            HDFullLog.w("captcha manual: ${t::class.java.simpleName}: ${t.message}")
            emptyList()
        } finally {
            enCurso.set(false)
        }
    }

    private suspend fun mostrar(
        actividad: Activity,
        embedUrl: String,
        referer: String?,
    ): List<HDFullParsedSource> {
        val fin = CompletableDeferred<List<HDFullParsedSource>>()
        val handler = Handler(Looper.getMainLooper())
        val web = crearWebView(actividad, fin)

        val medidas = actividad.resources.displayMetrics
        val alto = (medidas.heightPixels * 0.68f).toInt()
        val contenedor = FrameLayout(actividad).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            addView(
                web,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    alto,
                ),
            )
        }

        val dialogo = AlertDialog.Builder(actividad)
            .setTitle("Verificación del reproductor")
            .setMessage("Marca «No soy un robot»; el episodio se abre solo cuando termine.")
            .setView(contenedor)
            .setNegativeButton("Cancelar") { _, _ ->
                cancelado = true
                fin.complete(emptyList())
            }
            .setOnCancelListener {
                cancelado = true
                fin.complete(emptyList())
            }
            .create()
        dialogo.setCancelable(false)
        dialogo.setCanceledOnTouchOutside(false)
        dialogo.setOnDismissListener {
            if (!fin.isCompleted) {
                HDFullLog.w("captcha manual: el diálogo se cerró desde fuera")
                cancelado = true
                fin.complete(emptyList())
            }
        }

        HDFullLog.i("captcha manual: se abre el reproductor para resolverlo a mano ($embedUrl)")
        runCatching {
            dialogo.show()
            dialogo.window?.setLayout(
                (medidas.widthPixels * 0.95f).toInt(),
                (medidas.heightPixels * 0.85f).toInt(),
            )
        }.onFailure {
            HDFullLog.w("captcha manual: no se pudo mostrar el diálogo (${it.message})")
            fin.complete(emptyList())
        }

        val sondeo = object : Runnable {
            override fun run() {
                if (fin.isCompleted) return
                runCatching { web.evaluateJavascript(SCRIPT_LIMPIAR, null) }
                runCatching { web.evaluateJavascript(SCRIPT_CAPTCHA, null) }
                runCatching {
                    web.evaluateJavascript(SCRIPT_HTML) { crudo ->
                        if (fin.isCompleted || crudo.isNullOrBlank() || crudo == "null") return@evaluateJavascript
                        val html = descomillar(crudo)
                        if (html.isEmpty()) return@evaluateJavascript
                        val fuentes = HDFullHostParsers.extractMediaSourcesFromScript(html)
                        if (fuentes.isNotEmpty()) {
                            HDFullLog.i("captcha manual: ${fuentes.size} fuente(s) en el reproductor")
                            fin.complete(fuentes)
                        }
                    }
                }
                handler.postDelayed(this, SONDEO_MS)
            }
        }

        runCatching {
            web.loadUrl(embedUrl, mapOf("Referer" to (referer ?: embedUrl)))
        }.onFailure {
            HDFullLog.w("captcha manual: el WebView no cargó ($embedUrl) → ${it.message}")
            fin.complete(emptyList())
        }
        handler.postDelayed(sondeo, SONDEO_MS)

        val resultado = withTimeoutOrNull(ESPERA_MS) { fin.await() } ?: run {
            HDFullLog.w("captcha manual: se agotó la espera sin resolver")
            emptyList()
        }

        handler.removeCallbacks(sondeo)
        runCatching { dialogo.dismiss() }
        runCatching {
            web.stopLoading()
            web.loadUrl("about:blank")
            web.destroy()
        }
        return resultado
    }

    private fun crearWebView(
        actividad: Activity,
        fin: CompletableDeferred<List<HDFullParsedSource>>,
    ): WebView {
        val web = WebView(actividad)
        web.setBackgroundColor(Color.BLACK)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            userAgentString = HDFullAuthHelper.DEFAULT_USER_AGENT
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
        }
        runCatching {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                val destino = request.url?.toString().orEmpty()
                val propio = listOf("powwideo", "powvideo", "streamplay", "straemplay").any { it in destino }
                return !(propio || destino.isBlank())
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val destino = request.url?.toString().orEmpty()
                if (destino.contains(".m3u8") || destino.contains(".mp4")) {
                    fin.complete(
                        listOf(
                            HDFullParsedSource(
                                url = destino,
                                isM3u8 = destino.contains(".m3u8"),
                                label = "reproductor",
                            ),
                        ),
                    )
                }
                return null
            }

            override fun onPageFinished(view: WebView, url: String) {
                HDFullLog.d("captcha manual: página cargada ($url)")
                runCatching { view.evaluateJavascript(SCRIPT_LIMPIAR, null) }
                // El captcha aparece cuando la página lo decide; se adelanta.
                for (espera in longArrayOf(300L, 1_500L, 4_000L)) {
                    Handler(Looper.getMainLooper()).postDelayed({
                        runCatching {
                            view.evaluateJavascript(SCRIPT_CAPTCHA) {
                                if (!it.isNullOrBlank() && it != "\"\"") {
                                    HDFullLog.d("captcha manual: captcha pedido con $it")
                                }
                            }
                        }
                    }, espera)
                }
            }
        }
        return web
    }

    /** `evaluateJavascript` devuelve el resultado como cadena JSON con comillas. */
    private fun descomillar(valor: String): String = runCatching {
        JSONTokener(valor).nextValue() as? String ?: ""
    }.getOrDefault("")
}
