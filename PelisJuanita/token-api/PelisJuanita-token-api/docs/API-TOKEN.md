# Capa de API con token (`pj_token`) — datos explícitos

Referencia completa para iniciar la extensión sin captcha y para operar el canal APK.
Todo lo aquí documentado está implementado en `PelisJuanitaApi.kt` / `PelisJuanitaProvider.kt`
de este paquete y fue verificado contra el servidor en vivo el **2026-12-08**.

---

## 1. Constantes del APK (valores de fábrica en el código)

| Constante | Valor | Origen |
|---|---|---|
| Base de la API | `https://pelisjuanita.com/tv/app` | bundle SPA + tráfico del APK |
| `app_version` | `9` | `getAppVersionCode()` = versionCode del APK 1.9 |
| `package` | `com.pelisjuanita.app` | `AndroidManifest.xml` |
| Certificado (SHA-256 DER) | `9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d` | `inspect-apk-signature` / `openssl` |
| Seed por defecto | `pj_sec_seed_2026_init` | bundle JS (`localStorage` fallback) |
| Regla por defecto | `r1` | bundle JS / `version.php` |
| Clave AES servidores | `TuClaveSecretaSuperSeguraParaServidores2026!#` (primeros 32 bytes) | bundle JS `VK` |
| IV AES servidores | `1234567890123456` | bundle JS `KK` |
| User-Agent | UA Android/Chrome del plugin (`PelisJuanitaSessionHelper.DEFAULT_USER_AGENT`) | el servidor exige UA de navegador |

### Valores vivos (no hardcodear; los sirve el servidor)

`GET https://pelisjuanita.com/tv/app/version.php?app_version=9` — **sin token**:

```json
{
    "versionCode": 9,
    "versionName": "1.9",
    "minVersionCode": 8,
    "apkUrl": "https://full-online.xyz/Pelisjuanita.apk?v=9",
    "changelog": "Mejoras en códec y rendimiento.",
    "codAftv": "9329726",
    "onlineUsers": 1136,
    "sec_rule": "r1",
    "sec_seed": "pj_seed_ncuJEqlQ2784Z4hxGw0X"
}
```

> Capturado el 2026-12-08T02:46Z. `sec_seed` puede rotar; el complemento la relee en cada
> arranque. Si el operador cambia `sec_rule`, también se adopta automáticamente.

---

## 2. Algoritmo del token (replica exacta de `AndroidBridge.getSecurityToken`)

```text
minuto = floor(unix_seconds / 60)

r1 (activa):  payload = cert + ":" + pkg + ":" + path + ":" + seed + ":" + minuto
r2:           payload = seed + ":" + minuto + ":" + cert + ":" + path + ":" + pkg
r3:           payload = pkg + ":" + path + ":" + minuto + ":" + seed + ":" + cert
r4:           payload = cert + "#" + seed + "#" + path + "#" + minuto

pj_token = sha256_hex(payload UTF-8) + "." + minuto
```

- `path`: la SPA lo pasa vacío en todas sus llamadas; **debe ir vacío** (un `path` no vacío → 403).
- `cert`: fingerprint SHA-256 del certificado DER del APK, en minúsculas.
- El token se envía **en query string** (`&pj_token=`), URL-encoded (`:` → `%3A`).
- **Ventana de validez: ±30 minutos** (minuto ±30 → 200; ±31 → 403).

### Vector de prueba (del test `token matches the APK algorithm`)

Con `cert=9381e4d7…aa653d`, `pkg=com.pelisjuanita.app`, `seed=pj_seed_ncuJEqlQ2784Z4hxGw0X`,
`unix=1796610600` → minuto `29943510`:

```text
payload  = 9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d:com.pelisjuanita.app::pj_seed_ncuJEqlQ2784Z4hxGw0X:29943510
pj_token = ca72f062664d86527c3821fadcb32815e8976fd0ba49ca2ac8d645fd0dfcea88.29943510
```

(`nowSeconds = 1_796_610_600` → `2026-12-07T02:30:00Z`; el token cambia cada 60 s, por eso el
valor solo sirve como vector de test. Este mismo vector está en `PelisJuanitaApiTest`.)

Equivalente en Python (para validar desde tu máquina):

