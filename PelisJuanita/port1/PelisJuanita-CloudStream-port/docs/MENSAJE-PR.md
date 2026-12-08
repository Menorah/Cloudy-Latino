# PelisJuanita: API de la app oficial (pj_token) + Ajustes del complemento — sin captcha

> **Rama base:** `arena/a501b4a1-cloudy-latino` (commit `7ad81db`)
> **Bump de extensión:** `version = 8` → `9` (coincide con el `versionCode` de la API que consume)
> **Alcance:** 7 archivos — 3 nuevos (+1170 líneas), 4 modificados (+212/−6). Diff completo en `parche/cambios-completos.patch` del paquete adjunto.

---

## Resumen

El plugin **PelisJuanita** pasa de scrapear la web (que exige completar una verificación humana/captcha en cada sesión) a **replicar a la app oficial de Android**: consume la API JSON interna `/tv/app/*.php` firmada con `pj_token`, un token calculado en el cliente con las constantes de firma del APK oficial. Resultado: catálogo, búsqueda, detalles y servidores **sin pasar por ningún desafío antibot**, y una nueva sección de **Ajustes del complemento** donde se puede configurar todo el token y sus parámetros sin recompilar.

El flujo web anterior (con su verificación) se conserva **íntegro como respaldo**: si la API falla o el usuario elige «Solo web», el plugin se comporta exactamente como la versión 8.

## Motivación

| | Antes (v8) | Ahora (v9) |
|---|---|---|
| Acceso al catálogo | Scrapeo HTML de la web | API JSON firmada con `pj_token` |
| Verificación antibot | Captcha manual en Ajustes | Ninguna (modo por defecto) |
| Búsquedas / detalles | Parseo parcial del HTML | JSON estructurado (`buscar.php`, `series.php`) |
| Configuración | Solo diálogo de verificación web | Ajustes completos: modo, token, cert, seed, regla, AES, diagnóstico |

La ingeniería inversa del APK oficial (`com.pelisjuanita.app`, versionCode 9 / versionName 1.9) mostró que la app móvil nunca resuelve el captcha: firma cada petición con un token derivado de su certificado de firma más un seed que rota desde el endpoint público `version.php`. El algoritmo se replicó en Kotlin y se **verificó en vivo contra el servidor real el 2026-12-08** (incluido un control negativo: token inválido → HTTP 403).

## Capa de API con token (datos explícitos)

Constantes de inicialización (todas vienen precargadas por defecto en Ajustes; no hay que introducir nada a mano):

| Parámetro | Valor |
|---|---|
| Base de la API | `https://pelisjuanita.com/tv/app/` |
| `certSha256` | `9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d` |
| `packageName` | `com.pelisjuanita.app` |
| `app_version` | `9` (el **versionCode**, no el versionName «1.9») |
| Clave AES (servidores) | `TuClaveSecretaSuperSeguraParaSer` (32 bytes) |
| IV AES (servidores) | `1234567890123456` (16 bytes) |

**Algoritmo del token** (regla activa hoy; el servidor la dicta con `sec_rule` de `version.php`):

```
minutoEpoch = unix_epoch_segundos / 60          (división entera)
payload     = ""                                 (vacío en todos los endpoints actuales)
material r1 = certSha256 + ":" + packageName + ":" + payload + ":" + seed + ":" + minutoEpoch
pj_token    = sha256_hex(material) + "." + minutoEpoch
```

- El `seed` (`sec_seed`) y la regla (`sec_rule`) se obtienen en caliente de `version.php` (endpoint público, sin token) y se cachean 4 minutos; ante un rechazo de token se refrescan.
- Ventana de validez del servidor: `minutoEpoch` entre −3 y +1 minutos respecto a su reloj.
- Cada petición lleva `app_version=9` y `pj_token=<...>` como query strings, más cabeceras de navegador (`user-agent` en minúscula para que NiceHttp la respete, `Accept`, `Accept-Language`, `Referer`).
- Token inválido/caducado → HTTP 403 `{"error":true,"message":"Acceso no autorizado"}`.

**Endpoints usados por el plugin** (todos bajo la base, salvo indicación):

| Endpoint | Uso |
|---|---|
| `version.php` | Seed + regla vigentes (público, sin token) |
| `movies.php?filtro=recientes\|estrenos\|populares&pagina=N` | Catálogo de películas |
| `movies.php?slug=<slug>` | Detalle de película + `servidores` cifrado |
| `series.php?pagina=N` / `series.php?slug=<slug>` / `series.php?slug=<slug>&t=N` / `&e=E` | Catálogo, detalle, episodios y servidores de series |
| `buscar.php?q=<consulta>&pagina=N` | Búsqueda global (películas + series) |

