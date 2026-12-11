# Instalación y publicación de la extensión

> **Nota de integración en Cloudy-Latino.** Este documento viene de la carpeta original de la
> extensión. En este repositorio el módulo vive en la raíz (`SoloLatinoProvider/`) y hereda la
> configuración de `build.gradle.kts`; no hace falta `gradlew` propio ni `scripts/libs`. Los comandos
> equivalentes son `./gradlew :SoloLatinoProvider:testDebugUnitTest`, `./gradlew make` y
> `./gradlew makePluginsJson`. El proveedor se llama **SoloLatino 2** para convivir con
> **SoloLatino**, que se mantiene sin cambios.

## Opción A — Instalar el .cs3 directamente (sin compilar)

1. Copia `artefactos/SoloLatinoProvider.cs3` a tu teléfono (es un paquete de extensión de CloudStream).
2. Ábrelo con CloudStream o ve a **Ajustes → Extensiones → pestaña "Local" → Instalar desde archivo**.
3. Reinicia la app y el proveedor **SoloLatino** aparecerá en la lista de fuentes.

> El `.cs3` ya viene compilado con la versión 1. Para actualizarlo, vuelve a compilar o usa la opción B.

## Opción B — Repositorio de GitHub (recomendada: actualizaciones automáticas)

Esta es la vía oficial descrita en la documentación de CloudStream (plantilla TestPlugins + GitHub Actions):

1. Crea un repositorio en GitHub (p. ej. `SoloLatinoExtension`) y sube TODO el contenido de esta carpeta (sin `local.properties`).
2. Crea una rama huérfana llamada `builds`:
   ```bash
   git switch --orphan builds
   git commit --allow-empty -m "builds"
   git push origin builds
   git switch main   # o master
   ```
3. Activa Actions y dale permisos de escritura:
   - `Settings → Actions → General → Allow all actions and reusable workflows`
   - `Settings → Actions → General → Read and write permissions`
4. Haz un push (o re-ejecuta el workflow "Build"). El workflow:
   - compila el plugin con `./gradlew make`,
   - genera `plugins.json`,
   - los deja en la rama `builds`.
5. En CloudStream: **Ajustes → Extensiones → Añadir repositorio** e introduce:
   ```
   https://raw.githubusercontent.com/<tu-usuario>/<tu-repo>/builds/plugins.json
   ```
6. Instala **SoloLatinoProvider** desde el repositorio. En adelante, cada push compilará y actualizará la extensión automáticamente.

## Compilar manualmente

Requisitos:

- JDK 17 o superior.
- Android SDK con `platforms;android-35` y `build-tools;35.0.0`
  (o definido en `local.properties` como `sdk.dir=/ruta/al/SDK`).

```bash
./gradlew make                              # → SoloLatinoProvider/build/SoloLatinoProvider.cs3
./gradlew makePluginsJson                  # → build/plugins.json
./gradlew :SoloLatinoProvider:testDebugUnitTest   # pruebas unitarias (41)
```

El `.cs3` es un ZIP con `manifest.json` + `classes.dex`; CloudStream lo carga dinámicamente.

## Publicar actualizaciones

- Sube la `version` del módulo en `SoloLatinoProvider/build.gradle.kts` (`version = 2`, etc.). Debe ser un entero.
- Los metadatos del proveedor (nombre, idioma, tipos soportados) viven en la clase `SoloLatinoProvider` (`mainUrl`, `name`, `lang`, `supportedTypes`).
- La clase del plugin se registra con la anotación `@CloudstreamPlugin` (mecanismo del plugin de Gradle actual).

## Primer uso: Cloudflare

Al entrar por primera vez puede que CloudStream muestre el reto de Cloudflare ("Just a moment..."). La extensión lo resuelve sola mediante `CloudflareKiller` (abre un WebView, espera el paso del reto y guarda la cookie `cf_clearance`). Si alguna vez se queda bloqueada:

1. Abre el navegador integrado de CloudStream (icono de ajustes → WebView) y visita `https://sololatino.net/`.
2. Resuelve el reto manualmente si aparece.
3. Vuelve a la extensión; las cookies quedan compartidas.

## Problemas frecuentes

| Síntoma | Causa y solución |
| --- | --- |
| "No se pudo conectar (Cloudflare)" | El reto no se resolvió: abre el sitio en el navegador integrado de la app una vez. |
| Un episodio no da enlaces | El reproductor caduca (`et`) o está en rate-limit: reintenta o elige otro servidor/idioma. |
| "La página no ofrece servidores" | Contenido aún no estrenado en el sitio, o el sitio cambió su HTML (revisa `SoloLatinoParser`). |
| Enlaces "VidHide" no funcionan | El host rotado del sitio (morencius.com, hglink.to...) cambió: añade el dominio a `VIDEHIDE_HOSTS`/`STREAMWISH_HOSTS` en `SoloLatinoResolvers.kt`. |
