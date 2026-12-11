# Pruebas realizadas y cómo reproducirlas

> **Nota de integración en Cloudy-Latino.** Este documento viene de la carpeta original de la
> extensión. En este repositorio el módulo vive en la raíz (`SoloLatinoProvider/`) y hereda la
> configuración de `build.gradle.kts`; no hace falta `gradlew` propio ni `scripts/libs`. Los comandos
> equivalentes son `./gradlew :SoloLatinoProvider:testDebugUnitTest`, `./gradlew make` y
> `./gradlew makePluginsJson`. El proveedor se llama **SoloLatino 2** para convivir con
> **SoloLatino**, que se mantiene sin cambios.

## Resumen

| Prueba | Resultado |
| --- | --- |
| Suite JVM (kotlinc + JUnit 4) contra HTML real del sitio | **41/41 OK** |
| Suite Android (`gradlew :SoloLatinoProvider:testDebugUnitTest`) | **41/41 OK** |
| Compilación del plugin (.cs3) contra el API `pre-release` actual | **OK** (SoloLatinoProvider.cs3) |
| Extracción VidHide en vivo (morencius.com) | **OK** — m3u8 master 720p válido + segmentos `.ts` descargados |
| Descifrado AES-256-CBC de embed69.org con HTML real | **OK** — enlaces vidhide/voe/streamwish legibles |
| Criptografía del sitio (X-SL-Render y FNV-1a) contra vectores externos | **OK** |
| Tokens del reproductor pelisserieshoy (`_t`/`_qc`/`_qk`) con HTML real | **OK** |

## 1. Pruebas unitarias (sin dispositivo)

Los fixtures (`src/test/resources/fixtures/`) son **HTML real** de sololatino.net y de sus reproductores (obtenidos del `sololatino.zip` aportado y de una captura en vivo), con todas sus particularidades (estilos de extensiones del navegador incluidos), para garantizar que el parseo es fiel a la realidad.

Cobertura por archivo:

| Archivo | Qué garantiza |
| --- | --- |
| `SoloLatinoParserCardsTest` | 36 tarjetas por listado, título, póster, año (`span.card__year`), valoración (★), tipo por URL (`/pelicula/` vs `/serie/`), 24 tarjetas en géneros/plataformas, paginación "›" |
| `SoloLatinoParserDetailsTest` | Película (Clayface/Spider-Man): título, año, duración "1h 49m", rating 7.5, géneros propios (sin contaminar del pie), póster, fondo TMDB, reparto, relacionados. Serie (Stick): 17 episodios, T1/T2, numeración, miniaturas, sinopsis, "Piloto"/"Sirens in Soft Spikes". Botones de servidor (2 por episodio, lang mx, `data-resolved-url` de pelisserieshoy y embed69, tokens). API de sugerencias: personas filtradas |
| `SoloLatinoShieldTest` | `X-SL-Render` con minuto fijo coincide con SHA-256 calculado externamente; caduca por minuto; FNV-1a con vectores estándar ("", "a", "foobar") |
| `Embed69SolverTest` | `dataLink` real descifra 6 enlaces (LAT+SUB × vidhide/voe/streamwish); morencius.com exacto; normalización de dominios; AES reversible; Anubis detectado y su PoW verificable con SHA-256 externo |
| `VidHideUnpackerTest` | Unpack de la página viva y de la guardada; `hls2` absoluto preferido; `hls4` se absolutiza; sin JS empaquetado devuelve null |
| `PlayerPlanSolverTest` | Plan del player real (`_t`/`_qc`); firma reproducible; listado por `langs_s` y respaldo `s`; resolución `a=2`; URL del proxy con `url` y `sig` codificados; cabeceras POST con Origin correcto |

Ejecución en Android (requiere SDK):

```bash
./gradlew :SoloLatinoProvider:testDebugUnitTest
```

Ejecución standalone en JVM (sin Android; script de referencia):

```bash
kotlinc <fuentes puras> <tests> -cp jsoup:json:kotlin-test:junit:hamcrest -d out
java -cp out:fixtures:jars:... org.junit.runner.JUnitCore com.sololatino.plugin.*
```

## 2. Validación en vivo (red)

