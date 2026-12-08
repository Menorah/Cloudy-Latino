# Cuevana3v: «Enlaces no encontrados»

## Síntoma

Al abrir una película o un episodio, CloudStream mostraba **«Enlaces no encontrados»**.

Las listas, la búsqueda, las fichas y las carátulas funcionaban: solo fallaba el último paso,
`loadLinks`.

## Cómo se diagnosticó

1. Se guardaron desde el navegador el HTML de una película, tres episodios, la ficha de tres series
   y el contenido embebido del reproductor (workflow `cuevana3v-assets.yml`, material en
   `Cuevana3v/probe/material`).
2. Se ejecutó la sonda real en el emulador (`cuevana3v-playback.yml`, run `47879252581`). Resultado
   de partida, muy revelador:

```
home sections=15 empty=[] elapsedMs=1316
PASS coil posters=14
latest ep (…/episodio-6x6) extracted=5 labels=[[Latino] Hyper ×3, [Latino] Nebula ×2]
PASS latest ep (…/episodio-6x6) ([Latino] Hyper) frame and playback
dexter s2e4      extracted=0 labels=[]
movie hunger (Hyper/Nebula) extracted=0 labels=[]
movie matrix     extracted=0 labels=[]
FAIL playback failures: [dexter s2e4 produced no links, movie hunger (Hyper) produced no links, …]
```

Es decir: **un episodio reproducía** y películas y otro episodio no. La diferencia apuntaba al
router de tokens `tungtungsahur.cuevana3v.pro`, que reparte cada `data-server` entre los
reproductores. Los tokens son `?token=<clave><base64 xor>`: el primer carácter elige el prefijo del
servidor y el resto se descifra con una clave XOR.

3. El HTML guardado de `<https://tungtungsahur.cuevana3v.pro/>` mostró la tabla actual:

```js
const servers = {
    0: 'https://lplaygo.com/e/',
    1: 'https://morencius.com/v/',
    3: 'https://vibuxer.com/e/',
};
const key = 'a45f04ce'+'-'+'2394'+'-'+'47c3'+'-'+'b718'+'-'+'0ecd97ce51d6';
```

## Causas (tres, encadenadas)

1. **La clave XOR se leía truncada.** `TUNG_KEY_REGEX` capturaba el primer literal
   (`const key\s*=\s*'([^']+)'`), es decir `a45f04ce` en vez de la clave completa de 36 caracteres
   que el sitio arma concatenando cinco literales. Con 8 caracteres el descifrado devuelve basura
   (`nxeozvxt(0tm` en lugar de `nxeozvxtd6r2`) y la URL resultante no existe.
2. **La tabla de servidores estaba obsoleta y no se refrescaba.** `defaultTungConfig` decía
   `1 → lkhjerbhye3wikhoduh5xiczuvd.lol`, `2 → filemoon`, `3 → vibuxer`, `4 → dood`, mientras que el
   sitio publica `0 → lplaygo`, `1 → morencius`, `3 → vibuxer`. Además
   `refreshTungConfigIfNeeded` solo descargaba la configuración si la clave del token **no** estaba
   en el mapa actual; como `1` y `3` sí estaban (con hosts viejos), nunca se refrescaba.
3. **El refresco envenenaba la sesión.** Cuando aparecía un token de clave `0` (películas), sí se
   descargaba la configuración… pero con la clave truncada del punto 1, y un flag
   `tungRefreshedOnce` impedía volver a intentarlo. Desde ese momento **todos** los tokens se
   descifraban mal: por eso el episodio que iba primero funcionaba (usaba los valores por defecto,
   con la clave completa) y todo lo que venía después devolvía cero enlaces. El «a veces funciona»
   era en realidad «funciona hasta que se refresca la configuración».

## Arreglo (Cuevana3v v4)

1. `parseTungKey`: une **todos** los literales de la asignación de la clave, con lo que se recupera
   `a45f04ce-2394-47c3-b718-0ecd97ce51d6` tal como la usa el navegador.
2. `defaultTungConfig` alineado con el sitio (`0/1/3`) para que, incluso sin red, el caso habitual
   resuelva; `TOKEN_PLAYER_HOSTS` centraliza los hosts de estos reproductores.
3. `currentTungConfig(forceRefresh)`: la configuración se relee cada 10 minutos en vez de una sola
   vez, y `resolveServerUrl` reintenta el descifrado con la configuración recién descargada cuando el
   token falla. Se elimina el flag de «refresco único», que era la fuente del envenenamiento.
4. `decodeTungUrl` valida el id descifrado (`[0-9A-Za-z_-]{2,64}`); si no encaja, se descarta para
   disparar la recarga en lugar de construir una URL muerta.
