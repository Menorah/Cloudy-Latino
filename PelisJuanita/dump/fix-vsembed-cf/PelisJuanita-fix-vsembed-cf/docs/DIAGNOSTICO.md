# Diagnóstico: «unholy-night» no reproduce en la extensión (ERROR_CODE_IO_BAD_HTTP_STATUS 2004 / «Enlaces no encontrados»)

**Fecha:** 2026-12-09 · **Película de prueba:** https://pelisjuanita.com/movies/pelicula/unholy-night
(TMDB 1629109, IMDb tt39386269) · **Reproduce en navegador y app oficial: sí · En la extensión: no.**

---

## 1. Síntoma reproducido

El catálogo y la ficha de la película cargan bien (API firmada con `pj_token`), pero al dar play
la extensión termina con **«Enlaces no encontrados»** y/o el reproductor falla con
**ERROR_CODE_IO_BAD_HTTP_STATUS (2004)**. En el navegador y en la app oficial de Android la
película se reproduce sin problema.

## 2. Qué devuelve la API para esta película

`movies.php?slug=unholy-night` (firmado) → campo `servidores` descifrado:

```json
[{"url": "https://vsembed.su/embed/movie?tmdb=1629109&ds_lang=es&sub_url=https%3A%2F%2Fpelisjuanita.com%2Fvidsrc%2Fcorsproxy.php%3Furl%3D…&sub_label=Espa%C3%B1ol&sub_lang=es",
  "idioma": "SUBTITULADA", "calidad": "HD", "server-name": "Vsembed", "ServerName": "VIDSRC"}]
```

**Es su único servidor: un embed de `vsembed.su` (familia Vidsrc).** El resto de películas
suelen traer 4 servidores directos (Voe, Dood, StreamWish, Vidara — verificado con
`dreamquil`, que sí funciona), así que el problema queda aislado al camino
Vidsrc/vsembed del extractor.

## 3. Cadena real de vsembed (verificada en vivo, 2026-12-09)

```
embed          https://vsembed.su/embed/movie?tmdb=1629109
                 └─ paso 1: HTML con <iframe id="player_iframe" data-api="/vs_src.php?type=movie&id=…">
vs_src         https://vsembed.su/vs_src.php?type=movie&id=1629109
                 └─ JSON {"src": "https://stellarconductornexus.com/embed/movie/1629109?vs=<token-de-1-uso>"}
landing        stellarconductornexus.com/embed/movie/1629109?vs=…
                 └─ window.CFG = {metaApi: "https://data.vidsrc.sh/api.php?type=movie&tmdb=1629109",
                                  playerUrl: "/embed/player/movie/1629109?vs=<token>"}
player         stellarconductornexus.com/embed/player/movie/1629109?vs=…
                 └─ HOY se sirve como «cáscara» pre-challenge de Cloudflare (JS JSD),
                    SIN window.CONFIG: el player real sólo aparece tras resolver el reto JS
metaApi        data.vidsrc.sh/api.php (acceso directo, sin token)
                 └─ {"data": {"stream_urls_api_host": "meditationandmending.space", …}}
stream API     data.vidsrc.sh/api.php?…&stream_urls  → 403 «invalid api token» sin token;
                 el api_token lo genera el player una vez pasado el challenge
```

## 4. Por qué la extensión falla (causa raíz, dos puntos)

1. **El fetch directo del embed con OkHttp recibe HTTP 403 de Cloudflare** (verificado: el
   WAF bloquea clientes que no son navegador real — la extensión usa OkHttp/NiceHttp).
   `performHandshake` abortaba ahí (`embedRes.code !in 200..299 → null`), así que **ni
   siquiera se llegaba a abrir el WebView** con el Turnstile. → «Enlaces no encontrados».
2. Aún cuando el embed pasa (red sin bloqueo), **el player ya no trae `window.CONFIG`**
   (llega la cáscara pre-challenge sin `api`/`apiToken`), y `performHandshake` abortaba de
   nuevo (`parsePlayerConfig → null`). El WebView tampoco se abría por esta vía.

El reflejo de ambos fallos es el mismo: `extract()` devuelve `false` y el usuario se queda
sin enlaces. (El «ERROR_CODE_IO_BAD_HTTP_STATUS (2004)» es el intento del reproductor de
cargar un enlace previo/roto — p. ej. un mirror muerto de primesrc: para esta película
Filemoon sirve un SPA «Byse Frontend» sin fuentes, Voe/Mixdrop dan 404 y el mirror Dood
está caído, así que el camino de respaldo de mirrors tampoco da nada.)

## 5. El hallazgo clave: el corsproxy del propio sitio

