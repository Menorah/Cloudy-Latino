# Capa de API con token — datos explícitos

Documento de referencia de la capa de API interna (`/tv/app/`) que la app oficial de
Android de PelisJuanita (`com.pelisjuanita.app`, versionCode 9 / versionName 1.9) usa para
acceder al catálogo **sin completar ningún desafío antibot**. Todos los datos fueron
extraídos del APK (ingeniería inversa) y **verificados en vivo contra el servidor real**.

Última verificación en vivo: **2026-12-08** (ver `verificacion/verificacion-2026-12-08.txt`).

---

## 1. Datos de inicialización (constantes)

Estos son los valores que la extensión necesita para arrancar correctamente en modo
«Token automático». Todos vienen preconfigurados por defecto en Ajustes del complemento,
así que **no hay que introducir nada a mano**; se listan aquí por completitud y por si el
operador rota alguno (todos son editables en Ajustes → Parámetros del token).

| Parámetro | Valor | Origen |
|---|---|---|
| Base de la API | `https://pelisjuanita.com/tv/app/` | APK (buildConfig/endpoints) |
| `certSha256` | `9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d` | Huella SHA-256 del certificado de firma de la APK oficial |
| `packageName` | `com.pelisjuanita.app` | packageId de la APK oficial |
| `app_version` | `9` | **versionCode** de la APK (¡no el versionName «1.9»!) |
| `seed` | Se obtiene en caliente de `version.php` (campo `sec_seed`) | Rota en el servidor |
| `regla` | Se obtiene de `version.php` (campo `sec_rule`); hoy `r1` | Rota en el servidor |
| Clave AES (servidores) | `TuClaveSecretaSuperSeguraParaSer` (32 bytes exactos) | Bundle JS `index-CwuNeo_u.js` |
| IV AES (servidores) | `1234567890123456` (16 bytes exactos) | Bundle JS `index-CwuNeo_u.js` |

Valores de ejemplo de `version.php` capturados en la verificación del 2026-12-08:

```json
{
  "versionCode": 9,
  "versionName": "1.9",
  "minVersionCode": 8,
  "apkUrl": "https://full-online.xyz/Pelisjuanita.apk?v=9",
  "changelog": "Mejoras en códec y rendimiento.",
  "codAftv": "9329726",
  "onlineUsers": 1095,
  "sec_rule": "r1",
  "sec_seed": "pj_seed_ncuJEqlQ2784Z4hxGw0X"
}
```

El `seed` cambia periódicamente del lado del servidor (el plugin lo re-obtiene cada
4 minutos o al detectar un rechazo de token; nunca debe guardarse fijo).

## 2. El token `pj_token` (algoritmo exacto)

```
minutoEpoch = epoch_unix_en_segundos / 60        (división entera, minutos desde 1970)
payload      = ""                                 (cadena vacía en todos los endpoints actuales)

material según regla (la regla la dicta sec_rule de version.php):
  r1 (activa hoy):  certSha256 + ":" + packageName + ":" + payload + ":" + seed + ":" + minutoEpoch
  r2:               seed + ":" + minutoEpoch + ":" + certSha256 + ":" + payload + ":" + packageName
  r3:               packageName + ":" + payload + ":" + minutoEpoch + ":" + seed + ":" + certSha256
  r4:               certSha256 + "#" + seed + "#" + payload + "#" + minutoEpoch

pj_token = sha256_hex(material_UTF-8) + "." + minutoEpoch
```

- El SHA-256 se calcula sobre la cadena `material` codificada en UTF-8 y se expone en
  hexadecimal minúscula (64 caracteres).
- Ventana de validez del minuto: el servidor acepta tokens con `minutoEpoch` entre
  **−3 y +1 minutos** respecto al reloj del servidor (verificado con la matriz de casos de
  `poc_pj_token.py`).
- Cada petición lleva `app_version=9` y `pj_token=<...>` como query strings.
- Token inválido/caducado → HTTP 403 con cuerpo `{"error":true,"message":"Acceso no autorizado"}`.

Implementación de referencia en Python (autocontenida):

