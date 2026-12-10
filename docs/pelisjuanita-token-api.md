# PelisJuanita · canal APK (pj_token) y fin del captcha manual

Cómo el complemento deja de depender de la verificación humana del navegador integrado.

## El problema

`pelisjuanita.com` protege el sitio web con un captcha (`inicio.php`): sin completarlo, el HTML no
sirve catálogo ni servidores. El complemento pedía al usuario abrir *Ajustes → Verificar captcha* y
resolverlo en una WebView, y guardaba la cookie `PHPSESSID` para reutilizarla.

## La solución

La app oficial (`com.pelisjuanita.app`, Capacitor) no usa el sitio web: habla con un canal JSON
privado en `https://pelisjuanita.com/tv/app/*.php`, al que acompaña un token por minuto. El
complemento lo replica y, por defecto, usa ese canal sin pedir nada al usuario.

### Token (`PelisJuanitaApi.makeToken`)

```text
pj_token = sha256("<cert>:<package>:<path>:<seed>:<minuto>").hex + "." + <minuto>   (regla r1)
cert     = sha256(DER) del certificado con el que está firmada la APK
seed     = la publica version.php en `sec_seed` (cambia cuando el operador quiere)
regla    = `sec_rule` de version.php; el código soporta r1…r4
```

- `version.php` no pide token: de ahí se leen `sec_rule`, `sec_seed` y `versionCode` en cada arranque.
- El certificado y el package de fábrica (APK 1.9) están embebidos y son **editables** desde Ajustes.
- Un token inválido devuelve **403**, comprobado como control negativo.

### Endpoints usados

| Endpoint | Uso en el complemento |
| --- | --- |
| `version.php` | regla y seed vigentes |
| `movies.php?pagina=N&orden=…` | filas de catálogo de películas |
| `series.php?pagina=N&orden=…` | filas de catálogo de series |
| `movies.php?slug=…` | detalle de película + `servidores` |
| `series.php?slug=…&t=N` | episodios de la temporada |
| `series.php?slug=…&t=N&e=M` | `servidores` del episodio |
| `home.php` | secciones curadas (canales, estrenos, top) |
| `buscar.php?q=…` | búsqueda pública (sin token) |

### Servidores cifrados

`servidores` llega en doble base64 → **AES-CBC** con clave/IV del bundle del APK:

- Película: un **string** que descifra a `[{url, idioma, calidad, ServerName}]`.
- Episodio: un **array** de strings, cada uno con `{url, audio, quality, ServerName}`.

`PelisJuanitaApi.parseServers` acepta ambas formas y el complemento resuelve cada URL con los
extractores ya registrados (BYSE, VOE, StreamWish, DOOD, MixDrop, Lulustream, Vidara, Morencius…).

## Ajustes del complemento

*Complementos → PelisJuanita → ⚙ Ajustes*:

| Control | Efecto |
| --- | --- |
| **Modo de datos**: `heredada (web)` · `auto (APK sin sesión)` · `apk (siempre)` | por defecto `auto`: usa el canal APK y, si hay sesión web guardada, respeta la web |
| Certificado / Package / Regla / Seed | credenciales del token; en blanco = valores de fábrica + `version.php` |
| Token del minuto actual | vista informativa del `pj_token` calculado |
| Guardar y probar | consulta `version.php` y `movies.php` y muestra `✅ Canal APK operativo` |
| Mostrar adultos (`es_adulto=1`) | incluye títulos marcados para adultos |
| Verificar captcha / Borrar sesión | flujo web heredado, ahora opcional |

Si el canal APK falla (red, 403, operador rota la APK), el provider **cae al flujo web** sin lanzar
excepción, así que el complemento nunca queda inservible por un cambio del token.

## Verificación (2026-12-08)

Sonda `scripts/probe_pelisjuanita_api.py` (misma lógica en Python) contra el servidor real:

