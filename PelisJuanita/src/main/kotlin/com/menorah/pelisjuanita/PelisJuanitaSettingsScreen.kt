package com.menorah.pelisjuanita

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Preferencias del complemento (SharedPreferences propias, mismo archivo que la
 * sesión). En Cloudstream este objeto se abre desde:
 *   Complementos -> PelisJuanita -> ⚙ Ajustes  (Plugin.openSettings)
 */
internal object PelisJuanitaSettings {
    const val PREFS_NAME = "pelisjuanita_settings_v1"

    const val KEY_API_MODE = "api_mode"          // heredada | apk | auto
    const val KEY_ADULT = "show_adult"
    const val KEY_SEED = "api_seed"
    const val KEY_RULE = "api_rule"
    const val KEY_CERT = "api_cert"
    const val KEY_PACKAGE = "api_package"

    const val MODE_LEGACY = "heredada"
    const val MODE_APK = "apk"
    const val MODE_AUTO = "auto"

    fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun readString(context: Context, key: String): String =
        prefs(context).getString(key, "").orEmpty()

    fun readBool(context: Context, key: String, default: Boolean): Boolean =
        prefs(context).getBoolean(key, default)

    fun write(context: Context, key: String, value: String) {
        prefs(context).edit().putString(key, value).apply()
    }

    fun write(context: Context, key: String, value: Boolean) {
        prefs(context).edit().putBoolean(key, value).apply()
    }

    /**
     * Modo efectivo. Por defecto `auto`: usa el canal APK mientras no haya sesión web, así el
     * complemento arranca sin pedir el captcha. `heredada` sigue disponible para forzar la web.
     */
    fun apiMode(context: Context): String {
        val raw = readString(context, KEY_API_MODE).trim()
        return when (raw.lowercase(Locale.ROOT)) {
            MODE_APK -> MODE_APK
            MODE_LEGACY -> MODE_LEGACY
            MODE_AUTO -> MODE_AUTO
            else -> MODE_AUTO
        }
    }

    fun labelForMode(mode: String): String = when (mode) {
        MODE_APK -> "apk (siempre)"
        MODE_AUTO -> "auto (APK sin sesión)"
        else -> "heredada (web)"
    }
}

/**
 * Panel de configuración del complemento. Muestra:
 *  - modo de datos (heredada / APK / auto)
 *  - credenciales del token (certificado, paquete, regla, seed) editables
 *  - token del minuto actual (vista previa, no es un "secreto" guardado)
 *  - diagnóstico en vivo de version.php y movies.php
 *  - acceso al navegador de verificación web (modo heredado)
 */
internal object PelisJuanitaSettingsScreen {

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @SuppressLint("SetTextI18n")
    fun show(
        context: Context,
        sessionStore: PelisJuanitaSessionStore,
        onChanged: (() -> Unit)? = null,
    ) {
        val appCtx = context.applicationContext

        // En Cloudstream el pulsador de ajustes entrega un Context de Activity;
        // si no lo es (p. ej. previsualización), se usa un diálogo sin ventana propia.
        val activity = context.findActivity()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F1116"))
            val pad = dp(appCtx, 14)
            setPadding(pad, pad, pad, pad)
        }

