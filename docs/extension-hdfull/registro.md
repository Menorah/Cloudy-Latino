# HDFull · cómo capturar el registro

La extensión escribe todo lo que hace (peticiones, espejos encontrados, enlaces
resueltos, errores) en **dos sitios a la vez**:

1. `logcat`, con el tag `HDFull` (nivel DEBUG e inferiores).
2. Un fichero de texto en **`Descargas/hdfull.log`** (vía MediaStore), pensado
   para leerlo sin depender de `logcat`.

## 1. Sin comandos (lo más fácil)

Abre el gestor de archivos del móvil → **Descargas** → comparte **`hdfull.log`**.
La extensión lo escribe sola; no hace falta terminal.

## 2. Con aShellYou + Shizuku (por si el fichero no aparece)

`aShellYou` ejecuta los comandos con los privilegios de Shizuku (usuario
`shell`), que **sí puede leer `logcat`**. Dos comandos cortos:

```
logcat -c
```

```
logcat -d -s HDFull > /storage/emulated/0/Download/hdfull.txt
```

- `logcat -c` limpia el búfer: lánzalo **antes** de reproducir el capítulo.
- `logcat -d` vuelca y termina; `-s HDFull` deja solo las líneas de la extensión.
- Comparte el fichero **`Descargas/hdfull.txt`**.

Si prefieres una sola línea: `logcat -d -s HDFull > /storage/emulated/0/Download/hdfull.txt`
(pero entonces el fichero incluye también lo anterior a la reproducción).

## 3. Rutas alternativas del fichero propio

- `Descargas/hdfull.log` (la principal).
- `/storage/emulated/0/Android/data/com.lagradost.cloudstream3/files/hdfull.log`.

## Qué contiene el registro

La cabecera indica la versión del complemento:

```
HDFull — registro iniciado ... · plugin=9
```

Después, por cada reproducción:

```
loadLinks → https://hdfull.org/serie/tulsa-king/3/1
loadLinks: 15 espejo(s) reproducibles → {LAT=2, SUB=3, ESP=8, ENG=2}
PowVideo: página OK (21684 B) · token=0 car.
captcha: propio=0 car. · app=0 car.
PowVideo: POST https://powwideo.org/embed-xxxx-920x560.html → 200
PowVideo: con token sin fuentes (21680 B)
espejo powvideo.org (1) LAT/HD720 → 0 enlace(s)
...
loadLinks: 0 enlaces extraídos de 15 espejo(s)
```

Con eso se distingue si el problema es de red (dominio caído), de captcha
(`token=0 car.`) o de parseo (fuentes encontradas pero no emitidas).

## HTML de los reproductores (si hay que mirar más)

Si hace falta, guarda desde el navegador (con la sesión de HDFull iniciada y
**con el vídeo ya reproduciéndose**):

- `https://hdfull.org/ext/...` (botón «Enlace externo» del espejo)
- la página del reproductor resultante, para cada servidor y cada idioma
- guarda la página completa (Chrome: menú → **Descargar**), con su carpeta
  `_files`

Con esos ficheros se puede reproducir el flujo exacto del sitio (token de
captcha, formularios intermedios y URL final del vídeo) sin adivinar nada.

## Por qué PowVideo y Streamplay piden intervención (v14)

Los dos reproductores envuelven su formulario en un reCAPTCHA v2 de casilla:

```js
grecaptcha.render(gcon, { sitekey: '6LfsXx4TAAAA…', callback: t => {
    $('form [name=token]').val(t); $('form').submit(); } });
```

Se comprobó en el registro que el token se obtiene sin problema
(`captcha: token con anchor=normal reason=fi (2937 car.)`), que la página deja
listas las cookies `f_<código>`, `ref_adbl` y `ref_url`, y que el POST imita una
navegación real (`Sec-Fetch-*`, `Accept`, `Referer`, `Origin`) — y aun así el
sitio contesta **«Retry later..»**. Con las claves de prueba de Google se ve que
un token generado sin resolver el reto pasa `siteverify`, pero esa comprobación
no vale para claves reales: el sitio rechaza los tokens que no vienen de un reto
resuelto por una persona. No es un bloqueo por IP (el navegador reproduce a la
vez que la app falla).

Por eso, cuando el episodio solo tiene espejos de estos dos hosts, la extensión
abre la propia página del reproductor en un WebView dentro de la app:

- Tú marcas «No soy un robot» y esperas a que cargue el reproductor.
- El plugin lee las fuentes del DOM ya cargado y las entrega como enlaces.
- Si cancelas, se deja de insistir con el resto de espejos.

Es la única vía sin saltarse el captcha: es el mismo navegador, con una persona
delante.