```text
version http=200 rule=r1 seed=28 bytes
movies http=200 items=30 paginas=173
movie dreamquil http=200 titulo=DreamQuil servers=4
series el-don t=1 http=200 episodios=2
episode el-don 1x1 http=200 servers=9
home http=200 secciones=29
buscar dune http=200 resultados=12
token inválido http=403
```

Servidores descifrados del episodio: `BYSE`, `VOE`, `STREAMWISH`, `DOOD`, `MIXDROP`, `LULUSTREAM`,
`VIDARA`, `UNKNOWN` (savefiles), `EARNVIDS` (morencius).

En el emulador (run `47987935973`, `PASS all`):

- `PelisJuanitaApiLiveTest` (androidTest, `-e live true`): catálogo, detalle, servidores de película
  y de episodio, búsqueda y control negativo del token — **PASS**.
- `apk mode=auto version=200 rule=r1 seedLen=28 movie=200 servers=4` — el canal responde dentro de
  la app con el UA de navegador.
- Película: `loadLinks` entrega **2 enlaces sin captcha** (`[ESPAÑOL] MixDrop`, `[ESPAÑOL] DoodStream`).
- Serie `El Don`: detalle con **2 episodios** y **16 enlaces** del primer episodio
  (`DoodStream`, `MixDrop`, `StreamWish`, `Voe`), todo sin captcha.
- 28 secciones de portada no vacías y 10 servidores reproduciendo en Media3.
  `Vimeus` y `Savefiles` quedan como opcionales porque sus hosts no entregan enlaces desde hace días.

### Límite de peticiones (HTTP 429)

El backend cortó ráfagas en su momento: la portada pide 28 filas a la vez y la primera pasada recibió
`429`. La primera defensa fue serializar todas las peticiones con ~120 ms de separación, pero eso
hacía que una serie de 38 temporadas tardara 25-40 s en cargar y `load()` venciera. Verificado en
vivo (2026-12-10), el canal `/tv/app` tolera hoy ráfagas de 32 GET simultáneos sin un solo 429, así
que `PelisJuanitaAppApi` ahora limita solo las peticiones **en vuelo** (semáforo de 6, como hace la
app oficial que dispara sus consultas en paralelo) y mantiene el reintento con espera creciente ante
`429` por si el operador reactivara el corte de ráfagas. Con eso, la portada y las series largas
cargan en segundos; el detalle, cada temporada y sus episodios quedan cacheados en disco 6 h
(`AndroidPelisJuanitaAppCacheStore`), igual que hace la app al reabrir un título.

### Errores encontrados en el paquete y corregidos

1. KDoc con `/*` dentro de la ruta de ejemplo → comentario sin cerrar (no compilaba).
2. `TvSeriesEpisode` no existe en esta versión de la API (`Episode`).
3. `android.util.Base64` no está disponible en pruebas JVM → decodificador Base64 propio.
4. `decryptServerBlob` solo aceptaba arrays; las películas llegan como objeto suelto.
5. Vector de prueba del formato película inválido (se regeneró con la misma clave/IV).
6. `series.php` no manda `tipo` → las series se listaban como películas
   (`/movies/pelicula/el-don`); ahora se asume serie por endpoint y por `temporadas`.

## Origen del cambio

Paquete `pelisjuanita-token-api-cloudstream.zip` revisado archivo por archivo (SHA-256 verificados
contra `CHECKSUMS.txt`). Sobre ese material se corrigieron cuatro defectos que impedían compilar o
pasar las pruebas:

1. KDoc con `/*` dentro de la ruta de ejemplo → comentario sin cerrar.
2. `TvSeriesEpisode` no existe en esta versión de la API (`Episode`).
3. `android.util.Base64` no está disponible en pruebas JVM → decodificador Base64 propio.
4. `decryptServerBlob` solo aceptaba arrays; las películas llegan como objeto suelto.
5. Vector de prueba del formato película inválido (se regeneró con la misma clave/IV).

Las copias del paquete se conservan en `PelisJuanita/token-api/` (documentación y checksums) como
referencia; el código aplicado vive en `PelisJuanita/src/`.

## Soft-ban del canal `/tv/app` (dic-2026): vídeo señuelo y huella de la app

