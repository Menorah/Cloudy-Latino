# PelisJuanita · token de API para el complemento de Cloudstream

Paquete de cambios listos para portar a `Menorah/Cloudy-Latino`
(rama base: **`arena/a501b4a1-cloudy-latino`**, commit `7ad81db`, 2026-12-08).

> **Qué resuelve:** hoy el complemento depende de una sesión PHP obtenida resolviendo el captcha
> humano en la WebView (`inicio.php`). Este paquete añade el **canal privado del APK oficial**
> (`/tv/app/*.php` con `pj_token`) y una **sección de configuración** donde el usuario controla
> modo, credenciales y diagnóstico — sin captcha cuando el canal APK funciona.

---

## 1. Contenido del paquete

| Archivo | Destino en el repo | Tipo |
|---|---|---|
| `pelisjuanita-token-api.patch` | — (se aplica en la raíz del repo) | parche unificado git |
| `files/PelisJuanitaApi.kt` | `PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaApi.kt` | **nuevo** |
| `files/PelisJuanitaSettingsScreen.kt` | `PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaSettingsScreen.kt` | **nuevo** |
| `files/PelisJuanitaApiTest.kt` | `PelisJuanita/src/test/kotlin/com/menorah/pelisjuanita/PelisJuanitaApiTest.kt` | **nuevo** |
| `files/PelisJuanitaProvider.kt` | `PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaProvider.kt` | reemplazo completo |
| `files/PelisJuanitaPlugin.kt` | `PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaPlugin.kt` | reemplazo completo |
| `docs/API-TOKEN.md` | — | datos explícitos de la capa de API (referencia) |
| `docs/diagnostico-datos-reales.md` | — | evidencia de validación en vivo |
| `CHECKSUMS.txt` | — | SHA-256 de cada archivo |

El parche contiene exactamente los 5 archivos anteriores (2 modificados + 3 nuevos), 1.670 líneas.
Las versiones se verificaron **idénticas byte a byte** entre el parche aplicado y los archivos de
`files/` (ver `CHECKSUMS.txt`).

---

## 2. Portar los cambios (dos métodos)

### Método A — parche git (recomendado)

```bash
git clone -b arena/a501b4a1-cloudy-latino https://github.com/Menorah/Cloudy-Latino.git
cd Cloudy-Latino

# opcional: crear rama de trabajo
git switch -c feat/pelisjuanita-api-token

# comprobar que aplica sin conflictos
git apply --check --verbose /ruta/pelisjuanita-token-api.patch

# aplicar
git apply /ruta/pelisjuanita-token-api.patch

git status --short
#  M PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaPlugin.kt
#  M PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaProvider.kt
# ?? PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaApi.kt
# ?? PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaSettingsScreen.kt
# ?? PelisJuanita/src/test/kotlin/com/menorah/pelisjuanita/PelisJuanitaApiTest.kt
```

Si prefieres un commit único con mensaje convencional:

```bash
git add -A PelisJuanita/src
git commit -m "feat(pelisjuanita): API del APK con pj_token y panel de ajustes

- PelisJuanitaApi: token sha256(cert:pkg:path:seed:minuto) r1-r4, parsers JSON
  (movies/series/buscar/home) y descifrado AES-128-CBC de servidores
- PelisJuanitaSettingsScreen: modo heredada/auto/apk, credenciales editables,
  diagnostico en vivo, filtro adulto y acceso al captcha web
- Provider: getMainPage/search/load/loadLinks por API con fallback al flujo web
- Tests: 12 casos con blobs reales capturados en vivo"
```

### Método B — copiar archivos

Copia el contenido de `files/` respetando la tabla de destinos de la sección 1
(`PelisJuanitaPlugin.kt` y `PelisJuanitaProvider.kt` se reemplazan completos).

---

## 3. Compilar y probar

