package com.menorah.sololatino

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class SoloLatinoPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(SoloLatinoProvider())
        registerExtractorAPI(SoloLatinoPelisPlayerExtractor())
        registerExtractorAPI(SoloLatinoEmbed69Extractor())
        registerExtractorAPI(SoloLatinoVoeExtractor())
        registerExtractorAPI(SoloLatinoCaseySeeExtractor())
    }
}
