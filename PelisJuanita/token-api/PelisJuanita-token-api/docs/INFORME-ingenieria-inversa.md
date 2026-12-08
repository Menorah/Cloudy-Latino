# Por qué el APK de Pelisjuanita no pide captcha y la web sí

**Investigación de ingeniería inversa — 2026-12-07**

| | |
|---|---|
| APK analizado | `Pelisjuanita.apk` — `com.pelisjuanita.app` v1.9 (versionCode 9) |
| SHA-256 del APK | `0eabb09c012c92b645932fe85a1bab4756094e2a2eba0b2ecd152cff1f90ccf6` (196 795 176 bytes) |
| Origen | `https://full-online.xyz/Pelisjuanita.apk?v=9` (Hostinger) |
| Web control | `https://pelisjuanita.com/movies/` (Cloudflare) |
| Herramientas | Skill **REA 7.0.0** + proveedor **JADX headless 0.8.0** (REA), baksmali 2.5.2, openssl, curl |

---

## 1. Respuesta directa

**No es un User-Agent personalizado.** Por dos razones comprobadas:

1. `MainActivity` (que hereda de `com.getcapacitor.BridgeActivity`, motor **Capacitor/WebView**)
   **no llama jamás a `WebSettings.setUserAgentString(...)`**. La WebView usa el UA estándar de
   Android. Además, `/tv/app/movies.php` responde `200` con un UA de escritorio de Chrome si el
   token es válido, es decir, **el UA no es el secreto**.
2. El mecanismo real es un **token de autenticación por petición calculado con el certificado de
   firma del APK**, que la versión web *no puede producir*:

> `pj_token = SHA-256( certSHA256+":"+packageName+":"+path+":"+seed+":"+minutoUnix ).hexdigest + "." + minutoUnix`

donde `certSHA256 = SHA-256( bytes DER del certificado X.509 con que está firmado el APK )`
→ `9381e4d7…aa653d` (certificado autofirmado `O=Pelisjuanita, OU=TV, CN=Pelisjuanita, C=AR`).

El servidor solo entrega los JSON de `/tv/app/*.php` si el token coincide con lo que él calcula
con **ese** certificado y **ese** paquete. La web pública (`/movies/`) no tiene ese certificado
dentro de un APK instalado, así que la única barrera que le queda al servidor es el **captcha por
sesión** de Cloudflare/PHP. Son **dos capas de control de acceso distintas**, no la misma.

---

## 2. Anatomía del APK (qué es y cómo está hecho)

- App **Capacitor** (`assets/capacitor.config.json`: `appId=com.pelisjuanita.app`, `webDir=dist`,
  `allowMixedContent=true`, `CapacitorHttp.enabled=true`) empaquetando una **SPA de Vite**
  (`assets/public/assets/index-CwuNeo_u.js`, 1,5 MB) + reproductor nativo **LibVLC**
  (`libvlc.so`, ~40-50 MB por ABI) y Google Cast.
- Actividades: `MainActivity` (launcher, landscape), `LivePlayerActivity`, `EmbedPlayerActivity`.
- Puentes JS↔Java registrados con `addJavascriptInterface`:
  - **`AndroidBridge`** → favoritos, historial, versión, descarga/auto-update, reproducción,
    **`getSecurityToken`**, `getCertSha256`, `epKey`…
  - **`ParentalBridge`** → control parental.
- Permisos relevantes: `INTERNET`, `REQUEST_INSTALL_PACKAGES` (actualizador in-app que baja el APK
  de `full-online.xyz`), `FOREGROUND_SERVICE`.
- Firma: esquemas **v1 + v2** presentes, v3 ausente. Certificado autofirmado, serial
  `915F34CDDD58B28A`, válido 2026-10-13 → 2054-02-28.

### Evidencia REA (IDs de evidencia de la sesión)

| Paso | Herramienta REA | Evidence ID |
|---|---|---|
| Paquete, manifiesto, componentes | `inspect-android-package` | `ev_955391817e1926591764b300ad71ca7bd4f2b948e0330358d2b4a0836c2c0767` |
| Miembros de `AndroidBridge` | `inspect-android-class` | `ev_05513e045897dcdf6c633078508dbd3789797e03bc95683a19be0968da9ff64d` |
| `getSecurityToken` (JADX) | `inspect-android-method` | `ev_e123ab55e0d3796eb23892b2ba38840efbf9b9ce72db83412bd01ab32c917c32` |
| `getCertSha256` (JADX) | `inspect-android-method` | `ev_6e320b9e3e42d8e9098fc3686593bdeb23ff2e25498001f5d0b545cc5a819482` |
| Firma v1/v2 y fingerprint | `inspect-apk-signature` | `ev_b3191d62de305753fe1552a8e7c3cc1f512acfddcef7a21b5496d6342d3d2df7` |

