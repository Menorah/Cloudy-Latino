# SoloLatino (sololatino.net)

Complemento de películas, series, animes y doramas en español latino. Este documento recoge cómo
habla con el sitio, qué se comprobó con páginas reales y qué se rompió el 10-12-2026.

## Flujo de la web

1. **Listados y fichas**: HTML de Blade. Las tarjetas son `.card` con
   `.card__title`, `.card__year`, `.card__badge.badge-{movie,series,anime,dorama}` y
   `img.card__poster`; los episodios de una serie están todos en el DOM (`a.ep-item`) y los
   metadatos en JSON-LD (`Movie` / `TVSeries`).
2. **Botones de servidor** (`#player-section`): `[data-lang-group]` agrupa y `[data-server-btn]`
   lleva `data-player-token` (payload cifrado de Laravel) y, cuando el navegador ya resolvió,
   `data-resolved-url` / `data-resolved-type`.
3. **Resolución del token**: `POST /api/player-url` con `{"t": "<token>"}` → `{"url": …, "type": …}`.
   Requiere tres cosas a la vez:
   - **CSRF de Sanctum**: cabecera `X-XSRF-TOKEN` con la cookie `XSRF-TOKEN` **decodificada**
     (`decodeURIComponent` en el `app.js`); si la cookie no existe, primero
     `GET /sanctum/csrf-cookie`.
   - **Cookies de sesión**: el `fetch` va con `credentials: "same-origin"`, es decir **todas** las
     cookies (`laravel_session`, `XSRF-TOKEN`, `cf_*`). Laravel compara el token CSRF contra el de
     la sesión: sin la cookie de sesión el POST es un 419.
   - **Escudo `X-SL-Render`**: `sha256("<token>:<minuto del servidor>:sololatino_render_shield_2026")`
     truncado a 16 hex. El minuto sale del reloj del servidor, aprendido de la cabecera `Date`
     (`_slSD`/`_slOff` en el `app.js`).
4. **Reproductores**:
   - `player.pelisserieshoy.com/f/<id>?et=…`: página con `const _t = '…'` y `POST /s.php`
     (`a=1` escanear, `a=click`, `a=2` resolver con `{a:'2', v:url, tok:_t}`), que entrega el
     stream por el proxy `/p.php?url=…&sig=…`.
   - `embed69.org/f/<id>`: envoltorio hacia un espejo de VOE, con la configuración cifrada (F7) en
     un `script[type="application/json"]`.

## El fallo de «Enlaces no encontrados» (v3 → v4)

Las páginas guardadas del sitio seguían trayendo `data-player-token`, pero en el `app.js` la
resolución había pasado a Sanctum: `POST` con `X-XSRF-TOKEN` + **todas** las cookies, pidiendo
antes `/sanctum/csrf-cookie` si faltaba. El provider sólo mandaba la cookie `XSRF-TOKEN` suelta y,
si la página no la traía, ninguna cabecera CSRF: el POST caía en 419 y **ningún** servidor se
resolvía, así que CloudStream mostraba «Enlaces no encontrados» en todas las fichas.

Correcciones de la v4:

- `SiteSession` guarda el tarro de cookies del sitio (`siteGet` lo absorbe en cada respuesta) y
  `POST` lo reenvía completo.
- `csrfHeader()`: cookie `XSRF-TOKEN` → `GET /sanctum/csrf-cookie` → `<meta name="csrf-token">`.
- Reintento único tras refrescar el token, recalculando el escudo con el `Date` del bootstrap.
- Respaldo: si la API sigue fallando, se ofrece el iframe de reproductor ya montado en
  `#player-frame` (sólo hosts conocidos: pelisserieshoy, embed69, VOE, CaseySee).
- Si no sale ningún enlace, el error dice el motivo (`HTTP 419 · <cuerpo>`) en vez de un mensaje
  genérico, para poder diagnosticar desde el móvil.

## El 404 del escudo (v5 → v7)

Con la sesión y el CSRF en orden, la API seguía contestando **404** con cuerpo `{"message": ""}`.
Lo que descartó el volcado de trazas y la lectura del bundle nuevo del sitio:

- `Cache-Control: no-cache` **no** esquiva Cloudflare: las fichas seguían llegando con
  `cf-cache-status: HIT` y `age` de hasta 27 h, con los mismos `data-player-token` para todos
  (misma IV del payload cifrado). Un token emitido para otra sesión no vale: Laravel contesta 404.
- El escudo `X-SL-Render` es exactamente el `sha256` esperado (comprobado contra `_slP`/`_slH`
  del bundle); el fallo no era la sal ni el formato, sino **qué minuto** y **con qué sesión**.

Correcciones de la v7:

- Las **cookies viajan también en los GET** (`app.get(..., cookies = jar)`). El sitio usa una regla
  de Cloudflare del tipo *bypass cache on cookie*: sin `sololatinonet-session` la ficha sale de la
  caché; con ella, el origen la vuelve a renderizar para nuestra sesión.
