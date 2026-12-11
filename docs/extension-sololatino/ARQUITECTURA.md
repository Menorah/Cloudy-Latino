# Arquitectura: cómo funciona el sitio y la extensión

> **Nota de integración en Cloudy-Latino.** Este documento viene de la carpeta original de la
> extensión. En este repositorio el módulo vive en la raíz (`SoloLatinoProvider/`) y hereda la
> configuración de `build.gradle.kts`; no hace falta `gradlew` propio ni `scripts/libs`. Los comandos
> equivalentes son `./gradlew :SoloLatinoProvider:testDebugUnitTest`, `./gradlew make` y
> `./gradlew makePluginsJson`. El proveedor se llama **SoloLatino 2** para convivir con
> **SoloLatino**, que se mantiene sin cambios.

Este documento describe los mecanismos de sololatino.net tal y como se verificaron en diciembre de 2026 a partir del HTML real del sitio (el `sololatino.zip` aportado, más pruebas en vivo), y cómo la extensión los reproduce.

## 1. Estructura del sitio

| Página | URL | Contenido |
| --- | --- | --- |
| Listados | `/peliculas`, `/series`, `/animes`, `/doramas`, `/genero/<slug>`, `/red/<slug>` | `div.card` con `p.card__title`, `span.card__year`, `img.card__poster`, `.card__rating`; paginación `?page=N` (el salto usa "›") |
| Búsqueda | `/buscar?q=...` (HTML) y `/api/search/suggest?q=...` (JSON) | Sugiere `url/title/poster/year/type` (type `person` = reparto, se descarta) |
| Película | `/pelicula/<slug>` | `h1`, póster `img.w-44`, fondo `.detail-hero__bg`, año/duración en spans, insignia `.rating-badge--imdb`, géneros `a[href*="/genero/"]`, reparto `a[href*="/persona/"] p.text-xs.font-semibold`, relacionados `[id*="scroll-related"]` |
| Serie | `/serie/<slug>` | Igual + `div[data-season-panel="<N>"]` → `a.ep-item` con `p.ep-num` ("E4"), título, sinopsis e `img.ep-thumb` |
| Episodio | `/serie/<slug>/temporada-N/episodio-M` | Botones de servidor por idioma + CSRF `meta[name=csrf-token]` |

### Botones de servidor

Cada página de contenido tiene grupos de idioma (`div[data-lang-group="mx"]`, `"sub"`) con botones:

```html
<button class="server-btn"
        data-player-token="eyJpdiI6..."        <!-- token Laravel cifrado -->
        data-resolved-url="https://player.pelisserieshoy.com/f/tt31710249-2x05?et=v1...."
        data-resolved-type="iframe">⭐ Principal</button>
```

Algunos botones (p. ej. "Servidor 2" en algunas películas) **solo traen el token**: entonces se canjea en `POST /api/player-url`.

### API de tokens (`POST /api/player-url`)

Requisitos verificados:

- Cuerpo **JSON** `{"t": "<token>"}` (JSON y no form-data: los tokens base64 llevan `+`/`=`).
- Cabeceras: `Origin: https://sololatino.net`, `X-CSRF-TOKEN` (meta de la página) o `X-XSRF-TOKEN`, `X-SL-Render`.
- **`X-SL-Render`** = primeros 16 hex de `SHA-256(token + ":" + floor(ms/60000) + ":sololatino_render_shield_2026")` — caduca cada minuto.
- Respuesta: `{"url": "...", "type": "iframe"|"mp4"|"hls"}`.

## 2. Servidor principal: player.pelisserieshoy.com

1. `GET /f/<imdb-id>` (con Referer de sololatino) devuelve una página con:
   - `_t` — token de sesión (32 hex),
   - `_qc` — id de contenido (p. ej. `tt31710249-2x05`),
   - `_qk` — token firmado partido en **4 fragmentos** que se recompone `shards[1]+shards[3]+shards[0]+shards[2]`,
   - `tk` = **FNV-1a 32 bits** de `"<rt>|clk|<_qc>"`.
2. `POST /s.php` (form-urlencoded, con `Origin`/`Referer` del propio player) con los parámetros comunes `tok`, `rt`, `tk`, `ao=https://sololatino.net`:
   - `a=1` → listado de servidores por idioma: `{"langs_s": {"LAT": [["Principal","id1"],...], "SUB": [...]}}` (respaldo: `s`).
   - `a=click&ts=1` → marca la reproducción (opcional).
   - `a=2&v=<id>` → `{"u": "<m3u8/mp4>", "sig": "<firma>", "type": "..."}`.
3. El m3u8 firmado **solo se sirve a través del proxy del player**: `GET /p.php?url=<u>&sig=<sig>`. (Con Referer de sololatino responde 403; el navegador usa como referer la propia página del player, y así lo hace la extensión.)

