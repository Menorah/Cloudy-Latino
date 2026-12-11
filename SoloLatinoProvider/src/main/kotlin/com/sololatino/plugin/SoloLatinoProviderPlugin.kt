package com.sololatino.plugin

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

/**
 * Punto de entrada que exige CloudStream para cada extensión.
 *
 * La app carga el `.cs3`, lee `pluginClassName` del `manifest.json` y hace
 * `Class.forName(...) as Plugin`. Si la clase anotada con [CloudstreamPlugin]
 * no extiende [Plugin], el cargador lanza `ErrorLoadingException: Unable to
 * load plugin <nombre>` — era el fallo de la primera versión integrada, que
 * anotaba directamente el `MainAPI`.
 *
 * Aquí solo se registra el proveedor: los extractores propios de la app
 * (Voe, DoodStream, Streamtape…) ya vienen con ella.
 */
@CloudstreamPlugin
class SoloLatinoProviderPlugin : Plugin() {
    override fun load(context: Context) {
        // El registro en fichero se arranca aquí: es lo primero que hay
        // disponible y así cualquier fallo posterior queda anotado.
        SoloLatinoLog.start(context)
        registerMainAPI(SoloLatinoProvider())
        SoloLatinoLog.i("plugin cargado: proveedor '${SoloLatinoProvider().name}' registrado")
    }
}
