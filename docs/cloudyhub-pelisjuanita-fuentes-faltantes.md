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

Con la sonda se comprueba que el agregado ya llega a PelisJuanita:

```
CSPlaybackProbe: agg movie budget=10 ok=false ms=1039 links=0 providers={}
```

(1 s: búsqueda + `load` resueltos; antes eran 2-3 ms porque la búsqueda abortaba al instante). En el
emulador de CI no hay sesión verificada, así que `loadLinks` de PelisJuanita responde
`ErrorLoadingException: PelisJuanita requiere verificación humana`, excepción que ahora sí queda
registrada. En el dispositivo del usuario, con la sesión ya verificada, sus fuentes aparecen en
CloudyHub junto a las de los demás complementos.