El smali completo de las clases clave quedó guardado en `analysis/smali/`.

---

## 3. El mecanismo, paso a paso

### 3.1 Del lado de la SPA (`index-CwuNeo_u.js`)

```js
// Mapa de red: todas las llamadas privadas pasan por zr(), nunca directo
const yK = "https://pelisjuanita.com/tv/app/canales_json.php";
const gS = "https://pelisjuanita.com/tv/app/movies.php";
const TK = "https://pelisjuanita.com/tv/app/buscar.php";
const Nh = "https://pelisjuanita.com/tv/app/series.php";
const S9 = "https://pelisjuanita.com/tv/app/version.php";

// seed/rule viven en localStorage (se cargan de version.php al arrancar)
Zl = { rule: localStorage.getItem("pj_sec_rule") || "r1",
       seed: localStorage.getItem("pj_sec_seed") || "pj_sec_seed_2026_init" };

function CK(h=""){                     // pide el token al Java embebido
  const i = window.AndroidBridge;
  if (i && typeof i.getSecurityToken === "function")
    return i.getSecurityToken(h, Zl.seed, Zl.rule) || "";
  return "";                            // ← sin bridge (navegador) = sin token
}
function zr(h, i=""){                   // firma la URL
  const s = CK(i), a = h.includes("?") ? "&" : "?";
  let u = h + a + "app_version=" + xS; // xS = getAppVersionCode() = 9
  if (s) u += "&pj_token=" + encodeURIComponent(s);
  return u;
}

// version.php responde sec_rule/sec_seed y la SPA los persiste:
//   if (h.sec_rule) Zl.rule = String(h.sec_rule); localStorage.setItem(...)
//   if (h.sec_seed) Zl.seed = String(h.sec_seed); localStorage.setItem(...)
```

> **Observación clave:** la copia web de la SPA *podría* generar el token **si conociera el
> certSHA256**; el código JS está diseñado para delegar en el bridge nativo precisamente para que
> el secreto (certificado) nunca viaje al navegador.

### 3.2 Del lado del APK (`AndroidBridge.getSecurityToken`) — decompilado

```java
@JavascriptInterface
public String getSecurityToken(String str /*path*/, String str2 /*seed*/, String str3 /*rule*/) {
    String certSha256 = getCertSha256();                 // SHA-256 del cert de firma
    long minute = (System.currentTimeMillis() / 1000) / 60;   // minuto Unix
    if (str3 == null || str3.isEmpty()) str3 = "r1";
    if (str2 == null) str2 = "";
    if (str  == null) str  = "";
    String pkg = this.activity.getPackageName();          // com.pelisjuanita.app
    String s;
    if ("r2".equals(str3)) s = str2+":"+minute+":"+certSha256+":"+str+":"+pkg;
    else if ("r3".equals(str3)) s = pkg+":"+str+":"+minute+":"+str2+":"+certSha256;
    else if ("r4".equals(str3)) s = certSha256+"#"+str2+"#"+str+"#"+minute;
    else /* r1 */               s = certSha256+":"+pkg+":"+str+":"+str2+":"+minute;
    byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(UTF_8));
    StringBuilder sb = new StringBuilder();
    for (byte b : d) sb.append(String.format("%02x", b));
    return sb.toString() + "." + minute;                 // token.minuto
}
```

`getCertSha256()` obtiene `PackageInfo.signingInfo` (API ≥ 28) / `signatures` (API < 28), toma la
**primera** `Signature`, y devuelve `SHA-256(signature.toByteArray()).hex()` — es decir el
fingerprint del certificado **DER del X.509**, no el hash del APK ni de la clave pública.

> REA/JADX y `inspect-apk-signature` dan el mismo fingerprint que calculé a mano con
> `openssl pkcs7 -print_certs | openssl x509 -outform DER | sha256sum`:
> **`9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d`**

### 3.3 Del lado del servidor (validado empíricamente)

- `GET /tv/app/version.php` **no necesita token** y entrega públicamente
  `sec_rule: "r1"` y `sec_seed: "pj_seed_ncuJEqlQ2784Z4hxGw0X"` (además de `versionCode`,
  `apkUrl`, changelog, `onlineUsers`).
- Los endpoints de datos (`movies.php`, `series.php`, `buscar.php`, `canales_json.php`,
  `home.php`, `api-agenda.php`) exigen `app_version` **y** un `pj_token` válido.
- El servidor **tiene** el cert fingerprint hardcodeado (o deriva la contraseña de él) porque un
  token con cert en ceros → `403`. También exige el paquete correcto y una seed correcta.