El campo `servidores` llega cifrado (doble Base64 + AES-256-CBC, PKCS5) y se descifra en el cliente con la clave/IV de arriba, devolviendo `url`, `idioma`, `calidad` y `server-name` por servidor. La referencia completa —incluidos los endpoints adicionales detectados (`home.php`, `canales_json.php`, `api-agenda.php`), las formas de respuesta y una implementación de referencia en Python— está en `docs/API-CAPA-TOKEN.md` del paquete.

## Cambios

**Archivos nuevos:**

1. `src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaAppApi.kt` — Núcleo de la capa API: modos (`AUTO`/`MANUAL`/`OFF`), config persistida en `SharedPreferences`, lógica pura del token (`computeToken` con reglas r1–r4, testeable en JVM), descifrado AES de `servidores`, cliente con cacheo de seed (TTL 4 min, mutex), `signedUrl()`, detección de challenge de Cloudflare/403 con mensajes accionables, los 8 endpoints y `runDiagnostic()` para el botón «Probar conexión».
2. `src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaSettingsDialog.kt` — Nuevo diálogo de Ajustes del complemento: (1) modo de acceso, (2) parámetros del token (cert, paquete, `app_version`, seed y regla manuales), (3) cifrado AES de servidores, (4) diagnóstico con «Probar conexión» y «Restablecer predeterminados», (5) alternativa de verificación web.
3. `src/test/kotlin/com/menorah/pelisjuanita/PelisJuanitaAppApiTest.kt` — 10 tests JVM sin red: vectores de token r1–r4 (SHA-256 exacto), descifrado AES de un blob `servidores` real, validación de longitudes de clave/IV, mapeo de idiomas y defaults.

**Archivos modificados:**

4. `PelisJuanitaProvider.kt` (+205/−6) — Constructor con `appApi: PelisJuanitaAppApi? = null` (retrocompatible). `getMainPage`, `search`, `load` y `loadLinks` intentan primero la API firmada y caen al flujo web anterior ante fallo o modo OFF; los `servidores` descifrados entran a la cadena de extractores existente (sin tocar la lógica de extracción).
5. `PelisJuanitaPlugin.kt` (+3/−2) — Inyecta `PelisJuanitaAppApi` al provider y abre el nuevo diálogo de Ajustes (que incluye la verificación web clásica como alternativa).
6. `PelisJuanitaSession.kt` (+2) — Mensaje de «verificación requerida» actualizado: menciona que el modo Token automático no requiere captcha.
7. `build.gradle.kts` (+2/−2) — `version = 9` y descripción actualizada: «Por defecto usa el token de la app oficial (sin verificación); verificación web opcional en Ajustes».

## Modos de acceso (nuevos Ajustes)

1. **Token automático** (por defecto) — como la app oficial: obtiene seed de `version.php` y calcula el token en cada petición. Sin captcha.
2. **Token manual** — para pegar un token obtenido a mano (misma ventana de validez de minutos).
3. **Solo web (verificación)** — comportamiento idéntico a la v8, con el captcha como antes.

## Verificación

**En vivo contra el servidor real (2026-12-08**, salida completa en `verificacion/` del paquete**):**

- `version.php`: HTTP 200, `sec_rule=r1`, `sec_seed=pj_seed_ncuJEqlQ2784Z4hxGw0X`, 1095 usuarios online.
- `movies.php` firmado: HTTP 200, 30 items, `total_registros=5170`, `total_paginas=173`.
- `buscar.php` firmado: HTTP 200, 30 resultados.
- Control negativo (token inválido): HTTP 403 `Acceso no autorizado`.

**Tests JVM:** 10/10 OK (0,275 s) — compila el código real de `PelisJuanitaAppApi.kt` con kotlinc 2.1 más los stubs mínimos de Android/CloudStream; arnés reproducible en `verificacion/run-tests-jvm.sh`.

## Compatibilidad y riesgos

- `appApi` es opcional: sin inyectarlo, el provider se comporta igual que la v8. Con `mode = OFF` también.
- Si el operador rota constantes (cert nuevo, regla r2–r4, clave AES), se corrige desde Ajustes sin recompilar; los tests con vectores fijos siguen validando el algoritmo.
- El scrapeo web y la verificación manual permanecen como respaldo completo ante cualquier cambio del lado del servidor.

## Checklist

- [x] Código compilado y tests JVM en verde (10/10).
- [x] Verificado en vivo contra el servidor real (catálogo, búsqueda y control negativo).
- [x] Retrocompatible: flujo web intacto como fallback; sin breaking changes en la API pública del provider.
- [x] Bump de versión de la extensión (8 → 9) y descripción del repo actualizadas.
- [x] Documentación incluida: `docs/API-CAPA-TOKEN.md`, `docs/RESUMEN-CAMBIOS.md`, `docs/INSTRUCCIONES-PORTADO.md`, `docs/PLUGIN-README.md`.
