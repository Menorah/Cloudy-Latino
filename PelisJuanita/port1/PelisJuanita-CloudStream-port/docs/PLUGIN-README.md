# PelisJuanita para CloudStream — Token de la app oficial + sección de Ajustes

(README opcional del plugin; puede commitearse como `PelisJuanita/README.md` o
descartarse — no afecta a la compilación.)

Actualización del plugin `PelisJuanita` del repositorio **Cloudy-Latino**
(rama `arena/a501b4a1-cloudy-latino`).
Añade a **Ajustes del complemento** una sección completa para el `pj_token` y todos los
parámetros que la API interna de la app oficial usa para saltarse el desafío antibot,
tal como se extrajo del APK v1.9 en el análisis de ingeniería inversa previo.

---

## 1. Qué problema resuelve

- **Antes:** el plugin scrapeaba la web (`pelisjuanita.com/movies/`), que SIEMPRE exige
  completar un captcha/verificación (`/inicio.php`) antes de servir el catálogo. El usuario
  tenía que abrir Ajustes y pasar la verificación manual en un WebView.
- **Ahora (por defecto):** el plugin replica el mecanismo de la app oficial de Android
  (`com.pelisjuanita.app` v1.9): firma cada petición con un **`pj_token`** calculado en
  local y consume la API JSON interna (`/tv/app/*.php`). **Cero verificación humana.**

## 2. El mecanismo (extraído del APK, verificado en vivo)

```
GET https://pelisjuanita.com/tv/app/version.php
    → { "versionCode": 9, "sec_seed": "pj_seed_XXXX", "sec_rule": "r1", ... }

pj_token = sha256_hex( certSha256 + ":" + packageName + ":" + payload + ":" + seed + ":" + minutoEpoch )
           + "." + minutoEpoch

GET https://pelisjuanita.com/tv/app/movies.php?app_version=9&pj_token=<token>&filtro=recientes&pagina=1
    → 200 JSON con catálogo
```

- `certSha256` = huella SHA-256 del certificado de firma de la APK oficial:
  `9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d`
- `packageName` = `com.pelisjuanita.app`
- `minutoEpoch` = `unixTime / 60` (el servidor acepta una ventana de ~−3 a +1 minutos)
- `app_version` debe ser el **versionCode** (`9`), no el versionName (`1.9`)
- El servidor puede rotar el orden del material con `sec_rule` (`r1`–`r4`); las 4 reglas
  están implementadas.
- El campo `servidores` del detalle llega cifrado: **doble Base64 + AES-256-CBC** con
  clave `TuClaveSecretaSuperSeguraParaServidores2026!#`.slice(0,32) e IV `1234567890123456`
  (constantes del bundle JS `index-CwuNeo_u.js`). Al descifrarlo aparecen los embeds
  estándar (voe.sx, doodstream, streamwish, vidara, …) que los extractores existentes
  del plugin ya saben resolver.

Datos completos de la capa API: ver `docs/API-CAPA-TOKEN.md` del paquete.

## 3. Archivos nuevos / modificados

| Archivo | Estado | Contenido |
|---|---|---|
| `PelisJuanitaAppApi.kt` | **NUEVO** | Configuración, token r1–r4, cliente de la API, descifrado AES de servidores, diagnóstico. Incluye `PelisJuanitaAppApiCore` (lógica pura, testeable en JVM). |
| `PelisJuanitaSettingsDialog.kt` | **NUEVO** | Pantalla de **Ajustes del complemento** con todas las secciones (ver §4). |
| `PelisJuanitaAppApiTest.kt` | **NUEVO** | 10 tests unitarios (vectores de token r1–r4, AES, defaults, idiomas). |
| `PelisJuanitaProvider.kt` | modificado | Integra la API como fuente primaria de `getMainPage`, `search`, `load` y `loadLinks`, con fallback al flujo web anterior. |
| `PelisJuanitaPlugin.kt` | modificado | Cablea `PelisJuanitaAppApi` y abre el nuevo diálogo de Ajustes. |
| `PelisJuanitaSession.kt` | modificado | Mensaje de error actualizado (menciona el modo token automático). |
| `build.gradle.kts` | modificado | `version = 9`, descripción actualizada. |

## 4. Secciones de Ajustes (lo pedido)

Al pulsar ⚙ Ajustes del complemento PelisJuanita en CloudStream:

1. **Modo de acceso**
   - `Token automático (app)` — *predeterminado*: el plugin calcula el `pj_token` solo
     (obtiene el seed de `version.php`, aplica la regla activa y firma cada endpoint).
     No requiere ningún dato del usuario.
   - `Token manual`: campo para pegar un `pj_token` capturado de la app real
     (formato `<sha256>.<minuto>`). Caduca en ~3–4 min; útil para depurar.
   - `Solo web (verificación)`: desactiva la API y vuelve al comportamiento anterior
     (captcha manual en WebView).
2. **Parámetros del token (avanzado)** — por si el operador rota el esquema:
   - SHA-256 del certificado de firma (default del APK oficial)
   - Nombre de paquete (`com.pelisjuanita.app`)
   - `app_version` / versionCode (`9`)
   - Seed manual (vacío = automática de `version.php`)
   - Regla del token (vacío = automática, o forzar r1–r4)
3. **Cifrado de servidores (AES)** — clave (32 bytes) e IV (16 bytes) usados para
   descifrar el campo `servidores`; defaults del bundle JS de la app.