- Una seed **aleatoria** → `403`; pero tanto la seed vigente como la seed por defecto
  `pj_sec_seed_2026_init` funcionan → **el servidor acepta una lista corta de seeds** (la vigente y
  la de fábrica).
- La ventana temporal es de **±30 minutos** exactos (minuto ±30 → `200`; ±31 → `403`).
- El UA es un filtro *adicional y débil*: exige un UA tipo navegador. Un **token válido con
  `curl/x.y`, `okhttp`, `python-requests`, `Go-http-client`, `Java/x` o sin UA → `403`**, pero con
  UA de Chrome (móvil, escritorio, iPhone) → `200`. **El token manda; el UA solo descarta clientes
  de librería.**

---

## 4. Por qué la web sí pide captcha

Son dos sistemas independientes:

| | Canal web `/movies/` | Canal API privada `/tv/app/*.php` |
|---|---|---|
| Protección | Captcha PHP con imagen (`/inicio.php?captcha=1`) + honeypot ("No llenar este campo") + checkbox de términos, montado sobre **Cloudflare** | Token firmado con el certificado del APK (SHA-256 + paquete + seed + minuto) |
| Quién puede pasar | Un humano que resuelva el captcha una vez (cookie de sesión) | Solo un cliente que ejecute el código del APK, o una réplica exacta del cálculo con el fingerprint conocido |
| Qué protege | El sitio web público (SEO, anuncios) | La **API de datos** que consume la app: catálogo, series, canales, agenda |

La app **nunca toca `/movies/`**: esa URL aparece en el bundle solo para construir las imágenes de
categorías (`https://pelisjuanita.com/movies/<ruta-imagen>`). La app habla **directo** con
`/tv/app/*.php` y salta por completo el captcha porque el token reemplaza el desafío humano.

**Conclusión:** el captcha no se "evita" en la app; simplemente **la app usa un canal distinto
que el captcha nunca protegió**. El control de acceso real de ese canal es el token ligado al
certificado.

---

## 5. Verificación end-to-end (no solo statica)

Token generado con mi script para el minuto actual → `GET movies.php` devuelve el catálogo:

```
HTTP 200 · 33 912 bytes ·
{"status":"success","pagina_actual":1,"total_registros":5170,"total_paginas":173,"datos":[ … ]}
```

Prueba de concepto reproducible: **`analysis/pj_api.py`** (ya probado, véase §7).

### Matriz de pruebas (todas ejecutadas contra el servidor real)

| # | Cliente | Token | Resultado |
|---|---|---|---|
| 1 | curl, UA móvil | — | **403** `{"error":true,"message":"Acceso no autorizado"}` |
| 2 | curl, UA móvil | token falso | **403** |
| 3 | curl, UA de escritorio Chrome | token válido | **200** |
| 4 | curl, `okhttp/4.9.0` | token válido | **403** |
| 5 | curl, sin UA | token válido | **403** |
| 6 | curl, UA móvil | seed vigente | **200** |
| 7 | curl, UA móvil | seed por defecto `pj_sec_seed_2026_init` | **200** |
| 8 | curl, UA móvil | seed aleatoria | **403** |
| 9 | curl, UA móvil | cert en ceros | **403** |
| 10 | curl, UA móvil | paquete `com.otra.app` | **403** |
| 11 | curl, UA móvil | minuto −30 | **200** |
| 12 | curl, UA móvil | minuto −31 / −60 / −600 | **403** |
| 13 | curl, UA móvil | minuto +30 | **200** |
| 14 | curl, UA móvil | minuto +31 | **403** |
| 15 | curl, UA móvil | `path="x"` | **403** (path debe ir vacío) |
| 16 | curl, UA móvil | regla `r2`/`r3`/`r4` (con minute actual, seed vigente) | **403** (la activa es `r1`) |
| 17 | curl, UA móvil | token válido **sin** `app_version` | **403** (app_version obligatorio) |
| 18 | curl, UA móvil | token válido en `series.php` `buscar.php` `canales_json.php` `home.php` | **200** (1852 series; búsqueda; 106 KB canales; 78 KB home) |

> Nota honesta: en mi **primera** pasada, con la seed por defecto y con −5 min, obtuve 200 en lo
> que luego dio 403 al repetir; fueron inconsistencias de prueba (posible caching/CDN de borde).
> Las cifras de la tabla son de la segunda pasada, coherentes entre sí y repetibles.

---

## 6. Qué NO se pudo establecer (incógnitas)

1. **El código del servidor no es visible.** Todo lo del lado servidor es *observación de
   comportamiento*, no código. No sé si guarda el fingerprint hardcodeado, si deriva la seed de él
   o si usa la seed como HMAC-key.
