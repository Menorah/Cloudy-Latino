package com.menorah.repelis24cz

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.Coroutines.mainWork
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URLEncoder

internal object Repelis24CZSession {
    private val mutex = Mutex()

    /** Topes de tiempo: sin ellos la app aborta con "Timed out waiting for 120000 ms". */
    private const val TIMEOUT_WEBVIEW_MS = 30_000L
    private const val TIMEOUT_EVAL_MS = 6_000L
    private const val TIMEOUT_AJAX_MS = 35_000L

    /**
     * Contexto de la app, entregado por [Repelis24CZPlugin.load].
     *
     * Antes se usaba `com.lagradost.api.getContext()`: esa función vive en el
     * artefacto `com.lagradost:api` que sólo traen las versiones nuevas de la
     * app. En una versión sin él, la clase `ContextHelper_jvmKt` no existe y la
     * extensión reventaba al cargar con
     * `NoClassDefFoundError: Failed resolution of: Lcom/lagradost/api/ContextHelper_jvmKt;`.
     * Con el contexto que la propia app pasa a `Plugin.load(context)` funciona
     * en cualquier versión.
     */
    @Volatile
    private var appContext: Context? = null

    /** Guarda el contexto de la app (idempotente). */
    fun attach(context: Context) {
        appContext = context.applicationContext ?: context
    }

    /** Contexto para crear el WebView que resuelve el reto del sitio. */
    private fun contexto(): Context? = appContext

    /**
     * Resuelve el reto de Cloudflare dentro de la app (WebView propio de
     * CloudStream, cookies por dominio). El sitio está detrás de Cloudflare y
     * antes se intentaba resolver a mano con un WebView temporal y `fetch`
     * inyectado, que es lo que acababa colgado hasta el timeout de 120 s.
     */
    private val cfKiller = CloudflareKiller()

    @Volatile
    var cookieHeader: String = ""
        private set

    @Volatile
    var userAgent: String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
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

    suspend fun fetchHtml(url: String, referer: String = "${Repelis24CZMarkup.DEFAULT_MAIN_URL}/"): String? {
        val first = runCatching {
            app.get(url, headers = buildHeaders(referer), interceptor = cfKiller, timeout = 20L)
        }.getOrNull()
        if (first == null) {
            Repelis24CZLog.w("GET $url: sin respuesta de red")
        } else {
            val reto = Repelis24CZMarkup.isChallengePage(first.code, first.text)
            Repelis24CZLog.d("GET $url -> ${first.code}, ${first.text.length} B, reto=$reto")
            if (first.isSuccessful && !reto) return first.text
        }
        Repelis24CZLog.i("GET $url: Cloudflare no lo resolvió, se intenta el WebView propio")
        return solveWithWebView(url)
    }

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
        if (cookieHeader.isNotBlank()) headers["Cookie"] = cookieHeader

        val first = runCatching {
            app.post(ajaxUrl, headers = headers, data = params, interceptor = cfKiller, timeout = 20L)
        }.getOrNull()
        if (first != null && first.isSuccessful && !Repelis24CZMarkup.isChallengePage(first.code, first.text)) {
            return first.text
        }

        // Refresh cookies via WebView against the referer/main page, then retry POST
        solveWithWebView(referer)
        val retryHeaders = LinkedHashMap(headers)
        retryHeaders["user-agent"] = userAgent
        if (cookieHeader.isNotBlank()) retryHeaders["Cookie"] = cookieHeader
        val retry = runCatching {
            app.post(ajaxUrl, headers = retryHeaders, data = params, interceptor = cfKiller, timeout = 20L)
        }.getOrNull()
        if (retry != null && retry.isSuccessful && !Repelis24CZMarkup.isChallengePage(retry.code, retry.text)) {
            return retry.text
        }

        // Last resort: execute fetch() inside WebView origin so browser challenge cookies/TLS are used directly
        return postAjaxViaWebView(referer, ajaxUrl, params)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun solveWithWebView(targetUrl: String): String? = mutex.withLock {
        val ctx = contexto()
        if (ctx == null) {
            Repelis24CZLog.e("WebView: sin contexto de la app (¿no se llamó a attach en load?)")
            return@withLock null
        }
        // Tope duro: sin él, un `evaluateJavascript` que no responde deja la
        // corrutina colgada y la app acaba con "Timed out waiting for 120000 ms".
        val html = withTimeoutOrNull(TIMEOUT_WEBVIEW_MS) { intentaWebView(ctx, targetUrl) }
        if (html == null) Repelis24CZLog.w("WebView: sin HTML útil en ${TIMEOUT_WEBVIEW_MS} ms")
        html
    }

