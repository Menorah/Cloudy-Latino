# Diagnóstico con datos reales (2026-12-08)

Evidencia de que la lógica implementada en `PelisJuanitaApi.kt` funciona contra el servidor real:
se portó la misma lógica a Python en el sandbox (mismo algoritmo, mismo parser, mismo descifrado) y
se ejecutó contra `https://pelisjuanita.com/tv/app/*.php`.

## Resumen

| Prueba | Resultado |
|---|---|
| `version.php` (sin token) | `200` · `sec_rule=r1`, `sec_seed=pj_seed_ncuJEqlQ2784Z4hxGw0X`, `versionCode=9`, `onlineUsers=1136` |
| `movies.php?pagina=1` (token) | `200` · **30 objetos**, `total_paginas=173` |
| `movies.php?orden=estrenos` (token) | `200` · `total_registros=22650` |
| `movies.php?slug=dreamquil` (token) | `200` · `titulo=DreamQuil`, `es_adulto=0` |
| `servidores` de `dreamquil` | **4 servidores descifrados**: `VOE`, `DOOD`, … |
| `series.php?slug=el-don&t=1` (token) | `200` · **2 episodios**, primero `titulo=Episodio 1`, `enum=1` |
| `series.php?slug=el-don&t=1&e=1` (token) | `200` · servidor `BYSE` (`https://bysesukior.com/e/umrbx1gt5a36`) |
| `home.php` (token) | `200` · 29 `categoria` (canales, deportes, estrenos, últimas agregadas…) |
| `buscar.php?q=dune` (sin token) | `200` · 12 resultados |
| `canales_json.php` (sin token) | `200` · lista de canales |

## Matriz de rechazo (control negativo)

| Petición | HTTP |
|---|---|
| UA móvil, sin token | 403 |
| token falso | 403 |
| cert en ceros | 403 |
| package `com.otra.app` | 403 |
| seed aleatoria | 403 |
| minuto −31 / ±60 / −600 | 403 |
| `path="x"` | 403 |
| regla `r2`/`r3`/`r4` (hoy) | 403 |
| UA `okhttp` / `python-requests` / `curl` / sin UA (token válido) | 403 |
| UA navegador + token válido | 200 |
| seed vigente o `pj_sec_seed_2026_init` | 200 |

## Salida completa (port a Python)

```text
catalogo: objetos: 30 | primero: DreamQuil | total_paginas: 173
detalle: titulo: DreamQuil | es_adulto: 0
servidores: 4 [{'server': 'VOE', 'audio': 'SUBTITULADA', 'quality': 'HD', 'url': 'https://voe.sx/e/vmx1lbdlj2os'},
               {'server': 'DOOD', 'audio': 'SUBTITULADA', 'quality': 'HD', 'url': 'https://doodstream.com/e/994kout61d5u'}]
episodios: 2 | primero: Episodio 1 1
home secciones: ['Canales en Vivo', 'Deportes', ..., 'Películas Estrenos',
                 'Top Series', 'Películas más vistas esta semana', 'Destacadas por Pelisjuanita',
                 'Series Favoritas', 'Últimas Películas Agregadas', 'Últimas Series Agregadas']
```

## Blob de servidores (prueba reproducible)

- Entrada (episodio `el-don-1x1`, doble base64):

  ```
  TGtFK2NyVjMzQmpWUXZWYVEyR1RadUhtYWhMblg5ZWgzQUR4bTNNQ1RYRTNjbmtYUFl6Q1o5c2svY3VBOXdqUEZjbCttblFPdGpkS1Y5VTl0QkFNRXYydDdJaUNxek5jRUt3Zm4yNWFadEhsazZZVzRaenBKSjlWZFVLR1RuT2hkQXAxSVpQcUJTaGttbXdrU2NWNDk2T0dnWHY4WmtXa3dVUnRqZHMrNGxNQ0luR2gybU14azFuVVNyMmptMUZyYkJQQUhBTnJBdjNKQVhjNVg5SkQ0Zz09
  ```

- Salida descifrada (AES-128-CBC, clave/IV del APK):

  ```json
  {"id":954298,"slug":"el-don-1x1","audio":"LATINO","quality":"HD",
   "url":"https://bysesukior.com/e/umrbx1gt5a36","server_name":"BYSE","ServerName":"BYSE"}
  ```

Este par entrada/salida es el que usa el test `server blob decrypts to the original AES-CBC payload`.

## Nota de método

No se ejecutó el APK ni se automatizó el captcha web. Todo se obtiene del canal JSON que la propia
app usa, con el token derivado del certificado público del APK. Uso educativo/verificación técnica.
