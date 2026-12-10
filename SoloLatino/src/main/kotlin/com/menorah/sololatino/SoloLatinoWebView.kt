package com.menorah.sololatino

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Contexto de la app, que el provider deja aquí para poder abrir WebViews desde los extractores. */
internal object SoloLatinoRuntime {
    @Volatile
    var context: Context? = null
}

/**
 * Lo que se ve al abrir un reproductor en un WebView de verdad.
 *
 * Los reproductores de sololatino identifican a los clientes que no son un navegador y responden
 * con un señuelo o un corte de conexión. OkHttp no puede imitar la huella TLS/HTTP2 de Chrome, así
 * que la vía fiable es cargar la página en un WebView (mismo motor que el navegador del móvil) y
 * leer el DOM ya ejecutado.
 */
internal data class SoloWebProbe(
    val url: String,
    val title: String,
    val length: Int,
    val token: String?,
    val iframes: List<String>,
    val streams: List<String>,
    val excerpt: String,
) {
    val empty: Boolean get() = length == 0
}

internal object SoloLatinoWebView {
    /** Máximo de lecturas del DOM antes de darse por vencido. */
    private const val MAX_TRIES = 4
    private const val RETRY_MS = 1_200L

    /**
     * Devuelve título, `window._t`, iframes, `.m3u8` del DOM y un extracto. Copia la receta de
     * `BrowserSiteTransport` (PeliCineHD): un WebView desacoplado sin `measure`/`layout` tiene
     * viewport 0x0 y su `evaluateJavascript` puede no devolver nunca.
     */
    private const val JS = """
        (function(){
          try{
            var h = document.documentElement.outerHTML || '';
            var t = (typeof window._t !== 'undefined' && window._t) ? String(window._t) : '';
            var ifr = [];
            var fs = document.querySelectorAll('iframe');
            for (var i = 0; i < fs.length; i++) { if (fs[i].src) ifr.push(fs[i].src); }
            var m = h.match(/https?:\/\/[^"'\s\\]+\.m3u8[^"'\s\\]*/g) || [];
            var v = document.querySelectorAll('video[src]');
            for (var j = 0; j < v.length; j++) { m.push(v[j].src); }
            return JSON.stringify({
              url: location.href,
              title: document.title || '',
              len: h.length,
              t: t,
              ifr: ifr.slice(0, 5),
              m3u8: m.slice(0, 5),
              html: h.slice(0, 12000)
            });
          } catch (e) { return JSON.stringify({url:'', title:'', len:0, t:'', ifr:[], m3u8:[], html:'error: ' + e}); }
        })()
    """

    suspend fun probe(
        url: String,
        referer: String? = null,
        timeoutMs: Long = 18_000L,
    ): SoloWebProbe? {
        val context = SoloLatinoRuntime.context ?: run {
            SoloLatinoLog.log("webview: sin contexto, no se puede renderizar")
            return null
        }
        return withContext(Dispatchers.Main) { render(context, url, referer, timeoutMs) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun render(
        context: Context,
        url: String,
        referer: String?,
        timeoutMs: Long,
    ): SoloWebProbe? {
        val done = CompletableDeferred<String?>()
        val handler = Handler(Looper.getMainLooper())
        var view: WebView? = null
        try {
            val web = WebView(context)
            view = web
            runCatching {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(web, true)
            }
            web.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                // UA móvil: es un teléfono de verdad y algunos reproductores sólo sirven el
                // player a clientes móviles coherentes con la IP.
                userAgentString = SoloLatinoMarkup.UA_MOBILE
            }

            var tries = 0
            fun leer(v: WebView) {
                if (done.isCompleted) return
                tries++
                v.evaluateJavascript(JS) { raw ->
                    val probe = parse(raw)
                    SoloLatinoLog.log(
                        "webview[$tries]: ${probe.url.take(80)} title=\"${probe.title.take(50)}\" " +
                            "len=${probe.length} token=${probe.token?.take(8)} " +
                            "iframes=${probe.iframes.size} streams=${probe.streams.size}",
                    )
                    when {
                        !probe.empty -> done.complete(raw)
                        tries < MAX_TRIES -> handler.postDelayed({ leer(v) }, RETRY_MS)
                        else -> done.complete(raw)
                    }
                }
            }

            web.webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView?, finishedUrl: String?) {
                    SoloLatinoLog.log("webview: onPageFinished ${finishedUrl?.take(90) ?: "-"}")
                    if (v == null || done.isCompleted) return
                    // Se deja correr el JS del reproductor antes de mirar (y se reintenta con `leer`).
                    handler.postDelayed({ leer(v) }, 2_500L)
                }

                override fun shouldOverrideUrlLoading(
                    v: WebView?,
                    request: WebResourceRequest?,
                ): Boolean = false
            }

            // Viewport real: sin esto el DOM de un WebView desacoplado queda a 0x0.
            web.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            )
            web.layout(0, 0, 1080, 1920)

            web.loadUrl(url, referer?.let { mapOf("Referer" to it) } ?: emptyMap())

            val raw = withTimeoutOrNull(timeoutMs) { done.await() }
            if (raw == null) {
                SoloLatinoLog.log("webview: sin respuesta del DOM en ${timeoutMs}ms")
                return null
            }
            return parse(raw)
        } catch (t: Throwable) {
            SoloLatinoLog.log("webview: error ${t.javaClass.simpleName}: ${t.message?.take(90)}")
            return null
        } finally {
            handler.post {
                runCatching {
                    view?.stopLoading()
                    view?.destroy()
                }
            }
        }
    }

    private fun parse(raw: String?): SoloWebProbe {
        val json = decodeJsString(raw) ?: ""
        val obj = runCatching { JSONObject(json) }.getOrNull()
            ?: return SoloWebProbe("", "", 0, null, emptyList(), emptyList(), json.take(400))
        fun list(key: String): List<String> {
            val arr = obj.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }
        return SoloWebProbe(
            url = obj.optString("url"),
            title = obj.optString("title"),
            length = obj.optInt("len"),
            token = obj.optString("t").takeIf { it.isNotBlank() },
            iframes = list("ifr"),
            streams = list("m3u8"),
            excerpt = obj.optString("html").replace(Regex("\\s+"), " ").take(400),
        )
    }

    /** `evaluateJavascript` devuelve un literal JSON-encoded; se decodifica con org.json. */
    private fun decodeJsString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching { org.json.JSONTokener(raw).nextValue() as? String }.getOrNull()
    }
}
