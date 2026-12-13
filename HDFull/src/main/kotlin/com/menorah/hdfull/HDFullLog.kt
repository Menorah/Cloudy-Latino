package com.menorah.hdfull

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
 * así que un filtro por tag lanzado desde el propio móvil sale en blanco aunque
 * la extensión escriba. Cada línea se guarda además en un fichero que el usuario
 * puede abrir y compartir:
 *
 *  1. `Descargas/hdfull.log` vía MediaStore (Android 10+).
 *  2. `/sdcard/Download/hdfull.log` como fichero directo (Android ≤ 9).
 *  3. `/sdcard/Android/data/com.lagradost.cloudstream3/files/hdfull.log`.
 *  4. almacenamiento privado de la app.
 */
internal object HDFullLog {

    const val TAG = "HDFull"

    /** Versión del plugin: aparece en la cabecera para saber qué build generó el registro. */
    const val PLUGIN_VERSION = 8

    private const val NOMBRE = "hdfull.log"

    private val formato = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var fichero: File? = null

    @Volatile
    private var destino: Uri? = null

    @Volatile
    private var resolver: ContentResolver? = null

    @Volatile
    private var arrancado = false

    val ruta: String?
        get() = destino?.let { "Descargas/$NOMBRE" } ?: fichero?.absolutePath

    fun start(context: Context) {
        if (arrancado) return
        arrancado = true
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
            runCatching {
                fichero?.appendText(
                    "HDFull — registro iniciado ${Date()} · plugin=$PLUGIN_VERSION\n" +
                        "fichero=${fichero?.absolutePath}\n",
                )
            }
        }
        i("logcat (tag $TAG) + fichero listos en: ${ruta ?: "SIN FICHERO (solo logcat)"}")
    }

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
                "HDFull — registro iniciado ${Date()} · plugin=$PLUGIN_VERSION\n" +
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

    /** Ruta legible del registro, para pegarla en el gestor de archivos. */
    fun rutaRegistro(): String = "/storage/emulated/0/Download/$NOMBRE (o Descargas/$NOMBRE)"

    /**
     * Comando listo para pegar en aShellYou con Shizuku (o en `adb shell`): vuelca las
     * líneas de la extensión a un fichero de Descargas. Sirve aunque el plugin no pueda
     * escribir el suyo propio.
     */
    fun comandoAShellYou(): String =
        "logcat -c; logcat -d -v time -s HDFull:V AndroidRuntime:E > /storage/emulated/0/Download/hdfull-logcat.txt; " +
            "echo '\n--- hdfull.log ---' >> /storage/emulated/0/Download/hdfull-logcat.txt; " +
            "cat /storage/emulated/0/Download/$NOMBRE >> /storage/emulated/0/Download/hdfull-logcat.txt"

    fun d(mensaje: String) = escribe('D', mensaje)
    fun i(mensaje: String) = escribe('I', mensaje)
    fun w(mensaje: String) = escribe('W', mensaje)
    fun e(mensaje: String, error: Throwable? = null) {
        escribe('E', if (error == null) mensaje else "$mensaje :: ${error::class.java.simpleName}: ${error.message}")
    }
}