5. `resolveSingleSource` reconoce los reproductores VidHide por **host** (además del nombre del
   servidor) y deja el parser de VidHide como último recurso cuando `loadExtractor` no devuelve nada.
6. Pruebas JVM con tokens reales del sitio:
   - `token=1D0xQCUpCGxFJBEEL` → `https://morencius.com/v/nxeozvxtd6r2`
   - `token=3CgdAHFcAERxcClRR` → `https://vibuxer.com/e/k3uzg4ryq8gh`
   - `token=0D0RFU0dbDAAbX11e` → `https://lplaygo.com/e/npp5wooe6mng`
   - `parseTungConfig` sobre el fragmento literal del sitio (servidores `0/1/3` y clave completa).

## Verificación real

Run `47880256983` de `cuevana3v-playback.yml` → **`PASS all`**:

```
home sections=15 empty=[] elapsedMs=1080
PASS coil posters=14
PASS latest ep (episodio-6x6) ([Latino] Hyper) frame and playback
PASS dexter s2e4 ([Latino] Hyper) frame and playback
PASS movie hunger (Hyper) ([Latino] Hyper) frame and playback
PASS movie hunger (Nebula) ([Latino] Nebula) frame and playback
PASS movie matrix ([Latino] Hyper) frame and playback
```

Los cuatro objetivos que antes devolvían `extracted=0` (película en Hyper, película en Nebula,
película «Matrix» y `Dexter` S2E4) ahora entregan enlaces y **reproducen** con Media3.

## Notas de la documentación de CloudStream

Del repaso de <https://recloudstream.github.io/csdocs/devs/gettingstarted> y
`/devs/create-your-own-providers/` se aplicó lo que ya anticipa la guía: *«asegúrate de que puedes
scrapear los enlaces de vídeo primero; los enlaces suelen ser la parte más protegida»*. Las capas de
la API siguen el orden `search` → `load` → `loadLinks`, y un `loadLinks` que devuelve `false` o no
emite nada se traduce en el mensaje «Enlaces no encontrados» del reproductor, sin más detalle. Por
eso la comprobación útil es la emisión real de `ExtractorLink` y su reproducción, no el parseo.

## Segunda iteración (v5–v7): fuentes faltantes, enlaces muertos y filas repetidas

Tras la primera beta el usuario reportó tres cosas: faltaban las fuentes de la pestaña
**«Multilenguaje [CC]»**, aparecían enlaces que al abrirlos fallaban con
`ERROR_CODE_IO_BAD_HTTP_STATUS (2004)`, y los servidores **Hyper/Nebula** se repetían varias veces
(«hyper 720p», «hyper 480p», «hyper»).

### Qué era cada cosa

1. **Las filas repetidas no eran servidores duplicados**: cada servidor sirve un master HLS con
   varias resoluciones y `M3u8Helper.generateM3u8` lo partía en un enlace por variante (480p, 720p…).
   Ahora se emite **el master completo** (`ExtractorLinkType.M3U8`) y ExoPlayer elige la variante:
   una sola fila por servidor e idioma, con calidad adaptativa.
2. **Enlaces que aparecían y fallaban**: los embeds devuelven URLs caducadas o con token de un solo
   uso. Antes se emitían sin comprobarlas. Ahora, antes de entregarlas, se hace una petición
   `Range: bytes=0-2048` con su `Referer`/cabeceras y se descartan las que responden 403/404/410
   (`keepReachableLinks`). Si no se puede comprobar (timeout, red), el enlace **se conserva**.
3. **«Multilenguaje [CC]»**: sus hosts son envoltorios, no reproductores. Se añadió
   `extractFromEmbedChain`, que sigue la cadena con el `Referer` correcto:
   `vsembed.ru` → `data-api="/vs_src.php…"` (JSON con `src`) → reproductor VidHide →
   `CuevanaVidHideExtractor`. Con eso **Goldmember** ya aparece y reproduce.

### Estado real de cada host (sondeo `cuevana3v-hosts-probe.yml` + sonda de emulador)

| Pestaña | Servidor | Host | Estado |
| --- | --- | --- | --- |
| Multilenguaje [CC] | Goldmember | `vsembed.ru` → `stellarconductornexus.com` | ✅ recuperado por la cadena de embeds (necesita el `Referer` de vsembed; sin él responde 403) |
| Multilenguaje [CC] | Vimes | `vimeus.net` | ❌ el propio sitio publica un embed que responde **404** |
| Multilenguaje [CC] | Death Star | `vidlink.pro` | ❌ app Next.js con API cifrada (`/api/b/…` devuelve `null`, usa `encryptBlock`) |
| Multilenguaje [CC] | Trinity | `player.videasy.net` | ⚠️ no conecta desde el runner; se intenta por la cadena genérica |
| Multilenguaje [CC] | Mahoutokoro | `vidapi.xyz` → `stream.vidapi.site` | ⚠️ su iframe responde 404 desde el runner; queda la cadena genérica |