- La ficha se pide con un **query único** (`?sl=<epoch>`): la clave de caché cambia y la respuesta
  es un `MISS` del origen, no un `HIT` ajeno.
- El POST prueba el **minuto anterior, el actual y el siguiente** (el borde del minuto puede caer
  entre la ficha y la resolución); ante 419 refresca el CSRF y repite el mismo minuto.
- Las trazas añaden `enviadas=<n>` (cookies que salieron), la IV del token
  (`+token(eyJpdiI6…`) para saber si la página es la misma copia cacheada y el minuto rechazado.

## v8: la ficha desapareció del log

La v7 añadió cookies a los GET y el query único, y en el móvil la traza **se corta**: home y
listados (`cf=HIT`), `GET /sanctum/csrf-cookie` con `XSRF-TOKEN,sololatinonet-session`… y nada más.
No hay línea de la ficha ni del POST, así que la petición murió sin respuesta (timeout o reto de
Cloudflare interceptado) y `loadLinks` acabó en «no responde». La v7 no registraba ese camino.

Correcciones de la v8:

- `siteGet` captura la excepción y deja `GET … -> ERROR <tipo>: <mensaje>`; también imprime el
  `<title>` y si el cuerpo es un reto de Cloudflare (`bodyHint`).
- Si la ficha falla con la sesión puesta, se repite **sin cookies** antes de rendirse.
- Cabeceras de navegador completas (`Sec-Fetch-*`, `sec-ch-ua`, `Upgrade-Insecure-Requests`) y, en
  el POST, las del `fetch` (`Sec-Fetch-Site: same-origin`, `Mode: cors`, `Dest: empty`, `Priority`):
  un WAF que las eche en falta contesta 404/403 igual que un token inválido.
- Primero se pide la ficha **tal cual** (lo que hace el navegador) y sólo tras un 404 se repite con
  el query único; así el camino normal no se ensucia.
- **Sondas de diagnóstico** (una vez por proceso, sólo si la API da 404):
  `GET /api/player-url` (405 ⇒ la ruta existe), `POST {}` (422 ⇒ ruta y CSRF bien), `POST` sin
  escudo, `POST /api/player-embed`. El código de cada sonda dice en qué capa está la pared.

## v12→v25: los reproductores (cierre de la fase 2)

La API funcionaba (v8) pero los reproductores no soltaban enlaces. Recorrido:

1. **`player.pelisserieshoy.com` está caído**: su raíz responde `302 → https://www.google.com`.
   Con detectar ese redirect se descarta en un segundo.
2. **`embed69.org` es un *frame-buster***: como página principal ejecuta
   `if (window.self === window.top) { document.documentElement.innerHTML = '' }`. Hay que cargarlo
   dentro de un `<iframe>` propio, con `loadDataWithBaseURL` y el origen del sitio como base, para
   que el DOM del reproductor quede en **mismo origen** y se pueda leer con JS.
3. **El WebView necesita viewport real**: sin `measure(1080x1920)`/`layout` su
   `evaluateJavascript` no devuelve nunca (lección de `BrowserSiteTransport` de PeliCineHD).
4. **Los servidores son botones**: embed69 pinta `static/server/<nombre>.ico` (vidhide, voe…);
   el botón es el elemento clicable que contiene el icono. Se pulsa **cada uno** y se anota el
   iframe que monta. Así salen todos los mirrors, no sólo el preseleccionado.
5. **Escuchar la red** (`shouldInterceptRequest`) da el stream aunque el DOM no lo muestre, pero
   también los **anuncios** (`v.quickcore.fun/media/*.mp4`): sólo se aceptan `.m3u8`, rutas
   `/stream/`, `/master`, `/index`, y `.mp4` del mismo host del iframe.
6. **Nombres normalizados**: `[Latino] Earnvids · Vidhide · 720p`. El idioma sale del grupo de la
   ficha (`mx` → Latino, `sub` → Subtitulada…) y la calidad del `M3u8Helper`. Los enlaces se
   acumulan y se emiten al final porque `ExtractorLink.name` es de sólo lectura y
   `newExtractorLink` es `suspend`.

7. **La lista se relee antes de cada botón** (v19): al pulsar un servidor el reproductor se
   re-renderiza y las referencias guardadas mueren; por eso `JS_LISTAR` se evalúa otra vez en cada
   vuelta. El tope sube a **6 mirrors** para no dejar fuera ninguno, y el nombre del icono pasa a
   `nombreServidor()` (`voe` → VOE, `morencius` → Earnvids, `servidor-2` → Servidor 2).

8. **El listado de mirrors no puede depender de un selector concreto** (v20): en el log v19
   `webview: botones de servidor=0` aunque los iconos se habían descargado. Ahora la lista se arma
   recorriendo **todos** los elementos y buscando `static/server/<nombre>.` en `src`, `href`,
   `data-src`, `srcset`, `style`…, con respaldo sobre el HTML completo (`<style>` con
   `background:url(...)`), y el recolector deja `window.__slDiag` con el número de elementos e
   iconos vistos para diagnosticar.
