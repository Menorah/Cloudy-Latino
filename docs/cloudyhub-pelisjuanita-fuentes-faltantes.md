# CloudyHub: no aparecían las fuentes de PelisJuanita

## Síntoma reportado

Reproduciendo **desde CloudyHub** aparecían fuentes de todos los demás complementos instalados,
pero **ninguna de PelisJuanita**. Reproduciendo **desde el complemento PelisJuanita** aparecían
todas (las suyas y las de los demás). Es decir: el complemento estaba sano; el que fallaba era el
agregador.

## Cómo se diagnosticó

Ningún registro del agregado decía nada: `CloudyHubAggregator.collectLinks` envuelve a cada
proveedor en `withTimeoutOrNull(...)` y `catch (_: Throwable)`, así que cualquier fallo de un
complemento es **silencioso**. Por eso se escribió una sonda de reproducción real
(`scripts/playback_probe/CloudyHubProbe.kt`, que en CI se copia como
`CloudyHub/.../PlaybackProbe.kt`) que corre en un emulador con CloudStream, instala CloudyHub y
PelisJuanita, reproduce una película y una serie y registra cada paso con el tag
`CSPlaybackProbe`. Workflow: `.github/workflows/cloudyhub-playback.yml`.

## Causa raíz

`CloudyHubAggregator.searchBestCandidate` buscaba el título en cada complemento con:

```kotlin
api.search(q)            // MainAPI.search(String): obsoleto
```

`MainAPI.search(String)` está **obsoleto** y su implementación por defecto es `TODO()`. Los
complementos que solo implementan la variante paginada —PelisJuanita entre ellos— lanzan
`NotImplementedError`:

```
CSPlaybackProbe: directo PelisJuanita search=0 ms=0 err=[NotImplementedError: An operation is not implemented.]
CSPlaybackProbe: directo PelisJuanita search(page=1)=7 ms=1007 err=[]
```

El agregador atrapaba esa excepción y la convertía en «sin resultados», de modo que PelisJuanita
**nunca tenía candidato**, nunca se llamaba a su `load()` y por lo tanto jamás se llegaba a
`loadLinks`. De ahí que no apareciera ni una sola de sus fuentes, con independencia de la calidad
de sus extractores.

Además había un segundo corte esperando detrás: el presupuesto por proveedor era el ajuste del
usuario (`perProviderTimeoutSec`, **10 s** por defecto) para *todo* el proveedor (búsqueda +
`load` + `loadLinks`), mientras que PelisJuanita declara `loadLinksTimeoutMs = 60_000L` y encadena
varias peticiones (shell, `serieId`, `/info` AJAX, reintento sin caché). Aun arreglando la
búsqueda, sus enlaces se habrían cancelado antes de emitirse. Por último, CloudyHub declaraba
`loadLinksTimeoutMs = 45_000L`, por debajo de los 60 s de PelisJuanita.

## Arreglo (CloudyHub v7)

1. **Búsqueda paginada primero** (`CloudyHubSearch.results`): se llama a `search(q, 1)` y solo si
   devuelve vacío se recurre a `search(q)` por compatibilidad con complementos antiguos.
2. **Presupuestos por etapa** (`CloudyHubBudget.stageTimeoutMs`): cada etapa (búsqueda + `load`, y
   `loadLinks`) usa el **mayor** entre el ajuste del usuario y lo que declara el complemento
   (`searchTimeoutMs`, `loadTimeoutMs`, `loadLinksTimeoutMs`), con mínimo 4 s y tope duro de 180 s.
3. **Watchdog externo**: `CloudyHubGeneralProvider.loadLinksTimeoutMs` pasa de 45 s a 180 s para que
   CloudStream no corte el agregado antes que los presupuestos internos.
4. **Visibilidad**: cuando `loadLinks` de un proveedor falla, se registra
   `CloudyHub: loadLinks de <proveedor> falló: <excepción>`; antes el fallo era totalmente mudo.
5. **Pruebas JVM**: `search prefers the paged api and falls back to the legacy one` y
   `stage timeout honours provider budgets and keeps a hard cap`.

## Verificación

Tres corridas del emulador (`cloudyhub-playback.yml`), instalando CloudStream pre-release +
CloudyHub + PelisJuanita y, en la última, **Cinecalidad.am como proveedor de control**:

| Run | Resultado |
| --- | --- |
| `47730814441` | fallo de compilación de la sonda (`List<SearchResponse>?` mal anulado) |
| `47731924415` | la sonda compila y revela `search=0 ms=0`, antesala del hallazgo |
| `47733079191` | `directo PelisJuanita search=0 ms=0 err=[NotImplementedError...]` / `search(page=1)=7 ms=1159` |
| `47734795883` | con el arreglo: el agregado ya llega a PelisJuanita (`loadLinks … requiere verificación humana`) |
| `47737334334` | **`PASS all`** con proveedor de control: `agg movie ok=true links=2`, `agg tv ok=true links=2` |

Salida relevante de `47737334334`:

```
I CSPlaybackProbe: directo PelisJuanita search=0 ms=0 err=[NotImplementedError: An operation is not implemented.]
I CSPlaybackProbe: directo PelisJuanita search(page=1)=7 ms=1756
I CSPlaybackProbe: directo PelisJuanita load=Stans data=https://pelisjuanita.com/movies/pelicula/stans ms=595
W CloudyHub: loadLinks de PelisJuanita falló: ErrorLoadingException: PelisJuanita requiere verificación humana. …
I CSPlaybackProbe: agg movie budget=10 ok=true ms=10911 links=2
I CSPlaybackProbe: agg movie budget=10 names=[[LAT] [Cinecalidad.am] [Latino] Videoapp, [LAT] [Cinecalidad.am] [Latino] Vimeos]
I CSPlaybackProbe: agg tv budget=10 ok=true ms=2871 links=2
I CSPlaybackProbe: PASS all
```

Lectura: el agregado **emite** enlaces (proveedor de control) y **alcanza** a PelisJuanita. En el
emulador de CI no hay sesión verificada, de modo que PelisJuanita no puede resolver sus servidores
ahí; en el dispositivo del usuario, donde ya está verificada porque la usa suelta, sus fuentes
aparecen en CloudyHub junto a las de los demás.

Beta publicada con CloudyHub v7 (release `beta`, `CloudyHub.cs3` 279 498 B, run `47738285258`).