```python
import hashlib, json, time, urllib.request

CERT = "9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d"
PKG  = "com.pelisjuanita.app"
UA   = ("Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) "
        "Chrome/131.0.0.0 Mobile Safari/537.36")
BASE = "https://pelisjuanita.com/tv/app"

def pj_token(seed, payload="", cert=CERT, pkg=PKG, rule="r1", minute=None):
    m = int(time.time()) // 60 if minute is None else minute
    material = {
        "r1": f"{cert}:{pkg}:{payload}:{seed}:{m}",
        "r2": f"{seed}:{m}:{cert}:{payload}:{pkg}",
        "r3": f"{pkg}:{payload}:{m}:{seed}:{cert}",
        "r4": f"{cert}#{seed}#{payload}#{m}",
    }[rule]
    return hashlib.sha256(material.encode()).hexdigest() + f".{m}"

# 1) Obtener seed y regla vigentes (endpoint público, sin token)
req = urllib.request.Request(f"{BASE}/version.php", headers={"User-Agent": UA})
meta = json.load(urllib.request.urlopen(req, timeout=25))
seed, rule = meta["sec_seed"], meta.get("sec_rule", "r1")

# 2) Consumir el catálogo firmado
url = f"{BASE}/movies.php?app_version=9&pj_token={pj_token(seed, rule=rule)}&filtro=recientes&pagina=1"
req = urllib.request.Request(url, headers={"User-Agent": UA, "Referer": "https://pelisjuanita.com/"})
print(json.load(urllib.request.urlopen(req, timeout=25))["total_registros"])   # → 5170
```

Implementación productiva en Kotlin: `PelisJuanitaAppApiCore.computeToken()` en
`plugin/PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaAppApi.kt`
(con las 4 reglas y la misma salida verificada por vectores de test).

## 3. Cabeceras HTTP obligatorias

| Cabecera | Valor | Notas |
|---|---|---|
| `User-Agent` | `Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36` | Debe parecer de navegador. UAs de herramienta (p. ej. `curl/8`) reciben desafío de Cloudflare («Just a moment…», HTTP 403/503). En NiceHttp la clave se escribe en minúscula (`user-agent`) para que sobrescriba la de por defecto. |
| `Accept` | `application/json, text/plain, */*` | |
| `Accept-Language` | `es-MX,es;q=0.9,en;q=0.8` | |
| `Referer` | `https://pelisjuanita.com/` | |

## 4. Endpoints (todos bajo `https://pelisjuanita.com/tv/app/`)

| Endpoint | Parámetros (además de `app_version` + `pj_token`) | Función |
|---|---|---|
| `version.php` | — | **Público, sin token.** Devuelve seed (`sec_seed`), regla (`sec_rule`), `versionCode` vigente, URL de APK, changelog, usuarios online. |
| `home.php` | — | Secciones de portada de la app. |
| `movies.php` | `filtro=recientes\|estrenos\|populares`, `pagina=N` | Catálogo paginado de películas. |
| `movies.php` | `slug=<slug>` | Detalle de película (sinopsis, reparto, TMDB, …) + campo **`servidores` cifrado**. |
| `series.php` | `pagina=N` | Catálogo paginado de series. |
| `series.php` | `slug=<slug>` | Detalle de la serie (objeto `serie`, o `datos`/`episodio` según contexto). |
| `series.php` | `slug=<slug>&t=<temporada>` | Episodios de una temporada (array `episodios`). |
| `series.php` | `slug=<slug>&t=<temporada>&e=<episodio>` | **`servidores` cifrado** del episodio. |
| `buscar.php` | `q=<consulta URL-encoded>&pagina=N` | Búsqueda global (películas + series; cada resultado lleva `tipo`). |
| `canales_json.php` | — | Canales de TV en vivo (array con `nombre`, `slug`, `m3u8`, `embed`…). |
| `/tv/api-agenda.php` † | `app_version`, `pj_token`, `fecha=AAAA-MM-DD` | Agenda de emisión del día. **Ojo: vive en `/tv/`, no en `/tv/app/`.** |
| `canales_pageview.php` | — (método **POST**) | Contador de visitas de canal; no sirve datos (GET → 405 «Método no permitido»). |

† Detectado en el APK y verificado en vivo (200, ~21 KB de agenda), pero **no usado por
el plugin** (no aporta al catálogo); se documenta por completitud.

### Formas de respuesta (campos relevantes)

Catálogo (`movies.php`/`series.php`/`buscar.php`):

```json
{
  "datos": [
    {
      "id": 56004, "TMDbId": 1125627, "slug": "dreamquil",
      "titulo": "DreamQuil", "titulo2": "DreamQuil", "titulo_original": "DreamQuil",
      "img_frente": "/jiTZ0Ti3p7jfI80h6ppGSdqIuBt.jpg",
      "img_fondo": "/aRfZdEvvPYAoJNn25qJTTYmcyi2.jpg", "img_logo": "",
      "votos": "6.0", "nvotos": 0, "duracion": 89,
      "direccion": "Alex Prager", "reparto": "Elizabeth Banks, …",
      "año": "2025", "calidad": "HD", "genero": "…", "sinopsis": "…",
      "temporadas": 2
    }
  ],
  "pagina_actual": 1, "total_paginas": 173, "total_registros": 5170
}
```

