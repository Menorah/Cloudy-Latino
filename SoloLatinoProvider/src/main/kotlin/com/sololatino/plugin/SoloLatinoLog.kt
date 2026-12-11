package com.sololatino.plugin

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Registro de la extensión pensado para poder leerlo **sin `logcat`**.
 *
 * En Android 10+ una app normal no puede leer el búfer de `logcat` de otra app,
 * así que un `logcat -d -s SoloLatino2:V` lanzado en el propio móvil (Termux,
 * terminal…) sale **en blanco** aunque la extensión esté escribiendo. Por eso
 * cada línea se guarda además en un fichero que el usuario puede abrir y
 * compartir:
 *
 *  1. `Descargas/sololatino2.log` vía MediaStore (Android 10+; visible en
 *     cualquier gestor de archivos, sin permisos).
 *  2. `/sdcard/Download/sololatino2.log` como fichero directo (Android ≤ 9, o
 *     si la app tiene permiso de almacenamiento).
 *  3. `/sdcard/Android/data/com.lagradost.cloudstream3/files/sololatino2.log`.
 *  4. almacenamiento privado de la app.
 *
 * La ruta realmente usada se anuncia en la primera línea del fichero y en el
 * propio `logcat`.
 */
object SoloLatinoLog {

    const val TAG = "SoloLatino2"

    /** Versión del plugin: se escribe en la cabecera para saber qué build generó el registro. */
    const val PLUGIN_VERSION = 5

    private const val NOMBRE = "sololatino2.log"

    private val formato = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var fichero: File? = null

    @Volatile
    private var destino: Uri? = null

    @Volatile
    private var resolver: ContentResolver? = null

    @Volatile
    private var arrancado = false

    /** Ruta del registro en uso (null si aún no se ha arrancado). */
    val ruta: String?
        get() = destino?.let { "Descargas/$NOMBRE" } ?: fichero?.absolutePath

    fun start(context: Context) {
        if (arrancado) return
        arrancado = true
        val cabecera = "SoloLatino 2 — registro iniciado ${Date()} · plugin=$PLUGIN_VERSION"

        if (!abreEnDescargas(context)) {
            val candidatos = linkedSetOf(
                File("/sdcard/Download/$NOMBRE"),
                runCatching { context.getExternalFilesDir(null)?.let { File(it, NOMBRE) } }.getOrNull(),
                runCatching { File(context.filesDir, NOMBRE) }.getOrNull(),
            ).filterNotNull()
            for (candidato in candidatos) {
                val vale = runCatching {
                    candidato.parentFile?.mkdirs()
                    candidato.writeText("")
                    true
                }.getOrDefault(false)
                if (vale) {
                    fichero = candidato
                    break
                }
            }
            runCatching { fichero?.appendText(cabecera + "\nfichero=${fichero?.absolutePath}\n") }
        }
        i("logcat (tag $TAG) + fichero listos en: ${ruta ?: "SIN FICHERO (solo logcat)"}")
    }

    /** Crea (o recrea) `Descargas/sololatino2.log` con MediaStore. */
    private fun abreEnDescargas(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            val contentResolver = context.contentResolver
            runCatching {
                contentResolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                    arrayOf(NOMBRE),
                )
            }
            val valores = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, NOMBRE)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val nuevo = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, valores)
                ?: return false
            resolver = contentResolver
            destino = nuevo
            escribeTexto(
                "SoloLatino 2 — registro iniciado ${Date()} · plugin=$PLUGIN_VERSION\n" +
                    "fichero=Descargas/$NOMBRE\n",
            )
            true
        }.getOrDefault(false)
    }

    private fun escribeTexto(texto: String) {
        val uri = destino
        val contentResolver = resolver
        if (uri != null && contentResolver != null) {
            runCatching {
                contentResolver.openOutputStream(uri, "wa")?.use { salida ->
                    salida.write(texto.toByteArray())
                    salida.flush()
                }
            }
        } else {
            val file = fichero ?: return
            runCatching { file.appendText(texto) }
        }
    }

    private fun escribe(nivel: Char, mensaje: String) {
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
        escribeTexto("${formato.format(Date())} $nivel $mensaje\n")
    }

    fun d(mensaje: String) = escribe('D', mensaje)
    fun i(mensaje: String) = escribe('I', mensaje)
    fun w(mensaje: String) = escribe('W', mensaje)
    fun e(mensaje: String, error: Throwable? = null) {
        escribe('E', if (error == null) mensaje else "$mensaje :: ${error::class.java.simpleName}: ${error.message}")
    }
}
