# Resumen de cambios por archivo

Base: rama `arena/a501b4a1-cloudy-latino` del repo **Cloudy-Latino**, commit `7ad81db`.
Total: **7 archivos** — 3 nuevos (+1170 líneas), 4 modificados (+212/−6 líneas).

Objetivo: que el plugin acceda al catálogo igual que la app oficial de Android
(API `/tv/app/` firmada con `pj_token`) en lugar de scrapear la web con captcha, y que
todo lo necesario (token y parámetros) quede editable en **Ajustes del complemento**.

---

## Archivos NUEVOS

### 1. `src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaAppApi.kt` (564 líneas)

Núcleo de la capa API. Contiene:

- `PelisJuanitaAppApiMode` — enum de modos: `AUTO` (Token automático, por defecto),
  `MANUAL` (token pegado a mano), `OFF` (solo web con verificación).
- `PelisJuanitaAppApiConfig` — configuración completa: modo, token manual, `certSha256`,
  `packageName`, `appVersion`, seed/regla manuales, clave/IV AES.
- `PelisJuanitaAppApiStore` — persistencia en `SharedPreferences`
  (`pelisjuanita_appapi_v1`), con `resetToDefaults()`.
- `PelisJuanitaAppApiCore` — **lógica pura testeable en JVM**:
  - `computeToken(seed, rule, payload, certSha256, packageName, minuteEpoch)`:
    implementa `AndroidBridge.getSecurityToken` del APK con las 4 reglas de
    concatenación (`r1`–`r4`) → `sha256_hex(material) + "." + minutoEpoch`.
  - `decryptServers(encoded, aesKey, aesIv)`: doble Base64 + AES-256-CBC
    (PKCS5) → lista de servidores (`url`, `idioma`, `calidad`, `server-name`).
  - `normalizeLanguage(raw)`: normaliza idiomas a Latino/Español/Subtitulado.
- `PelisJuanitaAppApi` — cliente:
  - Cachea seed/regla de `version.php` durante 4 min (mutex); ante un fallo, la petición
    cae al flujo web y el seed se refresca al expirar el TTL o al cambiar Ajustes.
  - `signedUrl(endpoint, payload)`: añade `app_version` y `pj_token` (automático o manual).
  - `fetchJsonText`: detecta challenge de Cloudflare («Just a moment»), HTTP 403
    `Acceso no autorizado` y cuerpo vacío, lanzando `PelisJuanitaAppApiException`
    con mensajes accionables.
  - Endpoints: `fetchMoviesCatalog`, `fetchSeriesCatalog`, `search`,
    `fetchMovieDetail`, `fetchSeriesDetail`, `fetchSeasonEpisodes`,
    `fetchMovieServers`, `fetchEpisodeServers`.
  - `runDiagnostic()`: pasos que alimenta el botón «Probar conexión» de Ajustes
    (version.php → generación de token → movies.php → series.php).
  - Cabeceras: UA de navegador (clave en minúscula para que NiceHttp la respete),
    `Accept`, `Accept-Language`, `Referer`.
  - Constantes por defecto: `DEFAULT_CERT_SHA256`
    (`9381e4d7…aa653d`), `DEFAULT_PACKAGE_NAME` (`com.pelisjuanita.app`),
    `DEFAULT_APP_VERSION` (`9`), `DEFAULT_AES_KEY` (`TuClaveSecretaSuperSeguraParaSer`),
    `DEFAULT_AES_IV` (`1234567890123456`).

### 2. `src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaSettingsDialog.kt` (496 líneas)

Diálogo nativo que sustituye al de solo-verificación como pantalla de ⚙ Ajustes
del complemento. Secciones:

1. **Modo de acceso** (radio buttons): Token automático (app) / Token manual /
   Solo web (verificación), con descripción de cada uno.
2. **Parámetros del token (avanzado)**: SHA-256 del certificado, nombre de paquete,
   `app_version`, seed manual (vacío = automático), regla (auto o r1–r4).
3. **Cifrado de servidores (AES)**: clave (32 bytes) e IV (16 bytes).
4. **Diagnóstico**: botón «Probar conexión» (ejecuta `runDiagnostic()` y muestra el
   resultado paso a paso) y «Restablecer predeterminados».