### Síntoma

Con el modo «Token automático (app)», **todas** las películas y episodios devuelven el mismo
enlace (`voe.sx/e/nga3xb4enf37`, único servidor «Oficial» LATINO/HD). El catálogo y el detalle
siguen llegando correctos y el modo «Solo web (verificación)» funciona desde la misma IP:
el origen no bloquea, **envenena** selectivamente el campo `servidores` de clientes que marca
como «no la app oficial».

### Qué NO es

- No es el `pj_token`: el algoritmo (certSha256:packageName:payload:seed:minuto, r1) es
  idéntico al de `AndroidBridge.getSecurityToken`, el seed se pide en caliente a
  `version.php` y rota por minuto. El token no lleva datos del dispositivo, así que es
  indistinguible del de una app real.
- No es un ban de IP (la sesión web funciona).
- No es un seed marcado: `version.php` sirve la misma semilla a cualquier huella.

### Huella real de la app (verificada en la APK descompilada v1.9)

Los `fetch()` del bundle JS van por **CapacitorHttp** (`HttpURLConnection` nativo), no por el
WebView:

- **User-Agent**: el agente del sistema — `Dalvik/2.1.0 (Linux; U; Android 14; <modelo>)`,
  con el modelo REAL del dispositivo. Nunca un UA de navegador.
- **Accept**: solo `application/json` (no `application/json, text/plain, */*` de axios).
- **Accept-Language**: `<idioma>-<PAÍS>,<idioma>;q=0.5` desde el locale (fijado por
  `CapacitorHttpUrlConnection.setDefaultRequestProperties`).
- **Sin** `Referer`, `Origin`, `X-Requested-With` ni cabeceras `sec-*`.
- Cookies del WebView adjuntas automáticamente (`CookieHandler` de CapacitorCookies).

La extensión enviaba exactamente lo contrario: un UA de Chrome **fijo e idéntico para todos
los usuarios** (Pixel 8 / Chrome 131), `Referer` de navegador y Accept estilo axios — una
huella de bot trivial de marcar (además de compartirse entre todas las instalaciones).

### Parche aplicado

1. **Huella fiel al canal app** (`PelisJuanitaAppApi.buildHeaders`): UA =
   `System.getProperty("http.agent")` (el mismo Dalvik/… con el modelo real que enviaría la
   app en ese dispositivo), `Accept: application/json`, Accept-Language del locale y sin
   Referer. El canal «web» sigue usando el UA de navegador de `SessionHelper`. El UA es
   configurable en Ajustes (vacío = automático del dispositivo).
2. **Filtro anti-señuelo** (`PelisJuanitaPunishmentFilter`): se descarta el vídeo de castigo
   conocido (`voe.sx/e/nga3xb4enf37`) y se aprende en caliente cualquier url que aparezca
   como **fuente única de dos títulos (slugs) distintos** (un fichero legítimo solo se
   repite entre episodios de la misma serie). Al descartarse, `loadLinks` continúa con la
   sesión web y los respaldos (vidsrc/primesrc) en lugar de reproducir el señuelo.
3. **Diagnóstico**: «Probar conexión» muestra el UA efectivo del canal y una sonda que
   reporta `⚠ SOFT-BAN` si el origen sirve el señuelo.

### Nota operativa

Si la IP ya quedó marcada, es posible que el señuelo persista un tiempo incluso con la
huella corregida (el origen puede puntuar por IP + canal, no solo por huella). En ese caso
el filtro garantiza que nunca se reproduzca el vídeo de castigo: los enlaces llegan por la
sesión web o los respaldos, y el diagnóstico deja claro qué canal está envenenado.

## Verificación automática de la puerta (v39+) y opciones de usuario (v40)

### Captcha resuelto en Kotlin

