# PelisJuanita · sección de configuración del token en el plugin de Cloudstream

Cambios aplicados en la copia local `~/cloudy` (rama `arena/a501b4a1-cloudy-latino` del repo
[Menorah/Cloudy-Latino](https://github.com/Menorah/Cloudy-Latino)). Listos para copiar al worktree
y abrir PR.

## Qué añade

1. **Pantalla de ajustes completa** (`PelisJuanitaSettingsScreen.kt`) accesible desde
   *Complementos → PelisJuanita → ⚙ Ajustes* (`Plugin.openSettings`):
   - **Modo de datos**: `heredada (web)` · `auto (APK sin sesión)` · `apk (siempre)`
   - **Credenciales del token** editables: certificado SHA-256, package, regla (`r1/r2/r3/r4`), seed
   - **Vista del `pj_token` del minuto actual** (informativa, se recalcula solo)
   - **Diagnóstico en vivo**: `version.php` (sec_rule/sec_seed vigentes) + `movies.php` (prueba de token)
   - **Filtro de contenido adulto** (`es_adulto=1`)
   - Botones de *Verificar captcha* / *Borrar sesión* (flujo web existente)
2. **Capa de API APK** (`PelisJuanitaApi.kt`):
   - `makeToken(config, path)` reproduce `AndroidBridge.getSecurityToken` (r1...r4)
   - `buildUrl()` agrega `app_version=9` + `pj_token` a cada endpoint
   - Parsers para `movies.php`, `series.php`, `buscar.php`, `home.php` (JSON)
   - **Descifrado de `servidores`** (doble base64 → AES-128-CBC con clave/IV del bundle del APK)
3. **Provider** (`PelisJuanitaProvider.kt`):
   - `getMainPage` usa API cuando aplica, con fallback al flujo web
   - `search` aplica el filtro de adultos
   - `load` de película/serie desde JSON (sin HTML)
   - `loadLinks` descifra `servidores` y los resuelve con los extractores ya registrados
   - Nueva fila **"Estrenos (APK)"** (orden=estrenos, hasta 22 650 títulos)
4. **Tests** (`PelisJuanitaApiTest.kt`): 11 casos — token r1-r4, parsing de catálogo/detalle/
   episodios/home y descifrado con **blobs reales** capturados en vivo.

## Compatibilidad

- `assets/public` no cambia: la entrada de ajustes sigue viviendo en `Plugin.openSettings`.
- El modo por defecto es `heredada`: el comportamiento actual no cambia salvo que el usuario
  elija `auto`/`apk` en Ajustes.
- No se toca la sesión de cookies ni el navegador de verificación.

## Constantes embebidas (del APK v1.9)

| Dato | Valor |
|---|---|
| Certificado SHA-256 | `9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d` |
| Package | `com.pelisjuanita.app` |
| Seed por defecto | `pj_sec_seed_2026_init` (el vigente llega de `version.php`) |
| Clave AES servidores | `TuClaveSecretaSuperSeguraParaServidores2026!#`[:32] |
| IV servidores | `1234567890123456` |

Todo editable desde Ajustes: si el operador rota la APK, solo hay que pegar el nuevo
certificado/seed (o dejar la seed en blanco para leerla de `version.php`).

## Validación local

La lógica pura se probó en vivo desde este sandbox (Python, mismo algoritmo):
catálogo (30 títulos/página, 173 páginas), detalle con `es_adulto`, 4 servidores descifrados
(`VOE`, `DOOD`, ...), episodios y secciones de `home.php`.

⚠️ No compilé Gradle aquí: el sandbox no tiene Android SDK y el plugin de Gradle de Cloudstream
se resuelve por JitPack. Para verificar antes del PR:

```bash
./gradlew :PelisJuanita:test            # tests unitarios (11 nuevos)
./gradlew :PelisJuanita:assembleDebug   # build del plugin
```

Los workflows del repo (`pelisjuanita-android-test.yml`) corren en un emulador API 29; ahí se
puede añadir una prueba que abra los ajustes y pulse «Guardar y probar».

## Riesgos / límites

- El token depende de que el operador mantenga la regla `r1` y la seed publicada; el código
  soporta r2-r4 y lee `sec_rule`/`sec_seed` de `version.php` en cada arranque.
- El filtro de adultos no suprime en `buscar.php` hasta que se conozca el slug (se aprende al
  abrir el detalle); es una limitación del payload de búsqueda, no del plugin.
- `home.php` solo aporta la primera página de cada sección (canales/agenda); no se paginan canales.
