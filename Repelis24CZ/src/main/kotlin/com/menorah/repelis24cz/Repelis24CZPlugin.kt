package com.menorah.repelis24cz

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class Repelis24CZPlugin : Plugin() {
    override fun load(context: Context) {
        // El contexto debe guardarse antes de registrar nada: la sesión lo
        // necesita para el WebView que resuelve el reto del sitio.
        Repelis24CZSession.attach(context)
        registerMainAPI(Repelis24CZProvider())
        registerExtractorAPI(Repelis24CZVimeosExtractor())
        registerExtractorAPI(Repelis24CZVoeExtractor())
    }
}