Requisitos: JDK 17, Android SDK (compileSdk 35). `local.properties` con `sdk.dir` si no usas
Android Studio. Todo se orquesta desde la raíz del repo.

```bash
# tests unitarios del complemento (12 nuevos + los existentes)
./gradlew :PelisJuanita:test --tests "com.menorah.pelisjuanita.PelisJuanitaApiTest"

# build del plugin (.cs3)
./gradlew :PelisJuanita:assembleDebug
```

Una vez instalado el plugin en Cloudstream: **Complementos → PelisJuanita → ⚙ Ajustes**.

---

## 4. Puesta en marcha de la extensión (3 pasos)

1. **Ajustes → Modo de datos → `auto (APK sin sesión)`**
   (o `apk (siempre)` si quieres forzar la API aunque haya sesión web).
2. Deja **Seed** y **Regla** *en blanco*: el complemento lee `sec_seed`/`sec_rule` de
   `version.php` en cada arranque. El certificado y el package vienen embebidos y correctos.
3. Pulsa **«Guardar y probar»**. Debe mostrar:
   ```
   ✅ Canal APK operativo
   ```

Si aparece `❌ El canal APK rechazó el token`, revisa la sección 3 de `docs/API-TOKEN.md`
(credenciales) o actualiza el certificado si el operador publicó un APK nuevo.

> **Cualquier valor se puede sustituir** desde la propia pantalla: certificado (64 hex), package,
> regla (`r1`…`r4`) y seed. Nada queda escrito en código salvo los valores de fábrica del APK 1.9.

---

## 5. Qué hace el complemento en cada modo

| Modo | `getMainPage` / `search` | `load` (detalle) | `loadLinks` (servidores) |
|---|---|---|---|
| `heredada (web)` | HTML con sesión PHP; fallback `buscar.php` público | HTML (`movieInfo`/`serieInfo`) | HTML + `cargarServidor` |
| `auto (APK sin sesión)` | API JSON si no hay sesión; si hay, web | JSON (`movies.php?slug` / `series.php?slug`) | JSON + **AES descifrado** |
| `apk (siempre)` | API JSON siempre (fallback web si falla) | JSON siempre (fallback web) | JSON + AES (fallback web) |

En todos los casos, si la API responde con error de red/HTTP el provider **cae al flujo
heredado** sin lanzar excepción.

---

## 6. Verificación incluida

- `./gradlew :PelisJuanita:test` → 12 tests nuevos en `PelisJuanitaApiTest`:
  token r1/r2/r3/r4 con vectores conocidos, URL con `app_version`+`pj_token`, parsing de catálogo
  (película/serie/paginación), seed info, episodios, detalle con comillas escapadas, `es_adulto`,
  descifrado de **blob real** (`BYSE`) y de un blob cifrado de formato película (`idioma/calidad`),
  y casos negativos (`parseServers` con basura).
- Validación en vivo (ver `docs/diagnostico-datos-reales.md`): misma lógica en Python desde el
  sandbox contra el servidor real — catálogo (30/pág, 173 pág), detalle, 4 servidores descifrados,
  episodios y secciones de `home.php`.
- Workflow existente `pelisjuanita-android-test.yml`: puede ejecutarse igual; opcionalmente añadir
  un caso de instrumentación que abra los ajustes y pulse «Guardar y probar» (ver `docs/`).

---

## 7. Limitaciones conocidas

- El esquema depende de que el operador mantenga la regla publicada en `version.php`; el código ya
  soporta `r2`/`r3`/`r4` y relee seed/regla en cada arranque.
- `buscar.php` no distingue contenido adulto; el filtro se aprende al abrir cada detalle
  (`es_adulto=1`). Es una limitación del payload, no del complemento.
- `home.php` entrega una sola página por sección (canales, agenda, estrenos); los canales no se
  paginan.
- Los extractores de servidores siguen siendo los del complemento; si un host cambia de dominio,
  se arregla donde siempre (`PelisJuanitaExtractors.kt`).