```python
import hashlib, time
CERT = "9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d"
PKG  = "com.pelisjuanita.app"
m = int(time.time()) // 60
seed = "pj_seed_ncuJEqlQ2784Z4hxGw0X"        # o sec_seed de version.php
tok = hashlib.sha256(f"{CERT}:{PKG}::{seed}:{m}".encode()).hexdigest() + f".{m}"
print(tok)
```

---

## 3. Reglas del servidor (validadas empíricamente)

Una petición a `/tv/app/*.php` (salvo `version.php`) requiere **todo** esto:

| Requisito | Comprobación realizada | Resultado |
|---|---|---|
| `app_version` presente | token válido **sin** `app_version` | **403** |
| `pj_token` válido | sin token / token falso | **403** |
| Certificado correcto | cert en ceros o cambiado | **403** |
| Package correcto | `com.otra.app` | **403** |
| Seed conocida | seed vigente o `pj_sec_seed_2026_init` → 200; seed aleatoria → **403** | 200 / 403 |
| Ventana temporal | minuto ±30 → 200; ±31, ±60, ±600 → **403** | ±30 min |
| `path` vacío | `path="x"` | **403** |
| User-Agent de navegador | `curl/*`, `okhttp`, `python-requests`, `Go-http-client`, sin UA → 403 | UA navegador |
| Regla | solo `r1` aceptada hoy (`r2/r3/r4` → 403 con minuto actual) | `r1` |

**Endpoints y token:**

| Endpoint | Token | Notas |
|---|---|---|
| `version.php` | **no** | sec_rule/sec_seed/versión/en línea |
| `buscar.php?q=&pagina=` | **no** | también sirve como búsqueda pública |
| `canales_json.php` | **no** | lista de canales |
| `movies.php` | **sí** | catálogo, detalle (`?slug=`) |
| `series.php` | **sí** | catálogo, detalle (`?slug=`), episodios (`?slug=&t=&e=`) |
| `home.php` | **sí** | secciones (canales, agenda, estrenos) |
| `api-agenda.php` | sí | no usado por el complemento |

---

## 4. Endpoints usados por el complemento

### 4.1 Catálogo — `movies.php` / `series.php`

```text
GET /tv/app/movies.php?pagina=1&orden=recientes&app_version=9&pj_token=...
GET /tv/app/movies.php?pagina=1&orden=estrenos          (22 650 títulos)
GET /tv/app/movies.php?pagina=1&genero=terror
GET /tv/app/movies.php?pagina=1&audio=latino
GET /tv/app/series.php?pagina=1&ultimos-episodios=1
GET /tv/app/series.php?pagina=1&genero=anime
GET /tv/app/series.php?pagina=1&plataforma=netflix
```

Respuesta:

```json
{"status":"success","pagina_actual":1,"por_pagina":30,"total_registros":5170,
 "total_paginas":173,"datos":[{"id":56004,"TMDbId":1125627,"slug":"dreamquil",
 "titulo":"DreamQuil","votos":"6.0","genero":"Terror, Misterio",
 "img_frente":"/jiTZ0Ti3p7jfI80h6ppGSdqIuBt.jpg","img_fondo":"/aRfZdEvvPYAoJNn25qJTTYmcyi2.jpg",
 "fecha_estreno":"2026-10-16","calidad":"FULLHD", ... }]}
```

Imágenes: `img_frente`/`img_fondo` son rutas TMDB → `https://image.tmdb.org/t/p/w500|w1280/<archivo>`.

### 4.2 Detalle película — `movies.php?slug=`

```text
GET /tv/app/movies.php?slug=dreamquil&app_version=9&pj_token=...
```

Respuesta (`datos`): `titulo`, `sinopsis`, `duracion`, `votos`, `año`, `genero`, `reparto`,
`direccion`, `img_frente`, `img_fondo`, `trailer`, **`es_adulto` (0/1)**, **`servidores`**.

### 4.3 Detalle serie y episodios — `series.php`

```text
GET /tv/app/series.php?slug=el-don                      → datos: nombre, temporadas, sinopsis, reparto...
GET /tv/app/series.php?slug=el-don&t=1                  → {temporada, total_episodios,
                                                            episodios:[{enum,snum,titulo,duracion,air_date}]}
GET /tv/app/series.php?slug=el-don&t=1&e=1              → {serie, episodio, servidores}
```

### 4.4 Servidores cifrados (`servidores`)

El campo llega como **string** con **doble base64** y **AES-128-CBC**:

