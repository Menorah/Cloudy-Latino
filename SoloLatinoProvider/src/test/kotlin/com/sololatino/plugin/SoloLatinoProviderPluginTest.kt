package com.sololatino.plugin

import com.lagradost.cloudstream3.plugins.Plugin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * El cargador de CloudStream hace `Class.forName(pluginClassName) as Plugin`:
 * si la clase anotada no extiende [Plugin], la extensión no carga y la app
 * muestra "Unable to load plugin". Estas comprobaciones evitan que vuelva a
 * pasar (era el fallo de la primera integración, que anotaba el `MainAPI`).
 */
class SoloLatinoProviderPluginTest {

    @Test
    fun `el punto de entrada extiende Plugin`() {
        assertTrue(Plugin::class.java.isAssignableFrom(SoloLatinoProviderPlugin::class.java))
    }

    @Test
    fun `el proveedor no extiende Plugin`() {
        assertFalse(Plugin::class.java.isAssignableFrom(SoloLatinoProvider::class.java))
    }

    @Test
    fun `solo hay una clase anotada para cargar`() {
        val anotadas = listOf(SoloLatinoProviderPlugin::class, SoloLatinoProvider::class)
            .filter { clase -> clase.annotations.any { it.annotationClass.simpleName == "CloudstreamPlugin" } }
        assertEquals(listOf(SoloLatinoProviderPlugin::class), anotadas)
    }
}
