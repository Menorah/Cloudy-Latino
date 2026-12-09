# PelisJuanita — Fix películas con único servidor vsembed.su (unholy-night)

Paquete con la corrección para el problema reportado: **https://pelisjuanita.com/movies/pelicula/unholy-night
se ve en el navegador y en la app oficial pero NO en la extensión** («Enlaces no encontrados» /
ERROR_CODE_IO_BAD_HTTP_STATUS 2004).

Todo el análisis está en **`docs/DIAGNOSTICO.md`** (causa raíz verificada en vivo, cadena
completa de vsembed, el hallazgo del corsproxy del propio sitio y la lista de comprobaciones).

## Qué contiene

```
PelisJuanita-fix-vsembed-cf/
├── README.md                        ← este índice
├── parche/
│   └── fix-vsembed-cf.patch         ← git diff unificado vs main@2677028 (2 archivos, +147/−15)
├── solo-cambios/                    ← versión FINAL de los 2 archivos tocados
│   ├── PelisJuanitaVidSrcSuExtractor.kt
│   └── build.gradle.kts             (version = 24)
├── docs/
│   ├── DIAGNOSTICO.md               ← investigación completa con evidencia en vivo
│   └── MENSAJE-PR.md                ← mensaje de PR redactado, listo para pegar en GitHub
└── verificacion/
    ├── verify_new_handshake.py       ← reproduce el handshake nuevo paso a paso (solo lectura)
    └── verificacion-2026-12-09.txt  ← salida de la verificación en vivo
```

## Cómo aplicar

1. **Opción A (parche):** sobre la raíz del repo con `main` actualizado:
   `git apply parche/fix-vsembed-cf.patch`
2. **Opción B (archivos):** copiar `solo-cambios/` sobre
   `PelisJuanita/src/main/kotlin/com/menorah/pelisjuanita/PelisJuanitaVidSrcSuExtractor.kt`
   y `PelisJuanita/build.gradle.kts`.

## Resumen en una línea

Las películas cuyo único servidor es el embed de `vsembed.su` fallan porque (1) Cloudflare da
403 a OkHttp en el fetch directo del embed y (2) el player ya no sirve `window.CONFIG` (llega
una cáscara pre-challenge). El parche reintenta embed y `vs_src.php` a través del
`/vidsrc/corsproxy.php` del propio pelisjuanita.com y, ante la cáscara del player, devuelve una
config sintética para que el WebView pase el challenge como hace la app oficial y capture el
`api_token` — la maquinaria de captura/descifrado ya existía; lo que faltaba era llegar a ella.