```text
blob       = base64( ASCII( base64( ciphertext ) ) )
plaintext  = AES128-CBC_Decrypt(key = "TuClaveSecretaSuperSeguraParaServidores2026!#"[:32],
                                iv  = "1234567890123456", ciphertext)
servidores = JSON list
```

Ejemplo real descifrado (episodio `el-don-1x1`):

```json
{"id":954298,"slug":"el-don-1x1","audio":"LATINO","quality":"HD",
 "url":"https://bysesukior.com/e/umrbx1gt5a36","server_name":"BYSE","ServerName":"BYSE"}
```

Formato de películas (claves variantes): `{"idioma":"SUBTITULADA","calidad":"HD",
"server-name":"voesx","ServerName":"VOE","url":"https://voe.sx/e/..."}`.
`PelisJuanitaApi.parseServers` acepta `audio|idioma`, `quality|calidad`,
`ServerName|server_name|server-name` y des-escapa `\/` y entidades HTML de la URL.

### 4.5 Home — `home.php`

```text
GET /tv/app/home.php?app_version=9&pj_token=...
```

```json
{"status":"success","sections":[
  {"categoria":"Canales en Vivo","data":[{"nombre":"ESPN","slug":"espn","logo":"...","tipo":"TV"}]},
  {"categoria":"Películas Estrenos","data":[...]},
  {"categoria":"Últimas Películas Agregadas","data":[...]}
]}
```

El complemento usa las secciones cuyo nombre contiene **Canal/Vivo**, **Agenda/Deport** o
**Estreno** para filas adicionales.

---

## 5. Receta cURL mínima (inicio de la extensión)

```bash
# 1) semilla viva (sin token)
curl -s "https://pelisjuanita.com/tv/app/version.php?app_version=9" | jq -r .sec_seed

# 2) token (python) y petición
TOK=$(python3 - <<'PY'
import hashlib,time
CERT="9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d"
m=int(time.time())//60
print(hashlib.sha256(f"{CERT}:com.pelisjuanita.app::pj_seed_ncuJEqlQ2784Z4hxGw0X:{m}".encode()).hexdigest()+f".{m}")
PY
)
curl -s -A "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 Chrome/119 Mobile Safari/537.36" \
     "https://pelisjuanita.com/tv/app/movies.php?pagina=1&app_version=9&pj_token=$TOK" | head -c 400
```

Resultado esperado: `HTTP 200` y `{"status":"success",...`.

---

## 6. Correspondencia con el código

| Necesidad | Función |
|---|---|
| Construir token | `PelisJuanitaApi.makeToken(config, path="", nowSeconds)` |
| URL firmada | `PelisJuanitaApi.buildUrl(endpoint, query, config)` |
| Leer preferencias | `PelisJuanitaApi.tokenConfig(context)` |
| Seed viva | `version.php` desde `PelisJuanitaProvider.ensureSeedInfo()` |
| Catálogo | `PelisJuanitaApi.parseCatalog(json)` |
| Detalle película | `PelisJuanitaApi.parseMovieDetail(json)` |
| Detalle serie / episodios | `PelisJuanitaApi.parseSeriesDetail` / `parseEpisodePage` |
| Servidores | `PelisJuanitaApi.parseServers(obj)` → `decryptServerBlob(blob)` |
| Home | `PelisJuanitaApi.homeSectionNames` / `parseHomeSection` |
| Diagnóstico en Ajustes | `PelisJuanitaSettingsScreen.show(...)` |

---

## 7. Si el operador rota la APK

1. Descarga el APK nuevo y calcula el fingerprint del certificado:
   ```bash
   unzip -p Pelisjuanita.apk META-INF/CERT.RSA > /tmp/c.der
   openssl pkcs7 -inform DER -in /tmp/c.der -print_certs -out /tmp/c.pem
   openssl x509 -in /tmp/c.pem -outform DER | sha256sum
   ```
2. Actualiza **Ajustes → Certificado** con el hash resultante (o `DEFAULT_CERT_SHA256` en
   `PelisJuanitaApi.kt`).
3. Si `version.php` cambió `sec_seed`/`sec_rule`, no hay que hacer nada (se leen en cada arranque).
4. Si cambiara la clave/IV de `servidores`, actualiza `SERVERS_AES_KEY`/`SERVERS_AES_IV` en
   `PelisJuanitaApi.kt` (hoy vienen del bundle JS `index-*.js`).
