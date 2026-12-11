package com.menorah.sololatino

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** Contexto de la app, que el provider deja aquí para poder abrir WebViews desde los extractores. */
internal object SoloLatinoRuntime {
    @Volatile
    var context: Context? = null

    /** Idioma del servidor que se está resolviendo (`mx`, `sub`…), para etiquetar los enlaces. */
    @Volatile
    var langActual: String? = null
}

/** Vuelca un HTML largo en trozos, porque cada línea de logcat se corta sobre los 4 KB. */
internal object SoloLatinoDump {
    fun log(texto: String, etiqueta: String, chunk: Int = 900, max: Int = 6) {
        if (texto.isBlank()) return
        val clean = texto.replace(Regex("\\s+"), " ")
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

/**
 * Lo que se ve al abrir un reproductor en un WebView de verdad.
 *
 * `capturadas` es la lista de **peticiones de red** que hizo la página (incluidas las de iframes y
 * las de scripts de terceros): ahí aparece el stream real aunque el DOM no lo muestre.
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
    val body: String = "",
    val docs: List<String> = emptyList(),
    val urls: List<String> = emptyList(),
    val capturadas: List<String> = emptyList(),
) {
    val empty: Boolean get() = length == 0
}

/** Un botón de servidor del reproductor: su etiqueta y lo que montó al pulsarlo. */
internal data class SoloWebServer(
    val label: String,
    val frames: List<String>,
    val streams: List<String>,
)

internal object SoloLatinoWebView {
    private const val MAX_TRIES = 4
    private const val RETRY_MS = 1_500L

    /** Sólo importan lo que pueda ser el stream o la API del reproductor. */
    private val INTERESANTE = Regex(
        """(\.m3u8|\.mp4|\.webm|/manifest|master\.|playlist|/api/|/ajax|/embed|/player|voe|stream|vidhide|filemoon|dood|mixdrop|lulustream|caseys)""",
        RegexOption.IGNORE_CASE,
    )

    private val JS = """
        (function(){
          var out = {url: location.href, title: document.title || '', len: 0, t: '', ifr: [], m3u8: [],
                     html: '', body: '', docs: [], urls: []};
          function interesantes(h){
            var re = /https?:\/\/[^"'\s\\<>()]+/g;
            var m = h.match(re) || [];
            var ok = [];
            for (var i = 0; i < m.length && ok.length < 12; i++) {
              var u = m[i];
              if (/\.(m3u8|mp4|webm)(\?|$)/i.test(u) ||
                  /(voe|stream|embed|player|vidhide|filemoon|dood|mixdrop)/i.test(u)) ok.push(u);
            }
            return ok;
          }
          function collect(d, depth){
            try{
              if (!d || !d.documentElement) return;
              var h = d.documentElement.outerHTML || '';
              out.len += h.length;
              var docTitle = '', docUrl = '';
              try { docTitle = d.title || ''; } catch(e){}
              try { docUrl = d.location.href; } catch(e){}
              out.docs.push({url: docUrl, title: docTitle, len: h.length});
              if (h.length > out.html.length) out.html = h.slice(0, 15000);
              try {
                var b = d.body ? d.body.innerHTML : '';
                if (b.length > out.body.length) out.body = b.slice(0, 15000);
              } catch(e){}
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
              var v2 = d.querySelectorAll('video source[src]');
              for (var k = 0; k < v2.length; k++) out.m3u8.push(v2[k].src);
            }catch(e){}
          }
          collect(document, 0);
          out.m3u8 = out.m3u8.slice(0, 5);
          out.ifr = out.ifr.slice(0, 5);
          out.urls = out.urls.slice(0, 12);
          return JSON.stringify(out);
        })()
    """

    /** Pulsa "play" (y el botón grande de los reproductores) en todos los documentos accesibles. */
    private const val JS_CLICK = """
        (function(){
          var n = 0;
          function esServidor(el){
            var attrs = ['data-server', 'data-server-btn', 'data-id', 'data-player-token'];
            for (var a = 0; a < attrs.length; a++) {
              if (el.hasAttribute && el.hasAttribute(attrs[a])) return true;
            }
            var cls = (el.className && el.className.baseVal !== undefined) ? el.className.baseVal : (el.className || '');
            var txt = (cls + ' ' + (el.id || '')).toLowerCase();
            return txt.indexOf('server') >= 0;
          }
          function clickDeep(d, depth){
            try{
              // El vídeo primero: `play()` silenciado es lo que dispara la petición del HLS.
              var vs = d.querySelectorAll('video');
              for (var v = 0; v < vs.length; v++) {
                try { vs[v].muted = true; vs[v].play(); n++; } catch(e){}
              }
              var sels = ['.vjs-big-play-button', '.vjs-bigger-play-button', '[class*="play" i]', '[id*="play" i]'];
              if (depth > 0) sels.push('button');
              for (var s = 0; s < sels.length; s++) {
                var els = d.querySelectorAll(sels[s]);
                for (var i = 0; i < els.length && i < 3; i++) {
                  // Nunca los botones de la lista de mirrors: cambiarían el servidor elegido.
                  if (esServidor(els[i])) continue;
                  try { els[i].click(); n++; } catch(e){}
                }
              }
              var fs = d.querySelectorAll('iframe');
              for (var j = 0; j < fs.length && depth < 2; j++) {
                var sd = null; try { sd = fs[j].contentDocument; } catch(e){ sd = null; }
                if (sd && sd.documentElement) clickDeep(sd, depth + 1);
              }
            }catch(e){}
          }
          clickDeep(document, 0);
          return String(n);
        })()
    """

    /**
     * Lista los botones de servidor. La pista buena son los iconos
     * `static/server/<nombre>.ico` que pinta embed69: su elemento contenedor es el botón y el
     * nombre del archivo es el nombre del servidor (vidhide, voe, earnvids…).
     */
    private const val JS_LISTAR = """
        (function(){
          function tam(d){
            try {
              var h = d.documentElement ? d.documentElement.outerHTML : '';
              return h ? h.length : 0;
            } catch(e){ return 0; }
          }
          function innerDoc(){
            var mejor = null, mejorTam = 0;
            var fs = document.querySelectorAll('iframe');
            for (var i = 0; i < fs.length; i++) {
              var d = null; try { d = fs[i].contentDocument; } catch(e){ d = null; }
              if (!d || !d.documentElement) continue;
              var t = tam(d);
              if (t > mejorTam) { mejor = d; mejorTam = t; }
            }
            return mejor || document;
          }
          var d = innerDoc();
          var CLAVE = 'static/server/';
          function esNombre(ch){
            var c = ch.charCodeAt(0);
            return (c >= 48 && c <= 57) || (c >= 97 && c <= 122) || (c >= 65 && c <= 90) || c === 95 || c === 45;
          }
          // Saca el nombre del mirror de una pista («.../static/server/vidhide.ico» -> «vidhide»).
          function nombreDe(t){
            if (!t) return '';
            var i = t.indexOf(CLAVE);
            if (i < 0) return '';
            var resto = t.substring(i + CLAVE.length);
            var fin = 0;
            while (fin < resto.length && esNombre(resto.charAt(fin))) fin++;
            if (fin < 2) return '';
            if (resto.charAt(fin) !== '.') return '';   // tiene que ser el archivo del icono
            return resto.substring(0, fin).toLowerCase();
          }
          var ATTRS = ['src', 'href', 'data-src', 'srcset', 'poster', 'style', 'data-bg', 'data-lazy'];
          function pistas(el){
            var t = '';
            for (var k = 0; k < ATTRS.length; k++) {
              var v = null; try { v = el.getAttribute(ATTRS[k]); } catch(e){ v = null; }
              if (v) t += ' ' + v;
            }
            return t;
          }
          function clicable(el){
            var c = null;
            try {
              c = el.closest('button,a,li,label,[role="button"],[onclick],[data-server],[data-id],[data-server-btn]');
            } catch(e){ c = null; }
            if (c) return c;
            var p = el;
            for (var k = 0; k < 4 && p; k++) {
              var tg = (p.tagName || '').toUpperCase();
              if (tg === 'BUTTON' || tg === 'A' || tg === 'LI') return p;
              p = p.parentElement;
            }
            return el;
          }
          var els = [], nombres = [], vistos = {};
          // Los reproductores modernos montan la lista de mirrors dentro de shadow roots: esos
          // elementos no salen en `outerHTML` ni en `querySelectorAll('*')` del documento.
          var todos = [], sombras = 0;
          function juntar(raiz, nivel){
            var lista = null;
            try { lista = raiz.querySelectorAll('*'); } catch(e){ return; }
            for (var i = 0; i < lista.length; i++) {
              todos.push(lista[i]);
              var sr = null; try { sr = lista[i].shadowRoot; } catch(e){ sr = null; }
              if (sr && nivel < 4) { sombras++; juntar(sr, nivel + 1); }
            }
          }
          juntar(d, 0);
          // 1) Cualquier elemento cuya src/href/srcset/style apunte al icono del mirror.
          for (var i = 0; i < todos.length; i++) {
            var nombre = nombreDe(pistas(todos[i]));
            if (!nombre || vistos[nombre]) continue;
            vistos[nombre] = 1; els.push(clicable(todos[i])); nombres.push(nombre);
          }
          // 2) Respaldo: el HTML completo, por si el icono viene de un CSS o de un JS aparte.
          if (!els.length) {
            var html = ''; try { html = d.documentElement.outerHTML; } catch(e){ html = ''; }
            var desde = 0;
            while (html && desde < html.length) {
              var pos = html.indexOf(CLAVE, desde);
              if (pos < 0) break;
              desde = pos + CLAVE.length;
              var n2 = nombreDe(html.substring(pos));
              if (!n2 || vistos[n2]) continue;
              var el2 = null;
              try {
                el2 = d.querySelector('[data-server="' + n2 + '"],[data-id="' + n2 + '"],[onclick*="' + n2 + '"]');
              } catch(e){ el2 = null; }
              if (!el2) { try { el2 = d.querySelector('[data-server],[data-server-btn]'); } catch(e){ el2 = null; } }
              if (!el2) continue;
              vistos[n2] = 1; els.push(el2); nombres.push(n2);
            }
          }
          var htmlFinal = ''; try { htmlFinal = d.documentElement.outerHTML; } catch(e){ htmlFinal = ''; }
          var cuantos = 0, pos = 0;
          while (htmlFinal && (pos = htmlFinal.indexOf(CLAVE, pos)) >= 0) { cuantos++; pos += CLAVE.length; }
          window.__slDiag = String(todos.length) + ' el/' + String(cuantos) + ' ico/' + String(sombras) + ' sh';
          window.__slEls = els;
          return JSON.stringify(nombres);
        })()
    """

    /**
     * Respaldo cuando no hay iconos legibles: los botones de mirror son elementos clicables con
     * texto corto. Se devuelven sus etiquetas y se dejan en `window.__slEls` para pulsarlos.
     */
    private const val JS_CANDIDATOS = """
        (function(){
          function tam(d){
            try {
              var h = d.documentElement ? d.documentElement.outerHTML : '';
              return h ? h.length : 0;
            } catch(e){ return 0; }
          }
          function innerDoc(){
            var mejor = null, mejorTam = 0;
            var fs = document.querySelectorAll('iframe');
            for (var i = 0; i < fs.length; i++) {
              var d = null; try { d = fs[i].contentDocument; } catch(e){ d = null; }
              if (!d || !d.documentElement) continue;
              var t = tam(d);
              if (t > mejorTam) { mejor = d; mejorTam = t; }
            }
            return mejor || document;
          }
          var d = innerDoc();
          var todos = [];
          function juntar(raiz, nivel){
            var lista = null;
            try { lista = raiz.querySelectorAll('*'); } catch(e){ return; }
            for (var i = 0; i < lista.length; i++) {
              todos.push(lista[i]);
              var sr = null; try { sr = lista[i].shadowRoot; } catch(e){ sr = null; }
              if (sr && nivel < 4) juntar(sr, nivel + 1);
            }
          }
          juntar(d, 0);
          var PISTA = '[data-server],[data-id],[data-server-btn],[class*="server" i],[id*="server" i]';
          var CLICABLE = 'button,a,li,[role="button"],[onclick]';
          var FUERA = ['reproducir', 'descargar', 'compartir', 'expandir', 'pantalla completa', 'facebook', 'whatsapp', 'cerrar'];
          var out = [], labels = [], vistos = {};
          function etiqueta(el, i){
            var txt = ''; try { txt = (el.textContent || '').replace(/\\s+/g, ' ').trim(); } catch(e){ txt = ''; }
            if (!txt) { txt = el.getAttribute('data-server') || el.getAttribute('data-id') || ''; }
            return txt.replace(/[^0-9A-Za-zÁÉÍÓÚáéíóúñÑ _\\.-]/g, ' ').replace(/\\s+/g, ' ').trim().slice(0, 18);
          }
          function agregar(el, i){
            if (out.length >= 8) return;
            // Un contenedor de botones no es un botón: pulsarlo no cambia de mirror.
            var dentro = null; try { dentro = el.querySelector(CLICABLE); } catch(e){ dentro = null; }
            if (dentro) return;
            var txt = ''; try { txt = (el.textContent || '').trim(); } catch(e){ txt = ''; }
            if (txt.length > 30) return;
            var bajo = txt.toLowerCase();
            for (var f = 0; f < FUERA.length; f++) { if (bajo.indexOf(FUERA[f]) >= 0) return; }
            var lb = etiqueta(el, i);
            var clave = lb || ('boton ' + out.length);
            if (vistos[clave]) return;
            vistos[clave] = 1;
            out.push(el); labels.push(clave);
          }
          var i, casa;
          // 1) Lo que huele a lista de servidores.
          for (i = 0; i < todos.length && out.length < 8; i++) {
            casa = false; try { casa = todos[i].matches(PISTA); } catch(e){ casa = false; }
            if (casa) agregar(todos[i], i);
          }
          // 2) Botones y enlaces corrientes (los mirrors también son botones sin atributos raros).
          for (i = 0; i < todos.length && out.length < 8; i++) {
            casa = false; try { casa = todos[i].matches(CLICABLE); } catch(e){ casa = false; }
            if (casa) agregar(todos[i], i);
          }
          window.__slEls = out;
          return JSON.stringify(labels);
        })()
    """

    private const val JS_ESTADO = """
        (function(){
          function collect(d, depth, acc){
            try{
              var h = (d && d.documentElement) ? d.documentElement.outerHTML : '';
              var m = h.match(/https?:\/\/[^"'\s\\]+\.m3u8[^"'\s\\]*/g) || [];
              acc.streams = acc.streams.concat(m);
              var fs = d.querySelectorAll('iframe');
              for (var i = 0; i < fs.length; i++) {
                if (fs[i].src) acc.frames.push(fs[i].src);
                if (depth < 2) {
                  var sd = null; try { sd = fs[i].contentDocument; } catch(e){ sd = null; }
                  if (sd && sd.documentElement) collect(sd, depth + 1, acc);
                }
              }
              var v = d.querySelectorAll('video[src]');
              for (var j = 0; j < v.length; j++) acc.streams.push(v[j].src);
            }catch(e){}
          }
          var acc = {frames: [], streams: []};
          collect(document, 0, acc);
          return JSON.stringify(acc);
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

    suspend fun probe(
        url: String,
        referer: String? = null,
        timeoutMs: Long = 20_000L,
        framed: Boolean = false,
        click: Boolean = true,
    ): SoloWebProbe? {
        val context = SoloLatinoRuntime.context ?: run {
            SoloLatinoLog.log("webview: sin contexto, no se puede renderizar")
            return null
        }
        return withContext(Dispatchers.Main) { render(context, url, referer, timeoutMs, framed, click) }
    }

    /**
     * Recorre **todos** los botones de servidor del reproductor enmarcado: pulsa cada uno, espera a
     * que monte su iframe y anota lo que dejó. Es la forma de obtener los Vidhide/VOE/mirrors y no
     * sólo el que viene seleccionado por defecto.
     */
    suspend fun probeServers(
        url: String,
        maxServers: Int = 6,
        timeoutMs: Long = 40_000L,
    ): List<SoloWebServer> {
        val context = SoloLatinoRuntime.context ?: run {
            SoloLatinoLog.log("webview: sin contexto para listar servidores")
            return emptyList()
        }
        return withContext(Dispatchers.Main) { renderServers(context, url, maxServers, timeoutMs) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun renderServers(
        context: Context,
        url: String,
        maxServers: Int,
        timeoutMs: Long,
    ): List<SoloWebServer> {
        val cargada = CompletableDeferred<Unit>()
        var view: WebView? = null
        return try {
            val web = WebView(context)
            view = web
            preparar(web)
            val capturadas = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
            web.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    v: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    request?.url?.toString()?.let { capturadas.add(it) }
                    return null
                }

                override fun onPageFinished(v: WebView?, u: String?) {
                    if (!cargada.isCompleted) cargada.complete(Unit)
                }

                override fun shouldOverrideUrlLoading(
                    v: WebView?,
                    request: WebResourceRequest?,
                ): Boolean = false
            }
            cargarEnmarcado(web, url)
            withTimeoutOrNull(15_000L) { cargada.await() }
            delay(2_500L)

            var jsLista = JS_LISTAR
            var letras = parseLista(evaluar(web, JS_LISTAR)).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            SoloLatinoLog.log("webview: botones de servidor=${letras.size} ${letras.joinToString(",").take(160)}")
            if (letras.isEmpty()) {
                SoloLatinoLog.log("webview: sin iconos, ${evaluar(web, "String(window.__slDiag || '-')")}")
                // Respaldo: los mirrors como botones de texto corto (la lista suele montarse en un
                // shadow root, donde ni `outerHTML` ni los selectores por atributo los ven).
                jsLista = JS_CANDIDATOS
                letras = parseLista(evaluar(web, JS_CANDIDATOS)).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                SoloLatinoLog.log("webview: botones por texto=${letras.size} ${letras.joinToString(",").take(160)}")
                if (letras.isEmpty()) return emptyList()
                // «6 Servidores» no es un mirror: es el botón que **despliega** la lista. Se pulsa
                // y se vuelve a buscar los iconos con la lista ya abierta.
                val abreLista = letras.indexOfFirst { it.contains("servidor", ignoreCase = true) }
                if (abreLista >= 0) {
                    evaluar(
                        web,
                        "(function(){try{window.__slEls[$abreLista].click();return '1'}catch(e){return '0'}})()",
                    )
                    delay(1_800L)
                    val iconos = parseLista(evaluar(web, JS_LISTAR))
                        .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                    SoloLatinoLog.log(
                        "webview: tras abrir la lista iconos=${iconos.size} ${iconos.joinToString(",").take(140)}",
                    )
                    if (iconos.isNotEmpty()) {
                        jsLista = JS_LISTAR
                        letras = iconos
                    }
                }
            }

            val servidores = mutableListOf<SoloWebServer>()
            val yaServidos = mutableSetOf<String>()
            var sinNovedad = 0
            for (index in 0 until minOf(letras.size, maxServers)) {
                // Varios clics seguidos sin nada nuevo = son botones de recarga: se corta.
                if (sinNovedad >= 3) break
                // La lista se vuelve a leer en cada vuelta: al pulsar un servidor el reproductor se
                // re-renderiza y las referencias guardadas en `window.__slEls` quedan muertas.
                evaluar(web, jsLista)
                val previas = capturadas.toSet()
                evaluar(web, "(function(){try{window.__slEls[$index].click();return '1'}catch(e){return '0'}})()")
                // En modo «botones por texto» se prueban más candidatos: esperas más cortas.
                val espera = if (jsLista == JS_CANDIDATOS) 1_200L else 1_600L
                delay(espera)
                // Auto-play por si el mirror necesita un gesto.
                evaluar(web, JS_CLICK)
                delay(900L)
                val estado = parseEstado(evaluar(web, JS_ESTADO))
                val frames = estado.first.filterNot { SoloLatinoMarkup.hostOf(it) == "embed69.org" }
                // Cada mirror pide su stream por red (a veces sin que el DOM lo muestre): se anota
                // sólo lo que apareció al pulsar *este* botón.
                val deRed = capturadas.filter { it !in previas && MEDIA_WEB.containsMatchIn(it) }
                // Se compara el identificador del vídeo, no la URL: cada clic pide un token nuevo
                // para el mismo archivo y así se evita repetir el mirror.
                val streams = (estado.second + deRed).distinct()
                    .filter { yaServidos.add(SoloLatinoMarkup.claveStream(it)) }
                val nombre = nombreMirror(frames, letras[index])
                SoloLatinoLog.log(
                    "webview: servidor[$index]=$nombre frames=${frames.size} " +
                        "dom=${estado.second.size} red=${deRed.size}",
                )
                if (deRed.isNotEmpty()) SoloLatinoLog.log("webview: $nombre red=${deRed.take(3)}")
                sinNovedad = if (streams.isEmpty()) sinNovedad + 1 else 0
                servidores += SoloWebServer(nombre, frames, streams)
            }
            servidores
        } catch (t: Throwable) {
            SoloLatinoLog.log("webview: error servidores ${t.javaClass.simpleName}: ${t.message?.take(90)}")
            emptyList()
        } finally {
            runCatching {
                view?.stopLoading()
                view?.destroy()
            }
        }
    }

    private val MEDIA_WEB = Regex(
        """\.m3u8|/stream/|/master|/hls/|/index\.m3u8|\.mp4(\?|$)""",
        RegexOption.IGNORE_CASE,
    )

    @SuppressLint("SetJavaScriptEnabled")
    private fun preparar(web: WebView) {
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
            userAgentString = SoloLatinoMarkup.UA_MOBILE
        }
        web.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        web.layout(0, 0, 1080, 1920)
    }

    private fun cargarEnmarcado(web: WebView, url: String) {
        val origin = runCatching { java.net.URI(url) }.getOrNull()
            ?.let { "${it.scheme}://${it.authority}/" } ?: url
        SoloLatinoLog.log("webview: enmarcado en $origin")
        web.loadDataWithBaseURL(origin, FRAME_HTML.trimIndent().format(url), "text/html", "UTF-8", origin)
    }

    /** Ejecuta JS y espera su resultado (suspende hasta que el WebView responda). */
    private suspend fun evaluar(web: WebView, js: String): String? =
        withTimeoutOrNull(8_000L) {
            CompletableDeferred<String?>().also { espera ->
                web.evaluateJavascript(js) { raw ->
                    if (!espera.isCompleted) espera.complete(raw)
                }
            }.await()
        }

    private fun parseLista(raw: String?): List<String> {
        val json = decodeJsString(raw) ?: return emptyList()
        val arr = runCatching { org.json.JSONArray(json) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
    }

    /**
     * Nombre del mirror: manda el host del iframe que montó al pulsarlo (`vidhide`, `voe`…),
     * porque la etiqueta del botón suele ser un icono o un texto genérico («Servidor 2»).
     */
    private fun nombreMirror(frames: List<String>, etiqueta: String): String {
        for (frame in frames) {
            val host = SoloLatinoMarkup.hostOf(frame).lowercase()
            for (clave in CLAVES_MIRROR) {
                if (host.contains(clave)) return SoloLatinoMarkup.nombreServidor(clave)
            }
        }
        return SoloLatinoMarkup.nombreServidor(etiqueta)
    }

    private fun parseEstado(raw: String?): Pair<List<String>, List<String>> {
        val json = decodeJsString(raw) ?: return emptyList<String>() to emptyList()
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList<String>() to emptyList()
        fun list(key: String): List<String> {
            val arr = obj.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }
        return list("frames") to list("streams")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun render(
        context: Context,
        url: String,
        referer: String?,
        timeoutMs: Long,
        framed: Boolean,
        click: Boolean,
    ): SoloWebProbe? {
        val done = CompletableDeferred<String?>()
        val handler = Handler(Looper.getMainLooper())
        val vistas = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        val capturadas = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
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
                userAgentString = SoloLatinoMarkup.UA_MOBILE
            }

            var tries = 0
            fun leer(v: WebView) {
                if (done.isCompleted) return
                tries++
                v.evaluateJavascript(JS) { raw ->
                    val probe = parse(raw, capturadas.toList())
                    SoloLatinoLog.log(
                        "webview[$tries]: ${probe.url.take(70)} len=${probe.length} " +
                            "token=${probe.token?.take(8)} iframes=${probe.iframes.size} " +
                            "streams=${probe.streams.size} red=${probe.capturadas.size}",
                    )
                    if (probe.docs.isNotEmpty()) {
                        SoloLatinoLog.log("webview[$tries] docs=${probe.docs.joinToString(" | ")}")
                    }
                    val red = probe.capturadas.filter { INTERESANTE.containsMatchIn(it) }
                    if (red.isNotEmpty()) {
                        SoloLatinoLog.log("webview[$tries] red=${red.take(8).joinToString(" | ").take(900)}")
                    }
                    when {
                        !probe.empty -> done.complete(raw)
                        tries < MAX_TRIES -> handler.postDelayed({ leer(v) }, RETRY_MS)
                        else -> done.complete(raw)
                    }
                }
            }

            web.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    v: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val u = request?.url?.toString()
                    if (!u.isNullOrBlank() && (vistas.add(u) || u.length < 200)) {
                        capturadas.add(u)
                    }
                    return null
                }

                override fun onPageFinished(v: WebView?, finishedUrl: String?) {
                    SoloLatinoLog.log("webview: onPageFinished ${finishedUrl?.take(90) ?: "-"}")
                    if (v == null || done.isCompleted) return
                    handler.postDelayed({
                        if (click && !done.isCompleted) {
                            v.evaluateJavascript(JS_CLICK) { pulsados ->
                                SoloLatinoLog.log("webview: clics=$pulsados")
                            }
                        }
                        leer(v)
                    }, 3_000L)
                }

                override fun shouldOverrideUrlLoading(
                    v: WebView?,
                    request: WebResourceRequest?,
                ): Boolean = false
            }

            web.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            )
            web.layout(0, 0, 1080, 1920)

            if (framed) {
                val origin = runCatching { java.net.URI(url) }.getOrNull()
                    ?.let { "${it.scheme}://${it.authority}/" } ?: url
                SoloLatinoLog.log("webview: enmarcado en $origin")
                web.loadDataWithBaseURL(origin, FRAME_HTML.trimIndent().format(url), "text/html", "UTF-8", origin)
            } else {
                web.loadUrl(url, referer?.let { mapOf("Referer" to it) } ?: emptyMap())
            }

            val raw = withTimeoutOrNull(timeoutMs) { done.await() }
            if (raw == null) {
                SoloLatinoLog.log("webview: sin respuesta del DOM en ${timeoutMs}ms")
                return null
            }
            return parse(raw, capturadas.toList())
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

    private fun parse(raw: String?, red: List<String>): SoloWebProbe {
        val json = decodeJsString(raw) ?: ""
        val obj = runCatching { JSONObject(json) }.getOrNull()
            ?: return SoloWebProbe("", "", 0, null, emptyList(), emptyList(), json.take(400), capturadas = red)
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
            body = obj.optString("body"),
            docs = runCatching {
                val arr = obj.optJSONArray("docs") ?: return@runCatching emptyList<String>()
                (0 until arr.length()).mapNotNull { i ->
                    val d = arr.optJSONObject(i) ?: return@mapNotNull null
                    "${d.optString("title").take(40)}@${d.optString("url").take(60)}(${d.optInt("len")})"
                }
            }.getOrDefault(emptyList()),
            urls = list("urls"),
            capturadas = red,
        )
    }

    /** `evaluateJavascript` devuelve un literal JSON-encoded; se decodifica con org.json. */
    private fun decodeJsString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching { org.json.JSONTokener(raw).nextValue() as? String }.getOrNull()
    }
}

/** Hosts conocidos de los mirrors que agrega embed69. */
private val CLAVES_MIRROR = listOf(
    "vidhide", "voe", "streamwish", "morencius", "earnvids", "filemoon", "doodstream",
    "streamtape", "okru", "ok.ru", "vidsrc", "mixdrop",
)
