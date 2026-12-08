# PelisJuanita para CloudStream — Paquete de portado (token de la app oficial + Ajustes)

Este paquete contiene **todos los cambios** hechos al plugin `PelisJuanita` del
repositorio **Cloudy-Latino** (rama `arena/a501b4a1-cloudy-latino`, commit base `7ad81db`)
para que use el **token de la app oficial de Android** (`pj_token`) y evite por completo
la verificación antibot de la web, junto con una **sección de Ajustes del complemento**
donde se puede poner el token y todo lo necesario.

Contenido verificado en vivo contra el servidor real el **2026-12-08**
(los resultados están en `verificacion/`).

---

## Estructura del paquete

```
PelisJuanita-CloudStream-port/
├── README.md                        ← este índice
├── plugin/PelisJuanita/             ← el plugin COMPLETO actualizado (drop-in)
│   ├── build.gradle.kts             (version = 9)
│   └── src/                         (todo el código fuente, incl. 3 archivos nuevos)
├── parche/
│   └── cambios-completos.patch      ← git diff unificado vs upstream 7ad81db (7 archivos)
├── solo-cambios/
│   ├── nuevos/                      ← los 3 archivos NUEVOS sueltos
│   │   ├── PelisJuanitaAppApi.kt
│   │   ├── PelisJuanitaSettingsDialog.kt
│   │   └── PelisJuanitaAppApiTest.kt
│   └── modificados/                ← los 4 archivos MODIFICADOS (versión final)
│       ├── PelisJuanitaProvider.kt
│       ├── PelisJuanitaPlugin.kt
│       ├── PelisJuanitaSession.kt
│       └── build.gradle.kts
├── docs/
│   ├── API-CAPA-TOKEN.md            ← DATOS EXPLICITOS de la capa API con token
│   ├── INSTRUCCIONES-PORTADO.md     ← cómo portar esto al repo (3 métodos + CI + PR)
│   ├── MENSAJE-PR.md                ← mensaje de PR redactado, listo para pegar en GitHub
│   ├── RESUMEN-CAMBIOS.md           ← detalle de cada archivo tocado
│   └── PLUGIN-README.md             ← README opcional para la carpeta del plugin
└── verificacion/
    ├── verify_api.py                ← verificación en vivo (seed + catálogo + control negativo)
    ├── poc_pj_token.py             ← PoC del análisis (matriz token/ventana/UA)
    ├── verificacion-2026-12-08.txt  ← salida de verify_api.py (todo 200 + control negativo 403)
    ├── poc-resultado-2026-12-08.txt ← salida de poc_pj_token.py (matriz completa)
    ├── run-tests-jvm.sh             ← arnés reproducible de los 10 tests JVM (descarga deps solo)
    └── tests-jvm-2026-12-08.txt     ← salida de los tests: OK (10 tests)
```

> `run-tests-jvm.sh` compila el código REAL de `plugin/PelisJuanita/…/PelisJuanitaAppApi.kt`
> con kotlinc 2.1 y ejecuta los 10 tests unitarios (solo stubbea la superficie
> Android/CloudStream que los tests no ejecutan). Sirve para re-validar el paquete
> completo tras cualquier edición.

## Inicio rápido

1. **Para portar al repo:** sigue `docs/INSTRUCCIONES-PORTADO.md` — el método A
   (reemplazar la carpeta `PelisJuanita/` por `plugin/PelisJuanita/`) es el más simple.
2. **Para entender la capa API con token:** `docs/API-CAPA-TOKEN.md` tiene los datos
   explícitos: base de la API, los 12 endpoints, el algoritmo exacto del `pj_token`
   (reglas r1–r4 con sus materiales), constantes del APK (cert SHA-256, package,
   versionCode), cabeceras obligatorias, el descifrado AES de `servidores`, las formas
   de respuesta, los errores y una implementación de referencia en Python.
3. **Para ver qué cambió:** `docs/RESUMEN-CAMBIOS.md` (por archivo) o
   `parche/cambios-completos.patch` (diff completo).
4. **Para comprobar que el servidor sigue igual:** `python3 verificacion/verify_api.py`
   (solo lectura; tarda ~5 s).

## Resumen del cambio en una línea

El plugin pasa de scrapear la web (que exige captcha) a replicar la app oficial de
Android: obtiene `sec_seed`/`sec_rule` del endpoint público `version.php`, calcula
`pj_token = sha256(certSha256:packageName:payload:seed:minuto) + "." + minuto` con las
constantes del APK oficial, consume la API JSON `/tv/app/*.php` y descifra los
servidores (doble Base64 + AES-256-CBC); todo configurable desde la nueva sección de
Ajustes, con el flujo web anterior conservado como respaldo.