        val title = TextView(context).apply {
            text = "PelisJuanita · Ajustes del complemento"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        container.addView(title)

        val subtitle = TextView(context).apply {
            text = "Elige cómo obtener el catálogo. El modo APK replica el token del APK oficial " +
                "y evita el captcha web cuando el canal lo exige."
            setTextColor(Color.parseColor("#9AA4B2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            val top = dp(appCtx, 4)
            setPadding(0, top, 0, 0)
        }
        container.addView(subtitle)

        // ---- Modo de datos
        val modeLabel = TextView(context).apply {
            text = "Modo de datos"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(appCtx, 14), 0, dp(appCtx, 4))
        }
        container.addView(modeLabel)

        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val modeButtons = linkedMapOf<String, Button>()
        fun refreshModeButtons() {
            val current = PelisJuanitaSettings.apiMode(appCtx)
            modeButtons.forEach { (mode, button) ->
                button.setBackgroundColor(
                    Color.parseColor(if (mode == current) "#2563EB" else "#1F2937"),
                )
            }
        }
        for (mode in listOf(PelisJuanitaSettings.MODE_LEGACY, PelisJuanitaSettings.MODE_AUTO, PelisJuanitaSettings.MODE_APK)) {
            val b = Button(context).apply {
                text = PelisJuanitaSettings.labelForMode(mode)
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(Color.WHITE)
                val h = dp(appCtx, 8)
                val v = dp(appCtx, 5)
                setPadding(h, v, h, v)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(appCtx, 6)
                }
            }
            b.setOnClickListener {
                PelisJuanitaSettings.write(appCtx, PelisJuanitaSettings.KEY_API_MODE, mode)
                refreshModeButtons()
                onChanged?.invoke()
            }
            modeButtons[mode] = b
            modeRow.addView(b)
        }
        container.addView(modeRow)
        refreshModeButtons()

        // ---- Ajustes APK
        val apkBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val top = dp(appCtx, 14)
            setPadding(0, top, 0, 0)
        }
        val apkTitle = TextView(context).apply {
            text = "Canal APK (pj_token)"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        apkBox.addView(apkTitle)

        fun makeEdit(key: String, hint: String, default: String, mask: Boolean = false): EditText {
            val saved = PelisJuanitaSettings.readString(appCtx, key)
            return EditText(context).apply {
                this.hint = hint
                setText(if (saved.isBlank()) default else saved)
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#64748B"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                if (mask) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(appCtx, 6) }
            }
        }

        val certEdit = makeEdit(
            PelisJuanitaSettings.KEY_CERT,
            "SHA-256 del certificado de firma (64 hex)",
            PelisJuanitaApi.DEFAULT_CERT_SHA256,
        )
        val pkgEdit = makeEdit(
            PelisJuanitaSettings.KEY_PACKAGE,
            "Package del APK",
            PelisJuanitaApi.DEFAULT_PACKAGE,
        )
        val ruleEdit = makeEdit(
            PelisJuanitaSettings.KEY_RULE,
            "Regla (r1 / r2 / r3 / r4)",
            PelisJuanitaApi.DEFAULT_RULE,
        )
        val seedEdit = makeEdit(
            PelisJuanitaSettings.KEY_SEED,
            "Seed (vacío = leer de version.php)",
            PelisJuanitaApi.DEFAULT_SEED,
        )
        apkBox.addView(certEdit)
        apkBox.addView(pkgEdit)
        apkBox.addView(ruleEdit)
        apkBox.addView(seedEdit)

        val adultCheck = CheckBox(context).apply {
            text = "Mostrar películas marcadas para adultos (es_adulto=1)"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            isChecked = PelisJuanitaSettings.readBool(appCtx, PelisJuanitaSettings.KEY_ADULT, false)
            val top = dp(appCtx, 8)
            setPadding(0, top, 0, 0)
        }
        apkBox.addView(adultCheck)
        container.addView(apkBox)

        // ---- Guardar
        val saveBtn = Button(context).apply {
            text = "Guardar y probar"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#16A34A"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(appCtx, 12) }
        }
        container.addView(saveBtn)

        // ---- Estado / token / diagnóstico
        val statusText = TextView(context).apply {
            setTextColor(Color.parseColor("#FACC15"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            val top = dp(appCtx, 10)
            setPadding(0, top, 0, 0)
            text = "Estado: sin probar. Pulsa «Guardar y probar»."
        }
        container.addView(statusText)

        val tokenText = TextView(context).apply {
            setTextColor(Color.parseColor("#93C5FD"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            val top = dp(appCtx, 6)
            setPadding(0, top, 0, 0)
            text = "pj_token del minuto: (pulsa «Guardar y probar»)"
        }
        container.addView(tokenText)

        val diagText = TextView(context).apply {
            setTextColor(Color.parseColor("#A7F3D0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            val top = dp(appCtx, 8)
            setPadding(0, top, 0, 0)
        }
        container.addView(diagText)

        // ---- Sesión web
        val sessionInfo = TextView(context).apply {
            val session = sessionStore.read()
            val when_ = if (session.verifiedAtMs > 0) {
                SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(session.verifiedAtMs))
            } else {
                "nunca"
            }
            text = "Sesión web: ${if (session.hasPhpSession()) "guardada ($when_)" else "sin verificar"}"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            val top = dp(appCtx, 12)
            setPadding(0, top, 0, 0)
        }
        container.addView(sessionInfo)

        val sessionRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        var settingsDialog: android.app.Dialog? = null
        val verifyBtn = Button(context).apply {
            text = "Verificar captcha"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#374151"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        verifyBtn.setOnClickListener {
            runCatching { settingsDialog?.dismiss() }
            PelisJuanitaVerificationDialog.show(context, sessionStore) { onChanged?.invoke() }
        }
        val clearBtn = Button(context).apply {
            text = "Borrar sesión"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#7C2D12"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(appCtx, 6)
            }
        }
        clearBtn.setOnClickListener {
            sessionStore.clear()
            sessionInfo.text = "Sesión web: sin verificar"
            onChanged?.invoke()
        }
        sessionRow.addView(verifyBtn)
        sessionRow.addView(clearBtn)
        container.addView(sessionRow)

        // ---- Acción de prueba en hilo aparte
        saveBtn.setOnClickListener {
            // Si el campo quedó con el valor de fábrica se guarda vacío (= "auto"): así el
            // complemento adopta la seed/regla vigentes que publica version.php.
            fun storeUnlessDefault(key: String, edit: EditText, default: String) {
                val raw = edit.text.toString().trim()
                PelisJuanitaSettings.write(appCtx, key, if (raw == default) "" else raw)
            }
            storeUnlessDefault(
                PelisJuanitaSettings.KEY_CERT,
                certEdit,
                PelisJuanitaApi.DEFAULT_CERT_SHA256,
            )
            storeUnlessDefault(
                PelisJuanitaSettings.KEY_PACKAGE,
                pkgEdit,
                PelisJuanitaApi.DEFAULT_PACKAGE,
            )
            storeUnlessDefault(PelisJuanitaSettings.KEY_RULE, ruleEdit, PelisJuanitaApi.DEFAULT_RULE)
            storeUnlessDefault(PelisJuanitaSettings.KEY_SEED, seedEdit, PelisJuanitaApi.DEFAULT_SEED)
            PelisJuanitaSettings.write(appCtx, PelisJuanitaSettings.KEY_ADULT, adultCheck.isChecked)
            onChanged?.invoke()

            tokenText.text = "Token: calculando…"
            statusText.text = "Probando version.php y movies.php…"
            statusText.setTextColor(Color.parseColor("#FACC15"))
            diagText.text = ""

            executor.execute {
                val lines = mutableListOf<String>()

                // 1. version.php (sin token): de aquí salen sec_rule y sec_seed vigentes.
                val ver = kotlinx.coroutines.runBlocking { PelisJuanitaApi.fetchRaw(PelisJuanitaApi.versionUrl()) }
                var seedInfo: PelisJuanitaApi.SeedInfo? = null
                if (ver == null || !ver.ok) {
                    lines += "version.php: ERROR ${ver?.code ?: "red"}"
                } else {
                    seedInfo = PelisJuanitaApi.parseSeedInfo(ver.text)
                    lines += "version.php: OK · v${seedInfo.versionCode} ${seedInfo.versionName}".trim()
                    lines += "sec_rule=${seedInfo.secRule}  sec_seed=${seedInfo.secSeed}"
                    lines += "en línea: ${seedInfo.onlineUsers}"
                }

                // 2. movies.php con el token calculado igual que en el provider.
                val manual = PelisJuanitaApi.tokenConfig(appCtx)
                var effective = PelisJuanitaApi.resolveConfig(manual, seedInfo)
                var probe = kotlinx.coroutines.runBlocking {
                    PelisJuanitaApi.fetch("movies.php", mapOf("pagina" to "1"), effective)
                }
                // Si el token guardado a mano ya no vale, se reintenta con la seed del servidor y,
                // si esa sí responde, se borra el valor manual para volver al modo automático.
                if ((probe == null || !probe.ok) && manual.seed.isNotBlank() && seedInfo != null) {
                    val fromServer = PelisJuanitaApi.resolveConfig(manual.copy(seed = "", rule = ""), seedInfo)
                    val retry = kotlinx.coroutines.runBlocking {
                        PelisJuanitaApi.fetch("movies.php", mapOf("pagina" to "1"), fromServer)
                    }
                    if (retry != null && retry.ok) {
                        PelisJuanitaSettings.write(appCtx, PelisJuanitaSettings.KEY_SEED, "")
                        PelisJuanitaSettings.write(appCtx, PelisJuanitaSettings.KEY_RULE, "")
                        effective = fromServer
                        probe = retry
                        lines += "seed guardada obsoleta: se usó la de version.php"
                    }
                }

                val ok = probe != null && probe.ok
                if (ok) {
                    val page = runCatching { PelisJuanitaApi.parseCatalog(probe!!.text) }.getOrNull()
                    lines += "movies.php: OK · ${page?.items?.size ?: 0} títulos" +
                        if (page?.hasNext == true) " (hay más páginas)" else ""
                } else {
                    lines += "movies.php: ERROR ${probe?.code ?: "red"}"
                    val snippet = probe?.text?.replace(Regex("\\s+"), " ")?.take(160)
                    if (!snippet.isNullOrBlank()) lines += "respuesta: $snippet"
                    lines += PelisJuanitaApi.AUTH_HINT
                }
                lines += "regla=${effective.rule} seed=${effective.seed}"
                lines += "token minuto actual: ${PelisJuanitaApi.makeToken(effective)}"

                mainHandler.post {
                    tokenText.text = "pj_token del minuto: ${PelisJuanitaApi.makeToken(effective)}"
                    diagText.text = lines.joinToString("\n")
                    statusText.text = when {
                        ok -> "✅ Canal APK operativo"
                        probe != null -> "❌ El canal APK rechazó el token (HTTP ${probe.code})"
                        else -> "❌ No hubo respuesta del canal APK (red)"
                    }
                    statusText.setTextColor(
                        Color.parseColor(if (ok) "#86EFAC" else "#FCA5A5"),
                    )
                }
            }
        }

        val contentScroll = ScrollView(context).apply {
            addView(container)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
            activity.runOnUiThread {
                val dialog = android.app.Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar)
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
                dialog.setContentView(contentScroll)
                dialog.window?.apply {
                    setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                }
                settingsDialog = dialog
                val closeBtn = Button(activity).apply {
                    text = "Cerrar"
                    isAllCaps = false
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#1F2937"))
                }
                closeBtn.setOnClickListener { dialog.dismiss() }
                container.addView(closeBtn)
                dialog.show()
            }
        } else {
            mainHandler.post {
                Toast.makeText(
                    appCtx,
                    "Ajustes de PelisJuanita: abre la configuración desde Complementos en Cloudstream.",
                    Toast.LENGTH_LONG,
                ).show()
            }
            // Mantiene el panel vivo aunque no haya Activity (tests / previsualización).
            runCatching { contentScroll.isFocusable = true }
        }
    }

    private fun dp(context: Context, value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        context.resources.displayMetrics,
    ).toInt()

    private tailrec fun Context.findActivity(): android.app.Activity? = when (this) {
        is android.app.Activity -> this
        is android.content.ContextWrapper -> baseContext.findActivity()
        else -> null
    }
}
