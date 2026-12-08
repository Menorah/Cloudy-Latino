# Instrucciones para portar los cambios al repositorio

Destino: **https://github.com/Menorah/Cloudy-Latino**
Rama: `arena/a501b4a1-cloudy-latino` · Commit base sobre el que se generaron los cambios:
`7ad81db` («Eliminar la sonda de cabeceras de Matrix…», HEAD de esa rama al momento del análisis).

Alcance del cambio: **solo la carpeta `PelisJuanita/`** — 7 archivos (3 nuevos, 4
modificados). Ningún otro plugin, workflow o archivo raíz se toca, por lo que el `settings.gradle.kts`
no necesita cambios (incluye automáticamente todo directorio con `build.gradle.kts`).

---

## Método A — Reemplazar la carpeta completa (recomendado)

Es la opción más segura porque copia el estado exacto probado (incluye los archivos sin
modificar, por si el upstream divergió en ellos).

```bash
# 1. Clonar el repo en la rama destino
git clone -b arena/a501b4a1-cloudy-latino https://github.com/Menorah/Cloudy-Latino.git
cd Cloudy-Latino

# 2. Reemplazar la carpeta del plugin por la del paquete
#    (DESDE_EL_PAQUETE = carpeta donde descomprimiste este .zip)
rm -rf PelisJuanita
cp -r DESDE_EL_PAQUETE/plugin/PelisJuanita ./PelisJuanita

# 3. Compilar y ejecutar la suite de tests
./gradlew :PelisJuanita:testDebugUnitTest   # 18/18 tests en verde (8 previos + 10 nuevos)
./gradlew :PelisJuanita:makePlugin          # genera PelisJuanita.cs3
```

Notas:
- La carpeta `plugin/PelisJuanita/` del paquete contiene exactamente `build.gradle.kts` +
  `src/`, que es la estructura que usa el repo (ningún plugin del repo lleva
  `AndroidManifest.xml` ni `README.md` en la raíz de su carpeta; el manifest vive en
  `src/main/AndroidManifest.xml`, ya incluido).
- `docs/PLUGIN-README.md` es documentación opcional; puedes commitearla como
  `PelisJuanita/README.md` o descartarla — no afecta a la compilación.

## Método B — Aplicar el parche git

El paquete incluye `parche/cambios-completos.patch` (diff unificado generado con
`git diff` contra `7ad81db`, incluye la creación de los 3 archivos nuevos).

```bash
git clone -b arena/a501b4a1-cloudy-latino https://github.com/Menorah/Cloudy-Latino.git
cd Cloudy-Latino

# Comprobación en seco (no aplica nada)
git apply --check ../parche/cambios-completos.patch

# Aplicar
git apply ../parche/cambios-completos.patch
# Si el upstream avanzó desde 7ad81db y hay rechazos, prueba con 3-way:
git apply -3 ../parche/cambios-completos.patch
```

Genera estos cambios exactos:

```
 PelisJuanita/build.gradle.kts                      |   4 +-
 .../pelisjuanita/PelisJuanitaAppApi.kt             | 564 ++++++++++++++++++++
 .../pelisjuanita/PelisJuanitaPlugin.kt             |   5 +-
 .../pelisjuanita/PelisJuanitaProvider.kt           | 205 +++++++-
 .../pelisjuanita/PelisJuanitaSession.kt           |   4 +-
 .../pelisjuanita/PelisJuanitaSettingsDialog.kt     | 496 ++++++++++++++++++
 .../pelisjuanita/PelisJuanitaAppApiTest.kt         | 110 ++++++
 7 files changed, 1382 insertions(+), 6 deletions(-)
```

## Método C — Copia manual archivo por archivo

Si prefieres controlar exactamente qué entra:

**Archivos NUEVOS** (crear con el contenido de `solo-cambios/nuevos/`):

| Archivo del paquete | Destino en el repo |
|---|---|
| `solo-cambios/nuevos/PelisJuanitaAppApi.kt` | `PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaAppApi.kt` |
| `solo-cambios/nuevos/PelisJuanitaSettingsDialog.kt` | `PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaSettingsDialog.kt` |
| `solo-cambios/nuevos/PelisJuanitaAppApiTest.kt` | `PelisJuanita/src/test/kotlin/com/menorah/pelisjuanita/PelisJuanitaAppApiTest.kt` |

**Archivos MODIFICADOS** (reemplazar con la versión de `solo-cambios/modificados/`):

| Archivo del paquete | Destino en el repo | Cambio |
|---|---|---|
| `modificados/PelisJuanitaProvider.kt` | `PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaProvider.kt` | +205/−6 (integración API) |
| `modificados/PelisJuanitaPlugin.kt` | `PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaPlugin.kt` | cablea la API y el nuevo diálogo |
| `modificados/PelisJuanitaSession.kt` | `PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaSession.kt` | mensaje de error actualizado |
| `modificados/build.gradle.kts` | `PelisJuanita/build.gradle.kts` | `version = 8` → `9` + descripción nueva |

El resto de archivos del plugin (`PelisJuanitaExtractors.kt`, `PelisJuanitaMarkup.kt`,
`PelisJuanitaVerificationDialog.kt`, `PelisJuanitaVidSrcSuExtractor.kt`,
`src/main/AndroidManifest.xml`, tests previos) **no se tocan**.

## Verificación local antes del PR

```bash
./gradlew :PelisJuanita:testDebugUnitTest     # 18/18 en verde
./gradlew :PelisJuanita:makePlugin            # PelisJuanita.cs3
# Prueba en vivo opcional (red):
python3 verificacion/verify_api.py            # seed vigente + catálogo 200 + control negativo 403
```

Instalación de prueba del `.cs3` en CloudStream: Ajustes → Extensiones → (⋮) →
«Instalar desde archivo». Tras instalar, el catálogo debe cargar sin verificación alguna
(modo «Token automático» activo por defecto); el botón ⚙ de Ajustes abre el diálogo
nuevo con «Probar conexión».

## Qué se dispara automáticamente en el repo al hacer push

- **`build.yml` («Compilar extensión»)** — corre en cada push a `main` y `arena/**`;
  ejecuta `:PelisJuanita:testDebugUnitTest` junto al resto de plugins y luego
  `make makePluginsJson`, que compila los `.cs3` y regenera el índice del repositorio.
  Si los 18 tests pasan en local, este workflow pasa.
- **`pelisjuanita-android-test.yml` («Pruebas Android de PelisJuanita»)** — se dispara
  por cambios en `PelisJuanita/**` en ramas `arena/**`; levanta un emulador Android y
  comprueba catálogo, WebView y servidores contra el sitio real.
- **`pelisjuanita-playback.yml`** — pruebas de reproducción contra el sitio real.

Los tests nuevos (`PelisJuanitaAppApiTest.kt`) son de JVM puro (vectores SHA-256,
AES con blob real, defaults) y no tocan la red, así que son estables en CI.

## Checklist para el PR

1. Solo aparecen los 7 archivos listados arriba en el diff.
2. `version = 9` en `PelisJuanita/build.gradle.kts` (bump de versión de la extensión).
3. `authors`, `status` y `tvTypes` de `build.gradle.kts` sin cambios.
4. Tests en verde (`testDebugUnitTest`).
5. Descripción sugerida del PR: *"PelisJuanita: acceso directo vía token de la app
   oficial (API /tv/app) + sección de Ajustes con parámetros del token, AES y
   diagnóstico; verificación web queda como alternativa."*
