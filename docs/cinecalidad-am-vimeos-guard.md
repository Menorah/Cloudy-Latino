# Cinecalidad.am: por qué salía «Enlaces no encontrados» (v7, diciembre 2026)

## Síntoma

Al pulsar un servidor en una película o un episodio, CloudStream mostraba **«Enlaces no
encontrados»**, aunque la ficha sí listaba servidores (`Vimeos`, `Videoapp`).

## Cadena real de resolución

1. La ficha trae las opciones del reproductor en `li.dooplay_player_option[data-option]`. El sitio
   alterna dos formatos y el plugin entiende ambos:
   - directo: `data-option="https://vimeos.net/embed-<code>.html"`
   - envuelto: `data-option="/zopass/?zopass=<base64(url)>&sn=<base64(nombre)>"`
2. `vimeos.net/embed-<code>.html` **ya no entrega el reproductor**: responde 200 con ~1,7 KB,
   título `Loading video`, y un formulario que el sitio autoenvía por JS:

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

   Sin ese POST no hay player que parsear → el extractor devolvía 0 enlaces.
3. El **POST** `application/x-www-form-urlencoded` (con `Referer` del embed y
   `Origin: https://vimeos.net`) devuelve ~10 KB con el player empaquetado y
   `XVSPlaybackGuard.create({ url, credential })`.
4. El CDN (`s14.vimeos.net`, `p4.vimeos.zip`, …) responde **403** al master salvo que viaje la
   cabecera:

   ```
   X-XVS-Playback: <credential>
   ```

   Con ella: `200` y `#EXTM3U` (con `#EXT-X-MEDIA:TYPE=AUDIO` para Español/Inglés).
5. `videoapp.zip/e/movie/<id>` y `/e/tv/<id>/<s>/<e>` sirven un `<iframe>` hacia el **mismo** embed
   de Vimeos con un token `cf`; el plugin lo limpia y delega en el extractor de Vimeos.

## Implementación (v7)

- `CinecalidadAMVimeosParser.playbackGate(html)` lee el formulario y sus campos ocultos.
- `CinecalidadAMVimeosExtractor.openPlaybackGate()` hace el POST (con un segundo envío si el guard
  insiste), y el extractor mantiene el respaldo GET/bare-URL y `pickWorkingVimeosUrl`.
- `guardStream()` y `guardCredential()` leen `XVSPlaybackGuard.create({...})`; `parse` devuelve
  `ParsedVimeos.playbackHeaders` y los enlaces se emiten con `X-XVS-Playback` además de
  `Origin`, `Referer` y UA.
- `loadLinks` deduplica por ruta del master + calidad: Vimeos y Videoapp resuelven el mismo archivo
  y ya no aparecen como dos entradas idénticas.

## Evidencia

- Sondas versionadas: `scripts/cinecalidadam_player_probe.py` (workflow «Sonda player
  Cinecalidad.am») con salida en `CinecalidadAM/probe/player-probe.txt` y cuerpos en
  `CinecalidadAM/probe/bodies/`.
  Resultado: antesala 1695 B → POST 10 372 B → master `403` sin cabecera y `200 #EXTM3U` con
  `X-XVS-Playback`.
- Material del usuario en `CinecalidadAM/probe/material/` (ficha de película, de serie y de
  episodio) y fixtures de prueba `vimeos_guard_interstitial.html`, `vimeos_guard_player.html`,
  `detail_movie_page.html`, `detail_episode_page.html`.
- Reproducción real en emulador (workflow «Reproducción real Cinecalidad.am»): se reproduce
  **cada fuente por separado**. Resultado (run `47714900521`):
  - `movie Voe` (ficha reportada, `/ver-pelicula/el-ultimo-gran-golpe/`):
    `extracted=3 labels=[[Latino] Vimeos, [Latino] Videoapp, [Latino] Voe]` y `PASS` en las tres.
  - `movie`, `episode TMDB`, `Jeffrey Epstein`, `Vivir 100 años`, `Pinky y Cerebro`, `La Niñera`:
    `[Latino] Vimeos` y `[Latino] Videoapp` con `PASS` cada una → `PASS all`.

## Nota

Los archivos de género **DC Comics** y **Marvel** siguen en el menú del sitio pero hoy devuelven 0
títulos; no es un fallo del plugin (los demás géneros cargan 15 cada uno). La sonda de reproducción
tolera hasta dos secciones vacías por ese motivo.
