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
