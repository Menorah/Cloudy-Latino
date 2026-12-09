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

## Intentos de evitar el captcha (medidos, v15)

Antes de depender del WebView se probó todo lo que el propio reproductor de Vidsrc ofrece:

| Vía | Resultado medido |
| --- | --- |
| `data.vidsrc.sh` metadatos | 200 (`title`, `imdb_id`) **sin token** |
| `data.vidsrc.sh` + `stream_urls` | 403 `invalid api token` con token vacío, `null`, `vidsrc`… |
| `corsproxy.php` del sitio | reenvía la petición, pero con la IP del sitio: mismo 403 |
| nxsha.space (mirror es) | payload cifrado con esquema CryptoJS; la respuesta ya no descifra con la contraseña publicada |
| vidrock.net (`/api/movie/<id cifrado AES>`) | 200 con 15 servidores y **todas las `url` vacías** |
| 19 mirrors del `multi.html` | todos son SPAs; ninguno sirve `.m3u8` por HTTP |
| **primesrc.me** (`/api/v1/s?type=movie&tmdb=…`) | **200 con `servers`: Filemoon ×2, Voe, Mixdrop** (con su `key`) |

Ese último sí es aprovechable y desde v15 se usa **antes** del WebView:
`PelisJuanitaPrimesrcFallback` pide la lista, traduce cada `key` a la URL del host
(`filemoon.sx/e/…`, `voe.sx/e/…`, `mixdrop.top/e/…`, `streamwish.to/e/…`, `bysekoze.com/e/…`,
`luluvdo.com/e/…`, `vidhidepro.com/v/…`) y la resuelve con los extractores que ya tiene la
extensión. Si eso da enlaces, no se abre ningún WebView y los subtítulos del embed se emiten igual.

En CI esos hosts devuelven 404/timeout para estas `key` (bloqueo a IPs de datacenter), así que la
sonda sigue anotando `unholy-night links=0`; en una conexión doméstica es el primer camino que se
prueba y tarda unos segundos.

## Veredicto

El código está y el WebView hace su trabajo. Medido en el emulador de CI (`pelisjuanita-playback.yml`,
run `48135773234`):

```
vidsrc: page finished total=13 cf=1 verify=0 samples=…/embed/player/movie/1477963, …/player.css, …
vidsrc: js 15s -> {"rs":"complete","loc":"…/embed/player/movie/1477963?vs=…",
                   "ts":"_private,execute,getResponse,isExpired,ready,remove,render,reset", …}
vidsrc: click -> "clicked=2 ts=_private,execute,…"
vidsrc: console: Uncaught SyntaxError: Unexpected token .
vidsrc: webview timeout sin playlist total=17 cf=2 verify=0
```

Es decir: la página carga completa (`readyState=complete`), la API de Turnstile está presente
(`execute`, `render`, `getResponse`…), se simula el clic que suele dispararla… y aun así **cero**
peticiones a `/embed/verify.php` en 30 s, con sólo 2 peticiones a `challenges.cloudflare.com` y un
`SyntaxError: Unexpected token .` en consola.

Ese error es la clave: el `System WebView` de la imagen `google_apis` API 28 del emulador es un
Chromium viejo (sin Play Store que lo actualice) y no puede parsear el JS moderno del reto
(*optional chaining* `?.`, `??`). El widget nunca se resuelve, así que nunca hay `api_token`.

* En un móvil real con Android System WebView actualizado (Chromium 80+) el reto debería resolverse
  solo, igual que en el navegador, y los enlaces aparecerían. **Eso no se puede demostrar en CI**:
  la imagen del emulador no lo permite.
* Por eso la sonda reporta `NOTE unholy-night (Vidsrc/vsembed) sin enlaces en emulador` en vez de un
  fallo: es una limitación del entorno de pruebas, no una regresión de la extensión.
* No se añadió rascar los mirrors del `multi.html` de Vidsrc (`2embed.stream`, `vidlink.pro`,
  `111movies.net`, `vidfast.vc`, `vidrift`, `vidnest`, `vidcore`, `nxsha`, `vidrock`): se midieron
  todos por HTTP y ninguno entrega un `m3u8` sin ejecutar su propia aplicación JS; varios responden
  403 desde IP de datacenter. Sería una carrera de parches, no una corrección.

## Qué hacer si en un móvil concreto sigue sin salir nada

Desde v16 las trazas van al logcat del propio móvil con la etiqueta `PelisJuanita`, así que se
pueden leer sin PC (por ejemplo con Shizuku/ashell):

