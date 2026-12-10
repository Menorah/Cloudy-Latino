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
    val raw: String = "",
    val docs: List<String> = emptyList(),
    val urls: List<String> = emptyList(),
) {
    val empty: Boolean get() = length == 0
}

/** Vuelca un HTML largo en trozos, porque cada línea de logcat se corta sobre los 4 KB. */
internal object SoloLatinoDump {
    fun log(html: String, etiqueta: String, chunk: Int = 900, max: Int = 6) {
        if (html.isBlank()) return
        val clean = html.replace(Regex("\\s+"), " ")
        var offset = 0
        var n = 1
        while (offset < clean.length && n <= max) {
            val end = minOf(offset + chunk, clean.length)
            SoloLatinoLog.log("$etiqueta trozo$n/$max: ${clean.substring(offset, end)}")
            offset = end
            n++
        }
    }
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
          var out = {url: location.href, title: document.title || '', len: 0, t: '', ifr: [], m3u8: [],
                     html: '', docs: [], urls: []};
          function interesantes(h){
            var re = /https?:\/\/[^"'\s\\<>()]+/g;
            var m = h.match(re) || [];
            var ok = [];
            for (var i = 0; i < m.length && ok.length < 12; i++) {
              var u = m[i];
              if (/\.(m3u8|mp4|webm|avi|mkv)(\?|$)/i.test(u) ||
                  /(voe|stream|embed|player|vidhide|filemoon|dood|mixdrop)/i.test(u)) ok.push(u);
            }
            return ok;
          }
          function collect(d, depth){
            try{
              if (!d || !d.documentElement) return;
              var h = d.documentElement.outerHTML || '';
              out.len += h.length;
              var docTitle = '';
              try { docTitle = d.title || ''; } catch(e){}
              var docUrl = '';
              try { docUrl = d.location.href; } catch(e){}
              out.docs.push({url: docUrl, title: docTitle, len: h.length});
              // El HTML que se devuelve es el del documento MÁS grande (el reproductor real).
              if (h.length > out.html.length) out.html = h.slice(0, 15000);
              var m = h.match(/https?:\/\/[^"'\s\\]+\.m3u8[^"'\s\\]*/g) || [];
              out.m3u8 = out.m3u8.concat(m);
              out.urls = out.urls.concat(interesantes(h));
              var fs = d.querySelectorAll('iframe');
              for (var i = 0; i < fs.length; i++) {
                if (fs[i].src) out.ifr.push(fs[i].src);
                if (depth < 2) {
                  var sd = null;
                  try { sd = fs[i].contentDocument; } catch (e) { sd = null; }
                  if (sd && sd.documentElement) collect(sd, depth + 1);
                }
              }
              var w = d.defaultView;
              if (w && w._t && !out.t) out.t = String(w._t);
              var vids = d.querySelectorAll('video[src]');
              for (var j = 0; j < vids.length; j++) out.m3u8.push(vids[j].src);
            }catch(e){}
          }
          collect(document, 0);
          out.m3u8 = out.m3u8.slice(0, 5);
          out.ifr = out.ifr.slice(0, 5);
          out.urls = out.urls.slice(0, 12);
          return JSON.stringify(out);
        })()
    """

    private const val FRAME_HTML = """
        <html><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1"></head>
        <body style="margin:0;background:#000">
        <iframe src="%s" allow="autoplay; fullscreen" allowfullscreen
          style="width:100%%;height:100%%;border:0"></iframe>
        </body></html>
    """

    /**
     * @param framed carga la URL dentro de un iframe propio (con el origen del sitio como base).
     *   Algunos reproductores (`embed69.org`) son *frame-busters*: si se abren como página
     *   principal machacan el documento, pero dentro de un iframe sirven el player de verdad.
     */
    suspend fun probe(
        url: String,
        referer: String? = null,
        timeoutMs: Long = 18_000L,
        framed: Boolean = false,
    ): SoloWebProbe? {
        val context = SoloLatinoRuntime.context ?: run {
            SoloLatinoLog.log("webview: sin contexto, no se puede renderizar")
            return null
        }
        return withContext(Dispatchers.Main) { render(context, url, referer, timeoutMs, framed) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun render(
        context: Context,
        url: String,
        referer: String?,
        timeoutMs: Long,
        framed: Boolean,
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
                    if (probe.docs.isNotEmpty()) {
                        SoloLatinoLog.log("webview[$tries] docs=${probe.docs.joinToString(" | ")}")
                    }
                    if (probe.urls.isNotEmpty()) {
                        SoloLatinoLog.log("webview[$tries] urls=${probe.urls.joinToString(" | ").take(600)}")
                    }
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

            if (framed) {
                val origin = runCatching { java.net.URI(url) }
                    .getOrNull()
                    ?.let { "${it.scheme}://${it.authority}/" }
                    ?: url
                val wrapper = FRAME_HTML.trimIndent().format(url)
                SoloLatinoLog.log("webview: enmarcado en $origin")
                web.loadDataWithBaseURL(origin, wrapper, "text/html", "UTF-8", origin)
            } else {
                web.loadUrl(url, referer?.let { mapOf("Referer" to it) } ?: emptyMap())
            }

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
            raw = obj.optString("html"),
            docs = runCatching {
                val arr = obj.optJSONArray("docs") ?: return@runCatching emptyList<String>()
                (0 until arr.length()).mapNotNull { i ->
                    val d = arr.optJSONObject(i) ?: return@mapNotNull null
                    "${d.optString("title").take(40)}@${d.optString("url").take(60)}(${d.optInt("len")})"
                }
            }.getOrDefault(emptyList()),
            urls = list("urls"),
        )
    }

    /** `evaluateJavascript` devuelve un literal JSON-encoded; se decodifica con org.json. */
    private fun decodeJsString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching { org.json.JSONTokener(raw).nextValue() as? String }.getOrNull()
    }
}
