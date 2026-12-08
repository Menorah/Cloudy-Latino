package com.menorah.pelisjuanita

import android.content.Context
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Acceso al canal privado del APK oficial (com.pelisjuanita.app v1.9).
 *
 * Mecanismo (reconstruido por ingeniería inversa con REA/JADX + smali):
 *  - La APK usa Capacitor y habla con https://pelisjuanita.com/tv/app/<endpoint>.php
 *  - Cada petición lleva `app_version` y `pj_token`
 *  - pj_token = sha256("cert:paquete:path:seed:minuto").hex + "." + minuto  (regla r1)
 *  - cert = sha256 del certificado X.509 (DER) con que está firmada la APK
 *  - seed/regla se obtienen de version.php (público, sin token)
 *  - servidores de un título llegan cifrados en AES-128-CBC con clave e IV fijos
 *
 * Solo se usa cuando el usuario configura ``api_mode = apk`` o ``auto`` con el
 * canal verificado (captcha) sin sesión. Nada se ejecuta del APK.
 */
internal object PelisJuanitaApi {

    const val BASE_URL = "${PelisJuanitaMarkup.MAIN_URL}/tv/app"

    /** app_version esperado por el backend = versionCode del APK. */
    const val APP_VERSION = 9

    /** sha256(DER) del certificado de firma de PelisJuanita.apk 1.9. */
    const val DEFAULT_CERT_SHA256 =
        "9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d"

    const val DEFAULT_PACKAGE = "com.pelisjuanita.app"

    /** Semilla por defecto de la SPA si version.php no responde. */
    const val DEFAULT_SEED = "pj_sec_seed_2026_init"

    const val DEFAULT_RULE = "r1"

    /** Valor por defecto de las claves avanzadas: vacío = usar las constantes del APK. */
    const val AUTO = "auto"

    /** Claves del payload de descifrado (vienen del bundle JS del APK). */
    private const val SERVERS_AES_KEY = "TuClaveSecretaSuperSeguraParaServidores2026!#"
    private const val SERVERS_AES_IV = "1234567890123456"

    /** Últimas decisiones del canal APK (para Ajustes y para las pruebas). */
    private val debugLines = java.util.Collections.synchronizedList(mutableListOf<String>())

    fun debug(message: String) {
        synchronized(debugLines) {
            if (debugLines.size >= 40) debugLines.removeAt(0)
            debugLines.add(message)
        }
    }

    fun debugLog(): List<String> = synchronized(debugLines) { debugLines.toList() }

    fun clearDebug() = synchronized(debugLines) { debugLines.clear() }

    const val AUTH_HINT =
        "HTTP 401/403 del canal APK: revisa Certificado/Package/Seed/Regla en Ajustes. " +
            "Si el operador rotó la APK, vuelve a extraer el certificado (fingerprint SHA-256) y la seed de version.php."

    data class TokenConfig(
        val certSha256: String = DEFAULT_CERT_SHA256,
        val packageName: String = DEFAULT_PACKAGE,
        val rule: String = DEFAULT_RULE,
        val seed: String = DEFAULT_SEED,
    )

    data class SeedInfo(
        val secRule: String = DEFAULT_RULE,
        val secSeed: String = DEFAULT_SEED,
        val versionCode: Int = APP_VERSION,
        val versionName: String = "",
        val onlineUsers: Int = 0,
    ) {
        val secFound: Boolean
            get() = secRule.isNotBlank() && secSeed.isNotBlank()
    }

    data class ServerEntry(
        val slug: String,
        val serverName: String,
        val url: String,
        val audio: String,
        val quality: String,
    )

    data class EpisodePage(
        val season: Int,
        val episodes: List<EpisodeEntry>,
    )

    data class EpisodeEntry(
        val season: Int,
        val number: Int,
        val title: String,
        val synopsis: String,
        val runtimeMinutes: Int?,
        val airDate: String?,
        val stillUrl: String?,
    )

    data class MovieDetail(
        val title: String,
        val slug: String,
        val plot: String,
        val year: Int?,
        val rating: Double?,
        val runtimeMinutes: Int?,
        val genres: List<String>,
        val actors: List<String>,
        val director: String,
        val posterUrl: String?,
        val backdropUrl: String?,
        val trailerUrl: String?,
        val servers: List<ServerEntry>,
    )

