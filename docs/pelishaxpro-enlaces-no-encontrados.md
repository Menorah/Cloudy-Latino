# PelishaxPro: «Enlaces no encontrados / ERROR_CODE_IO_NETWORK_CONNECTION_FAILED» (v3)

## Síntoma

Al abrir una película o un episodio la app mostraba **«Enlaces no encontrados»** y, al intentar
reproducir, `ERROR_CODE_IO_NETWORK_CONNECTION_FAILED (2001) Source error`.

## Causa raíz (medida en CI)

1. **Los hosts de la ficha están caducados o sirven un shell.**
   - `https://streamwish.to/e/<code>` devuelve **819 B** con título `Loading…` y solo `main.js`
     (sin `eval`/`sources`): no hay player que parsear.
   - `https://vidhidevip.com/v/<code>` devuelve **404**.
2. **El plugin entregaba basura a ExoPlayer.** Cuando el parser no encontraba streams, el último
   recurso (`StreamWishExtractor` de CloudStream) tomaba cualquier URL absoluta de la página: el
   único enlace que quedaba era el beacon de Cloudflare
   (`https://static.cloudflareinsights.com/beacon.min.js/…`), que se emitía como si fuera el vídeo.
   Además `PelishaxHlsHelper.emitHlsSafely` publicaba el candidato **sin verificarlo** cuando la
   petición al playlist fallaba. De ahí el error de red del reproductor.
3. **Un 404 en el primer espejo abortaba la búsqueda.** En `PelishaxVidHideExtractor` un `404/410`
   del host original hacía `break`, así que nunca se probaban los espejos vivos.

## Espejos comprobados (sonda `scripts/pelishaxpro_extract_probe.py`)

| Servidor de la ficha | Resultado | Espejo que funciona |
|---|---|---|
| `streamwish.to/e/<code>` | 819 B, `main.js` | **`streamwish.fun/e/<code>`** (≈16 KB, `eval(function…)` + `sources`) · `medixiru.com` · `playerwish.com` |
| `vidhidevip.com/v/<code>` | 404 | **`vidhidepre.com/v/<code>`** (redirige a `callistanise.com`) · `callistanise.com` · `peytonepre.com` |
| `hlswish.com` | redirige a publicidad (`ww19.hlswish.com`) | descartado |

## Cambios (v3)

- `PelishaxMediaUrl`: filtro de candidatos (hosts de analítica/captcha y extensiones `.js`, `.css`,
  imágenes, fuentes, `.json`, `.html`). `parse()` ya no añade basura y `emitHlsSafely` no emite un
  candidato que no sea media **y** que no se haya verificado con `#EXTM3U`.
- El respaldo a `StreamWishExtractor` de CloudStream solo acepta URLs que parezcan vídeo.
- `REDIRECT_HOSTS` de StreamWish: `streamwish.fun` primero y fuera los espejos muertos.
- `PelishaxVidHideExtractor`: un `404/410` de un espejo ya no corta la lista, y `vidhidepre.com`
  pasa al frente.

## Evidencia

- Sonda de extracción: `PelishaxPro/probe/extract-probe.txt` (workflow «Sonda extracción PelishaxPro»).
- Material del usuario en `PelishaxPro/probe/material/` (fichas y players guardados).
- Prueba unitaria `rejectsAnalyticsScriptsAndKeepsRealStreams`.
- Reproducción real en emulador (workflow «Reproducción real PelishaxPro», run `47724589469`):
  - `movie` → `[StreamWish [Latino], StreamWish [Castellano]]` con
    `s71.primequantdesk.cfd/…/master.txt` y `s71.orbitpackpress.sbs/…/master.txt` → **PASS** ambas.
  - `episode` → `[StreamWish [Latino], Earnvids [Latino] ×2]` con
    `s36.corematrixsync.cfd/…/master.txt` y `2zo6SB3mYz7fApC.acek-cdn.com/hls2/…/index-v1-a2.m3u8`
    → **PASS** las tres → `PASS all`.