El captcha de `/inicio.php` es una imagen GD con 4 dígitos en fuente bitmap fija y un color por
posición. `PelisJuanitaCaptchaSolver` (núcleo puro, sin Android ni red) lo resuelve separando cada
dígito por color (modelo de mezcla alfa sobre el fondo), descartando ruido por forma y comparando
con 10 plantillas binarias por IoU con tolerancia de ±2 px. Umbrales: 0.75 de similitud y 0.10 de
margen sobre el segundo candidato; si no se alcanzan, no se envía nada.

El envío lo hace siempre el WebView con un click real (`PelisJuanitaCaptchaGate.buildFillJs`), no
una petición fabricada: honeypot `empresa_hp` vacío, casilla de términos marcada y setter nativo +
evento `input`. La imagen se pide **una sola vez** en `shouldInterceptRequest` y se le devuelve al
WebView tal cual; si la pidiera el navegador después, el servidor generaría otro código y el leído
dejaría de valer.

### Opciones en Ajustes

- **Resolver el captcha automáticamente en el verificador** (`captcha_auto`, activado por defecto):
  el diálogo rellena el formulario solo. Desactivado, se comporta como hasta v38.
- **Verificar sin abrir el verificador cuando haga falta** (`captcha_silent`, desactivado por
  defecto): `PelisJuanitaSilentGate` abre un WebView oculto **sólo cuando aparece la puerta**, la
  resuelve y guarda `PHPSESSID`, y el provider reintenta la petición que falló. Reglas:
  - una sola verificación a la vez (el resto espera el mismo resultado);
  - cooldown de 8 s entre intentos, para que recargar o reabrir un título reintente enseguida; cada
    fallo seguido lo duplica (8, 16, 32, 60 s) y un acierto lo devuelve a 8 s;
  - timeout de 25 s y WebView destruido siempre al terminar;
  - el disparador es un `ErrorLoadingException` con el mensaje de verificación en
    `load`/`loadLinks`, nunca un 429 ni un fallo de red;
  - si no puede, se propaga el error de siempre (mensaje o diálogo manual).

### Correcciones de v41

El disparador de la puerta silenciosa ya no espera al error: **si no hay `PHPSESSID` y la casilla
está marcada, la puerta se resuelve antes de pedir la página**. Es el caso real de «Solo web» con el
almacén recién vaciado, donde el provider entraba directamente por el camino sin sesión (en
películas caía al registro público y en series lanzaba el mensaje de verificación).

- El relleno del captcha se reintenta hasta 8 veces (como el verificador visible): el formulario
  aparece después de la imagen y un único intento se quedaba esperando.
- Si el origen responde **403/429/503** en la página principal se abandona el intento de inmediato
  en vez de agotar los 25 s.
- Nuevo botón **«Probar ahora la verificación silenciosa»** en Ajustes: ejecuta la puerta real,
  muestra el resultado y deja la traza en el portapapeles. Sirve para diagnosticar en el móvil sin
  logcat.
- El WebView se crea con la Activity viva si existe (algunos fabricantes exigen un contexto con
  tema) y la espera usa `Handler` en el hilo principal, nunca `Dispatchers.Main`.

### Confirmación en dispositivo (v42)

Traza real en un móvil con «Solo web» y la casilla silenciosa marcada, sesión borrada y CloudStream
reiniciado:

```
puerta: abriendo …/inicio.php?redirect=%2Fmovies%2F (contexto MainActivity)
captcha: leído 1820 (similitud 1,00, margen 0,18)
puerta: relleno sent (intento 1)
puerta: cargando …/movies/
puerta: sesión capturada en …/movies/
puerta: verificación silenciosa OK (intento #2)
```

La ficha abre sola, sin mensaje de verificación, en unos pocos segundos, y el WebView se destruye al
terminar.

### Cooldown corto (v43)

Con el cooldown fijo de 45 s, recargar o reabrir un título tras un intento fallido devolvía el
resultado anterior sin reintentar. Ahora la espera es de 8 s y sólo crece cuando los intentos
fallan de forma consecutiva (8 → 16 → 32 → 60 s), de modo que el caso normal —un fallo puntual de
red o un captcha ilegible— se reintenta al momento sin martillear la puerta cuando el problema es
persistente.
