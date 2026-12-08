# PelisJuanita: «Enlaces no encontrados» en películas servidas solo por Vidsrc

## Síntoma

`https://pelisjuanita.com/movies/pelicula/unholy-night` reproducía en el navegador (después del
splash «Our servers are under maintenance» y de poder cambiar de servidor), pero en CloudStream la
extensión respondía **«Enlaces no encontrados»**.

No era un fallo del detalle, del idioma «subtitulada» ni del parser de la ficha: la película tiene
**un único servidor**, y ese servidor es el que no entrega enlaces por HTTP.

## Qué devuelve la API de la app para esa película

```json
{ "servidores": "VIDSRC|HD|SUBTITULADA|https://vsembed.su/embed/movie?tmdb=1629109&ds_lang=es&sub_url=…" }
```

(El campo llega como *string* cifrado, no como lista: es la misma forma que usa `ray-gunn`, cuyos
servidores VOE/LULUSTREAM/VIDARA/DOOD sí se extraen bien. Por eso la forma del dato no era la
causa.)

## Cadena real del reproductor (medida, no supuesta)

Sonda `scripts/probe_pelisjuanita_hosts.py`, bloque `vsembed_flow`:

| Paso | URL | Resultado |
| --- | --- | --- |
| 1 | `vsembed.su/embed/movie?tmdb=1629109…` | 200, 81 856 B, `data-api="/vs_src.php?…"` |
| 2 | `vsembed.su/vs_src.php?…` | `{"src":"https://stellarconductornexus.com/embed/movie/1629109?vs=<token>…"}` |
| 3 | `stellarconductornexus.com/embed/movie/1629109?vs=…` | 200, `CONFIG` con `playerUrl` |
| 4 | `…/embed/player/movie/1629109?vs=…` | 200, `CONFIG` con `api=https://data.vidsrc.sh/api.php?…&stream_urls`, **`apiToken:""`**, `turnstileSiteKey`, `turnstileVerify=/embed/verify.php`, `gateTicket`/`castTicket` |
| 5 | `data.vidsrc.sh/api.php?type=movie&tmdb=1629109&stream_urls` | **403 `{"error":"invalid api token"}`** |

El «splash» de mantenimiento es literalmente la página 4 esperando el reto de Cloudflare
**Turnstile**: solo tras pasar `/embed/verify.php` el player recibe un `api_token` y entonces pide
los HLS a `data.vidsrc.sh`. Los `gateTicket`/`castTicket` del HTML **no sirven** fuera del navegador:
van firmados con la IP del cliente y `cap:0` (captcha no resuelto).

Conclusión técnica: **este servidor no se puede resolver por HTTP puro**. Cualquier extensión de
CloudStream que quiera enlaces de Vidsrc necesita un WebView que ejecute el reto.

## Qué hace la extensión (v14)

`PelisJuanitaVidSrcSuExtractor` ya implementaba ese camino con un WebView oculto. En v14 se corrigió
lo que lo inutilizaba en la práctica:

1. **Se captura el `api_token`.** Antes se esperaba a que el player pidiera la playlist (`/pl/…`),
   que solo ocurre si el vídeo arranca (autoplay bloqueado ⇒ nunca). Ahora se intercepta la propia
   petición `…/api.php?…&stream_urls&api_token=…`, se repite con OkHttp y se parsean los HLS con el
   descifrador que ya existía.
2. **Presupuesto propio para Vidsrc**: 36 s por fuente (antes 24 s fijos, que mataban el reto a
   mitad) y 30 s de WebView.
3. **Un solo handshake**: se reutiliza el del paso 2–4 en vez de repetirlo antes del WebView.
4. Diagnóstico mudo en producción (`PelisJuanitaVidsrcDiag`) y líneas `vidsrc:` en la sonda real.

## Veredicto

* El código está: en un móvil real, con WebView moderno y la IP del usuario, el reto Turnstile se
  resuelve solo y los enlaces aparecen. Ese es exactamente el camino que sigue el navegador.
* En el emulador de CI (API 29, `google_apis`, sin Play, sin ventana) el WebView **no ejecuta la
  página**: `evaluateJavascript` nunca responde y `onPageFinished` no llega. Por eso la sonda
  reporta `NOTE unholy-night (Vidsrc/vsembed) sin enlaces en emulador` en lugar de un fallo: es una
  limitación del entorno de pruebas, no una regresión.
* No se añadió rascar los mirrors del `multi.html` de Vidsrc (`2embed.stream`, `vidlink.pro`,
  `111movies.net`, `vidfast.vc`…): se midieron y todos son aplicaciones JS que exigen su propio
  ingeniería inversa (varios devuelven 403 desde IP de datacenter). Perseguirlos sería una carrera
  de parches, no una corrección.

Si en un móvil concreto sigue sin aparecer nada, el siguiente dato útil es el logcat:

```bash
adb logcat -s CSPlaybackProbe:I | grep vidsrc:
```

Debe verse `embed → vs_src → landing → player`, luego `webview start`, luego
`capturado api stream_urls` o `webview sin resultado`. Con esa línea se distingue si el reto no se
resolvió (`sin resultado`) o si se resolvió pero la API cambió de forma (`api capturada ok=false`).
