# PelisJuanita · Series Populares: títulos que no cargan (timeout / «requiere verificación»)

Cómo se portan al complemento las dos optimizaciones que hacen que la app oficial abra cualquier
serie al instante.

## El síntoma

En la fila **Series Populares**, títulos como `los-simpson` (`https://pelisjuanita.com/series/ver-serie/los-simpson`)
no cargaban y aparecía uno de estos dos errores:

- `Timed out waiting for 45000 ms` (timeout de `load()`), o
- «PelisJuanita requiere verificación. Abre Ajustes (⚙) del complemento…».

El catálogo, la búsqueda y las películas funcionaban; solo fallaban **las series largas**.

## Diagnóstico en vivo (2026-12-10)

El canal de la app (`/tv/app` con `pj_token`) sirve perfectamente esos títulos; el problema estaba
en cómo el complemento pedía los episodios:

1. `series.php?slug=los-simpson` devuelve el detalle con `temporadas=38` y **sin** lista de
   episodios: hay que pedir cada temporada por separado (`&t=N`). No existe endpoint por lotes
   (probado `t=all`, `t=0`, `t=1-38`, `todas=1`: o 404 o solo la temporada 1).
2. `PelisJuanitaAppApi` **serializaba** todas sus peticiones (mutex `pace` con ≥120 ms de hueco):
   38 temporadas ⇒ 39 peticiones en fila ⇒ **26 s** medidos desde un host con RTT ≈ 400 ms; en
   móvil (RTT mayor, reintentos 429) superaba los 45 s del `loadTimeoutMs`.
3. Al vencer o fallar una temporada, el provider caía al flujo web (HTML), que exige
   `PHPSESSID` de la verificación → mensaje de «requiere verificación».

De las 28 series de las 3 primeras páginas de Series Populares, **8 tienen ≥15 temporadas**
(Los Simpson 38, Ley y Orden: SVU 27, Pokémon 25, Padre de Familia 24, Anatomía según Grey 23,
NCIS 23, Mentes Criminales 19, Filadelfia 17): justo las que se caían.

## Qué hace la app oficial (y se portó al complemento)

| Optimización de la app | Parche en el complemento |
| --- | --- |
| Dispara sus peticiones en paralelo (portada y temporadas); no serializa | `PelisJuanitaAppApi.requestOnce` pasa de mutex con espera de 120 ms a un semáforo de 6 peticiones en vuelo. El provider ya tenía `seasonGate(4)`: ahora sí corre en paralelo. Medido en vivo: Los Simpson (38 temporadas, 39 peticiones) baja de 26 s a 7,3 s |
| Persiste su catálogo: reabrir un título no repite peticiones | Caché de detalle y de cada temporada en memoria **y disco** (`AndroidPelisJuanitaAppCacheStore`, prefs `pelisjuanita_appapi_cache_v1`), TTL 6 h, autolimpieza a 600 entradas. Reabrir la ficha es instantáneo (0-1 peticiones) |
| Pide solo lo que hace falta y entrega en cuanto lo tiene | Presupuesto global de 30 s para la fase de temporadas (`SERIES_SEASONS_BUDGET_MS`): en redes muy lentas se devuelven los episodios ya recogidos y el resto queda cacheado; la próxima apertura la completa |
| Sin límites artificiales | Tope de `temporadas` 40 → 60 (ahora es rápido y cacheado) y `loadTimeoutMs` 45 → 90 s de margen |

El reintento con espera creciente ante HTTP 429 se conserva por si el operador reactivara el corte
de ráfagas (hoy, 32 GET simultáneos devuelven 200).

## Cambios

- `PelisJuanitaAppApi.kt`: semáforo en vuelo; `PelisJuanitaAppCacheStore` +
  `AndroidPelisJuanitaAppCacheStore`; códec puro y testeable
  (`encodeCacheNode`/`decodeCacheNode`); `fetchSeriesDetail` y `fetchSeasonEpisodes` con caché
  (memoria → disco, TTL 6 h); `clearCaches()` también limpia el caché nuevo.
- `PelisJuanitaProvider.kt`: `loadTimeoutMs` 90 s; tope de temporadas 60; `withTimeoutOrNull`
  de 30 s alrededor de la fase de temporadas (devuelve lo recogido en vez de fallar).
- `PelisJuanitaPlugin.kt`: cablea el almacén en disco.
- `build.gradle.kts`: versión 36 → 37.

## Verificación

- Sonda Python (misma lógica del provider) contra el servidor real, flujo parcheado
  (`seasonGate` 4 + 6 en vuelo + caché):

  | Serie | Temporadas | 1ª apertura | 2ª apertura (caché) |
  | --- | --- | --- | --- |
  | los-simpson | 38 (801 episodios) | 39 peticiones, 7,3 s | 0,4 s (revisa solo la T38 no estrenada) |
  | padre-de-familia | 24 (456 episodios) | 25 peticiones, 3,4 s | 0 s, 0 peticiones |
  | pokemon | 25 (1 234 episodios) | 26 peticiones, 3,8 s | 0 s, 0 peticiones |

  Con el código anterior el mismo flujo serializado tardaba 26 s solo con Los Simpson y superaba el
  `loadTimeoutMs` de 45 s en móvil.
- Ráfagas de 8/12/16/24/32 GET simultáneos: **todo 200** (no hay 429).
- Pruebas JVM (`PelisJuanitaAppApiTest`): 14/14 OK, incluidas 4 nuevas del códec de caché
  (empaquetado, arrays vacíos y con episodios, expiración por TTL, payloads corruptos).
- Compilación verificada con kotlinc 2.0.21 + Jackson 2.13.1 + jsoup + coroutines contra stubs
  de la API de CloudStream (`Provider`, `AppApi`, `Plugin`, `Markup`, `Session`, `Preferences`).
- Nueva prueba en vivo de emulador (`PelisJuanitaApiLiveTest.livePopularSeriesWithManySeasonsLoadWithinBudget`,
  `-e live true`): detalle de Los Simpson + 38 temporadas con 4 hilos debe quedar en <20 s con
  ≥300 episodios; habría cazado este bug en CI.