    data class SeriesDetail(
        val title: String,
        val slug: String,
        val plot: String,
        val year: Int?,
        val rating: Double?,
        val genres: List<String>,
        val actors: List<String>,
        val director: String,
        val posterUrl: String?,
        val backdropUrl: String?,
        val trailerUrl: String?,
        val seasons: Int,
    )

    data class CatalogPage(
        val items: List<PelisJuanitaSearchRecord>,
        val hasNext: Boolean,
    )

    // ------------------------------------------------------------------ token

    /** Reproduce AndroidBridge.getSecurityToken(path, seed, rule). */
    fun makeToken(config: TokenConfig, path: String = "", nowSeconds: Long = System.currentTimeMillis() / 1000L): String {
        val minute = nowSeconds / 60L
        val seed = config.seed
        val cert = config.certSha256.lowercase(Locale.ROOT).trim()
        val pkg = config.packageName.trim()
        val payload = when (config.rule.trim().lowercase(Locale.ROOT)) {
            "r2" -> "$seed:$minute:$cert:$path:$pkg"
            "r3" -> "$pkg:$path:$minute:$seed:$cert"
            "r4" -> "$cert#$seed#$path#$minute"
            else -> "$cert:$pkg:$path:$seed:$minute"
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        val hex = buildString(digest.size * 2) { digest.forEach { append(String.format("%02x", it)) } }
        return "$hex.$minute"
    }

    /** URL de un endpoint /tv/app con app_version + pj_token. */
    fun buildUrl(endpoint: String, query: Map<String, String> = emptyMap(), config: TokenConfig): String {
        val token = makeToken(config)
        val params = linkedMapOf<String, String>()
        params.putAll(query)
        params["app_version"] = APP_VERSION.toString()
        params["pj_token"] = token
        val qs = params.entries.joinToString("&") { (k, v) -> "$k=${urlEncode(v)}" }
        val base = if (endpoint.startsWith("http")) endpoint else "$BASE_URL/$endpoint"
        val sep = if (base.contains('?')) '&' else '?'
        return "$base$sep$qs"
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    fun versionUrl(): String = "$BASE_URL/version.php?app_version=$APP_VERSION"

    // ------------------------------------------------------------------ requests

    data class ApiResponse(val code: Int, val text: String) {
        val ok: Boolean get() = code in 200..299
    }

    /** Cabeceras del canal APK: el backend rechaza (403) cualquier user-agent que no sea de navegador. */
    fun requestHeaders(): Map<String, String> = mapOf(
        "user-agent" to PelisJuanitaSessionHelper.DEFAULT_USER_AGENT,
        "Accept" to "application/json",
        "Accept-Language" to "es-MX,es;q=0.9,en;q=0.8",
        "Referer" to "${PelisJuanitaMarkup.MAIN_URL}/",
    )

    /** GET a una URL del canal APK, sin token (version.php). */
    suspend fun fetchRaw(url: String): ApiResponse? = runCatching {
        val res = com.lagradost.cloudstream3.app.get(url, headers = requestHeaders(), timeout = 20L)
        ApiResponse(res.code, res.text)
    }.getOrNull()

    /** GET a un endpoint /tv/app con el token calculado para `config`. */
    suspend fun fetch(
        endpoint: String,
        query: Map<String, String> = emptyMap(),
        config: TokenConfig,
    ): ApiResponse? = fetchRaw(buildUrl(endpoint, query, config))

    /** Configuración efectiva: overrides manuales de Ajustes + seed/regla vigentes de version.php. */
    fun resolveConfig(manual: TokenConfig, seedInfo: SeedInfo?): TokenConfig {
        val seed = manual.seed.takeUnless { it.isBlank() || it.equals(AUTO, true) }
            ?: seedInfo?.secSeed?.takeIf { it.isNotBlank() }
            ?: DEFAULT_SEED
        val rule = manual.rule.takeUnless { it.isBlank() || it.equals(AUTO, true) }
            ?: seedInfo?.secRule?.takeIf { it.isNotBlank() }
            ?: DEFAULT_RULE
        return manual.copy(seed = seed, rule = rule)
    }

    // --------------------------------------------------------------------- JSON

    /** Extrae una propiedad de string de un objeto JSON plano sin depender de un parser concreto. */
    fun stringField(json: String, key: String): String? {
        val regex = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
        val raw = regex.find(json)?.groupValues?.get(1) ?: return null
        return unescapeJson(raw)
    }

    fun intField(json: String, key: String): Int? {
        val regex = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(-?\\d+)")
        return regex.find(json)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun unescapeJson(value: String): String {
        if ('\\' !in value) return value
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (val n = value[i + 1]) {
                    'n' -> out.append('\n'); 'r' -> out.append('\r'); 't' -> out.append('\t')
                    '"' -> out.append('"'); '\\' -> out.append('\\'); '/' -> out.append('/')
                    'u' -> {
                        val hex = value.substring(i + 2, minOf(i + 6, value.length))
                        out.append(hex.toIntOrNull(16)?.toChar() ?: ' ')
                        i += 4
                    }
                    else -> out.append(n)
                }
                i += 2
            } else {
                out.append(c); i++
            }
        }
        return out.toString()
    }

    /**
     * Parsea la respuesta de movies.php / series.php / buscar.php.
     * tipo == "serie" -> serie; el resto -> película (buscar.php a veces omite tipo).
     */
    fun parseCatalog(json: String, assumeSeries: Boolean = false): CatalogPage {
        val items = mutableListOf<PelisJuanitaSearchRecord>()
        val datosIdx = json.indexOf("\"datos\"")
        if (datosIdx >= 0) {
            val arrayStart = json.indexOf('[', datosIdx)
            if (arrayStart >= 0) {
                for (obj in splitTopLevelObjects(json, arrayStart)) {
                    val record = parseRecord(obj, assumeSeries) ?: continue
                    items += record
                }
            }
        }
        val current = intField(json, "pagina_actual") ?: 1
        val total = intField(json, "total_paginas") ?: current
        return CatalogPage(items = items, hasNext = current < total)
    }

    private fun parseRecord(obj: String, assumeSeries: Boolean = false): PelisJuanitaSearchRecord? {
        val slug = stringField(obj, "slug")?.trim().orEmpty()
        if (slug.isEmpty()) return null
        val title = stringField(obj, "titulo")?.trim()
            ?: stringField(obj, "nombre")?.trim()
            ?: return null
        if (title.isEmpty()) return null
        val tipo = stringField(obj, "tipo")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        // series.php no siempre manda `tipo`; ahí se asume serie, y si hay `temporadas` también.
        val isSeries = tipo == "serie" || tipo == "series" ||
            (tipo.isEmpty() && (assumeSeries || stringField(obj, "temporadas") != null))
        val url = if (isSeries) {
            "${PelisJuanitaMarkup.MAIN_URL}/series/ver-serie/$slug"
        } else {
            "${PelisJuanitaMarkup.MAIN_URL}/movies/pelicula/$slug"
        }
        val rating = stringField(obj, "votos")?.toDoubleOrNull()?.takeIf { it > 0.0 }
        val year = stringField(obj, "fecha_estreno")?.let(::extractYear)
            ?: stringField(obj, "año")?.let(::extractYear)
        val genres = stringField(obj, "genero")?.split(',')
            ?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        return PelisJuanitaSearchRecord(
            id = intField(obj, "id")?.toLong() ?: 0L,
            tmdbId = intField(obj, "TMDbId")?.toLong() ?: 0L,
            kind = if (isSeries) PelisJuanitaItemKind.Series else PelisJuanitaItemKind.Movie,
            title = title,
            originalTitle = stringField(obj, "titulo_original")?.trim().orEmpty(),
            slug = slug,
            url = url,
            posterUrl = PelisJuanitaMarkup.resolvePosterUrl(stringField(obj, "img_frente")),
            backdropUrl = PelisJuanitaMarkup.resolveBackdropUrl(stringField(obj, "img_fondo")),
            rating = rating,
            genres = genres,
            year = year,
            quality = stringField(obj, "calidad")?.trim().takeUnless { it.isNullOrEmpty() },
            synopsis = stringField(obj, "sinopsis")?.trim().orEmpty(),
            seasonsCount = stringField(obj, "temporadas")?.toIntOrNull(),
        )
    }

    private fun extractYear(raw: String): Int? =
        Regex("(19|20)\\d{2}").find(raw)?.value?.toIntOrNull()

    /** Recorre un array JSON de nivel superior y devuelve cada objeto { ... } completo. */
    fun splitTopLevelObjects(json: String, arrayStart: Int): List<String> {
        val objects = mutableListOf<String>()
        var depth = 0
        var inString = false
        var escaped = false
        var objStart = -1
        var i = arrayStart
        while (i < json.length) {
            val c = json[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> {
                        if (depth == 1) objStart = i
                        depth++
                    }
                    '}' -> {
                        depth--
                        if (depth == 1 && objStart >= 0) {
                            objects += json.substring(objStart, i + 1)
                            objStart = -1
                        } else if (depth == 0) return objects
                    }
                    ']' -> if (depth == 0) return objects
                    '[' -> depth++
                }
            }
            i++
        }
        return objects
    }

