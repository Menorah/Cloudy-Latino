package com.sololatino.plugin

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Registro de la extensión pensado para poder leerlo **sin `logcat`**.
 *
 * En Android 10+ una app normal (Termux, un gestor de archivos…) no puede leer
 * el búfer de `logcat` de otra app, así que un `logcat -d -s SoloLatino2:I`
 * lanzado en el propio móvil sale **en blanco** aunque la extensión esté
 * escribiendo. Por eso cada línea se guarda además en un fichero que el
 * usuario puede abrir y compartir:
 *
 *  1. `/sdcard/Download/sololatino2.log` (lo primero que se intente)
 *  2. `/sdcard/Android/data/com.lagradost.cloudstream3/files/sololatino2.log`
 *  3. almacenamiento privado de la app (último recurso)
 *
 * La ruta realmente usada se anuncia en la primera línea del fichero y en el
 * propio `logcat`.
 */
object SoloLatinoLog {

    const val TAG = "SoloLatino2"

    /** Versión del plugin: se escribe en la cabecera para saber qué build generó el registro. */
    const val PLUGIN_VERSION = 3

    private val formato = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var fichero: File? = null

    @Volatile
    private var arrancado = false

    /** Ruta del fichero de registro en uso (null si aún no se ha arrancado). */
    val ruta: String?
        get() = fichero?.absolutePath

    fun start(context: Context) {
        if (arrancado) return
        arrancado = true
        val candidatos = linkedSetOf(
            File("/sdcard/Download/sololatino2.log"),
            runCatching { context.getExternalFilesDir(null)?.let { File(it, "sololatino2.log") } }.getOrNull(),
            runCatching { File(context.filesDir, "sololatino2.log") }.getOrNull(),
        ).filterNotNull()

        for (candidato in candidatos) {
            val vale = runCatching {
                candidato.parentFile?.mkdirs()
                // Se empieza de cero en cada arranque del plugin: el fichero
                // se queda pequeño y siempre corresponde a la última sesión.
                candidato.writeText("")
                candidato.appendText("SoloLatino 2 — registro iniciado ${Date()}\n")
                candidato.appendText("plugin=$PLUGIN_VERSION fichero=${candidato.absolutePath}\n")
                true
            }.getOrDefault(false)
            if (vale) {
                fichero = candidato
                break
            }
        }
        i("logcat y fichero listos: ${ruta ?: "SIN FICHERO (solo logcat)"}")
    }

    private fun escribe(nivel: Char, mensaje: String) {
        val linea = "${formato.format(Date())} $nivel $mensaje"
        Log.println(
            when (nivel) {
                'E' -> Log.ERROR
                'W' -> Log.WARN
                'D' -> Log.DEBUG
                else -> Log.INFO
            },
            TAG,
            mensaje,
        )
        val destino = fichero ?: return
        runCatching { destino.appendText(linea + "\n") }
    }

    fun d(mensaje: String) = escribe('D', mensaje)
    fun i(mensaje: String) = escribe('I', mensaje)
    fun w(mensaje: String) = escribe('W', mensaje)
    fun e(mensaje: String, error: Throwable? = null) {
        escribe('E', if (error == null) mensaje else "$mensaje :: ${error::class.java.simpleName}: ${error.message}")
    }
}
