package com.menorah.hdfull

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.app
import com.lagradost.nicehttp.cookies
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

internal data class HDFullLoginOutcome(
    val success: Boolean,
    val cookieHeader: String = "",
    val message: String = "",
)

internal object HDFullAuthClient {
    suspend fun performLogin(
        baseUrl: String,
        username: String,
        password: String,
        uiLanguage: String,
        seedCookieHeader: String = "",
    ): HDFullLoginOutcome {
        val cleanBase = HDFullAuthHelper.normalizeBaseUrl(baseUrl)
        val cleanUser = username.trim()
        if (cleanUser.isEmpty() || password.isEmpty()) {
            return HDFullLoginOutcome(false, message = "Ingresa tu usuario/email y contraseña de HDFull.")
        }

        val lang = if (uiLanguage.equals("en", ignoreCase = true)) "en" else "es"
        var cookieMap = HDFullAuthHelper.parseCookieHeader(seedCookieHeader)
        cookieMap["language"] = lang

        val initHeaders = mapOf(
            "user-agent" to HDFullAuthHelper.DEFAULT_USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Referer" to "$cleanBase/",
        )
        val getLogin = runCatching {
            app.get("$cleanBase/login", headers = initHeaders, cookies = cookieMap, timeout = 15L)
        }.getOrElse { err ->
            return HDFullLoginOutcome(
                false,
                message = "No se pudo conectar a $cleanBase (${err.message ?: "error de red"}).",
            )
        }

        if (HDFullAuthHelper.looksLikeCloudflareChallenge(getLogin.code, getLogin.text)) {
            return HDFullLoginOutcome(
                false,
                message = "HDFull activó verificación antibots. Toca 'Abrir navegador' para iniciar sesión manualmente.",
            )
        }

        for ((k, v) in getLogin.cookies) {
            if (v.isNotBlank()) cookieMap[k] = v
        }

        val ajaxHeaders = mapOf(
            "user-agent" to HDFullAuthHelper.DEFAULT_USER_AGENT,
            "Accept" to "application/json, text/javascript, */*; q=0.01",
            "X-Requested-With" to "XMLHttpRequest",
            "Referer" to "$cleanBase/login",
            "Origin" to cleanBase,
        )
        val postLogin = runCatching {
            app.post(
                "$cleanBase/a/login",
                headers = ajaxHeaders,
                cookies = cookieMap,
                data = mapOf("username" to cleanUser, "password" to password),
                timeout = 15L,
            )
        }.getOrElse { err ->
            return HDFullLoginOutcome(
                false,
                message = "Error al enviar credenciales a $cleanBase (${err.message ?: "red"}).",
            )
        }

        for ((k, v) in postLogin.cookies) {
            if (v.isNotBlank()) cookieMap[k] = v
        }

        val rawJson = postLogin.text.trim()
        val parsed = runCatching { HDFullCrypto.JSON.readTree(rawJson) }.getOrNull()
        val status = parsed?.path("status")?.asText("")?.trim().orEmpty()
        val msgCode = parsed?.path("message")?.asText("")?.trim().orEmpty()

        if (status.equals("ERROR", ignoreCase = true)) {
            return HDFullLoginOutcome(
                false,
                message = HDFullAuthHelper.translateLoginError(msgCode),
            )
        }

        // Apply preferred web language on server session as well
        runCatching {
            val langRes = app.post(
                "$cleanBase/",
                headers = mapOf(
                    "user-agent" to HDFullAuthHelper.DEFAULT_USER_AGENT,
                    "Referer" to "$cleanBase/",
                    "Origin" to cleanBase,
                ),
                cookies = cookieMap,
                data = mapOf("action" to "change_language", "lang" to lang),
                timeout = 10L,
            )
            for ((k, v) in langRes.cookies) {
                if (v.isNotBlank()) cookieMap[k] = v
            }
        }

        // Verify authenticated home page works
        val verifyRes = runCatching {
            app.get(
                "$cleanBase/",
                headers = mapOf(
                    "user-agent" to HDFullAuthHelper.DEFAULT_USER_AGENT,
                    "Referer" to "$cleanBase/login",
                ),
                cookies = cookieMap,
                timeout = 15L,
            )
        }.getOrNull()

        if (verifyRes != null) {
            for ((k, v) in verifyRes.cookies) {
                if (v.isNotBlank()) cookieMap[k] = v
            }
            val uid = HDFullAuthHelper.extractLoggedUid(verifyRes.text)
            if (verifyRes.url.contains("/login", ignoreCase = true) ||
                (HDFullAuthHelper.looksLikeLoginPage(verifyRes.code, verifyRes.url, verifyRes.text) && uid == null)
            ) {
                return HDFullLoginOutcome(
                    false,
                    message = "HDFull no confirmó la sesión. Verifica usuario/contraseña o usa 'Abrir navegador'.",
                )
            }
        } else if (!status.equals("OK", ignoreCase = true)) {
            return HDFullLoginOutcome(
                false,
                message = "Respuesta inesperada del servidor al iniciar sesión.",
            )
        }

        cookieMap["language"] = lang
        val mergedCookieHeader = cookieMap.entries.joinToString("; ") { (k, v) -> "$k=$v" }
        return HDFullLoginOutcome(
            success = true,
            cookieHeader = mergedCookieHeader,
            message = "Sesión iniciada correctamente como $cleanUser.",
        )
    }
}