    fun parseSeedInfo(json: String): SeedInfo = SeedInfo(
        secRule = stringField(json, "sec_rule")?.trim().takeUnless { it.isNullOrEmpty() } ?: DEFAULT_RULE,
        secSeed = stringField(json, "sec_seed")?.trim().takeUnless { it.isNullOrEmpty() } ?: DEFAULT_SEED,
        versionCode = intField(json, "versionCode") ?: APP_VERSION,
        versionName = stringField(json, "versionName").orEmpty(),
        onlineUsers = intField(json, "onlineUsers") ?: 0,
    )

    fun parseEpisodePage(json: String, requestedSeason: Int): EpisodePage {
        val season = intField(json, "temporada") ?: requestedSeason
        val episodes = mutableListOf<EpisodeEntry>()
        val idx = json.indexOf("\"episodios\"")
        if (idx >= 0) {
            val arrayStart = json.indexOf('[', idx)
            if (arrayStart >= 0) {
                for (obj in splitTopLevelObjects(json, arrayStart)) {
                    val number = intField(obj, "enum") ?: intField(obj, "num") ?: continue
                    episodes += EpisodeEntry(
                        season = intField(obj, "snum") ?: season,
                        number = number,
                        title = stringField(obj, "titulo")?.trim().orEmpty().ifEmpty { "Episodio $number" },
                        synopsis = stringField(obj, "sinopsis")?.trim().orEmpty(),
                        runtimeMinutes = intField(obj, "duracion")?.takeIf { it > 0 },
                        airDate = stringField(obj, "air_date")?.trim().takeUnless { it.isNullOrEmpty() },
                        stillUrl = PelisJuanitaMarkup.resolveBackdropUrl(stringField(obj, "img_frente")),
                    )
                }
            }
        }
        return EpisodePage(season = season, episodes = episodes)
    }