- Películas usan `titulo` (+ `titulo2` como respaldo); series usan `nombre`.
- Las imágenes TMDB llegan como rutas relativas (`/abc.jpg`) → anteponer
  `https://image.tmdb.org/t/p/w500` (póster) o `/w1280` (fondo); el plugin ya lo resuelve
  con `resolvePosterUrl`/`resolveBackdropUrl`.
- Búsqueda: cada ítem añade `"tipo": "pelicula" | "serie" | "episodio"`.
- Detalle de serie: objeto `serie` con `temporadas`, más `episodios` al pedir `&t=N`.

### Respuestas de error

| Condición | Respuesta |
|---|---|
| `pj_token` inválido, caducado o calculado con cert/paquete/seed equivocados | HTTP 403 · `{"error":true,"message":"Acceso no autorizado"}` |
| UA no navegador → Cloudflare | HTTP 403/503 · HTML con «Just a moment…» / `challenge-platform` |
| API vacía | HTTP 200 con cuerpo en blanco |

## 5. Descifrado del campo `servidores` (doble Base64 + AES-256-CBC)

El detalle de películas y de episodios entrega los servidores cifrados:

```
servidores (string recibido)
  → Base64-decode #1  → cadena ASCII (sigue siendo Base64)
  → Base64-decode #2  → bytes cifrados
  → AES-256-CBC decrypt (PKCS5Padding)
       clave = "TuClaveSecretaSuperSeguraParaSer"   (32 bytes, UTF-8)
       iv    = "1234567890123456"                    (16 bytes, UTF-8)
  → JSON
```

La clave es `TuClaveSecretaSuperSeguraParaServidores2026!#` recortada a 32 bytes
(= `TuClaveSecretaSuperSeguraParaSer`). JSON descifrado resultante (array):

```json
[
  {
    "url": "https://voe.sx/e/xxxxxxxx",
    "idioma": "latino",
    "calidad": "HD",
    "server-name": "Voe"
  }
]
```

- `server-name` también puede aparecer como `ServerName` o `servidor`; el plugin
  acepta las tres variantes.
- Los hosts que aparecen (voe.sx, doodstream, streamwish, vidara, vidhide, …) ya los
  resuelve la cadena de extractores existente del plugin; el modo API solo cambia de
  dónde salen las URLs, no cómo se resuelven.
- Descifrado equivalente en consola:

```bash
echo "<servidores>" | base64 -d | base64 -d \
  | openssl enc -d -aes-256-cbc -K "$(printf 'TuClaveSecretaSuperSeguraParaSer' | xxd -p -c 64)" \
    -iv "$(printf '1234567890123456' | xxd -p -c 32)"
```

## 6. Flujo completo de arranque de la extensión

1. **Al abrir el catálogo** el plugin hace `GET version.php` (sin token) → guarda
   `sec_seed`, `sec_rule` y `versionCode` en caché durante 4 minutos.
2. Por cada petición de datos calcula `pj_token` (regla activa, minuto actual) y arma
   `GET <endpoint>?app_version=9&pj_token=<token>&…` con las cabeceras del §3.
3. Si la respuesta es `403 Acceso no autorizado` (seed rotado a mitad de ventana, rechazo
   del token) o cualquier otro error → la petición cae **inmediatamente** al flujo web
   clásico (verificación manual) para no dejar al usuario sin servicio. No hay reintento
   en vuelo: el seed cacheado se refresca solo cuando expira su TTL (4 min), al cambiar
   algo en Ajustes o al pulsar «Probar conexión».
4. Los `servidores` cifrados se descifran (§5) y se pasan a la cadena de extractores
   existente (prioridad por idioma/servidor, resolución en paralelo).

**No hay nada que el usuario deba escribir** para que la extensión arranque: el modo
«Token automático (app)» viene activado por defecto y el token se calcula solo. Las
opciones manuales de Ajustes existen solo para depurar o para reaccionar si el operador
cambia el esquema (cert nuevo de una APK actualizada, nueva regla r2–r4, nueva clave AES).

## 7. Scripts de verificación incluidos

| Script | Uso |
|---|---|
| `verificacion/verify_api.py` | Verifica hoy: `version.php`, catálogo firmado, búsqueda firmada y control negativo (token falso → 403 esperado). |
| `verificacion/poc_pj_token.py` | Matriz completa del análisis original: token válido/inválido por cert, paquete, seed, minuto ±3, y UA navegador vs curl. |

Ambos son de solo lectura (peticiones GET normales, no modifican nada en el servidor).
