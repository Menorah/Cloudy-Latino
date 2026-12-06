# AllCalidad: por qué salía «Enlaces no encontrados» y qué exige Vimeos

Documento de referencia del arreglo de la versión 4 del plugin `AllCalidad`
(diciembre 2026). Sustituye a la hipótesis anterior («el sitio cambió el HTML del player»).

## Síntoma

Al abrir una película o un episodio, CloudStream mostraba **«Enlaces no encontrados»**, aunque la
API del sitio sí devolvía embeds (`vimeos.net`, `videoapp.zip`, `voe.sx`).

## Cadena real de resolución

1. `loadLinks` pide `player` a la API del sitio y obtiene los embeds.
2. `https://vimeos.net/embed-<code>.html` **no entrega el reproductor en el primer GET**: responde
   `200` con 2055 bytes, título `Loading video` y un formulario que el propio sitio autoenvía por JS:

   ```html
   <form id="playback" method="post" action="/embed-<code>.html">
     <input type="hidden" name="op" value="embed">
     <input type="hidden" name="file_code" value="<code>">
     <input type="hidden" name="pg_challenge" value="pg1.…">
     <input type="hidden" name="pg_credential" value="<hex 64>">
     <input type="hidden" name="pg_context" value="<base64 con referrer>">
     <input type="hidden" name="pg_retry_ticket" value="r1.…">
   </form>
   ```

   Es una **antesala** (`playback gate`): sin ese POST no existe player que parsear, y de ahí el
   «Enlaces no encontrados».
3. El **POST** `application/x-www-form-urlencoded` con `Referer` = URL del embed y
   `Origin` = `https://vimeos.net` devuelve 10 580 bytes con el player ya empaquetado (Dean Edwards)
   y un objeto `XVSPlaybackGuard.create({...})` que publica `url` (master HLS) y `credential`.
4. El CDN de los segmentos (`s14.vimeos.net`, `p4.vimeos.zip`, …) **rechaza con 403** cualquier
   petición al master si no viaja la cabecera que el guard usa:

   ```
   X-XVS-Playback: <credential>
   ```

   Comprobado con sonda: sin la cabecera (o con `x-xvs-credential`, `Authorization`, cookies o
   parámetros en la URL) → `403`; con `X-XVS-Playback` → `200` y `#EXTM3U`.
   El propio JS del player lo hace así (`74`/`CORS` preflight con
   `Access-Control-Request-Headers: x-xvs-playback`), y es lo que se ve al interceptar la petición
   real desde un WebView.

## Implementación en el plugin

- `AllCalidadVimeosParser.playbackGate(html)` lee el formulario y sus campos ocultos.
- `AllCalidadVimeosExtractor.extract` hace GET → si hay formulario, **POST** con los campos
  (`Origin`, `Referer`, `Content-Type`) y, si el guard vuelve a pedirlo, un segundo envío. Se
  mantiene el respaldo por GET/bare-URL y `pickWorkingMirror`.
- `AllCalidadVimeosParser.guardCredential(html)` extrae `credential` del guard; `parse` lo devuelve
  en `Parsed.playbackHeaders` y `emitAllCalidadStreams` lo publica como cabecera `X-XVS-Playback`
  del `ExtractorLink` (junto con `Origin`, `Referer` y UA).
- `AllCalidadVideoappExtractor` se beneficia igual: quita el token `cf` y delega en Vimeos.

## Evidencia

- Antesala (2055 B) y respuesta del POST (10 580 B) guardadas en
  `AllCalidad/probe/vimeos_net__embed-*.html` y `…__post.html`.
- Pruebas unitarias: `AllCalidadEmbedPagesTest.readsVimeosPlaybackGateForm`,
  `parsesVimeosPlaybackGuardResponse` y `carriesVimeosPlaybackCredential` (fixtures
  `vimeos_guard_interstitial.html` y `vimeos_guard_player.html`).
- Sonda de cabeceras: `scripts/allcalidad_vimeos_guard_probe.py` (workflow
  «Sonda guard Vimeos (AllCalidad)»), salida en `AllCalidad/probe/vimeos-guard.txt`.
- Prueba de reproducción real en emulador (workflow «Reproducción real AllCalidad»):
  `PASS all` con película (Vimeos + Videoapp), serie y anime, `frame and playback`, y
  `replay status=200 exthls=true` para el master.

## Notas para futuros servidores

`voe.sx` no resolvió desde el runner (conexión rechazada), así que el plugin no lo exige. Si vuelve
a cambiar el guard, el patrón a buscar es: formulario con `pg_challenge`/`pg_credential` +
`XVSPlaybackGuard.create({ url, credential })` + cabecera `X-XVS-Playback`.