```sh
logcat -c    # limpia
# reproduce la película en CloudStream y espera al aviso
logcat -d -s PelisJuanita:I | grep -iE "primesrc|webview|verify="
```

Con PC: `adb logcat -s PelisJuanita:I | grep -iE "primesrc|webview|verify="`.

* `webview sin resultado (timeout o error)` + `verify=0`: el WebView del móvil tampoco resolvió el
  reto (System WebView antiguo). Actualizar «Android System WebView» / «Chrome» en el móvil.
* `capturado api stream_urls` y luego `api capturada ok=false`: el reto se resolvió pero cambió la
  forma de la respuesta de `data.vidsrc.sh`; ahí sí hay trabajo que hacer en la extensión.
* `embed http=403` al principio: el `vs_src.php` de vsembed falló de forma transitoria; reintentar.

## Estado del caso «unholy-night» (2026-12-09)

Cadena resuelta y verificada en el móvil del usuario (v19–v25):

```
embed (vs_src.php)  → landing (?vs=) → player  → WebView sin captcha
clic en #bigPlay    → boot() → data.vidsrc.sh/api.php?…&stream_urls&api_token=…  (capturado)
```

Ese último paso es el que hacía falta: el player se sirve en **modo landing** y sólo pide los
streams cuando se pulsa `#bigPlay` (`bigPlay.addEventListener('click', primaryAction)` →
`boot()`); pulsar `#play` únicamente hace *play/pause* sobre un `<video>` vacío.

Lo que queda bloqueado y **no depende de la extensión**: el CDN del vídeo
(`moon.goldenkite.top`) responde **403** a cualquier cliente que no sea el WebView
(`m3u8 http=403 bytes=552`, página `openresty`), tanto con `Referer`/`Origin` del player como
sin ellos, con y sin cookie de sesión, y también al reproductor de CloudStream
(`ERROR_CODE_IO_BAD_HTTP_STATUS 2004`). La firma del enlace (`?s=s1.<ts>.<hash>`) y el token de
`/generate.php` son válidos: el rechazo es por identidad del cliente (huella TLS/HTTP), no por
credenciales.

Vías exploradas y descartadas:

* reenviar la cookie del WebView al CDN → no hay cookie (`cookie para el CDN: ninguna`);
* variantes de `Referer` (player, CDN, ninguno) y cabeceras de navegador (`Sec-Fetch-*`,
  `Accept-Language`) → siempre 403;
* proxy CORS del propio sitio (`/vidsrc/corsproxy.php`), que sí sirve el embed y `vs_src.php`
  desde el servidor de pelisjuanita.com → se sondeó con `m3u8 vía corsproxy` sin éxito;
* mirrors de primesrc (Filemoon/Voe/Dood/Mixdrop) para esta película → claves caducadas o
  embeds sin fuentes (`enlaces=0`).


### Resuelto (v28) — el CDN no era el problema

Esa conclusión anterior era errónea y quedó desmentida por la medición. Con el camino del API
(`stream_urls` pedido desde el WebView, v27) el log del móvil muestra:

```
api: http=200 bytes=868 · plain=0 enc=360 wasm=0/…/wasm.php   → URLs cifradas + wasm
gen:  http=200 bytes=211                                      → token JWT del host
api: token=211 url=https://<host>/plp/<hash>?token=eyJ…
m3u8 http=200 bytes=946 ext=true                              → la playlist SÍ se sirve
```

La playlist nunca estuvo bloqueada: lo que fallaba era su contenido. Las playlists `/plp/`
llevan los segmentos como `.jpg` con una **foto pegada delante del MPEG-TS** y **sin token en
las URLs hijas**; el player web estampa `?token=` en cada petición y recorta la foto antes de
entregar los bytes al decodificador:

```js
/* /plp/…: segments /staticp/…/*.jpg are image/jpeg = photo + MPEG-TS.
 * photo bytes = parseInt(hex,16) - parseInt(ck.slice(0,7),16);
 * the fragment loader cuts them off before hls.js sees the data. */
```

ExoPlayer no hace ninguna de las dos cosas, de ahí el `ERROR_CODE_IO_BAD_HTTP_STATUS (2004)`:
cada segmento se pedía sin token (403) y, aun con él, no era un TS válido.

La solución es `PelisJuanitaHlsProxy` (v28): un servidor en `127.0.0.1` que descarga con OkHttp,
reescribe cada URI de la playlist (líneas sueltas y `URI="…"` de `#EXT-X-KEY`/`#EXT-X-MAP`/
`#EXT-X-MEDIA`) para que pase por él, estampa `?token=` en cada petición hija y recorta los bytes
de la foto en los segmentos `/staticp/<a32>/<b32>/<22>-<hex>.jpg`.