internal object HDFullSettingsDialog {
    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

    internal fun collectWebCookies(baseUrl: String): String = runCatching {
        val cm = CookieManager.getInstance()
        val urls = linkedSetOf(
            HDFullAuthHelper.normalizeBaseUrl(baseUrl),
            HDFullAuthHelper.DEFAULT_MAIN_URL,
            HDFullAuthHelper.ALT_MAIN_URL,
        )
        var merged = ""
        for (u in urls) {
            val c = cm.getCookie(u).orEmpty()
            if (c.isNotBlank()) merged = HDFullAuthHelper.mergeCookieHeaders(merged, c)
        }
        merged
    }.getOrNull().orEmpty()

    fun show(
        context: Context,
        sessionStore: HDFullSessionStore,
        onSessionUpdated: (() -> Unit)? = null,
    ) {
        val activity = context.findActivity()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(
                    context.applicationContext,
                    HDFullAuthHelper.AUTH_REQUIRED_MESSAGE,
                    Toast.LENGTH_LONG,
                ).show()
            }
            return
        }

        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

            val existing = sessionStore.read()
            var selectedUiLang = existing.normalizedLanguage()
            var selectedAudio = existing.normalizedPreferredAudio()
            var showPassword = false

            val outer = ScrollView(activity).apply {
                setBackgroundColor(Color.parseColor("#0F1218"))
                isFillViewport = true
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }

            val wrapper = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                val pad = dp(activity, 20)
                setPadding(pad, pad, pad, pad)
            }

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBox(Color.parseColor("#181D27"), Color.parseColor("#2A3344"), dp(activity, 14), dp(activity, 1))
                val pad = dp(activity, 20)
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(
                    minOf(dp(activity, 580), activity.resources.displayMetrics.widthPixels - dp(activity, 32)),
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }

            val titleTv = TextView(activity).apply {
                text = "Ajustes de HDFull"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setTypeface(typeface, Typeface.BOLD)
            }

            val subtitleTv = TextView(activity).apply {
                text = "Conecta tu cuenta gratuita de HDFull para navegar el catálogo, buscar, guardar tu progreso y reproducir enlaces."
                setTextColor(Color.parseColor("#B0BAC9"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                layoutParams = topMargin(activity, 4)
            }

            val statusBanner = TextView(activity).apply {
                val p = dp(activity, 10)
                setPadding(p, p, p, p)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = topMargin(activity, 12)
            }

            fun refreshBanner(session: HDFullSessionData, customMsg: String? = null, isError: Boolean = false) {
                when {
                    customMsg != null && isError -> {
                        statusBanner.text = customMsg
                        statusBanner.setTextColor(Color.parseColor("#FECACA"))
                        statusBanner.background = roundedBox(Color.parseColor("#3B161B"), Color.parseColor("#EF4444"), dp(activity, 8), dp(activity, 1))
                    }
                    customMsg != null -> {
                        statusBanner.text = customMsg
                        statusBanner.setTextColor(Color.parseColor("#DCFCE7"))
                        statusBanner.background = roundedBox(Color.parseColor("#133824"), Color.parseColor("#22C55E"), dp(activity, 8), dp(activity, 1))
                    }
                    session.hasPhpSession() -> {
                        val userLabel = session.username.ifBlank { "usuario web" }
                        statusBanner.text = "Sesión activa ($userLabel) en ${session.normalizedBaseUrl()}"
                        statusBanner.setTextColor(Color.parseColor("#DCFCE7"))
                        statusBanner.background = roundedBox(Color.parseColor("#133824"), Color.parseColor("#22C55E"), dp(activity, 8), dp(activity, 1))
                    }
                    session.hasCredentials() -> {
                        statusBanner.text = "Credenciales guardadas para ${session.username}. Toca 'Iniciar sesión' para verificar."
                        statusBanner.setTextColor(Color.parseColor("#FEF3C7"))
                        statusBanner.background = roundedBox(Color.parseColor("#3B2E12"), Color.parseColor("#F59E0B"), dp(activity, 8), dp(activity, 1))
                    }
                    else -> {
                        statusBanner.text = "Sin sesión iniciada. Ingresa tu cuenta o ábrela desde el navegador integrado."
                        statusBanner.setTextColor(Color.parseColor("#CBD5E1"))
                        statusBanner.background = roundedBox(Color.parseColor("#1E2533"), Color.parseColor("#3B475E"), dp(activity, 8), dp(activity, 1))
                    }
                }
            }
            refreshBanner(existing)

            val userLabel = fieldLabel(activity, "Usuario o Email", topDp = 14)
            val userInput = styledEditText(activity, "Tu usuario o correo de HDFull", existing.username).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                imeOptions = EditorInfo.IME_ACTION_NEXT
            }

            val passLabel = fieldLabel(activity, "Contraseña", topDp = 10)
            val passRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = topMargin(activity, 4)
            }
            val passInput = styledEditText(activity, "Tu contraseña", existing.password).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                imeOptions = EditorInfo.IME_ACTION_DONE
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(activity, 8)
                }
            }
            val togglePassBtn = pillButton(activity, "Ver", Color.parseColor("#2A3344")).apply {
                setOnClickListener {
                    showPassword = !showPassword
                    val pos = passInput.selectionEnd.coerceAtLeast(0)
                    passInput.inputType = if (showPassword) {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    } else {
                        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    }
                    passInput.setSelection(pos.coerceAtMost(passInput.text?.length ?: 0))
                    text = if (showPassword) "Ocultar" else "Ver"
                }
            }
            passRow.addView(passInput)
            passRow.addView(togglePassBtn)

            // Preferred Audio Row
            val audioLabel = fieldLabel(activity, "Prioridad de idioma en enlaces", topDp = 12)
            val audioOptions = listOf(
                "ALL" to "Todos",
                "LAT" to "Latino",
                "ESP" to "Castellano",
                "ESPSUB" to "Subtitulado",
            )
            val audioRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = topMargin(activity, 6)
            }
            val audioButtons = mutableMapOf<String, Button>()
            fun refreshAudioPills() {
                for ((key, btn) in audioButtons) {
                    val active = key == selectedAudio
                    btn.background = focusAwarePill(
                        if (active) Color.parseColor("#0284C7") else Color.parseColor("#232A38"),
                        if (active) Color.parseColor("#38BDF8") else Color.parseColor("#3A455B"),
                        dp(activity, 8),
                    )
                }
            }
            for ((idx, pair) in audioOptions.withIndex()) {
                val (code, label) = pair
                val b = pillButton(activity, label, Color.parseColor("#232A38")).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = dp(activity, 6)
                    }
                    setOnClickListener {
                        selectedAudio = code
                        refreshAudioPills()
                    }
                }
                audioButtons[code] = b
                audioRow.addView(b)
            }
            refreshAudioPills()

            // Site Language & Domain
            val langLabel = fieldLabel(activity, "Idioma de fichas / títulos en HDFull", topDp = 12)
            val langRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = topMargin(activity, 6)
            }
            val langButtons = mutableMapOf<String, Button>()
            fun refreshLangPills() {
                for ((key, btn) in langButtons) {
                    val active = key == selectedUiLang
                    btn.background = focusAwarePill(
                        if (active) Color.parseColor("#0284C7") else Color.parseColor("#232A38"),
                        if (active) Color.parseColor("#38BDF8") else Color.parseColor("#3A455B"),
                        dp(activity, 8),
                    )
                }
            }
            for ((idx, pair) in listOf("es" to "Español", "en" to "Inglés (Original)").withIndex()) {
                val (code, label) = pair
                val b = pillButton(activity, label, Color.parseColor("#232A38")).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = dp(activity, 8)
                    }
                    setOnClickListener {
                        selectedUiLang = code
                        refreshLangPills()
                    }
                }
                langButtons[code] = b
                langRow.addView(b)
            }
            refreshLangPills()

            val domainLabel = fieldLabel(activity, "Dominio / Mirror de HDFull", topDp = 12)
            val domainRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = topMargin(activity, 4)
            }
            val domainInput = styledEditText(activity, HDFullAuthHelper.DEFAULT_MAIN_URL, existing.normalizedBaseUrl()).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(activity, 6)
                }
            }
            val altDomainBtn = pillButton(activity, ".sbs", Color.parseColor("#2A3344")).apply {
                setOnClickListener {
                    val next = if (domainInput.text.toString().contains(".sbs", ignoreCase = true)) {
                        HDFullAuthHelper.DEFAULT_MAIN_URL
                    } else {
                        HDFullAuthHelper.ALT_MAIN_URL
                    }
                    domainInput.setText(next)
                }
            }
            domainRow.addView(domainInput)
            domainRow.addView(altDomainBtn)

            // Primary Action Buttons
            val primaryRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = topMargin(activity, 16)
            }
            val loginBtn = pillButton(activity, "Iniciar sesión y guardar", Color.parseColor("#0EA5E9")).apply {
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(activity, 8)
                }
            }
            val webBtn = pillButton(activity, "Abrir navegador", Color.parseColor("#2A3344")).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            primaryRow.addView(loginBtn)
            primaryRow.addView(webBtn)

            val footerRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = topMargin(activity, 10)
            }
            val savePrefsBtn = pillButton(activity, "Solo guardar ajustes", Color.parseColor("#232A38")).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(activity, 6)
                }
            }
            val logoutBtn = pillButton(activity, "Cerrar sesión", Color.parseColor("#542228")).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(activity, 6)
                }
            }
            val closeBtn = pillButton(activity, "Cerrar", Color.parseColor("#334155")).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            // Diagnóstico: copiar el comando que captura el registro con aShellYou + Shizuku
            val diagLabel = fieldLabel(activity, "Diagnóstico: capturar el registro con aShellYou", topDp = 12)
            val diagRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = topMargin(activity, 6)
            }
            val copyCmdBtn = pillButton(activity, "Copiar comando aShellYou", Color.parseColor("#232A38")).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(activity, 6)
                }
            }
            val copyPathBtn = pillButton(activity, "Copiar ruta del registro", Color.parseColor("#232A38")).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            diagRow.addView(copyCmdBtn)
            diagRow.addView(copyPathBtn)

            copyCmdBtn.setOnClickListener {
                copiarAlPortapapeles(activity, HDFullLog.comandoAShellYou())
                Toast.makeText(
                    activity,
                    "Comando copiado. Pégalo en aShellYou (Shizuku) y compárteme hdfull-logcat.txt de Descargas.",
                    Toast.LENGTH_LONG,
                ).show()
            }
            copyPathBtn.setOnClickListener {
                copiarAlPortapapeles(activity, HDFullLog.rutaRegistro())
                Toast.makeText(activity, "Ruta del registro copiada", Toast.LENGTH_SHORT).show()
            }

            footerRow.addView(savePrefsBtn)
            footerRow.addView(logoutBtn)
            footerRow.addView(closeBtn)

            loginBtn.setOnClickListener {
                val u = userInput.text?.toString().orEmpty().trim()
                val p = passInput.text?.toString().orEmpty()
                val b = HDFullAuthHelper.normalizeBaseUrl(domainInput.text?.toString())
                domainInput.setText(b)
                loginBtn.isEnabled = false
                loginBtn.text = "Conectando..."
                scope.launch {
                    val outcome = withContext(Dispatchers.IO) {
                        HDFullAuthClient.performLogin(
                            baseUrl = b,
                            username = u,
                            password = p,
                            uiLanguage = selectedUiLang,
                            seedCookieHeader = sessionStore.read().cookieHeader,
                        )
                    }
                    loginBtn.isEnabled = true
                    loginBtn.text = "Iniciar sesión y guardar"
                    if (outcome.success) {
                        val saved = HDFullSessionData(
                            cookieHeader = outcome.cookieHeader,
                            username = u,
                            password = p,
                            uiLanguage = selectedUiLang,
                            preferredAudio = selectedAudio,
                            baseUrl = b,
                            verifiedAtMs = System.currentTimeMillis(),
                        )
                        sessionStore.save(saved)
                        refreshBanner(saved, outcome.message, isError = false)
                        onSessionUpdated?.invoke()
                        Toast.makeText(activity, outcome.message, Toast.LENGTH_SHORT).show()
                        Handler(Looper.getMainLooper()).postDelayed({
                            if (dialog.isShowing && !activity.isFinishing) dialog.dismiss()
                        }, 600L)
                    } else {
                        refreshBanner(sessionStore.read(), outcome.message, isError = true)
                    }
                }
            }

            savePrefsBtn.setOnClickListener {
                val cur = sessionStore.read()
                val updated = cur.copy(
                    username = userInput.text?.toString().orEmpty().trim(),
                    password = passInput.text?.toString().orEmpty(),
                    uiLanguage = selectedUiLang,
                    preferredAudio = selectedAudio,
                    baseUrl = HDFullAuthHelper.normalizeBaseUrl(domainInput.text?.toString()),
                )
                sessionStore.save(updated)
                refreshBanner(updated, "Preferencias guardadas.", isError = false)
                onSessionUpdated?.invoke()
            }

            logoutBtn.setOnClickListener {
                sessionStore.clearAll()
                userInput.setText("")
                passInput.setText("")
                refreshBanner(HDFullSessionData(), "Sesión y credenciales borradas.", isError = false)
                onSessionUpdated?.invoke()
            }

            closeBtn.setOnClickListener { dialog.dismiss() }

            webBtn.setOnClickListener {
                val targetBase = HDFullAuthHelper.normalizeBaseUrl(domainInput.text?.toString())
                openWebLoginDialog(activity, targetBase) { capturedCookies ->
                    if (capturedCookies.isNotBlank()) {
                        val cur = sessionStore.read()
                        val merged = HDFullAuthHelper.mergeCookieHeaders(cur.cookieHeader, capturedCookies)
                        val updated = cur.copy(
                            cookieHeader = merged,
                            username = userInput.text?.toString().orEmpty().trim().ifEmpty { cur.username },
                            password = passInput.text?.toString().orEmpty().ifEmpty { cur.password },
                            uiLanguage = selectedUiLang,
                            preferredAudio = selectedAudio,
                            baseUrl = targetBase,
                            verifiedAtMs = System.currentTimeMillis(),
                        )
                        sessionStore.save(updated)
                        refreshBanner(updated, "Sesión web capturada y guardada.", isError = false)
                        onSessionUpdated?.invoke()
                    }
                }
            }

            card.addView(titleTv)
            card.addView(subtitleTv)
            card.addView(statusBanner)
            card.addView(userLabel)
            card.addView(userInput)
            card.addView(passLabel)
            card.addView(passRow)
            card.addView(audioLabel)
            card.addView(audioRow)
            card.addView(langLabel)
            card.addView(langRow)
            card.addView(domainLabel)
            card.addView(domainRow)
            card.addView(primaryRow)
            card.addView(diagLabel)
            card.addView(diagRow)
            card.addView(footerRow)

            wrapper.addView(card)
            outer.addView(wrapper)

            dialog.setContentView(outer)
            dialog.window?.apply {
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
            dialog.setOnDismissListener { scope.cancel() }
            dialog.show()
            userInput.requestFocus()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openWebLoginDialog(
        activity: Activity,
        baseUrl: String,
        onCaptured: (String) -> Unit,
    ) {
        val webDialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        webDialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val completed = AtomicBoolean(false)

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
            val p = dp(activity, 10)
            setPadding(p, p, p, p)
        }

        val statusTv = TextView(activity).apply {
            text = "Inicia sesión o regístrate en HDFull"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val saveBtn = pillButton(activity, "Guardar sesión", Color.parseColor("#16A34A")).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(activity, 8)
            }
        }
        val cancelBtn = pillButton(activity, "Cerrar", Color.parseColor("#334155"))

        topBar.addView(statusTv)
        topBar.addView(saveBtn)
        topBar.addView(cancelBtn)

        val webView = WebView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        fun finishWithCookies(autoClose: Boolean) {
            runCatching { CookieManager.getInstance().flush() }
            val cookies = collectWebCookies(webView.url ?: baseUrl)
            if (cookies.isBlank()) {
                if (!autoClose) {
                    Toast.makeText(activity, "Aún no hay cookies de sesión guardadas.", Toast.LENGTH_SHORT).show()
                }
                return
            }
            if (completed.compareAndSet(false, true)) {
                onCaptured(cookies)
                if (webDialog.isShowing && !activity.isFinishing) webDialog.dismiss()
            }
        }

        saveBtn.setOnClickListener { finishWithCookies(autoClose = false) }
        cancelBtn.setOnClickListener { webDialog.dismiss() }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = HDFullAuthHelper.DEFAULT_USER_AGENT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (url != null) statusTv.text = "Cargando ${url.take(45)}..."
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (url == null) return
                val isLoginOrRegister = url.contains("/login", ignoreCase = true) ||
                    url.contains("/register", ignoreCase = true) ||
                    url.contains("/recover", ignoreCase = true)
                val cookies = collectWebCookies(url)
                val hasSess = HDFullAuthHelper.parseCookieHeader(cookies)
                    .keys.any { it.equals("PHPSESSID", ignoreCase = true) }

                if (!isLoginOrRegister && HDFullMarkup.isSiteUrl(url, baseUrl) && hasSess) {
                    view?.evaluateJavascript(
                        "(function(){return typeof uid !== 'undefined' ? String(uid) : '';})()",
                    ) { raw ->
                        val cleaned = raw?.trim('"', ' ') ?: ""
                        if (cleaned.isNotEmpty() && cleaned != "0" && cleaned != "null") {
                            statusTv.text = "¡Sesión detectada! Guardando..."
                            finishWithCookies(autoClose = true)
                        }
                    }
                } else {
                    statusTv.text = "Inicia sesión o regístrate en HDFull"
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) {
                    statusTv.text = "Error de conexión (${error?.description ?: "reintenta"})"
                }
            }
        }

        root.addView(topBar)
        root.addView(webView)
        webDialog.setContentView(root)
        webDialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        webDialog.setOnDismissListener {
            runCatching {
                webView.stopLoading()
                webView.destroy()
            }
        }
        webDialog.show()
        webView.loadUrl("$baseUrl/login")
    }

    private fun copiarAlPortapapeles(context: Context, texto: String) {
        runCatching {
            val gestor = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            gestor.setPrimaryClip(ClipData.newPlainText("HDFull", texto))
        }
    }

    private fun fieldLabel(context: Context, text: String, topDp: Int): TextView = TextView(context).apply {
        this.text = text
        setTextColor(Color.parseColor("#D1D9E6"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTypeface(typeface, Typeface.BOLD)
        layoutParams = topMargin(context, topDp)
    }

    private fun styledEditText(context: Context, hint: String, value: String): EditText = EditText(context).apply {
        setText(value)
        this.hint = hint
        setHintTextColor(Color.parseColor("#6B768B"))
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        isSingleLine = true
        isFocusable = true
        isFocusableInTouchMode = true
        background = focusAwarePill(Color.parseColor("#111622"), Color.parseColor("#334059"), dp(context, 8))
        val hPad = dp(context, 12)
        val vPad = dp(context, 10)
        setPadding(hPad, vPad, hPad, vPad)
        layoutParams = topMargin(context, 4)
    }

    private fun pillButton(context: Context, label: String, bgColor: Int): Button = Button(context).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        isFocusable = true
        isFocusableInTouchMode = false
        background = focusAwarePill(bgColor, Color.parseColor("#475569"), dp(context, 8))
        val hPad = dp(context, 12)
        val vPad = dp(context, 8)
        setPadding(hPad, vPad, hPad, vPad)
        minHeight = dp(context, 38)
        minimumHeight = dp(context, 38)
    }

    private fun focusAwarePill(fillColor: Int, borderColor: Int, radiusPx: Int): StateListDrawable {
        val focused = roundedBox(fillColor, Color.parseColor("#38BDF8"), radiusPx, dpStroke = 3)
        val normal = roundedBox(fillColor, borderColor, radiusPx, dpStroke = 1)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun roundedBox(fillColor: Int, strokeColor: Int, radiusPx: Int, dpStroke: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fillColor)
            setStroke(dpStroke, strokeColor)
        }

    private fun topMargin(context: Context, topDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(context, topDp)
        }

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()
}