### Verificación real

Run `47897947675` de `cuevana3v-playback.yml` → **`PASS all`**, con una sola fila por servidor y el
nuevo servidor Multilenguaje:

```
home sections=15 empty=[] elapsedMs=1097
PASS coil posters=14
multilenguaje links=3 [Latino] Hyper, [Latino] Nebula, [Multilenguaje] Goldmember
latest ep extracted=3 [Latino] Hyper, [Latino] Nebula, [Multilenguaje] Goldmember
PASS latest ep ([Latino] Hyper) frame and playback
dexter s2e4 extracted=3 … PASS frame and playback
movie hunger (Hyper) extracted=5 Hyper, Nebula, Subtitulado×2, Multilenguaje Goldmember … PASS
movie hunger (Nebula) extracted=5 … PASS
movie matrix extracted=3 … PASS
PASS all
```

Antes de esta iteración el mismo objetivo devolvía 7 filas con `Hyper 720p / Hyper 400p / …` y ningún
enlace de Multilenguaje.

## Tercera iteración (v8–v14): servidor Matrix y manifiestos inválidos

### Matrix (`lplaygo.com`): se extrae bien, lo bloquea su CDN

Se resolvió el primer problema. La página de Matrix es un reproductor **LuluStream** con las claves
del objeto **sin comillas** (`sources:[{file:"…/master.m3u8?…"}]`), y el parser solo entendía
`links = {…}` en JSON estricto; además el token usa la clave `0` del router. Ahora el enlace se
obtiene de forma fiable (`resolved=https://lplaygo.com/e/42usk7vxccmx ok=true links=1 Matrix`).

El segundo problema no se puede resolver desde un complemento. El CDN de esos masters
(`*.tnmr.org`) responde **403** a todo cliente que corra en Android, con cualquier cabecera:

| cliente (dentro del emulador) | resultado |
| --- | --- |
| `app.get` de CloudStream (OkHttp) | 403 |
| mismas cabeceras con `Accept-Encoding: identity`, sin cabeceras, con cabeceras de Chrome | 403 |
| reproductor (Media3) | `InvalidResponseCodeException: Response code: 403` |
| socket TLS propio, HTTP/1.1, IPv4 forzada | 403 |
| cliente OpenSSL en el mismo runner (Python) | **200 con `#EXTM3U`** |

Mismo enlace, misma URL con token recién emitido, misma máquina: cambia solo la pila TLS. Es un
bloqueo por huella de cliente (el navegador del usuario usa BoringSSL y sí pasa). Un complemento no
puede cambiar la pila TLS del reproductor, así que **Matrix queda oculto** (`TOKEN_PLAYER_SOURCE_NAMES`
no lo incluye y la comprobación previa lo descarta): mostrarlo solo servía para que el usuario viera
el error 2004.

### «Multilenguaje [CC]»: los embeds no publican ninguna URL reproducible

Ya no aparece ninguno de esos servidores porque no hay nada que extraer, no porque CloudStream no los
soporte:

- `vsembed.ru` responde **403** a cualquier cliente que no sea su propio iframe; cuando responde
  (dentro de la app) delega en `stellarconductornexus.com`, cuya página es una cáscara JS de 10 KB que
  **descifra un sobre de API cifrado en el navegador** (`vsdec.js`): sin ejecutar su JavaScript no hay
  master que sacar.
- `vimeus.net` publica un embed 404; `vidlink.pro` usa la misma idea (`/api/mercury`, `/api/venus`);
  `player.videasy.net` y `vidapi.xyz` no responden desde el runner.

Además se probó a **delegar en el registro de extractores de la propia app**
(`com.lagradost.cloudstream3.utils.loadExtractor`) para `vidlink`, `videasy`, `vidapi`, `vimeus`,
`vsembed` y `stellar`: la app no tiene extractor para ninguno, así que la cadena vuelve a la
extracción propia y termina sin enlaces.

El error `ERROR_CODE_PARSING_MANIFEST_MALFORMED (3002)` ya no puede aparecer: cada enlace `M3U8` se
descarga entero y se descarta si no empieza por `#EXTM3U`, así que nunca se entrega al reproductor un
`.txt` disfrazado de manifiesto.

### Verificación

Run `47953773574` → `PASS all` con `user secretos links=2 [Latino] Hyper, [Latino] Nebula`
(antes de v14 Matrix se listaba y fallaba con 2004). Los enlaces Hyper/Nebula siguen reproduciendo.
