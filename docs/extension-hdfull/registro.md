# HDFull · cómo capturar el registro

La extensión escribe todo lo que hace (peticiones, espejos encontrados, enlaces
resueltos, errores) en **dos sitios a la vez**:

1. `logcat`, con el tag `HDFull` (nivel DEBUG e inferiores).
2. Un fichero de texto en **`Descargas/hdfull.log`** (vía MediaStore), pensado
   para leerlo sin depender de `logcat`.

## 1. Con aShellYou + Shizuku (recomendado)

`aShellYou` ejecuta los comandos con los privilegios de Shizuku (usuario
`shell`), que **sí puede leer `logcat`**; por eso este método funciona donde un
filtro de `logcat` lanzado desde el móvil sale en blanco.

1. Abre CloudStream → **HDFull → Ajustes del complemento**.
2. Pulsa **«Copiar comando aShellYou»** (queda en el portapapeles).
3. Abre **aShellYou** (con Shizuku activo) y pega el comando:

   ```
   logcat -c; logcat -d -v time -s HDFull:V AndroidRuntime:E > /storage/emulated/0/Download/hdfull-logcat.txt; echo '\n--- hdfull.log ---' >> /storage/emulated/0/Download/hdfull-logcat.txt; cat /storage/emulated/0/Download/hdfull.log >> /storage/emulated/0/Download/hdfull-logcat.txt
   ```

   - `logcat -c` limpia el búfer para que el registro empiece limpio.
   - `-d` vuelca lo que hay y termina.
   - `-s HDFull:V` deja pasar **todas** las líneas del tag `HDFull`.
   - El resultado se concatena con el contenido de `hdfull.log`.

4. **Orden importante**: limpia (`logcat -c`), luego reproduce en CloudStream el
   capítulo que falla, y **después** lanza el volcado.
5. Comparte el fichero **`Descargas/hdfull-logcat.txt`**.

Si prefieres lanzarlo «en vivo», sin `-d`:

```
logcat -v time -s HDFull:V > /storage/emulated/0/Download/hdfull-logcat.txt
```

## 2. Sin Shizuku

- Copia directamente **`Descargas/hdfull.log`** (el plugin lo escribe él mismo).
- También está la ruta interna:
  `/storage/emulated/0/Android/data/com.lagradost.cloudstream3/files/hdfull.log`.

## Qué contiene el registro

La cabecera indica la versión del complemento:

```
HDFull — registro iniciado ... · plugin=6
```

Después, por cada reproducción:

```
loadLinks → https://hdfull.org/serie/tulsa-king/3/1
loadLinks: 15 espejo(s) reproducibles → {LAT=2, SUB=3, ESP=8, ENG=2}
PowVideo: página OK (21684 B) · token=0 car.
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
