# Cloudy-Latino

Repositorio de extensiones no oficiales en **español latino (`mx`)** para CloudStream.

## Complementos incluidos

- **AllCalidad** (películas, series y animes; catálogo, búsqueda, temporadas y reproducción HLS desde Vimeos/Videoapp)
- **CloudyHub** (meta-catálogo TMDB + MDBList con canales por plataforma de streaming, filtros de audio y enlaces desde tus complementos ya instalados)
- **AnimeOnlineNinja** (anime y películas)
- **Latanime** (anime, películas y OVAs)
- **VerAni** (anime y películas)
- **CinecalidadAM** (películas y series)
- **CinecalidadMY** (películas)
- **CinecalidadOrg** (películas, series y anime)
- **CineHDPlus** (películas, series, anime y colecciones)
- **Cuevana3v** (películas, series y anime)
- **GnulaHD** (películas, series y anime)
- **HDFull** (películas, series, anime y novelas; requiere cuenta gratuita desde Ajustes del complemento)
- **PeliCineHD** (películas y series)
- **Pelis182** (películas, series y anime)
- **PelishaxPro** (películas, series y anime)
- **PelisJuanita** (películas y series; requiere verificación manual desde Ajustes del complemento)
- **PoseidonHD2** (películas y series)
- **Repelis24CZ** (películas y series)
- **RePelis24Shop** (películas y series)
- **RePelisHD** (películas y series)
- **SoloLatino** (películas, series, animes y doramas)
- **SoloLatino 2** (películas, series, animes y doramas; reimplementación independiente que resuelve el escudo X-SL-Render, el proxy firmado de PelisSeriesHoy y el AES + Anubis de Embed69)

## Instalación

1. En CloudStream abre **Ajustes → Extensiones → Repositorios → Añadir repositorio**.
2. Pega la URL del repositorio:

   ```text
   https://github.com/Menorah/Cloudy-Latino/releases/download/cloudstream/repo.json
   ```

3. Instala los complementos que quieras y verifica en los ajustes de idioma que **Español mexicano** (`mx`) esté activo.

## Compilación

Para compilar localmente (JDK 17 y Android SDK 35):

```bash
./gradlew make makePluginsJson
```

Al integrar cambios en `main`, GitHub Actions compila y publica `repo.json`, `repo-icon.png`, `plugins.json` y los paquetes `.cs3` en la release `cloudstream`.

## Aviso

La disponibilidad de catálogos y servidores depende de terceros y de la red del dispositivo. Este proyecto no aloja contenido multimedia ni elude DRM; úsalo solo con contenido al que tengas derecho de acceso.
