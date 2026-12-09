# Fix PelisJuanita: películas con único servidor vsembed.su no reproducen («Enlaces no encontrados» / 2004)

> **Rama base:** `main` (commit `2677028`) · **Bump de extensión:** `version = 23` → `24`
> **Alcance:** 2 archivos — `PelisJuanitaVidSrcSuExtractor.kt` (+143/−13), `build.gradle.kts` (+1/−1).
> Película de referencia: `unholy-night` (https://pelisjuanita.com/movies/pelicula/unholy-night) — reproduce en navegador y en la app oficial, no en la extensión.

---

## Problema

Las películas cuyo único servidor es el embed de **vsembed.su** (familia Vidsrc) — p. ej. `unholy-night` — no dan enlaces en la extensión («Enlaces no encontrados»), mientras que la web y la app oficial de Android las reproducen sin problema. Las películas con servidores directos (Voe/Dood/StreamWish/Vidara) funcionan con normalidad.

## Causa raíz (verificada en vivo, 2026-12-09)

Dos puntos de fallo en `performHandshake`:

1. **Cloudflare responde HTTP 403 al fetch directo del embed hecho con OkHttp** (el WAF de `vsembed.su` bloquea a los clientes que no son navegador real). El handshake abortaba en su primera petición → `extract()` devolvía `false` **sin llegar a abrir siquiera el WebView** con el reto.
2. Aunque el embed pase, **el player de vidsrc ya no sirve `window.CONFIG`**: hoy `/embed/player/…` devuelve una «cáscara» pre-challenge (JS JSD de Cloudflare sin `api`/`apiToken`). `parsePlayerConfig` devolvía `null` y el handshake volvía a abortar → de nuevo sin WebView → sin enlaces.

El camino de respaldo de mirrors (primesrc) tampoco ayuda en estos casos: para `unholy-night` Filemoon sirve un SPA «Byse Frontend» sin fuentes, Voe/Mixdrop responden 404 y el mirror Dood está caído.

## Solución

El propio sitio expone un **proxy CORS** (`https://pelisjuanita.com/vidsrc/corsproxy.php?url=…`) que ya usa la web para los subtítulos de vidsrc. Verificado en vivo: ese proxy también sirve las páginas de `vsembed.su` desde el servidor de pelisjuanita.com con el WAF ya resuelto (y rechaza User-Agent de herramienta, por lo que se le envía uno de navegador).

1. **`PelisJuanitaVidSrcSuParser`**: `VIDSRC_CORS_PROXY_URL` + `corsProxyUrl(url)` y `parseLandingMetaApi(html)` (extrae `window.CFG.metaApi`).
2. **`httpGetTextViaCorsProxy(...)`**: fetch vía el proxy, devolviendo `finalUrl` = URL original (para resolver rutas relativas contra el host real).
3. **`performHandshake`**:
   - embed y `vs_src.php`: intento directo y, si Cloudflare lo bloquea (403/paso 1 no parseable), **reintento vía corsproxy**.
   - player: si llega la cáscara sin `window.CONFIG`, **ya no se aborta** — se devuelve una resolución con **config sintética** (`metaApi`/`api` de la landing de `data.vidsrc.sh`) para que `extract()` abra el WebView con el player. Allí el challenge JS pasa solo en el motor real (igual que la app oficial), el player llama a la API con su `api_token` y el interceptor ya existente (`shouldInterceptRequest`) lo captura → `extractViaApiToken` → `stream_urls` (descifrado ChaCha20/wasm ya implementado) → enlaces.
4. Si el player vuelve a servir `window.CONFIG` con token abierto, se usa tal cual (ruta actual intacta).

## Verificación

- **Cadena completa simulada en vivo** (`verificacion/verificacion-2026-12-09.txt`, reproducible con `verificacion/verify_new_handshake.py`): embed directo 403 → vía proxy **200** con paso 1 parseado; `vs_src` directo 403 → vía proxy **200** con landing; landing **200** (`playerUrl` + `metaApi`); player cáscara → **config sintética devuelta** (antes: aborto); `metaApi` **200** (`stream_urls_api_host=meditationandmending.space`); API sin token 403 «invalid api token» (confirma que el token se captura en el WebView).
- **Control de no-regresión**: `dreamquil` (película con servidores directos) sigue devolviendo sus 4 servidores (Voe/Dood/StreamWish/Vidara); el cambio sólo añade reintentos cuando el intento directo falla.
- **Compilación**: 0 errores de sintaxis en kotlinc para el archivo modificado; el código nuevo compila aislado con 0 errores.

## Cambios por archivo

- `src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaVidSrcSuExtractor.kt` (+143/−13): proxy CORS + config sintética + reintentos (detalles arriba).
- `build.gradle.kts` (+1/−1): `version = 24`.

## Riesgos

- Bajo: no se toca la API pública del provider ni otros extractores; el reintento por proxy sólo ocurre cuando el directo falla; si pelisjuanita.com retirara el corsproxy, el comportamiento vuelve al actual (fallback web).