9. **El auto-play no debe pulsar los botones de mirror**: `JS_CLICK` los excluye por
   `data-server`/`data-server-btn`/clase; si no, cada vuelta cambiaba el servidor elegido y todo
   salía como el mismo mirror.
10. **La captura de red se anota por servidor** (lo que aparece al pulsar *ese* botón) y admite
    rutas sin extensión (`/stream/…/master`). Si un mirror ya dio su stream no se le vuelve a
    pedir a su extractor, y si el DOM no lo soltó se hace una **sonda** al iframe ajeno cargado
    aparte para escucharle la red.

11. **El `GET` de embed69 no es imprescindible** (v21): Cloudflare a veces devuelve código 0
    (la petición ni llega) y el extractor se rendía ahí. Ahora, si no hay HTML, se salta el
    análisis estático y se va **directo al WebView**, que es el camino que reproduce. Si el fallo
    fue de cabeceras (444/403) se reintenta una vez con UA de navegador; si fue de red, no se
    pierde el tiempo.

12. **La lista de mirrors puede vivir en un shadow root** (v22): el log v21 dio
    `sin botones, "97 el/2 iconos"` — la página tenía 97 elementos y sólo 2 referencias a los
    iconos, aunque el navegador los descargaba. `JS_LISTAR` ahora recorre también los
    `shadowRoot` abiertos y, si aun así no hay nombres, entra `JS_CANDIDATOS`: pulsar por turno
    los botones con aspecto de servidor (clase/id/`data-*`) y luego los botones corrientes, con
    el nombre sacado del host del iframe que monte cada uno (`vidhide` → Vidhide).
13. **Nombres y duplicados**: el nombre sale del host del stream (`morencius` → Earnvids) y se
    deja **un master por carpeta** (`…/master.m3u8` gana a `…/index-v1-a1.m3u8`), así no salen
    dos filas «Embed69» del mismo vídeo.

14. **«6 Servidores» es el botón que abre la lista** (v23): en el log v22 los candidatos eran
    `boton 0…3`, `6 Servidores`, `Servidor`… y cada clic recargaba el mismo player con un token
    nuevo. Ahora, si entre los candidatos aparece algo con «servidor», se pulsa **primero** y se
    vuelve a buscar iconos con la lista desplegada.
15. **Sin repetidos**: la clave de un stream es el identificador del vídeo
    (`…/stream/<token>/<x>/<ts>/<id>/master.m3u8` → `host/<id>`), no la URL, y se corta la
    ronda tras tres clics seguidos sin nada nuevo. La calidad no va en el nombre
    (CloudStream la pinta aparte): `[Latino] Earnvids`, no `… · 720p 720p`.

16. **`player.pelisserieshoy.com` («⭐ Principal») no está muerto** (v24): su `302` a
    google.com es *anti-bot* para clientes que no parecen un navegador. Al detectarlo se abre en
    el WebView y se emiten los streams que pida por red, con el nombre `Principal`.
17. **HLS disfrazado**: algunos mirrors sirven el master como `…/master.txt` o bajo `/hls2/`,
    `/hls3/`. `esHls()` y `streamUtil()` ahora los aceptan (antes se descartaban y el episodio
    quedaba con cero enlaces).

18. **Los mirrors estaban cifrados en la página, no en el DOM** (v25). Con las páginas
    completas del sitio se vio que `embed69.org/f/<id>` trae
    `let dataLink = [{video_language:"LAT", sortedEmbeds:[{servername,link,type}…]}, …SUB…]`;
    cada `link` es `base64(iv + AES-CBC)` y la clave es `SHA-256(LINK_CHALLENGE + LINK_SALT)`,
    constantes ambas de la misma página. Con eso salen **todos** los servidores y su idioma real
    (LAT/SUB) sin pulsar nada: `[Latino] Vidhide`, `[Subtitulada] VOE`,…
19. **Cada mirror publica su `master.m3u8` en un JS empaquetado** (*packer* de Dean Edwards,
    `eval(function(p,a,c,k,e,d)…`). `SoloLatinoCifrado.desempaquetar()` lo resuelve por sustitución
    de diccionario, sin ejecutar el script, y de ahí sale el `.m3u8` de morencius (Earnvids) y de
    hglink/streamwish. Los enlaces directos de morencius terminan en `master.m3u8`/`master.txt`.
20. El DOM de embed69 (`#serverDropdown .dropdown-option` con `./vidhide.ico`) usa **rutas
    relativas**, por eso los selectores `static/server/...` nunca encontraron nada; la lista vive
    además en un desplegable que hay que abrir. Todo eso queda sólo como respaldo.

Servidores vistos en `embed69.org`: morencius.com (Earnvids), vidhide, voe y streamwish.

## Cortesía con el sitio

Todas las peticiones pasan por `SoloLatinoPoliteness` (una a la vez, 650 ms de separación) y la
primera página de cada sección se cachea 10 minutos. El sitio reta con Cloudflare las IPs de
datacenter, así que las pruebas en vivo (`SOLOLATINO_LIVE=true`) hay que lanzarlas desde una IP
residencial o desde el móvil.