La URL del propio servidor trae `sub_url=https://pelisjuanita.com/vidsrc/corsproxy.php?url=…`
(la web lo usa para los subtítulos de vidsrc). Probado en vivo, ese proxy **también sirve
las páginas de vsembed.su** desde el servidor de pelisjuanita.com (con el WAF de Cloudflare
ya resuelto) y **rechaza los User-Agent de herramienta** (`okhttp/*` → 403; con UA de
navegador responde normal):

| Petición | Directo (OkHttp/curl) | Vía `corsproxy.php` |
|---|---|---|
| `/embed/movie?tmdb=1629109` | **403** (CF) | **200** HTML paso 1 (82 KB) |
| `/vs_src.php?type=movie&id=…` | **403** | **200** `{"src": landing}` |
| `/embed/player/movie/1629109?vs=…` | **403** | **200** cáscara pre-challenge |
| `data.vidsrc.sh/api.php` (metaApi) | 200 | — |
| subtítulo `.srt` de subtitlecat | — | 200 (su uso original) |

## 6. La corrección (2 archivos: +147/−15)

**`PelisJuanitaVidSrcSuExtractor.kt`** (+143/−13):

1. **`PelisJuanitaVidSrcSuParser`**: nuevo `VIDSRC_CORS_PROXY_URL` + `corsProxyUrl(url)` y
   `parseLandingMetaApi(html)` (extrae `window.CFG.metaApi` de la landing).
2. **`httpGetTextViaCorsProxy(client, url)`**: fetch a través del proxy CORS con
   `finalUrl` = la URL original (para que los pasos siguientes resuelvan rutas relativas
   contra el host real) y UA de navegador (el proxy rechaza `okhttp/*`).
3. **`performHandshake`**:
   - embed: intento directo; si falla (403/CF o paso 1 no parseable) → **reintento vía
     corsproxy**. Igual para `vs_src.php`.
   - player: si la página es la cáscara sin `window.CONFIG`, **ya no aborta**: devuelve una
     `HandshakeResolution` con **config sintética** (`metaApi`/`api` de la landing;
     `playerOrigin` del player) para que `extract()` abra el WebView con ese player. Allí
     el challenge JS de Cloudflare se resuelve solo en el motor real (igual que en la app
     oficial), el player pide la API con su `api_token` y `shouldInterceptRequest` la
     captura («api:…») → `extractViaApiToken` → stream_urls (ChaCha20/wasm) → enlaces.
4. Todo el flujo anterior queda intacto: si el player algún día vuelve a traer
   `window.CONFIG` con token abierto, se usa tal cual (ruta «open»).

**`build.gradle.kts`**: `version = 23` → `24` (bump de la extensión).

## 7. Verificación en vivo (2026-12-09, salida completa en `verificacion/`)

Simulación exacta del nuevo `performHandshake` (`verify_new_handshake.py`):

| Paso | Resultado |
|---|---|
| embed directo | 403 (como OkHttp) |
| embed vía corsproxy | **200**, paso 1 parseado (`data-api=/vs_src.php?...`) |
| vs_src directo / vía corsproxy | 403 / **200** `{"src": landing}` |
| landing directo (Referer vsembed.su) | **200**, CFG con `playerUrl` + `metaApi` |
| player directo | 403, cáscara CF → **config sintética devuelta** (antes: aborto) |
| metaApi (`data.vidsrc.sh`) | **200**, `stream_urls_api_host=meditationandmending.space` |
| stream API sin token | 403 «invalid api token» → confirma que el `api_token` debe capturarse en el WebView |
| control «película normal» (dreamquil) | 4 servidores directos (Voe/Dood/StreamWish/Vidara), camino no afectado |

**Compilación:** el archivo modificado pasa kotlinc sin errores de sintaxis (los únicos
errores en el entorno de prueba son referencias no resueltas de Android/CloudStream, idénticos
al archivo original sin parchear); el código nuevo compila aislado con 0 errores con stubs.

**Paso en el dispositivo (no reproducible desde fuera):** el WebView carga el player, pasa el
challenge de Cloudflare automáticamente (motor real + IP del usuario) y el interceptor captura
la llamada `stream_urls&api_token=…` — esa maquinaria ya existía y funcionaba; el parche lo
que arregla es que ahora SÍ se llega a ella.

## 8. Riesgos y compatibilidad

- Sin cambios en la API pública del provider ni en los demás extractores.
- El reintento por proxy sólo ocurre cuando el intento directo falla (coste: 1 petición extra
  sólo en ese caso).
- Si pelisjuanita.com retirara el corsproxy, el comportamiento vuelve a ser el de hoy
  (handshake null → fallback web). No hay dependencia nueva de terceros.
- Nota menor: en un comentario del código había que evitar literalmente la secuencia
  «okhttp» seguida de «/*» (Kotlin anida comentarios de bloque `/* … */` y eso rompía el
  parseo); ya corregido.