    fun parseMovieDetail(json: String): MovieDetail? {
        val root = json.substringAfter("\"datos\"", json)
        val objStart = root.indexOf('{')
        if (objStart < 0) return null
        val obj = firstTopLevelObject(root, objStart) ?: return null
        val title = stringField(obj, "titulo")?.trim().orEmpty()
        if (title.isEmpty()) return null
        return MovieDetail(
            title = title,
            slug = stringField(obj, "slug")?.trim().orEmpty(),
            plot = stringField(obj, "sinopsis")?.trim().orEmpty(),
            year = stringField(obj, "año")?.let(::extractYear) ?: stringField(obj, "fecha_estreno")?.let(::extractYear),
            rating = stringField(obj, "votos")?.toDoubleOrNull()?.takeIf { it > 0.0 },
            runtimeMinutes = intField(obj, "duracion")?.takeIf { it > 0 },
            genres = stringField(obj, "genero")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
            actors = stringField(obj, "reparto")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
            director = stringField(obj, "direccion")?.trim().orEmpty(),
            posterUrl = PelisJuanitaMarkup.resolvePosterUrl(stringField(obj, "img_frente")),
            backdropUrl = PelisJuanitaMarkup.resolveBackdropUrl(stringField(obj, "img_fondo")),
            trailerUrl = stringField(obj, "trailer")?.trim().takeUnless { it.isNullOrEmpty() },
            servers = parseServers(obj),
        )
    }