Contra los servidores reales, desde la IP del entorno de desarrollo:

- **morencius.com (VidHide)**: `GET /embed/a0o75os10bqe` → 200 → JS empaquetado → desempaquetado → `hls2` (master.m3u8 en CDN acek) → HTTP 200 `#EXTM3U` con variante **1280x720** → sub-playlist 200 OK → segmento `seg-1-v1-a1.ts` **descargado (242 KB de vídeo real)**. La cadena completa de extracción funciona sin navegador.
- **embed69.org / player.pelisserieshoy.com / sololatino.net**: responden 403 con el reto gestionado de Cloudflare a clientes no navegador desde IP de datacenter (comportamiento esperado y verificado también con curl y headers de Chrome completos). Sus flujos internos (`s.php`, `p.php`, `dataLink`, tokens) se validaron contra el HTML real del zip + la lógica del JavaScript del propio player, y en el dispositivo los resuelve `CloudflareKiller` (interceptor oficial de la app).
- **API `/api/search/suggest`**: responde con el reto de Cloudflare desde datacenter; su formato (campos `url/title/poster/year/type`) se extrajo del JS del sitio (`app-*.js`) y está cubierto por pruebas con JSON de ejemplo.

## 3. Compilación

- `./gradlew make` produce `SoloLatinoProvider/build/SoloLatinoProvider.cs3` (ZIP con `manifest.json` + `classes.dex`), compilado contra `com.lagradost:cloudstream3:pre-release` (API Kotlin 2.4.0, la que usa la app 4.9.1).
- El paquete se generó y verificó con éxito en este entorno (ver registro de compilación en `artefactos/`).

## 4. Pruebas funcionales recomendadas en el dispositivo

1. **Home**: al abrir el proveedor deben verse las secciones (Películas, Series, Animes, Doramas, géneros y plataformas) con desplazamiento infinito (probar llegar a la página 2+).
2. **Búsqueda**: buscar "spider" y "stick" → resultados correctos con póster y año.
3. **Detalle de película**: abrir *Clayface* → sinopsis, géneros, rating y relacionados; pulsar reproducir → enlaces "Latino [⭐ Principal]" (HLS del proxy) y "Latino [VidHide]" (m3u8 directo), más los del resto de idiomas/servidores.
4. **Detalle de serie**: abrir *Stick: El swing perfecto* → T1 (10 eps) y T2 (7 eps) con títulos y miniaturas; reproducir S01E01 y S02E05.
5. **Idiomas**: comprobar que los enlaces están etiquetados "Latino"/"Subtitulado" según el grupo del sitio.
6. **Descarga**: CloudStream permite descargar los enlaces M3U8/MP4 que expone la extensión.

## Registro en el móvil (sin `logcat`)

En Android 10+ una app normal **no puede leer el búfer de `logcat` de otra app**
(sólo `adb` desde un PC, o `root`). Por eso un `logcat -d -s SoloLatino2:I`
lanzado en Termux o en un terminal del propio móvil sale **en blanco** aunque la
extensión esté escribiendo.

Desde la versión 3 el plugin escribe su propio registro y lo deja en un fichero
que se puede abrir y compartir sin permisos especiales, en el primer sitio donde
pueda escribir:

1. **`Descargas/sololatino2.log`** (MediaStore, Android 10+, visible en cualquier
   gestor de archivos)
2. `/sdcard/Download/sololatino2.log` (fichero directo, Android ≤ 9)
3. `/sdcard/Android/data/com.lagradost.cloudstream3/files/sololatino2.log`
4. almacenamiento privado de la app

La primera línea del fichero dice la ruta que se está usando y la versión del
plugin. Se reinicia en cada arranque de la app, así que siempre contiene la
última sesión.

### Con `adb` desde un PC (si hace falta `logcat`)

```bash
adb logcat -c
# …reproducir el título en la app…
adb logcat -d -v time -s SoloLatino2:V CloudStream:V AndroidRuntime:E '*:S' > sololatino2.txt
```

El tag de esta extensión es **`SoloLatino2`** (el del plugin original es
`SoloLatino`), así que el filtro correcto *no* es `SoloLatino`.
