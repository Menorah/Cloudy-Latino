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

## Cortesía con el sitio

Todas las peticiones pasan por `SoloLatinoPoliteness` (una a la vez, 650 ms de separación) y la
primera página de cada sección se cachea 10 minutos. El sitio reta con Cloudflare las IPs de
datacenter, así que las pruebas en vivo (`SOLOLATINO_LIVE=true`) hay que lanzarlas desde una IP
residencial o desde el móvil.
