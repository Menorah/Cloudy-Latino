package com.menorah.pelisjuanita

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ajustes del complemento PelisJuanita.
 *
 * Secciones:
 *  1. Modo de acceso: token automático (API de la app, sin verificación), token manual, o solo web.
 *  2. Token manual: pega un pj_token capturado de la app real (p. ej. con un proxy).
 *  3. Parámetros del token: certificado SHA-256, paquete, app_version, seed y regla.
 *  4. Cifrado de servidores (clave/IV AES) del campo "servidores" de la API.
 *  5. Diagnóstico: prueba version.php + generación de token + catálogos.
 *  6. Sesión web alternativa: abre la verificación manual clásica (WebView).
 */
internal object PelisJuanitaSettingsDialog {

    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

    @SuppressLint("SetTextI18n")
    fun show(
        context: Context,
        appApi: PelisJuanitaAppApi,
        sessionStore: PelisJuanitaSessionStore,
        onSettingsChanged: (() -> Unit)? = null,
    ) {
        val activity = context.findActivity()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(
                    context.applicationContext,
                    "Abre los Ajustes del complemento PelisJuanita desde CloudStream.",
                    Toast.LENGTH_LONG,
                ).show()
            }
            return
        }

        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread

            val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

            // ---------------------------------------------------------------- UI helpers

            fun dp(value: Int): Int = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value.toFloat(),
                activity.resources.displayMetrics,
            ).toInt()

            fun sectionLabel(text: String): TextView = TextView(activity).apply {
                this.text = text
                setTextColor(Color.parseColor("#9CA3AF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(typeface, Typeface.BOLD)
                val padH = dp(16)
                setPadding(padH, dp(14), padH, dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }

            fun bodyText(text: String, colorHex: String = "#D1D5DB"): TextView = TextView(activity).apply {
                this.text = text
                setTextColor(Color.parseColor(colorHex))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                val padH = dp(16)
                setPadding(padH, dp(2), padH, dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }

            fun makeButton(label: String, bgHex: String): Button = Button(activity).apply {
                text = label
                isAllCaps = false
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setBackgroundColor(Color.parseColor(bgHex))
                setPadding(dp(12), dp(8), dp(12), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(8) }
            }

            fun fieldRow(label: String, initial: String, hint: String, maxLines: Int = 1): Pair<LinearLayout, EditText> {
                val container = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    val padH = dp(16)
                    setPadding(padH, dp(4), padH, dp(4))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                }
                val labelView = TextView(activity).apply {
                    text = label
                    setTextColor(Color.parseColor("#9CA3AF"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                }
                val input = EditText(activity).apply {
                    setText(initial)
                    this.hint = hint
                    setTextColor(Color.WHITE)
                    setHintTextColor(Color.parseColor("#6B7280"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setSingleLine(maxLines == 1)
                    setBackgroundColor(Color.parseColor("#1F2937"))
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                }
                container.addView(labelView)
                container.addView(input)
                return container to input
            }

            // ---------------------------------------------------------------- estado inicial

            val initial = appApi.snapshotConfig()
            var selectedMode = initial.mode

            // ---------------------------------------------------------------- root

            val root = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#111318"))
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }

            val topBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.parseColor("#1B1F2A"))
                val pad = dp(12)
                setPadding(pad, pad, pad, pad)
            }

            val titleText = TextView(activity).apply {
                text = "Ajustes de PelisJuanita"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val closeBtn = makeButton("Cerrar", "#374151")
            topBar.addView(titleText)
            topBar.addView(closeBtn)

            val scroll = ScrollView(activity).apply {
                setBackgroundColor(Color.parseColor("#111318"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f,
                )
            }
            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                val pad = dp(8)
                setPadding(0, pad, 0, dp(24))
            }

            // ---------------------------------------------------------------- 1. Modo

            content.addView(sectionLabel("MODO DE ACCESO"))
            content.addView(
                bodyText(
                    "La app oficial de PelisJuanita no pasa el captcha: firma cada petición con un " +
                        "pj_token (SHA-256 del certificado + paquete + seed + minuto). Con el token " +
                        "automático el complemento lo calcula solo y NO requiere verificación humana.",
                ),
            )

            val modeGroup = RadioGroup(activity).apply {
                orientation = RadioGroup.VERTICAL
                val padH = dp(16)
                setPadding(padH, dp(4), padH, dp(4))
            }

            fun modeRadio(mode: PelisJuanitaAppApiMode): RadioButton =
                RadioButton(activity).apply {
                    // Sin id propio los tres botones valen `View.NO_ID` (-1): RadioGroup no
                    // puede distinguirlos y deja varios marcados a la vez.
                    id = View.generateViewId()
                    text = mode.label
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(0, dp(4), dp(8), dp(4))
                }

            val autoRadio = modeRadio(PelisJuanitaAppApiMode.AUTO)
            val manualRadio = modeRadio(PelisJuanitaAppApiMode.MANUAL)
            val offRadio = modeRadio(PelisJuanitaAppApiMode.OFF)
            val manualHint = bodyText(
                "Token manual: pega un pj_token recién capturado de la app (formato <sha256>.<minuto>). " +
                    "Caduca en ~3-4 minutos; es útil solo para depurar.",
                "#9CA3AF",
            )
            val offHint = bodyText(
                "Solo web: ignora la API de la app y usa la sesión web con verificación manual.",
                "#9CA3AF",
            )

            modeGroup.addView(autoRadio)
            modeGroup.addView(manualRadio)
            modeGroup.addView(offRadio)
            // La marca se pone DESPUÉS de añadirlos al grupo: si se marca antes, el grupo
            // pierde la cuenta y quedan dos opciones activas al mismo tiempo.
            modeGroup.check(
                when (selectedMode) {
                    PelisJuanitaAppApiMode.AUTO -> autoRadio.id
                    PelisJuanitaAppApiMode.MANUAL -> manualRadio.id
                    PelisJuanitaAppApiMode.OFF -> offRadio.id
                },
            )
            content.addView(modeGroup)
            content.addView(manualHint)
            content.addView(offHint)

            // ---------------------------------------------------------------- 2. Token manual

            val manualSection = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            val (tokenRow, tokenInput) = fieldRow(
                label = "pj_token manual",
                initial = initial.manualToken,
                hint = "hash-sha256.minuto (ej. 26bb5591cde6….29944959)",
            )
            manualSection.addView(tokenRow)
            content.addView(manualSection)

            // ---------------------------------------------------------------- 3. Parámetros del token

            content.addView(sectionLabel("PARÁMETROS DEL TOKEN (AVANZADO)"))
            content.addView(
                bodyText(
                    "Dejar tal cual si la API funciona. Edítalos solo si el operador rota el esquema " +
                        "(los valores por defecto corresponden a la APK oficial v1.9).",
                ),
            )
            val (certRow, certInput) = fieldRow("SHA-256 del certificado de firma", initial.certSha256, "hex 64")
            val (pkgRow, pkgInput) = fieldRow("Nombre de paquete", initial.packageName, "com.ejemplo.app")
            val (versionRow, versionInput) = fieldRow("app_version (versionCode)", initial.appVersion, "9")
            val (uaRow, uaInput) = fieldRow(
                "User-Agent del canal app (vacío = el real del dispositivo)",
                initial.appUserAgent,
                "Dalvik/2.1.0 (Linux; U; Android 14; SM-A536B)",
            )
            val (seedRow, seedInput) = fieldRow(
                "Seed manual (vacío = automática de version.php)",
                initial.seedOverride,
                "pj_seed_…",
            )
            val (ruleRow, ruleInput) = fieldRow("Regla del token (vacío = automática)", initial.ruleOverride, "r1…r4")
            content.addView(certRow)
            content.addView(pkgRow)
            content.addView(versionRow)
            content.addView(uaRow)
            content.addView(seedRow)
            content.addView(ruleRow)

            // ---------------------------------------------------------------- 3b. Catálogo

            content.addView(sectionLabel("CATÁLOGO"))
            val adultCheck = CheckBox(activity).apply {
                text = "Mostrar contenido para adultos"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                isChecked = PelisJuanitaPreferences.showAdult(activity)
                val padH = dp(16)
                setPadding(padH, dp(4), padH, dp(4))
            }
            content.addView(adultCheck)

            // ---------------------------------------------------------------- 3c. Verificación

            content.addView(sectionLabel("VERIFICACIÓN DE LA PUERTA"))
            val captchaAutoCheck = CheckBox(activity).apply {
                text = "Resolver el captcha automáticamente en el verificador"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                isChecked = PelisJuanitaPreferences.captchaAuto(activity)
                val padH = dp(16)
                setPadding(padH, dp(4), padH, dp(4))
            }
            content.addView(captchaAutoCheck)
            val captchaSilentCheck = CheckBox(activity).apply {
                text = "Verificar sin abrir el verificador cuando haga falta"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                isChecked = PelisJuanitaPreferences.captchaSilent(activity)
                val padH = dp(16)
                setPadding(padH, dp(4), padH, dp(4))
            }
            content.addView(captchaSilentCheck)
            content.addView(
                bodyText(
                    "La verificación silenciosa abre un WebView oculto sólo cuando el sitio pide la " +
                        "puerta, lo resuelve y sigue sola. Al recargar reintenta enseguida (8 s); si " +
                        "falla varias veces seguidas espera hasta un minuto. Automatizar la puerta " +
                        "con mucha frecuencia puede hacer que el sitio marque tu IP.",
                ),
            )

            val gateStatus = TextView(activity).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                val padH = dp(16)
                setPadding(padH, dp(2), padH, dp(6))
            }
            val gateTestBtn = Button(activity).apply {
                text = "Probar ahora la verificación silenciosa"
                setTextColor(Color.WHITE)
            }
            content.addView(gateTestBtn)
            content.addView(gateStatus)
            gateTestBtn.setOnClickListener {
                val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
                val previousSink = PelisJuanitaVidsrcDiag.sink
                PelisJuanitaVidsrcDiag.sink = { msg -> lines.add(msg) }
                gateTestBtn.isEnabled = false
                gateStatus.text = "Probando… (hasta 30 s)"
                PelisJuanitaSilentGate.reset()
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    val started = android.os.SystemClock.elapsedRealtime()
                    val ok = runCatching {
                        PelisJuanitaSilentGate.verify(
                            activity.applicationContext,
                            AndroidPelisJuanitaSessionStore(activity.applicationContext),
                        )
                    }.getOrDefault(false)
                    val ms = android.os.SystemClock.elapsedRealtime() - started
                    PelisJuanitaVidsrcDiag.sink = previousSink
                    val trace = lines.joinToString("\n").ifBlank { "(sin traza)" }
                    android.util.Log.i("PelisJuanita", "prueba puerta ok=$ok ms=$ms: $trace")
                    withContext(Dispatchers.Main) {
                        gateTestBtn.isEnabled = true
                        gateStatus.text = if (ok) {
                            "Verificación correcta en $ms ms: sesión guardada."
                        } else {
                            "No se pudo verificar en $ms ms. La traza está en el portapapeles."
                        }
                        runCatching {
                            val clipboard = activity
                                .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(
                                ClipData.newPlainText("verificación pelisjuanita", trace),
                            )
                        }
                    }
                }
            }

            // ---------------------------------------------------------------- 4. AES servidores

            content.addView(sectionLabel("CIFRADO DE SERVIDORES (AES)"))
            content.addView(
                bodyText(
                    "El campo «servidores» de la API llega cifrado (doble Base64 + AES-256-CBC). " +
                        "Clave e IV vienen fijos en el bundle JS de la app.",
                ),
            )
            val (keyRow, keyInput) = fieldRow("Clave AES (32 bytes)", initial.aesKey, "32 caracteres")
            val (ivRow, ivInput) = fieldRow("IV AES (16 bytes)", initial.aesIv, "16 caracteres")
            content.addView(keyRow)
            content.addView(ivRow)

            val resetRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                val padH = dp(16)
                setPadding(padH, dp(8), padH, dp(8))
            }
            val resetBtn = makeButton("Restablecer predeterminados", "#374151")
            resetRow.addView(resetBtn)
            content.addView(resetRow)

            // ---------------------------------------------------------------- 5. Diagnóstico

            content.addView(sectionLabel("DIAGNÓSTICO"))
            val diagRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                val padH = dp(16)
                setPadding(padH, dp(4), padH, dp(4))
            }
            val testBtn = makeButton("Probar conexión", "#065F46")
            diagRow.addView(testBtn)
            content.addView(diagRow)

            val diagResult = TextView(activity).apply {
                text = "Pulsa «Probar conexión» para verificar seed, token y catálogos."
                setTextColor(Color.parseColor("#A7F3D0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                val padH = dp(16)
                setPadding(padH, dp(6), padH, dp(6))
                setBackgroundColor(Color.parseColor("#0B1210"))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            content.addView(diagResult)

            // ---------------------------------------------------------------- 6. Sesión web

            content.addView(sectionLabel("SESIÓN WEB (ALTERNATIVA)"))
            val session = sessionStore.read()
            content.addView(
                bodyText(
                    if (session.hasPhpSession()) {
                        "Hay una sesión web guardada (PHPSESSID). Úsala como respaldo si la API falla."
                    } else {
                        "Sin sesión web guardada. El modo «Solo web» requiere completar la verificación."
                    },
                ),
            )
            val webRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                val padH = dp(16)
                setPadding(padH, dp(6), padH, dp(6))
            }
            val verifyBtn = makeButton("Abrir verificación web", "#1D4ED8")
            val clearSessionBtn = makeButton("Borrar sesión web", "#7C2D12")
            webRow.addView(verifyBtn)
            webRow.addView(clearSessionBtn)
            content.addView(webRow)

            // ---------------------------------------------------------------- barra inferior

            val bottomBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setBackgroundColor(Color.parseColor("#1B1F2A"))
                val pad = dp(12)
                setPadding(pad, pad, pad, pad)
            }
            val saveBtn = makeButton("Guardar y cerrar", "#065F46")
            bottomBar.addView(saveBtn)

            scroll.addView(content)
            root.addView(topBar)
            root.addView(scroll)
            root.addView(bottomBar)

            dialog.setContentView(root)
            dialog.window?.apply {
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                clearFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
                )
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }

            // ---------------------------------------------------------------- lógica

            fun updateModeVisibility() {
                manualSection.visibility = if (selectedMode == PelisJuanitaAppApiMode.MANUAL) View.VISIBLE else View.GONE
                manualHint.visibility = if (selectedMode == PelisJuanitaAppApiMode.MANUAL) View.VISIBLE else View.GONE
                offHint.visibility = if (selectedMode == PelisJuanitaAppApiMode.OFF) View.VISIBLE else View.GONE
            }

            fun collectConfig(): PelisJuanitaAppApiConfig = PelisJuanitaAppApiConfig(
                mode = selectedMode,
                manualToken = tokenInput.text.toString().trim(),
                certSha256 = certInput.text.toString().trim().ifBlank { PelisJuanitaAppApi.DEFAULT_CERT_SHA256 },
                packageName = pkgInput.text.toString().trim().ifBlank { PelisJuanitaAppApi.DEFAULT_PACKAGE_NAME },
                appVersion = versionInput.text.toString().trim().ifBlank { PelisJuanitaAppApi.DEFAULT_APP_VERSION },
                appUserAgent = uaInput.text.toString().trim(),
                seedOverride = seedInput.text.toString().trim(),
                ruleOverride = ruleInput.text.toString().trim().lowercase(),
                aesKey = keyInput.text.toString().ifBlank { PelisJuanitaAppApi.DEFAULT_AES_KEY },
                aesIv = ivInput.text.toString().ifBlank { PelisJuanitaAppApi.DEFAULT_AES_IV },
            )

            fun saveFromUi(silent: Boolean): PelisJuanitaAppApiConfig {
                val config = collectConfig()
                appApi.saveConfig(config)
                PelisJuanitaPreferences.setShowAdult(activity, adultCheck.isChecked)
                PelisJuanitaPreferences.setCaptchaAuto(activity, captchaAutoCheck.isChecked)
                PelisJuanitaPreferences.setCaptchaSilent(activity, captchaSilentCheck.isChecked)
                PelisJuanitaSilentGate.reset()
                if (!silent) {
                    Toast.makeText(activity, "Ajustes guardados", Toast.LENGTH_SHORT).show()
                }
                return config
            }

            modeGroup.setOnCheckedChangeListener { _, checkedId ->
                selectedMode = when (checkedId) {
                    autoRadio.id -> PelisJuanitaAppApiMode.AUTO
                    manualRadio.id -> PelisJuanitaAppApiMode.MANUAL
                    else -> PelisJuanitaAppApiMode.OFF
                }
                updateModeVisibility()
            }
            updateModeVisibility()

            resetBtn.setOnClickListener {
                tokenInput.setText("")
                certInput.setText(PelisJuanitaAppApi.DEFAULT_CERT_SHA256)
                pkgInput.setText(PelisJuanitaAppApi.DEFAULT_PACKAGE_NAME)
                versionInput.setText(PelisJuanitaAppApi.DEFAULT_APP_VERSION)
                uaInput.setText("")
                seedInput.setText("")
                ruleInput.setText("")
                keyInput.setText(PelisJuanitaAppApi.DEFAULT_AES_KEY)
                ivInput.setText(PelisJuanitaAppApi.DEFAULT_AES_IV)
                autoRadio.isChecked = true
                selectedMode = PelisJuanitaAppApiMode.AUTO
                updateModeVisibility()
                Toast.makeText(activity, "Valores restablecidos (pulsa Guardar para aplicar)", Toast.LENGTH_SHORT).show()
            }

            testBtn.setOnClickListener {
                saveFromUi(silent = true)
                diagResult.text = "Probando conexión con la API…"
                diagResult.setTextColor(Color.parseColor("#FDE68A"))
                scope.launch {
                    val lines = withContext(Dispatchers.IO) {
                        runCatching { appApi.runDiagnostic() }
                            .getOrElse { listOf("ERROR: ${it.message ?: it.javaClass.simpleName}") }
                    }
                    val ok = lines.none { it.startsWith("ERROR") }
                    diagResult.text = lines.joinToString("\n")
                    diagResult.setTextColor(
                        if (ok) Color.parseColor("#A7F3D0") else Color.parseColor("#FCA5A5"),
                    )
                }
            }

            verifyBtn.setOnClickListener {
                saveFromUi(silent = true)
                runCatching { dialog.dismiss() }
                PelisJuanitaVerificationDialog.show(activity, sessionStore) {
                    onSettingsChanged?.invoke()
                }
            }

            clearSessionBtn.setOnClickListener {
                sessionStore.clear()
                Toast.makeText(activity, "Sesión web borrada", Toast.LENGTH_SHORT).show()
            }

            saveBtn.setOnClickListener {
                saveFromUi(silent = false)
                onSettingsChanged?.invoke()
                runCatching { dialog.dismiss() }
            }

            closeBtn.setOnClickListener {
                runCatching { dialog.dismiss() }
            }

            dialog.setOnDismissListener {
                scope.cancel()
            }

            dialog.show()
        }
    }
}