    fun parseSeriesDetail(json: String): SeriesDetail? {
        val root = json.substringAfter("\"datos\"", json)
        val objStart = root.indexOf('{')
        if (objStart < 0) return null
        val obj = firstTopLevelObject(root, objStart) ?: return null
        val title = stringField(obj, "nombre")?.trim() ?: stringField(obj, "titulo")?.trim() ?: return null
        if (title.isEmpty()) return null
        return SeriesDetail(
            title = title,
            slug = stringField(obj, "slug")?.trim().orEmpty(),
            plot = stringField(obj, "sinopsis")?.trim().orEmpty(),
            year = stringField(obj, "año")?.let(::extractYear),
            rating = stringField(obj, "votos")?.toDoubleOrNull()?.takeIf { it > 0.0 },
            genres = stringField(obj, "genero")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
            actors = stringField(obj, "reparto")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
            director = stringField(obj, "direccion")?.trim().orEmpty(),
            posterUrl = PelisJuanitaMarkup.resolvePosterUrl(stringField(obj, "img_frente")),
            backdropUrl = PelisJuanitaMarkup.resolveBackdropUrl(stringField(obj, "img_fondo")),
            trailerUrl = stringField(obj, "trailer")?.trim().takeUnless { it.isNullOrEmpty() },
            seasons = intField(obj, "temporadas") ?: 1,
        )
    }