**Verificado en el dispositivo del usuario: la película reproduce.** Aplica igual a
`unholy-night` y a cualquier otra cuyo único servidor sea este embed de vsembed.

Lección para el futuro: antes de declarar «lo bloquea el CDN», comprobar qué hay **dentro** de la
playlist (formato de segmento y token por petición) y qué hace el `player.js` del sitio.

### Resuelto (v32) — cuando el host del stream no responde a esta IP

`unholy-night` siguió fallando después de v28 porque sus dos URLs descifradas no son `/plp/`
(estáticas) sino **`/pla/<hash>`** (adaptativo fMP4), y su host `meditationandmending.space`
**resuelve pero no contesta** desde la IP del móvil:

```
wasm descifrado n=2 https://meditationandmending.space/pla/u5RD… | …/pla/SPLD…
http fallo https://meditationandmending.space/generate.php: SocketTimeoutException timeout
```

Tres hallazgos, en orden:

1. **`/pla/` no es `/plp/`.** El player lo documenta como «playlists **sin token** como `/pl/`,
   segmentos en `/sa/<P>/…` del mismo host», y sus variantes `/plai/` (iOS adaptativo) y `/plac/`
   (cast) llevan el token **incrustado por el servidor en cada URL**. Antes de pedir
   `/generate.php` hay que probar esas formas: el orden importa, porque el token cuesta 12 s
   cuando el host no contesta.
2. **`SocketTimeoutException` con DNS correcto = bloqueo por IP**, no token inválido. Ningún
   `api_token`, ni siquiera uno recién capturado del WebView (`403 invalid api token`), puede
   arreglarlo.
3. **El `corsproxy` del sitio sí alcanza el host.** `pelisjuanita.com/vidsrc/corsproxy.php` es el
   mismo proxy con el que ya se obtenía `vs_src.php` y el `embed`; usándolo para la playlist y
   para cada segmento la reproducción deja de depender de la IP del dispositivo.

Implementación: `PelisJuanitaVidSrcSuParser.playlistCandidates()` enumera las variantes
(`/plai/` → `/plac/` → `/pla/master.m3u8` → `?token=`), `emitPlayablePliUrl()` sondea en directo y
si falla repite por `corsproxy`, y `PelisJuanitaHlsProxy` pasa a modo remoto (`x=1`, heredado a
todas las URLs hijas de la playlist) para pedir también los segmentos desde el servidor del sitio.

**Verificado en el dispositivo del usuario: `unholy-night` reproduce.**

Lección: un fallo de red no es un fallo de token. Antes de gastar presupuesto en credenciales,
probar las variantes sin token y comprobar **si el host responde a esta IP** (la excepción lo dice).

## Subtítulos: de dónde salen de verdad (v35)

No todos los títulos traen subtítulo en la ficha. En `deathwoods`
(`https://pelisjuanita.com/movies/pelicula/deathwoods`) el embed llega **sin `sub_url`**:

```
https://vsembed.su/embed/movie?imdb=tt30247172&ds_lang=es
```

y su `CONFIG` tampoco tiene `subUrl` ni `default_subs`. Comparado con las fichas que sí
funcionan, que traen `sub_url=<corsproxy a subtitlecat>`.

El subtítulo existe igualmente porque el **propio panel del player** lo busca en OpenSubtitles
(`subtitles.js` del embed):

```js
var url = 'https://rest.opensubtitles.org/search/imdbid-' + SUB.imdbId + '/sublanguageid-' + lang;
fetch(url, { headers: { 'X-User-Agent': 'trailers.to-UA' } })
```

Los resultados son `.gz` (`…/filead/1962589391.gz`), y el player los convierte a VTT con su
backend (`cache.php?action=cache_subtitle`). La extensión hace lo mismo por su cuenta:

1. Si la ficha no trae `sub_url`, consulta `rest.opensubtitles.org` por `imdbid` (idiomas `spa`,
   `mex`, `eng`, máximo 3 resultados) **antes** del handshake, porque ese paso puede quedar gated.
2. Entrega cada resultado a través de `PelisJuanitaHlsProxy` (`/s?u=…`), que descarga el `.gz`, lo
   descomprime y lo sirve como texto UTF-8 (con fallback a windows-1252). Así el reproductor
   recibe SRT de verdad y no un gzip.

Trazas: `subs[os] <lang> bytes=… resultados=…`, `subs[os] emitido …`, `subs proxy: bytes=… srt=…`.
La sonda de CI comprueba el caso completo (petición → proxy → texto con `-->`).