La extensión implementa el flujo completo en `PlayerPlanSolver` (parseo puro) + `SoloLatinoResolvers.resolvePelisSeriesHoy` (red).

## 3. Servidor 2: embed69.org (Anubis + AES)

1. `GET https://embed69.org/f/<id>` — a veces protegido con **Anubis** (proof of work):
   - la página trae `<script id="anubis_challenge">{"challenge":{"randomData","difficulty","id"}}`.
   - hay que encontrar un nonce tal que `SHA-256(randomData + nonce)` empiece con `difficulty` bits a cero,
   - y validarlo en `/.within.website/x/cmd/anubis/api/pass-challenge?id=...&response=...&nonce=...&redir=...`; la cookie resultante desbloquea la página.
2. La página contiene `let dataLink = [...]` con los servidores por idioma:
   ```json
   [{ "file_id": 131761, "video_language": "SUB",
      "sortedEmbeds": [
        {"servername":"vidhide","link":"<base64 AES>","type":"video"},
        {"servername":"voe","link":"<base64 AES>","type":"video"},
        {"servername":"streamwish","link":"<base64 AES>","type":"video"}], ... }]
   ```
3. **Clave** = `SHA-256(LINK_CHALLENGE + LINK_SALT)` (constantes de la página). El base64 decodificado es `IV (16 bytes) + ciphertext` en **AES-256-CBC**.
4. Los enlaces descifrados apuntan a **dominios rotados** (morencius.com → VidHide, hglink.to → Streamwish, voe.sx → Voe...). Importante: los dominios canónicos (vidhidepro.com, etc.) devuelven **404** para estos archivos; el válido es el rotado (verificado en vivo).

Implementado en `Embed69Solver` (AES + Anubis + mapa de dominios) y `SoloLatinoResolvers.fetchEmbed69`.

## 4. VidHide/Streamwish/Filemoon (JS empaquetado)

Los embeds usan `eval(function(p,a,c,k,e,d){...}('payload',radix,count,'keys'.split('|')))`. Tras desempaquetar aparece:

```js
var links = {
  "hls2": "https://<cdn>/.../master.m3u8?t=...",  // absoluto (CDN con token)
  "hls3": "https://<cdn>/.../master.txt",         // absoluto alternativo
  "hls4": "/stream/<hash>/.../master.m3u8"        // relativo (sesión del navegador)
};
jwplayer("vplayer").setup({sources:[{file:links.hls4||links.hls3||links.hls2, type:"hls"}]});
```

La extensión desempaqueta **sin WebView** y prioriza `hls2`/`hls3` (absolutos, validados en vivo: master m3u8 720p + segmentos `.ts` reales). El unpacker evita regex recursivas (el motor de Java desborda la pila con payloads de 10 KB) resolviendo los separadores por posiciones de cadena.

Implementado en `VidHideUnpacker` + `SoloLatinoResolvers.resolvePackedJs`.

## 5. Cloudflare

`sololatino.net`, `player.pelisserieshoy.com` y `embed69.org` responden 403 "Just a moment..." (reto gestionado) a clientes no navegador. La extensión pasa **todas** las peticiones por el interceptor oficial `CloudflareKiller` (`com.lagradost.cloudstream3.network.CloudflareKiller`):

- si la respuesta viene de Cloudflare con 403/503, abre la URL en un WebView real, espera el paso del reto y reintenta con la cookie `cf_clearance` (guardada por dominio);
- desde la red de un teléfono normal el reto normalmente ni aparece.

## 6. Diseño de la extensión

```
SoloLatinoProvider (MainAPI)
 ├── getMainPage → SoloLatinoParser.parseCards / parseHasNext
 ├── search     → SoloLatinoParser.parseCards → fallback parseSuggest
 ├── load       → SoloLatinoParser.parseDetails + parseEpisodes
 └── loadLinks  → SoloLatinoParser.parseServerButtons
                  ├─ token sin URL → SoloLatinoResolvers.resolvePlayerToken (X-SL-Render: SoloLatinoShield)
                  ├─ pelisserieshoy → PlayerPlanSolver + resolvePelisSeriesHoy (s.php/p.php)
                  ├─ embed69 → Embed69Solver (Anubis + AES) → por cada host:
                  │     ├─ familia VidHide/Streamwish/Filemoon → VidHideUnpacker (m3u8 directo)
                  │     └─ resto (Voe/Dood/...) → extractores internos de la app (loadExtractor)
                  └─ mp4/hls directo → ExtractorLink
```

Las clases de parseo y criptografía **no dependen de CloudStream** (solo Jsoup/org.json/javax.crypto), lo que permite probarlas en la JVM contra HTML real del sitio.
