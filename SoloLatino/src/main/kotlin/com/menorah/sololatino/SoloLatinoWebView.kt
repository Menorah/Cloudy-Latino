package com.menorah.sololatino

import android.annotation.SuppressLint
import android.content.Context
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
 * Los reproductores de sololatino (`player.pelisserieshoy.com`, `embed69.org`) identifican a los
 * clientes que no son un navegador y responden con un señuelo: el primero **redirige a google.com**
 * y el segundo cierra la conexión (444). OkHttp no puede imitar la huella TLS/HTTP2 de Chrome, así
 * que la única vía es cargar la página en un WebView real (mismo motor, mismo JS) y leer el DOM.
 */
internal data class SoloWebProbe(
    val title: String,
    val length: Int,
    val token: String?,
    val iframes: List<String>,
    val streams: List<String>,
    val excerpt: String,
)

internal object SoloLatinoWebView {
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
              title: document.title || '',
              len: h.length,
              t: t,
              ifr: ifr.slice(0, 5),
              m3u8: m.slice(0, 5),
              html: h.slice(0, 12000)
            });
          } catch (e) { return JSON.stringify({title:'', len:0, t:'', ifr:[], m3u8:[], html:'error: ' + e}); }
        })()
    """

    /**
     * Carga [url] en un WebView oculto, espera a que corra su JS y devuelve lo relevante del DOM.
     * Devuelve `null` si no se pudo (sin contexto, sin red, tiempo agotado).
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun probe(
        url: String,
        referer: String? = null,
        waitMs: Long = 3_500L,
        timeoutMs: Long = 22_000L,
    ): SoloWebProbe? {
        val context = SoloLatinoRuntime.context ?: run {
            SoloLatinoLog.log("webview: sin contexto, no se puede renderizar")
            return null
        }
        return withContext(Dispatchers.Main) { render(context, url, referer, waitMs, timeoutMs) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun render(
        context: Context,
        url: String,
        referer: String?,
        waitMs: Long,
        timeoutMs: Long,
    ): SoloWebProbe? {
        val done = CompletableDeferred<String?>()
        var view: WebView? = null
        try {
            val appContext = context.applicationContext ?: context
            val web = WebView(appContext)
            view = web
            web.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                userAgentString = SoloLatinoMarkup.UA
            }
            CookieManager.getInstance().setAcceptCookie(true)
            web.webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView?, finishedUrl: String?) {
                    SoloLatinoLog.log("webview: onPageFinished ${finishedUrl?.take(90) ?: "-"}")
                    v?.postDelayed({
                        v.evaluateJavascript(JS) { raw ->
                            if (!done.isCompleted) done.complete(raw)
                        }
                    }, waitMs)
                }

                override fun shouldOverrideUrlLoading(
                    v: WebView?,
                    request: WebResourceRequest?,
                ): Boolean = false
            }
            web.loadUrl(url, referer?.let { mapOf("Referer" to it) } ?: emptyMap())

            val raw = withTimeoutOrNull(timeoutMs) { done.await() }
            if (raw == null) {
                SoloLatinoLog.log("webview: sin respuesta del DOM en ${timeoutMs}ms")
                return null
            }
            val probe = parse(raw)
            SoloLatinoLog.log(
                "webview: ${url.take(80)} title=\"${probe.title.take(60)}\" len=${probe.length} " +
                    "token=${probe.token?.take(10)} iframes=${probe.iframes.size} streams=${probe.streams.size}",
            )
            return probe
        } catch (t: Throwable) {
            SoloLatinoLog.log("webview: error ${t.javaClass.simpleName}: ${t.message?.take(90)}")
            return null
        } finally {
            runCatching {
                view?.stopLoading()
                view?.destroy()
            }
        }
    }

    private fun parse(raw: String?): SoloWebProbe {
        val json = decodeJsString(raw) ?: ""
        val obj = runCatching { JSONObject(json) }.getOrNull()
            ?: return SoloWebProbe("", 0, null, emptyList(), emptyList(), json.take(400))
        fun list(key: String): List<String> {
            val arr = obj.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }
        return SoloWebProbe(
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