    private suspend fun intentaWebView(ctx: Context, targetUrl: String): String? =
        runCatching {
            var resolvedHtml: String? = null
            val webView = mainWork {
                CookieManager.getInstance().setAcceptCookie(true)
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webViewClient = object : WebViewClient() {}
                    userAgent = settings.userAgentString
                    loadUrl(targetUrl)
                }
            }
            try {
                for (attempt in 0 until 40) {
                    delay(400L)
                    val html = evalHtml(webView)
                    if (html.isNotBlank() && !Repelis24CZMarkup.isChallengePage(200, html) && html.length > 800) {
                        val cmCookie = runCatching { CookieManager.getInstance().getCookie(targetUrl).orEmpty() }.getOrDefault("")
                        if (cmCookie.isNotBlank()) cookieHeader = cmCookie
                        resolvedHtml = html
                        break
                    }
                }
            } finally {
                mainWork {
                    runCatching {
                        webView.stopLoading()
                        webView.destroy()
                    }
                }
            }
            if (resolvedHtml == null) Repelis24CZLog.w("WebView: el reto no se resolvió para $targetUrl")
            resolvedHtml
        }.onFailure { Repelis24CZLog.e("WebView: fallo resolviendo $targetUrl", it) }.getOrNull()

    private suspend fun evalHtml(webView: WebView): String = withTimeoutOrNull(TIMEOUT_EVAL_MS) {
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            webView.post {
                webView.evaluateJavascript(
                    "(function(){return document.documentElement?document.documentElement.outerHTML:'';})()",
                ) { jsonResult ->
                    val unquoted = if (jsonResult != null && jsonResult.startsWith("\"") && jsonResult.endsWith("\"")) {
                        decodeJsString(jsonResult.substring(1, jsonResult.length - 1))
                    } else {
                        jsonResult.orEmpty()
                    }
                    if (cont.isActive) cont.resumeWith(Result.success(unquoted))
                }
            }
        }
    } ?: ""

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun postAjaxViaWebView(
        pageUrl: String,
        ajaxUrl: String,
        params: Map<String, String>,
    ): String? = withTimeoutOrNull(TIMEOUT_AJAX_MS) {
        postAjaxWebViewInterno(pageUrl, ajaxUrl, params)
    }

    private suspend fun postAjaxWebViewInterno(
        pageUrl: String,
        ajaxUrl: String,
        params: Map<String, String>,
    ): String? {
        val ctx = contexto() ?: return null
        val encodedBody = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        return runCatching {
            val webView = mainWork {
                CookieManager.getInstance().setAcceptCookie(true)
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    webViewClient = object : WebViewClient() {}
                    loadUrl(pageUrl)
                }
            }
            try {
                for (attempt in 0 until 25) {
                    delay(350L)
                    val h = evalHtml(webView)
                    if (h.isNotBlank() && !Repelis24CZMarkup.isChallengePage(200, h) && h.length > 800) {
                        break
                    }
                }
                val js = """
                    (function(){
                      window.__czAjaxDone = false;
                      window.__czAjaxRes = '';
                      fetch('${ajaxUrl.replace("'", "\\'")}', {
                        method: 'POST',
                        credentials: 'same-origin',
                        headers: {'Content-Type':'application/x-www-form-urlencoded; charset=UTF-8','X-Requested-With':'XMLHttpRequest'},
                        body: '${encodedBody.replace("'", "\\'")}'
                      }).then(function(r){return r.text();}).then(function(t){
                        window.__czAjaxRes = t;
                        window.__czAjaxDone = true;
                      }).catch(function(){
                        window.__czAjaxDone = true;
                      });
                    })();
                """.trimIndent()
                evalJs(webView, js)
                repeat(20) {
                    delay(300L)
                    val done = evalJs(webView, "(function(){return window.__czAjaxDone?'1':'0';})()")
                    if (done == "1") {
                        val body = evalJs(webView, "(function(){return window.__czAjaxRes||'';})()")
                        return@runCatching body.takeIf { it.isNotBlank() }
                    }
                }
                null
            } finally {
                mainWork {
                    runCatching {
                        webView.stopLoading()
                        webView.destroy()
                    }
                }
            }
        }.getOrNull()
    }

    private suspend fun evalJs(webView: WebView, script: String): String =
        withTimeoutOrNull(TIMEOUT_EVAL_MS) {
            kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                webView.post {
                    webView.evaluateJavascript(script) { res ->
                        val cleaned = if (res != null && res.startsWith("\"") && res.endsWith("\"")) {
                            decodeJsString(res.substring(1, res.length - 1))
                        } else {
                            res.orEmpty()
                        }
                        if (cont.isActive) cont.resumeWith(Result.success(cleaned))
                    }
                }
            }
        } ?: ""

    private fun decodeJsString(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val n = raw[i + 1]) {
                    '\\' -> { sb.append('\\'); i += 2 }
                    '"' -> { sb.append('"'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'u' -> {
                        if (i + 5 < raw.length) {
                            val hex = raw.substring(i + 2, i + 6).toIntOrNull(16)
                            if (hex != null) {
                                sb.append(hex.toChar())
                                i += 6
                                continue
                            }
                        }
                        sb.append("\\u")
                        i += 2
                    }
                    else -> { sb.append(n); i += 2 }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }
}