    fun firstTopLevelObject(json: String, start: Int): String? {
        var depth = 0
        var inString = false
        var escaped = false
        var i = start
        while (i < json.length) {
            val c = json[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return json.substring(start, i + 1)
                    }
                }
            }
            i++
        }
        return null
    }

    // ----------------------------------------------------------------- servers

    /** Descifra `servidores` (string, string[] o array de arrays) -> lista de servidores. */
    fun parseServers(obj: String, isHtmlEscaped: Boolean = false): List<ServerEntry> {
        val keyIdx = obj.indexOf("\"servidores\"")
        if (keyIdx < 0) return emptyList()
        val valueStart = obj.indexOf(':', keyIdx) + 1
        if (valueStart <= 0) return emptyList()

        val out = mutableListOf<ServerEntry>()
        // Extrae los literales de string del valor (uno o varios blobs).
        val literals = mutableListOf<String>()
        var i = valueStart
        var inString = false
        var escaped = false
        val current = StringBuilder()
        var depth = 0
        while (i < obj.length) {
            val c = obj[i]
            if (inString) {
                if (escaped) { current.append('\\').append(c); escaped = false }
                else when (c) {
                    '\\' -> escaped = true
                    '"' -> { inString = false; literals += current.toString(); current.clear() }
                    else -> current.append(c)
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '[', '{' -> depth++
                    ']', '}' -> { if (depth == 0) i = obj.length else depth-- }
                }
            }
            i++
        }
        for (literal in literals) {
            val asArray = literal.trim().takeIf { it.startsWith("[") }
            val blobs = if (asArray != null) {
                Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(asArray).map { unescapeJson(it.groupValues[1]) }.toList()
            } else listOf(literal)
            for (blob in blobs) {
                val plain = if (isHtmlEscaped) unescapeHtml(blob) else blob
                out += decryptServerBlob(plain)
            }
        }
        return out
    }

    fun decryptServerBlob(blob: String): List<ServerEntry> {
        val cleaned = blob.filterNot { it.isWhitespace() }
        if (cleaned.isEmpty()) return emptyList()
        return try {
            // El JS hace doble base64: atob(blob) -> bytes -> atob(bytes) -> ciphertext
            val inner = base64Decode(cleaned) ?: return emptyList()
            val innerText = inner.toString(Charsets.ISO_8859_1).filterNot { it.isWhitespace() }
            val cipherBytes = base64Decode(innerText) ?: return emptyList()
            val key = SERVERS_AES_KEY.toByteArray(Charsets.UTF_8).copyOfRange(0, 32)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                IvParameterSpec(SERVERS_AES_IV.toByteArray(Charsets.UTF_8)),
            )
            val json = String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
            // Películas: un objeto suelto. Episodios: un array de objetos.
            val arrayStart = json.indexOf('[')
            val objects = if (arrayStart >= 0) {
                splitTopLevelObjects(json, arrayStart)
            } else {
                val objStart = json.indexOf('{')
                listOfNotNull(if (objStart >= 0) firstTopLevelObject(json, objStart) else null)
            }
            if (objects.isEmpty()) return emptyList()
            objects.mapNotNull { entry ->
                val url = stringField(entry, "url")?.trim().orEmpty()
                if (url.isEmpty()) return@mapNotNull null
                ServerEntry(
                    slug = stringField(entry, "slug")?.trim().orEmpty(),
                    serverName = stringField(entry, "ServerName")?.trim()
                        ?: stringField(entry, "server_name")?.trim()
                        ?: stringField(entry, "server-name")?.trim().orEmpty(),
                    url = unescapeHtml(url),
                    // Películas usan {idioma, calidad}; episodios usan {audio, quality}.
                    audio = stringField(entry, "audio")?.trim()
                        ?: stringField(entry, "idioma")?.trim().orEmpty(),
                    quality = stringField(entry, "quality")?.trim()
                        ?: stringField(entry, "calidad")?.trim().orEmpty(),
                )
            }
        } catch (t: Throwable) {
            emptyList()
        }
    }

    private const val B64_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /**
     * Base64 estándar en Kotlin puro: `android.util.Base64` no existe en las pruebas unitarias
     * (JVM) y el descifrado de `servidores` se verifica ahí.
     */
    fun base64Decode(raw: String): ByteArray? {
        val clean = raw.filterNot { it.isWhitespace() }
        if (clean.isEmpty()) return null
        val out = java.io.ByteArrayOutputStream(clean.length * 3 / 4)
        var buffer = 0
        var bits = 0
        for (c in clean) {
            if (c == '=') break
            val value = B64_ALPHABET.indexOf(c)
            if (value < 0) return null
            buffer = ((buffer shl 6) or value) and 0xFFFFFF
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    private fun unescapeHtml(value: String): String = value
        .replace("&amp;", "&")
        .replace("&#038;", "&")
        .replace("&quot;", "\"")
        .replace("&#039;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")

    // ---------------------------------------------------------------- home.php

    /** Nombres de las secciones de home.php, en orden. */
    fun homeSectionNames(json: String): List<String> =
        Regex("\"categoria\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
            .findAll(json).map { unescapeJson(it.groupValues[1]) }.toList()

    fun parseHomeSection(json: String, index: Int, assumeSeries: Boolean = false): CatalogPage {
        val startIdx = Regex("\"categoria\"").findAll(json).elementAtOrNull(index)?.range?.first ?: return CatalogPage(emptyList(), false)
        val dataIdx = json.indexOf("\"data\"", startIdx)
        if (dataIdx < 0) return CatalogPage(emptyList(), false)
        val arrayStart = json.indexOf('[', dataIdx)
        if (arrayStart < 0) return CatalogPage(emptyList(), false)
        val items = splitTopLevelObjects(json, arrayStart).mapNotNull { parseRecord(it, assumeSeries) }
        return CatalogPage(items, hasNext = false)
    }

    // ---------------------------------------------------------------- settings

    /** Configura las preferencias del complemento (las guarda Cloudstream). */
    fun tokenConfig(context: Context): TokenConfig {
        fun read(key: String): String = PelisJuanitaSettings.readString(context, key)
            .trim().takeUnless { it.isEmpty() || it.equals(AUTO, true) }.orEmpty()
        return TokenConfig(
            certSha256 = read(PelisJuanitaSettings.KEY_CERT).ifEmpty { DEFAULT_CERT_SHA256 },
            packageName = read(PelisJuanitaSettings.KEY_PACKAGE).ifEmpty { DEFAULT_PACKAGE },
            // Vacío = "auto": resolveConfig() adopta la regla/seed que publique version.php.
            rule = read(PelisJuanitaSettings.KEY_RULE),
            seed = read(PelisJuanitaSettings.KEY_SEED),
        )
    }
}