5. **Sesión web (alternativa)**: «Abrir verificación web» (diálogo clásico) y
   «Borrar sesión web».

UI construida programáticamente (misma técnica que el resto de diálogos del plugin),
«Guardar y cerrar» persiste la configuración y limpia caches del provider.

### 3. `src/test/kotlin/com/menorah/pelisjuanita/PelisJuanitaAppApiTest.kt` (110 líneas)

10 tests unitarios JVM (sin red):

- Vectores de token para `r1`–`r4`, con payload vacío y con payload (SHA-256 exacto).
- Descifrado AES de un blob `servidores` REAL capturado de la API → servidores esperados.
- Validación de longitudes de clave (32) e IV (16) con mensaje de error.
- Mapeo de idiomas (`latino`→Latino, `castellano`→Español, `sub`→Subtitulado…).
- Defaults de `PelisJuanitaAppApiConfig` (modo AUTO + constantes del APK).

---

## Archivos MODIFICADOS

### 4. `src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaProvider.kt` (+205/−6)

- **Constructor**: nuevo parámetro opcional `appApi: PelisJuanitaAppApi? = null`
  (retrocompatible — sin él, comportamiento idéntico al anterior).
- `appApiOrNull()` + `withAppApi { … }`: ejecuta el bloque solo si la API está activa;
  si devuelve null o falla, el código continúa por el flujo web previo.
  **Toda la funcionalidad anterior sigue existiendo como fallback.**
- `getMainPage`: las secciones de películas (`estrenos`, `ultimas-agregadas`,
  `populares`) usan `movies.php?filtro=…` y `Últimas series` usa `series.php`;
  el resto de secciones (géneros, plataformas) mantienen el flujo web.
- `search`: intenta primero `buscar.php?q=…` firmado; fallback web.
- `load`: `buildMovieLoadResponseFromApp` / `buildSeriesLoadResponseFromApp`
  (pósters/fondos TMDB, géneros, reparto, sinopsis, temporadas/episodios con
  `series.php?slug=…&t=N`); si la API falla o está apagada, flujo web.
- `loadLinks`: `resolveAndEmitSources` toma los `servidores` descifrados (película o
  episodio) y los pasa a la cadena de extractores existente (prioridad por
  idioma/servidor, resolución en paralelo) — no se toca la lógica de extracción.

### 5. `src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaPlugin.kt` (+3/−2)

- Construye `PelisJuanitaAppApi(PelisJuanitaAppApiStore(context))` y se lo inyecta al
  provider.
- `openSettings` ahora abre `PelisJuanitaSettingsDialog` (que incluye la verificación
  web clásica como alternativa) en lugar de solo `PelisJuanitaVerificationDialog`.

### 6. `src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaSession.kt` (+2 líneas)

- `VERIFICATION_REQUIRED_MESSAGE` actualizado: menciona que el modo «Token automático»
  no requiere captcha y que la verificación web queda como alternativa.

### 7. `build.gradle.kts` (+2/−2)

- `version = 8` → `version = 9` (bump de la extensión; coincide con el versionCode
  de la API que usa).
- `description` actualizada: antes «Requiere completar verificación humana…», ahora
  «Por defecto usa el token de la app oficial (sin verificación); verificación web
  opcional en Ajustes».
- `authors`, `status`, `tvTypes`: sin cambios.

---

## Compatibilidad y riesgos

- **Retrocompatible**: el parámetro `appApi` es opcional y todo el flujo web previo
  sigue intacto; con `mode = OFF` el plugin se comporta exactamente como la versión 8.
- **Sin verificación humana**: con el modo por defecto el usuario no pasa por captcha.
- Si el operador cambia el esquema (cert nuevo, regla, clave AES), se corrige desde
  Ajustes sin recompilar; los tests con vectores fijos siguen validando el algoritmo.
- Los datos explícitos de la capa API (endpoints, algoritmo del token, constantes,
  AES, cabeceras) están documentados en `docs/API-CAPA-TOKEN.md`.
