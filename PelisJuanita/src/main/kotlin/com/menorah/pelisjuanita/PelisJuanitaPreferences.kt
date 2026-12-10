package com.menorah.pelisjuanita

import android.content.Context

/**
 * Preferencias del complemento que no forman parte del token.
 *
 * Se guardan en el mismo archivo que usaban las versiones 10/11 (`pelisjuanita_settings_v1`) para
 * que quien ya había activado el contenido para adultos no pierda la elección al actualizar.
 */
internal object PelisJuanitaPreferences {

    private const val PREFS_NAME = "pelisjuanita_settings_v1"
    private const val KEY_ADULT = "show_adult"
    private const val KEY_CAPTCHA_AUTO = "captcha_auto"
    private const val KEY_CAPTCHA_SILENT = "captcha_silent"

    // Claves heredadas del token (v10/v11): se copian una sola vez al almacén nuevo.
    private const val KEY_API_MODE = "api_mode"
    private const val KEY_SEED = "api_seed"
    private const val KEY_RULE = "api_rule"
    private const val KEY_CERT = "api_cert"
    private const val KEY_PACKAGE = "api_package"

    private fun prefs(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun showAdult(context: Context): Boolean = prefs(context).getBoolean(KEY_ADULT, false)

    fun setShowAdult(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ADULT, value).apply()
    }

    /**
     * Rellenar solo el captcha de la puerta cuando el verificador está abierto.
     * Activado por defecto: es lo que evita teclear el código a mano.
     */
    fun captchaAuto(context: Context): Boolean = prefs(context).getBoolean(KEY_CAPTCHA_AUTO, true)

    fun setCaptchaAuto(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_CAPTCHA_AUTO, value).apply()
    }

    /**
     * Resolver la puerta sin abrir el verificador cuando aparece (verificación silenciosa).
     * Desactivado por defecto: automatizar la puerta con más frecuencia puede acelerar el
     * marcado de la IP, así que la decide el usuario.
     */
    fun captchaSilent(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CAPTCHA_SILENT, false)

    fun setCaptchaSilent(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_CAPTCHA_SILENT, value).apply()
    }

    /**
     * Copia a [`PelisJuanitaAppApiStore`] la configuración de token guardada por v10/v11
     * (`api_mode`, `api_cert`, `api_package`, `api_seed`, `api_rule`) la primera vez que se usa
     * esta versión. Devuelve `true` si migró algo.
     */
    fun migrateLegacyTokenSettings(context: Context, store: PelisJuanitaAppApiStore): Boolean {
        val legacy = prefs(context)
        if (legacy.contains("api_mode") || legacy.contains(KEY_SEED) || legacy.contains(KEY_CERT)) {
            // Solo si el almacén nuevo sigue sin configurar.
            val current = store.read()
            val untouched = current.mode == PelisJuanitaAppApiMode.AUTO &&
                current.seedOverride.isBlank() &&
                current.ruleOverride.isBlank() &&
                current.certSha256 == PelisJuanitaAppApi.DEFAULT_CERT_SHA256 &&
                current.packageName == PelisJuanitaAppApi.DEFAULT_PACKAGE_NAME
            if (untouched) {
                val legacyMode = legacy.getString(KEY_API_MODE, "").orEmpty().trim().lowercase()
                val mode = when (legacyMode) {
                    "heredada", "legacy", "web" -> PelisJuanitaAppApiMode.OFF
                    "manual" -> PelisJuanitaAppApiMode.MANUAL
                    "apk", "auto", "" -> PelisJuanitaAppApiMode.AUTO
                    else -> PelisJuanitaAppApiMode.AUTO
                }
                store.save(
                    current.copy(
                        mode = mode,
                        seedOverride = legacy.getString(KEY_SEED, "").orEmpty().trim()
                            .takeUnless { it.equals("auto", true) }.orEmpty(),
                        ruleOverride = legacy.getString(KEY_RULE, "").orEmpty().trim().lowercase()
                            .takeUnless { it.equals("auto", true) }.orEmpty(),
                        certSha256 = legacy.getString(KEY_CERT, "").orEmpty().trim()
                            .ifBlank { PelisJuanitaAppApi.DEFAULT_CERT_SHA256 },
                        packageName = legacy.getString(KEY_PACKAGE, "").orEmpty().trim()
                            .ifBlank { PelisJuanitaAppApi.DEFAULT_PACKAGE_NAME },
                    ),
                )
                // Se borra la marca antigua para no repetir la migración si el usuario cambia de idea.
                legacy.edit().remove(KEY_API_MODE).apply()
                return true
            }
        }
        return false
    }
}
