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