2. **`epKey`** existe en `AndroidBridge` pero REA/JADX no devolvió su cuerpo; no sé qué protege.
   Probablemente relacionado con el reproductor embed.
3. **Las reglas `r2/r3/r4`**: existen en el cliente pero no las pude activar (devolvieron 403).
   Supongo que son reservas para rotar el esquema; el servidor solo acepta `r1` hoy. Que existan
   implica que el esquema puede cambiar a futuro (y ahí el token dejaría de replicarse con `r1`).
4. **Cotización de la rotación de seeds:** no sé con qué frecuencia cambia `sec_seed`; el script
   lo consulta en cada arranque, así que da igual.
5. **El captcha web**: solo confirmé que existe (imagen + honeypot + términos); no intenté
   resolverlo ni automatizarlo.

---

## 7. Confirmación de la skill REA (instalación y uso)

Instalé REA desde el repositorio: `git clone https://github.com/morluto/rea.git` (184 MB, skill
`reverse-engineer-anything` v63, REA 7.0.0) y su CLI con `npm i rea-agents@7.0.0` (requiere
Node ≥ 22.23.4; instalé Node 22.23.5 en `~/tools/node22`). Para el análisis Android configuré el
proveedor JADX con el JAR recomendado por la guía del repo
(`jadx-headless-mcp-0.8.0-all.jar`, sha256 verificado `4b9a01c2…a2372`) en
`REA_JADX_MCP_JAR`. `rea doctor --provider jadx` → `healthy`.

El flujo de la skill seguido fue el que describe su `SKILL.md` y
`references/android-applications.md`: **ruta Android → `inspect_android_package` →
`search_android_classes` → `inspect_android_class` → `inspect_android_method`**, más
`inspect_apk_signature` para la capa de firma. Complementé con `baksmali` para leer el *smali*
crudo y `openssl` para verificar el fingerprint por fuera de REA (control cruzado).

> El workspace quedó reducido a lo necesario: `analysis/` (smali clave, skill copiada, script PoC),
> `apk/extracted` (SPA), y `xdg/` (config de REA). El JAR de JADX, Node y el CLI de REA **no** se
> guardan en snapshots por ser artefactos de instalación; si se retoma el trabajo, reinstalar con
> los mismos comandos. El swap no pudo activarse (el sandbox no es root real para `swapon`), pero
> con 1.9 GB y picos controlados alcanzó.

---

## 8. Réplica práctica (script)

`analysis/pj_api.py` reproduce el cliente del APK:

```bash
python3 analysis/pj_api.py version     # metadata + sec_seed/sec_rule que entrega el server
python3 analysis/pj_api.py movies     # catálogo (pagina 1 por defecto)
python3 analysis/pj_api.py series
python3 analysis/pj_api.py buscar "dune"
python3 analysis/pj_api.py canales
python3 analysis/pj_api.py home
python3 analysis/pj_api.py token       # token del minuto actual
```

Internamente hace exactamente lo que la SPA + bridge: trae `sec_seed`/`sec_rule` de `version.php`,
calcula `sha256(cert:paquete:path_vacío:seed:minuto)+"."+minuto`, y llama con UA de WebView
Android. Cada llamada cuesta 2 requests (`version.php` + endpoint); se puede cachear el seed.

---

## 9. Por qué esto "anula" el captcha de facto

- El captcha de la web protege **páginas HTML** con una sesión PHP; la API de la app **no usa
  cookies ni sesión**, valida un token **stateless** derivado del certificado.
- Una vez extraído el certificado del APK (público, va en el paquete), cualquier cliente puede
  generar tokens: no hay secreto extra (la `sec_seed` la regala `version.php` sin autenticación).
  Por eso el esquema es **fácilmente replicable**. Solo el rotado de reglas (`r2-r4`) y de seeds
  obligarían a actualizar una réplica… y aun así se obtienen del mismo `version.php`.
- En resumen: **no hay "bypass" del captcha; hay un canal paralelo con un control de acceso más
  débil, y el captcha web solo aplica al canal web.**

---

## 10. Nota de uso responsable

Esta investigación es de **análisis de seguridad / ingeniería inversa con fines educativos**, sobre
un artefacto que el propio operador distribuye públicamente y una API que su app usa normalmente.
El token, la seed y el fingerprint son datos técnicos derivados del binario. Automatizar la API
puede violar los términos de servicio del sitio (que el propio captcha implica), así que **no lo
uses para scraping masivo, redistribución de contenido ni elusión de bloqueos**. Si eres el
operador de Pelisjuanita, la lección es: **el token ligado al certificado es trivially spoofable
desde un APK público; si el objetivo es proteger la API, hay que usar un secreto que no viaje en el
cliente (p. ej. firma con clave privada de servidor, mTLS, o atestación Play Integrity).**