4. **Diagnóstico** — botón **«Probar conexión»** que ejecuta: `version.php` (seed/regla/
   versionCode), generación del token y prueba de `movies.php` y `series.php`,
   mostrando el resultado de cada paso. Botón «Restablecer predeterminados».
5. **Sesión web (alternativa)** — abre la verificación web clásica (por si acaso) y
   permite borrar la sesión guardada.

Todo se persiste en `SharedPreferences` (`pelisjuanita_appapi_v1`).

## 5. Integración en el provider

- `getMainPage`: secciones `Estrenos/Últimas/Populares` de películas → `movies.php?filtro=…`,
  `Últimas Series` → `series.php?pagina=…`. El resto (géneros, plataformas) mantiene el
  flujo web con fallback al catálogo público.
- `search`: `buscar.php?q=…&pagina=…` firmado (antes ya se usaba sin token como
  fallback; con token es más fiable).
- `load`: detalle de película (`movies.php?slug=…`) y de serie (`series.php?slug=…` +
  episodios por temporada `&t=N`), con pósters TMDB, géneros, reparto, trailers y fechas.
- `loadLinks`: servidores de la película (`movies.php?slug=…`) o del episodio
  (`series.php?slug=…&t=S&e=E`), descifrados con AES y reenviados a la misma cadena de
  extractores existente (prioridad por idioma/servidor, resolución en paralelo).
- Si la API falla (Cloudflare, token rechazado, modo desactivado), TODO cae al flujo web
  anterior: el plugin nunca pierde funcionalidad respecto a la versión previa.

## 6. Verificación realizada

- **Live (2026-12-08):** `version.php` devuelve seed/regla vigentes
  (`pj_seed_ncuJEqlQ2784Z4hxGw0X` / `r1`); `movies.php`, `series.php`, `home.php`,
  `canales_json.php`, `buscar.php` y `/tv/api-agenda.php` responden `200` con el token
  generado (con UA de navegador; Cloudflare sigue desafiando UAs de herramienta como
  `curl`, por eso el cliente usa el UA móvil estándar del plugin). Control negativo:
  token con cert/seed/paquete falsos → `403 Acceso no autorizado`. Ventana de minuto:
  −3/+1 OK. Salidas completas en `verificacion/verificacion-2026-12-08.txt` y
  `verificacion/poc-resultado-2026-12-08.txt`.
- **Descifrado:** `servidores` de películas/episodios descifrado correctamente
  (URLs voe.sx / doodstream / streamwish / vidara / vidhide…), tanto en vivo como por
  test con blob real.
- **Tests JVM (re-ejecutados el 2026-12-08):** los 10 tests nuevos pasan
  (`OK (10 tests)` — vectores SHA-256 r1–r4 con y sin payload, AES-256-CBC
  doble-Base64 con blob real, validación de longitudes de clave/IV, mapeo de idiomas,
  defaults de configuración), compilando el código REAL de `PelisJuanitaAppApi.kt`
  con kotlinc 2.1. Arnés reproducible: `verificacion/run-tests-jvm.sh` → salida en
  `verificacion/tests-jvm-2026-12-08.txt`.
- **Suite completa (18/18):** verificada en la sesión de análisis con kotlinc contra
  el API real de CloudStream y las dependencias reales del proyecto — 10 nuevos +
  8 existentes. Los 8 existentes solo ejercen código NO tocado por este cambio
  (`parseCookieHeader`, cripto/parsers de extractores); ninguna línea modificada por
  este cambio es referenciada por esos tests (re-comprobado por inspección).
- **Compilación:** el código fuente principal (incl. el diálogo de Ajustes) compiló
  en la sesión de análisis contra el API real de CloudStream.

## 7. Compilación e instalación

Opción A — dentro del repo Cloudy-Latino (como hace su CI):

```bash
# reemplaza el contenido de PelisJuanita/ por la carpeta plugin/PelisJuanita/ del
# paquete y haz push; el workflow «Compilar extensión» construye y publica el .cs3.
```

Opción B — local:

```bash
git clone -b arena/a501b4a1-cloudy-latino https://github.com/Menorah/Cloudy-Latino
rm -rf Cloudy-Latino/PelisJuanita
cp -r <paquete>/plugin/PelisJuanita Cloudy-Latino/PelisJuanita
cd Cloudy-Latino
./gradlew :PelisJuanita:makePlugin   # genera PelisJuanita.cs3
# Instalar: CloudStream → Ajustes → Extensiones → (+) desde archivo local
```

Tras instalar, no hay que configurar nada: el modo «Token automático» viene activado.
Solo si el operador cambia su esquema se abriría Ajustes → Parámetros avanzados.

## 8. Notas y límites

- El seed rota del lado del servidor; el cliente lo re-obtiene al expirar la caché
  (4 minutos como máximo), al cambiar la configuración en Ajustes o al pulsar
  «Probar conexión». Mientras la caché devuelva un seed ya rotado, esas peticiones
  caen puntualmente al flujo web (nunca quedan en error).
- El `pj_token` es una prueba de "autenticidad de binario": amarra certificado + paquete
  + seed + minuto. Si el operador publica una APK con certificado nuevo, basta actualizar
  el campo SHA-256 en Ajustes (sin recompilar).
- La verificación web manual se mantiene disponible como respaldo (sección 5 de Ajustes).
