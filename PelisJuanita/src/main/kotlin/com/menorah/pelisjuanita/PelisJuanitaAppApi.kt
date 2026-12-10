package com.menorah.pelisjuanita

import android.content.Context
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cliente de la API interna de la app oficial de PelisJuanita (endpoints /tv/app).
 *
 * La app Android no completa el desafío antibot de la web: en su lugar firma cada petición con un
 * `pj_token` calculado en Java nativo (AndroidBridge.getSecurityToken) a partir de:
 *   material(r1) = certSha256 : packageName : payload : seed : minutoEpoch
 *   pj_token     = sha256_hex(material) + "." + minutoEpoch
 *
 * - `seed` y `regla` (r1..r4) se obtienen en caliente de /tv/app/version.php (público).
 * - `certSha256` y `packageName` son constantes del binario oficial (configurables en Ajustes).
 * - El catálogo (movies.php/series.php/buscar.php), el detalle (movies.php?slug=) y la lista de
 *   servidores llegan como JSON; el campo `servidores` viaja cifrado con doble Base64 + AES-CBC.
 * - Huella HTTP idéntica a la de la app real: el canal /tv/app se consulta con el UA del sistema
 *   (Dalvik/…, sin Referer ni cabeceras de navegador) porque el origen «soft-banea» sirviendo
 *   un vídeo señuelo fijo a los clientes del canal que no parecen la app oficial (dic-2026).
 * - Los enlaces de castigo se filtran con [PelisJuanitaPunishmentFilter]; si el canal queda
 *   envenenado el provider continúa con la sesión web y los respaldos (vidsrc/primesrc).
 *
 * Toda la configuración se expone en Ajustes del complemento (PelisJuanitaSettingsDialog).
 */

internal enum class PelisJuanitaAppApiMode(val label: String) {
    AUTO("Token automático (app)"),
    MANUAL("Token manual"),
    OFF("Solo web (verificación)"),
}

internal data class PelisJuanitaAppApiConfig(
    val mode: PelisJuanitaAppApiMode = PelisJuanitaAppApiMode.AUTO,
    val manualToken: String = "",
    val certSha256: String = PelisJuanitaAppApi.DEFAULT_CERT_SHA256,
    val packageName: String = PelisJuanitaAppApi.DEFAULT_PACKAGE_NAME,
    val appVersion: String = PelisJuanitaAppApi.DEFAULT_APP_VERSION,
    /** UA del canal /tv/app; vacío = agente del sistema del dispositivo (como la app real). */
    val appUserAgent: String = "",
    val seedOverride: String = "",
    val ruleOverride: String = "",
    val aesKey: String = PelisJuanitaAppApi.DEFAULT_AES_KEY,
    val aesIv: String = PelisJuanitaAppApi.DEFAULT_AES_IV,
) {
    val usesToken: Boolean get() = mode != PelisJuanitaAppApiMode.OFF
    val isAuto: Boolean get() = mode == PelisJuanitaAppApiMode.AUTO
}

internal class PelisJuanitaAppApiException(message: String) : Exception(message)

internal class PelisJuanitaAppApiStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun read(): PelisJuanitaAppApiConfig = PelisJuanitaAppApiConfig(
        mode = prefs.getString(KEY_MODE, null)
            ?.let { stored -> PelisJuanitaAppApiMode.entries.firstOrNull { it.name == stored } }
            ?: PelisJuanitaAppApiMode.AUTO,
        manualToken = prefs.getString(KEY_MANUAL_TOKEN, "").orEmpty().trim(),
        certSha256 = prefs.getString(KEY_CERT, "").orEmpty().ifBlank { PelisJuanitaAppApi.DEFAULT_CERT_SHA256 },
        packageName = prefs.getString(KEY_PACKAGE, "").orEmpty().ifBlank { PelisJuanitaAppApi.DEFAULT_PACKAGE_NAME },
        appVersion = prefs.getString(KEY_APP_VERSION, "").orEmpty().ifBlank { PelisJuanitaAppApi.DEFAULT_APP_VERSION },
        appUserAgent = prefs.getString(KEY_APP_USER_AGENT, "").orEmpty().trim(),
        seedOverride = prefs.getString(KEY_SEED, "").orEmpty().trim(),
        ruleOverride = prefs.getString(KEY_RULE, "").orEmpty().trim().lowercase(),
        aesKey = prefs.getString(KEY_AES_KEY, "").orEmpty().ifBlank { PelisJuanitaAppApi.DEFAULT_AES_KEY },
        aesIv = prefs.getString(KEY_AES_IV, "").orEmpty().ifBlank { PelisJuanitaAppApi.DEFAULT_AES_IV },
    )

    fun save(config: PelisJuanitaAppApiConfig) {
        prefs.edit()
            .putString(KEY_MODE, config.mode.name)
            .putString(KEY_MANUAL_TOKEN, config.manualToken)
            .putString(KEY_CERT, config.certSha256.trim().lowercase())
            .putString(KEY_PACKAGE, config.packageName.trim())
            .putString(KEY_APP_VERSION, config.appVersion.trim())
            .putString(KEY_APP_USER_AGENT, config.appUserAgent.trim())
            .putString(KEY_SEED, config.seedOverride.trim())
            .putString(KEY_RULE, config.ruleOverride.trim().lowercase())
            .putString(KEY_AES_KEY, config.aesKey.trim())
            .putString(KEY_AES_IV, config.aesIv.trim())
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "pelisjuanita_appapi_v1"
        const val KEY_MODE = "mode"
        const val KEY_MANUAL_TOKEN = "manual_token"
        const val KEY_CERT = "cert_sha256"
        const val KEY_PACKAGE = "package_name"
        const val KEY_APP_VERSION = "app_version"
        const val KEY_APP_USER_AGENT = "app_user_agent"
        const val KEY_SEED = "seed_override"
        const val KEY_RULE = "rule_override"
        const val KEY_AES_KEY = "aes_key"
        const val KEY_AES_IV = "aes_iv"
    }
}

/**
 * Almacén persistente opcional para el caché de fichas de serie y temporadas de episodios
 * (lo que en la app oficial hace que reabrir un título sea instantáneo y no repita peticiones).
 */
internal interface PelisJuanitaAppCacheStore {
    fun read(key: String): String?
    fun write(key: String, payload: String)
    fun clear()
}

internal class AndroidPelisJuanitaAppCacheStore(context: Context) : PelisJuanitaAppCacheStore {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var lastPruneAtMs = 0L

    override fun read(key: String): String? = prefs.getString(key, null)

    override fun write(key: String, payload: String) {
        prefs.edit().putString(key, payload).apply()
        maybePrune()
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }

    /** Suelta las entradas más antiguas para que el caché no crezca sin límite. */
    private fun maybePrune() {
        val now = System.currentTimeMillis()
        if (now - lastPruneAtMs < PRUNE_INTERVAL_MS) return
        lastPruneAtMs = now
        val all = prefs.all
        if (all.size <= MAX_ENTRIES) return
        val byAge = all.entries.mapNotNull { (key, value) ->
            if (key !is String || value !is String) return@mapNotNull null
            val ts = runCatching {
                PelisJuanitaMarkup.jsonMapper.readTree(value).get("ts")?.asLong(0L)
            }.getOrNull() ?: return@mapNotNull null
            key to ts
        }.sortedBy { it.second }
        val editor = prefs.edit()
        for ((key, _) in byAge.take(all.size - MAX_ENTRIES)) {
            editor.remove(key)
        }
        editor.apply()
    }

    private companion object {
        const val PREFS_NAME = "pelisjuanita_appapi_cache_v1"
        const val PRUNE_INTERVAL_MS = 10 * 60_000L
        const val MAX_ENTRIES = 600
    }
}

internal data class PelisJuanitaAppCatalogItem(
    val id: Long,
    val tmdbId: Long,
    val kind: PelisJuanitaItemKind,
    val title: String,
    val slug: String,
    val posterUrl: String?,
    val backdropUrl: String?,
    val rating: Double?,
    val year: Int?,
    val quality: String?,
    val synopsis: String?,
    val genres: List<String>,
    val seasonsCount: Int?,
)

internal data class PelisJuanitaAppCatalogPage(
    val items: List<PelisJuanitaAppCatalogItem>,
    val page: Int,
    val totalPages: Int,
) {
    val hasNext: Boolean get() = page < totalPages && items.isNotEmpty()
}

internal data class PelisJuanitaAppServer(
    val url: String,
    val languageLabel: String,
    val qualityLabel: String,
    val serverName: String,
)

/** Lógica pura (testeable en JVM): token pj_token, descifrado AES de servidores y normalización. */
internal object PelisJuanitaAppApiCore {

    /** Implementa el algoritmo AndroidBridge.getSecurityToken para las reglas r1..r4. */
    fun computeToken(
        seed: String,
        rule: String,
        payload: String,
        certSha256: String,
        packageName: String,
        minuteEpoch: Long,
    ): String {
        val m = minuteEpoch.toString()
        val material = when (rule.lowercase()) {
            "r2" -> "$seed:$m:$certSha256:$payload:$packageName"
            "r3" -> "$packageName:$payload:$m:$seed:$certSha256"
            "r4" -> "$certSha256#$seed#$payload#$m"
            else -> "$certSha256:$packageName:$payload:$seed:$m"
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "$digest.$m"
    }

    /** Doble Base64 + AES-256-CBC (clave/IV fijas del bundle JS de la app) → JSON de servidores. */
    fun decryptServers(encoded: String, aesKey: String, aesIv: String): List<PelisJuanitaAppServer> {
        val cleaned = encoded.replace(Regex("""\s+"""), "")
        val outer = String(PelisJuanitaCrypto.decodeBase64Flexible(cleaned), Charsets.ISO_8859_1)
        val cipherBytes = PelisJuanitaCrypto.decodeBase64Flexible(outer)
        val keyBytes = aesKey.toByteArray(Charsets.UTF_8)
        val ivBytes = aesIv.toByteArray(Charsets.UTF_8)
        if (keyBytes.size != 32) {
            throw PelisJuanitaAppApiException("Clave AES debe tener 32 bytes (tiene ${keyBytes.size})")
        }
        if (ivBytes.size != 16) {
            throw PelisJuanitaAppApiException("IV AES debe tener 16 bytes (tiene ${ivBytes.size})")
        }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        val plain = cipher.doFinal(cipherBytes).toString(Charsets.UTF_8)
        val node = PelisJuanitaMarkup.jsonMapper.readTree(plain)
        val array = if (node.isArray) node else PelisJuanitaMarkup.jsonMapper.createArrayNode().add(node)
        return array.toList().mapNotNull { entry ->
            val url = entry.get("url")?.asText("").orEmpty().trim()
            if (url.isEmpty()) return@mapNotNull null
            PelisJuanitaAppServer(
                url = url,
                languageLabel = entry.get("idioma")?.asText("").orEmpty(),
                qualityLabel = entry.get("calidad")?.asText("").orEmpty(),
                serverName = entry.get("server-name")?.asText("")
                    ?: entry.get("ServerName")?.asText("")
                    ?: entry.get("servidor")?.asText("")
                    ?: "",
            )
        }
    }

    fun normalizeLanguage(raw: String): String {
        val lower = raw.trim().lowercase()
        return when {
            lower.isEmpty() -> "Latino"
            lower.contains("latino") || lower.contains("doblado") || lower.contains("dub") -> "Latino"
            lower.contains("cast") || lower.contains("español") || lower == "es" -> "Español"
            lower.contains("sub") -> "Subtitulado"
            else -> raw.trim().replaceFirstChar { it.uppercase() }
        }
    }

    /** Normaliza una url de servidor (sin esquema, sin barra final, minúsculas) para
     *  poder comparar el mismo enlace entre títulos distintos. */
    fun normalizeServerUrl(url: String): String =
        url.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')
            .lowercase()

    /**
     * Empaqueta un nodo JSON (detalle de serie o temporada de episodios) para el caché en disco:
     * `{"ts": <epoch ms>, "v": <nodo>}`. La app oficial persiste su catálogo de la misma manera:
     * al reabrir una ficha no repite ninguna petición.
     */
    fun encodeCacheNode(node: JsonNode, storedAtMs: Long): String {
        val wrapper = PelisJuanitaMarkup.jsonMapper.createObjectNode()
        wrapper.put("ts", storedAtMs)
        wrapper.set<JsonNode>("v", node)
        return wrapper.toString()
    }

    /** Devuelve `nodo a timestamp` del payload cacheado si es legible y no ha expirado según `ttlMs`. */
    fun decodeCacheNode(raw: String, nowMs: Long, ttlMs: Long): Pair<JsonNode, Long>? {
        val parsed = runCatching { PelisJuanitaMarkup.jsonMapper.readTree(raw) }.getOrNull() ?: return null
        val storedAt = parsed.get("ts")?.asLong(0L) ?: 0L
        if (nowMs - storedAt >= ttlMs) return null
        val node = parsed.get("v") ?: return null
        return node to storedAt
    }
}

/**
 * Filtro del «señuelo» del canal /tv/app (soft-ban del origen): cuando el origen marca al
 * cliente como no-oficial, `servidores` descifra a un único vídeo de castigo idéntico para
 * todas las películas y episodios (verificado en vivo: voe.sx/e/nga3xb4enf37, «LATINO/HD»).
 * Un archivo legítimo jamás se repite entre títulos distintos (un mismo fichero solo puede
 * reaparecer entre episodios de la misma serie), así que:
 *  1) se descartan los enlaces de castigo conocidos, y
 *  2) se aprende en caliente cualquier url que aparezca como fuente única de dos títulos
 *     (slugs) diferentes.
 */
internal class PelisJuanitaPunishmentFilter(
    knownPunishments: Set<String> = setOf(KNOWN_PUNISHMENT_URL),
) {
    private val known = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply {
        addAll(knownPunishments.map { PelisJuanitaAppApiCore.normalizeServerUrl(it) })
    }
    private val titlesByUrl = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

    /** Registra el resultado descifrado de un título (slug) y devuelve solo los enlaces jugables. */
    fun filter(slug: String, urls: List<String>): List<String> {
        if (urls.size == 1) {
            val norm = PelisJuanitaAppApiCore.normalizeServerUrl(urls.first())
            if (norm in known) return emptyList()
            val titles = titlesByUrl.computeIfAbsent(norm) {
                java.util.concurrent.ConcurrentHashMap.newKeySet()
            }
            titles.add(slug)
            if (titles.size >= 2) {
                // La misma url como única fuente de dos títulos distintos: es un señuelo.
                known.add(norm)
                titlesByUrl.remove(norm)
            }
            if (titlesByUrl.size > MAX_TRACKED_URLS) titlesByUrl.clear()
        }
        return urls.filterNot { PelisJuanitaAppApiCore.normalizeServerUrl(it) in known }
    }

    companion object {
        /** Vídeo de castigo servido por el origen a clientes del canal /tv/app marcados. */
        const val KNOWN_PUNISHMENT_URL = "voe.sx/e/nga3xb4enf37"
        private const val MAX_TRACKED_URLS = 400
    }
}

internal class PelisJuanitaAppApi(
    private val store: PelisJuanitaAppApiStore,
    private val cacheStore: PelisJuanitaAppCacheStore? = null,
) {

    private data class SeedInfo(
        val seed: String,
        val rule: String,
        val versionCode: String,
        val fetchedAtMs: Long,
    )

    private data class CachedNode(val node: JsonNode, val storedAtMs: Long)

    private var cachedSeed: SeedInfo? = null
    private val catalogCache = java.util.concurrent.ConcurrentHashMap<String, Pair<JsonNode, Long>>()
    private val nodeCache = java.util.concurrent.ConcurrentHashMap<String, CachedNode>()
    private val punishmentFilter = PelisJuanitaPunishmentFilter()
    private val seedMutex = Mutex()
    private val inflight = Semaphore(MAX_INFLIGHT_REQUESTS)

    fun snapshotConfig(): PelisJuanitaAppApiConfig = store.read()

    fun saveConfig(config: PelisJuanitaAppApiConfig) {
        store.save(config)
        clearCaches()
    }

    fun isEnabled(): Boolean = snapshotConfig().usesToken

    fun clearCaches() {
        cachedSeed = null
        synchronized(catalogCache) { catalogCache.clear() }
        nodeCache.clear()
        cacheStore?.clear()
    }

    /** Obtiene (y cachea 4 min) el seed y la regla vigentes de /tv/app/version.php. */
    private suspend fun fetchSeedInfo(): SeedInfo {
        val config = snapshotConfig()
        if (config.seedOverride.isNotBlank()) {
            val rule = config.ruleOverride.ifBlank { "r1" }
            return SeedInfo(
                seed = config.seedOverride,
                rule = rule,
                versionCode = config.appVersion,
                fetchedAtMs = System.currentTimeMillis(),
            )
        }
        seedMutex.withLock {
            cachedSeed?.let { cached ->
                if (System.currentTimeMillis() - cached.fetchedAtMs < SEED_TTL_MS) return cached
            }
            val body = fetchJsonText(VERSION_URL)
            val root = PelisJuanitaMarkup.jsonMapper.readTree(body)
            val seed = root.get("sec_seed")?.asText("").orEmpty().trim()
            val rule = (root.get("sec_rule")?.asText("") ?: "").ifBlank { "r1" }
            if (seed.isEmpty()) {
                throw PelisJuanitaAppApiException("version.php no devolvió sec_seed")
            }
            val versionCode = root.get("versionCode")?.asText("").orEmpty().ifBlank { config.appVersion }
            val info = SeedInfo(seed, rule.lowercase(), versionCode, System.currentTimeMillis())
            cachedSeed = info
            return info
        }
    }

    /** Implementa el algoritmo AndroidBridge.getSecurityToken para las reglas r1..r4. */
    fun computeToken(
        seed: String,
        rule: String,
        payload: String,
        certSha256: String,
        packageName: String,
        minuteEpoch: Long,
    ): String = PelisJuanitaAppApiCore.computeToken(seed, rule, payload, certSha256, packageName, minuteEpoch)

    private fun currentMinuteEpoch(): Long = System.currentTimeMillis() / 60_000L

    /** URL con app_version y pj_token (automático o manual según configuración). */
    suspend fun signedUrl(endpoint: String, payload: String = ""): String {
        val config = snapshotConfig()
        val base = "$APP_BASE/${endpoint.removePrefix("/")}"
        val joiner = if (base.contains("?")) "&" else "?"
        val versioned = "$base${joiner}app_version=${config.appVersion}"
        if (!config.usesToken) return versioned
        val token = when (config.mode) {
            PelisJuanitaAppApiMode.MANUAL -> config.manualToken.takeIf { it.isNotBlank() }
                ?: throw PelisJuanitaAppApiException("Token manual vacío: pégalo en Ajustes del complemento")
            PelisJuanitaAppApiMode.OFF -> null
            PelisJuanitaAppApiMode.AUTO -> {
                val seedInfo = fetchSeedInfo()
                val rule = config.ruleOverride.ifBlank { seedInfo.rule }
                computeToken(
                    seed = seedInfo.seed,
                    rule = rule,
                    payload = payload,
                    certSha256 = config.certSha256.trim().lowercase(),
                    packageName = config.packageName,
                    minuteEpoch = currentMinuteEpoch(),
                )
            }
        }
        return if (token == null) versioned else "$versioned&pj_token=${token}"
    }

    private fun buildHeaders(): Map<String, String> {
        val config = snapshotConfig()
        return mapOf(
            // Huella idéntica a la de la app real: sus fetch() del bundle JS van por CapacitorHttp
            // (HttpURLConnection), que no manda UA de navegador, ni Referer, ni cabeceras de
            // navegador; el UA es el agente del sistema (Dalvik/… + modelo real del dispositivo)
            // y el Accept-Language sale del locale, como en CapacitorHttpUrlConnection.
            // El modo «web» sigue usando el UA de navegador de SessionHelper.
            // Minúscula para que NiceHttp reemplace el UA por defecto (mismo truco que SessionHelper).
            "user-agent" to appChannelUserAgent(config.appUserAgent),
            "Accept" to "application/json",
            "Accept-Language" to appChannelAcceptLanguage(),
        )
    }

    /**
     * GET JSON firmado; lanza PelisJuanitaAppApiException ante challenge de CF o error del origen.
     * Si el backend cortara por ráfaga (HTTP 429) se reintenta con espera creciente: la portada
     * pide varias filas a la vez y las series largas piden muchas temporadas.
     */
    private suspend fun fetchJsonText(url: String): String {
        var attempt = 0
        var res = requestOnce(url)
        // Por si el backend volviera a cortar por ráfaga: se reintenta con espera creciente.
        while (res.code == 429 && attempt < 5) {
            attempt++
            delay(1_200L * attempt)
            res = requestOnce(url)
        }
        val body = res.text
        if (res.code == 403 || res.code == 503) {
            if (body.contains("Just a moment", ignoreCase = true) ||
                body.contains("challenge-platform", ignoreCase = true)
            ) {
                throw PelisJuanitaAppApiException("Cloudflare bloqueó la petición (HTTP ${res.code}); reintenta en unos segundos.")
            }
            throw PelisJuanitaAppApiException("HTTP ${res.code}: ${body.take(120)}")
        }
        if (res.code !in 200..299) {
            throw PelisJuanitaAppApiException("HTTP ${res.code}")
        }
        if (body.contains("Acceso no autorizado", ignoreCase = true)) {
            throw PelisJuanitaAppApiException("El origen rechazó el pj_token (Acceso no autorizado). Revisa cert/paquete/regla en Ajustes.")
        }
        if (body.isBlank()) {
            throw PelisJuanitaAppApiException("Respuesta vacía de la API")
        }
        return body
    }

    /**
     * Una petición con límite de peticiones en vuelo. La app oficial dispara sus consultas en
     * paralelo (portada y temporadas) y el canal `/tv/app` lo tolera: verificado en vivo, ráfagas
     * de 32 GET simultáneos devuelven 200. Antes todas las peticiones se serializaban con ~120 ms
     * de separación y una serie de 38 temporadas tardaba 25-40 s en cargar (timeout de `load()`).
     * Se mantiene el reintento con espera creciente de `fetchJsonText` por si el operador
     * reactivara el corte de ráfagas (HTTP 429).
     */
    private suspend fun requestOnce(url: String) = inflight.withPermit {
        app.get(url, headers = buildHeaders(), timeout = 20L)
    }

    private suspend fun fetchJsonTree(endpoint: String, payload: String = ""): JsonNode =
        PelisJuanitaMarkup.jsonMapper.readTree(fetchJsonText(signedUrl(endpoint, payload)))

    // ------------------------------------------------------------------ catálogo

    /** Catálogo de películas ordenado (`recientes`, `estrenos`, …). */
    suspend fun fetchMoviesCatalog(orden: String, page: Int): PelisJuanitaAppCatalogPage =
        fetchCatalog("movies.php", mapOf("orden" to orden), page, series = false)

    /**
     * Catálogo de películas con filtros arbitrarios del backend: `genero=`, `audio=`, `orden=`.
     * Valores verificados en vivo contra el origen.
     */
    suspend fun fetchMoviesCatalogBy(params: Map<String, String>, page: Int): PelisJuanitaAppCatalogPage =
        fetchCatalog("movies.php", params, page, series = false)

    /** Catálogo de series con filtros: `genero=`, `plataforma=`, `orden=`. */
    suspend fun fetchSeriesCatalogBy(params: Map<String, String>, page: Int): PelisJuanitaAppCatalogPage =
        fetchCatalog("series.php", params, page, series = true)

    private suspend fun fetchCatalog(
        endpoint: String,
        params: Map<String, String>,
        page: Int,
        series: Boolean,
    ): PelisJuanitaAppCatalogPage {
        // El backend ignora `filtro=` (devuelve siempre "recientes"); el parámetro válido es `orden=`.
        val safePage = page.coerceAtLeast(1)
        val query = buildList {
            for ((key, value) in params) {
                if (value.isBlank()) continue
                add("$key=${java.net.URLEncoder.encode(value.trim(), "UTF-8")}")
            }
            add("pagina=$safePage")
        }.joinToString("&")
        val cacheKey = "$endpoint?$query"
        val now = System.currentTimeMillis()
        synchronized(catalogCache) {
            catalogCache[cacheKey]?.let { (node, storedAt) ->
                if (now - storedAt < CATALOG_TTL_MS) {
                    return PelisJuanitaAppCatalogPage(
                        items = node.arrayOrEmpty("datos").mapNotNull {
                            if (series) it.toSeriesCatalogItem() else it.toMovieCatalogItem()
                        },
                        page = node.intOr("pagina_actual", safePage),
                        totalPages = node.intOr("total_paginas", safePage),
                    )
                }
            }
        }
        val root = fetchJsonTree(cacheKey)
        synchronized(catalogCache) { catalogCache[cacheKey] = root to now }
        return PelisJuanitaAppCatalogPage(
            items = root.arrayOrEmpty("datos").mapNotNull {
                if (series) it.toSeriesCatalogItem() else it.toMovieCatalogItem()
            },
            page = root.intOr("pagina_actual", safePage),
            totalPages = root.intOr("total_paginas", safePage),
        )
    }


    suspend fun search(query: String, page: Int): PelisJuanitaAppCatalogPage {
        val encoded = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        val root = fetchJsonTree("buscar.php?q=$encoded&pagina=${page.coerceAtLeast(1)}")
        val items = root.arrayOrEmpty("datos").mapNotNull { node ->
            val kind = when (node.get("tipo")?.asText("")?.lowercase()) {
                "serie" -> PelisJuanitaItemKind.Series
                "episodio" -> PelisJuanitaItemKind.Episode
                else -> PelisJuanitaItemKind.Movie
            }
            if (kind == PelisJuanitaItemKind.Series) node.toSeriesCatalogItem() else node.toMovieCatalogItem()
        }
        return PelisJuanitaAppCatalogPage(
            items = items,
            page = root.intOr("pagina_actual", page),
            totalPages = root.intOr("total_paginas", page),
        )
    }

    // ------------------------------------------------------------------ detalle

    suspend fun fetchMovieDetail(slug: String): JsonNode? =
        fetchJsonTree("movies.php?slug=${java.net.URLEncoder.encode(slug, "UTF-8")}")
            .get("datos")
            ?.takeIf { it.isObject }

    suspend fun fetchSeriesDetail(slug: String): JsonNode? {
        val key = "serie|$slug"
        cachedNode(key)?.let { return it.takeIf { it.isObject } }
        val root = fetchJsonTree("series.php?slug=${java.net.URLEncoder.encode(slug, "UTF-8")}")
        val node = root.get("serie")?.takeIf { it.isObject }
            ?: root.get("datos")?.takeIf { it.isObject }
            ?: root.get("episodio")?.takeIf { it.isObject }
            ?: return null
        storeNode(key, node)
        return node
    }

    /** Volcado del árbol crudo de `series.php?slug=…` para diagnosticar fichas sin detalle. */
    suspend fun debugSeriesJson(slug: String): String = runCatching {
        val root = fetchJsonTree("series.php?slug=${java.net.URLEncoder.encode(slug, "UTF-8")}")
        "campos=${root.fieldNames().asSequence().toList()} cuerpo=${root.toString().take(300)}"
    }.getOrElse { "error: ${it.message}" }

    /**
     * Episodios de una temporada (`series.php?slug=..&t=N`). Cada temporada se cachea en memoria y
     * en disco (TTL `NODE_CACHE_TTL_MS`): así, reabrir una serie con muchas temporadas no repite
     * ninguna petición y las temporadas restantes se piden en paralelo, igual que hace la app.
     */
    suspend fun fetchSeasonEpisodes(slug: String, season: Int): List<JsonNode> {
        val safeSeason = season.coerceAtLeast(1)
        val key = "eps|$slug|$safeSeason"
        cachedNode(key)?.takeIf { it.isArray }?.let { return it.toList() }
        val root = fetchJsonTree(
            "series.php?slug=${java.net.URLEncoder.encode(slug, "UTF-8")}&t=$safeSeason",
        )
        val list = root.get("episodios")?.takeIf { it.isArray }
            ?: root.get("datos")?.takeIf { it.isArray }
            ?: return emptyList()
        // Los vacíos explícitos (temporada aún sin episodios) también se cachean; los errores HTTP
        // (404 de la temporada última sin publicar) nunca llegan aquí: no se cachean.
        storeNode(key, list)
        return list.toList()
    }

    // ------------------------------------------------------------------ servidores

    suspend fun fetchMovieServers(slug: String): List<PelisJuanitaStreamSource> {
        val detail = fetchMovieDetail(slug) ?: return emptyList()
        val encoded = detail.get("servidores")?.asText("").orEmpty()
        if (encoded.isBlank()) return emptyList()
        return mapServers(decryptServers(encoded), poisonKey = slug)
    }

    suspend fun fetchEpisodeServers(slug: String, season: Int, episode: Int): List<PelisJuanitaStreamSource> {
        val root = fetchJsonTree(
            "series.php?slug=${java.net.URLEncoder.encode(slug, "UTF-8")}" +
                "&t=${season.coerceAtLeast(1)}&e=${episode.coerceAtLeast(1)}",
        )
        // En películas `servidores` es un string; en episodios llega como array de blobs.
        val node = root.get("servidores") ?: return emptyList()
        val blobs = when {
            node.isArray -> node.toList().map { it.asText("") }
            node.isTextual -> listOf(node.asText(""))
            else -> listOf(node.asText(""))
        }
        val servers = blobs
            .filter { it.isNotBlank() }
            .flatMap { blob -> runCatching { decryptServers(blob) }.getOrDefault(emptyList()) }
        return mapServers(servers, poisonKey = slug)
    }

    /** Doble Base64 + AES-256-CBC con clave/IV de la configuración actual. */
    fun decryptServers(encoded: String): List<PelisJuanitaAppServer> {
        val config = snapshotConfig()
        return PelisJuanitaAppApiCore.decryptServers(encoded, config.aesKey, config.aesIv)
    }

    private fun mapServers(servers: List<PelisJuanitaAppServer>, poisonKey: String): List<PelisJuanitaStreamSource> {
        val mapped = servers.map { srv ->
            PelisJuanitaStreamSource(
                serverName = srv.serverName,
                languageLabel = normalizeLanguage(srv.languageLabel),
                qualityLabel = srv.qualityLabel,
                url = srv.url,
            )
        }
        // Anti-señuelo: si el origen «soft-banea» este cliente, `servidores` descifra a un vídeo
        // de castigo fijo; se descarta para que el provider siga con la sesión web y los respaldos.
        // Se cuenta por slug: un fichero legítimo solo se repite entre episodios de la misma serie.
        val playable = punishmentFilter.filter(poisonKey, mapped.map { it.url }).toHashSet()
        if (mapped.isNotEmpty() && playable.isEmpty()) {
            PelisJuanitaVidsrcDiag.log(
                "app: señuelo (soft-ban) en '$poisonKey': descartados ${mapped.size} enlace(s) de castigo " +
                    "(${mapped.first().url.take(64)}); se usará sesión web / respaldos",
            )
        }
        return mapped.filter { it.url in playable }
    }

    internal fun normalizeLanguage(raw: String): String = PelisJuanitaAppApiCore.normalizeLanguage(raw)

    // ------------------------------------------------------------------ diagnóstico

    /** Prueba completa para el botón "Probar conexión" de Ajustes. */
    suspend fun runDiagnostic(): List<String> {
        val lines = mutableListOf<String>()
        val config = snapshotConfig()
        lines += "Modo: ${config.mode.label}"
        if (!config.usesToken) {
            lines += "API de la app desactivada: se usará la sesión web."
            return lines
        }
        try {
            val seedInfo = fetchSeedInfo()
            val rule = config.ruleOverride.ifBlank { seedInfo.rule }
            lines += "version.php OK — seed=${seedInfo.seed}  regla=$rule  versionCode=${seedInfo.versionCode}"
            lines += "UA canal app: ${appChannelUserAgent(config.appUserAgent)}"
            if (config.mode == PelisJuanitaAppApiMode.AUTO) {
                val token = computeToken(
                    seed = config.seedOverride.ifBlank { seedInfo.seed },
                    rule = rule,
                    payload = "",
                    certSha256 = config.certSha256.trim().lowercase(),
                    packageName = config.packageName,
                    minuteEpoch = currentMinuteEpoch(),
                )
                lines += "pj_token generado: ${token.take(24)}…"
            } else {
                lines += "pj_token manual: ${config.manualToken.take(24)}…"
            }
        } catch (t: Throwable) {
            lines += "ERROR version.php: ${t.message}"
            return lines
        }
        for ((label, endpoint) in listOf(
            "movies.php" to "movies.php?filtro=recientes&pagina=1",
            "series.php" to "series.php?pagina=1",
        )) {
            try {
                val root = fetchJsonTree(endpoint)
                val count = root.arrayOrEmpty("datos").size
                val total = root.intOr("total_registros", 0)
                lines += "$label OK — $count ítems en página, total=$total"
            } catch (t: Throwable) {
                lines += "ERROR $label: ${t.message}"
            }
        }
        // Sonda de señuelo (soft-ban): si el origen envenena `servidores`, el canal app no
        // devolverá enlaces reales y habrá que usar la sesión web o los respaldos.
        try {
            val probeSlug = fetchJsonTree("movies.php?filtro=recientes&pagina=1")
                .arrayOrEmpty("datos").firstOrNull()?.get("slug")?.asText("").orEmpty()
            if (probeSlug.isBlank()) {
                lines += "Sonda señuelo: catálogo vacío, no se pudo probar"
            } else {
                val servers = fetchMovieServers(probeSlug)
                lines += if (servers.isEmpty()) {
                    "⚠ SOFT-BAN del canal app: el origen solo sirve el vídeo señuelo; los enlaces reales llegarán por la sesión web o los respaldos"
                } else {
                    "Sonda señuelo OK: «$probeSlug» → ${servers.size} servidor(es) (${servers.first().serverName})"
                }
            }
        } catch (t: Throwable) {
            lines += "Sonda señuelo ERROR: ${t.message}"
        }
        return lines
    }

    // ------------------------------------------------------------------ helpers JSON

    /** Lee un nodo cacheado (memoria → disco) si existe y no ha expirado. */
    private fun cachedNode(key: String): JsonNode? {
        val now = System.currentTimeMillis()
        nodeCache[key]?.let { cached ->
            if (now - cached.storedAtMs < NODE_CACHE_TTL_MS) return cached.node
            nodeCache.remove(key)
        }
        val raw = cacheStore?.read(key) ?: return null
        val (node, storedAt) = PelisJuanitaAppApiCore.decodeCacheNode(raw, now, NODE_CACHE_TTL_MS)
            ?: return null
        nodeCache[key] = CachedNode(node, storedAt)
        return node
    }

    /** Guarda un nodo en el caché de memoria y, si hay almacén, también en disco. */
    private fun storeNode(key: String, node: JsonNode) {
        val now = System.currentTimeMillis()
        nodeCache[key] = CachedNode(node, now)
        cacheStore?.write(key, PelisJuanitaAppApiCore.encodeCacheNode(node, now))
    }

    private fun JsonNode.arrayOrEmpty(field: String): List<JsonNode> =
        get(field)?.takeIf { it.isArray }?.toList().orEmpty()

    private fun JsonNode.intOr(field: String, fallback: Int): Int =
        get(field)?.asInt(fallback) ?: fallback

    private fun JsonNode.toMovieCatalogItem(): PelisJuanitaAppCatalogItem? {
        val title = get("titulo")?.asText("").orEmpty().ifBlank { get("titulo2")?.asText("").orEmpty() }
        val slug = get("slug")?.asText("").orEmpty()
        if (title.isBlank() || slug.isBlank()) return null
        return PelisJuanitaAppCatalogItem(
            id = longOr("id") ?: 0L,
            tmdbId = longOr("TMDbId") ?: 0L,
            kind = PelisJuanitaItemKind.Movie,
            title = title,
            slug = slug,
            posterUrl = PelisJuanitaMarkup.resolvePosterUrl(get("img_frente")?.asText()),
            backdropUrl = PelisJuanitaMarkup.resolveBackdropUrl(get("img_fondo")?.asText()),
            rating = doubleOr("votos") ?: doubleOr("averageRating"),
            year = get("año")?.asText("")?.let { extractYearFrom(it) }
                ?: get("anio")?.asText("")?.let { extractYearFrom(it) },
            quality = get("calidad")?.asText("")?.takeIf { it.isNotBlank() },
            synopsis = get("sinopsis")?.asText("")?.takeIf { it.isNotBlank() },
            genres = splitList(get("genero")?.asText("")),
            seasonsCount = get("temporadas")?.asText("")?.trim()?.toIntOrNull(),
        )
    }

    private fun JsonNode.toSeriesCatalogItem(): PelisJuanitaAppCatalogItem? {
        val title = get("nombre")?.asText("").orEmpty()
        val slug = get("slug")?.asText("").orEmpty()
        if (title.isBlank() || slug.isBlank()) return null
        return PelisJuanitaAppCatalogItem(
            id = longOr("id") ?: longOr("Id") ?: 0L,
            tmdbId = longOr("TMDbId") ?: 0L,
            kind = PelisJuanitaItemKind.Series,
            title = title,
            slug = slug,
            posterUrl = PelisJuanitaMarkup.resolvePosterUrl(get("img_frente")?.asText()),
            backdropUrl = PelisJuanitaMarkup.resolveBackdropUrl(get("img_fondo")?.asText()),
            rating = doubleOr("votos") ?: doubleOr("averageRating"),
            year = get("año")?.asText("")?.let { extractYearFrom(it) }
                ?: get("anio")?.asText("")?.let { extractYearFrom(it) },
            quality = get("calidad")?.asText("")?.takeIf { it.isNotBlank() },
            synopsis = get("sinopsis")?.asText("")?.takeIf { it.isNotBlank() },
            genres = splitList(get("genero")?.asText("")),
            seasonsCount = get("temporadas")?.asText("")?.trim()?.toIntOrNull(),
        )
    }

    private fun JsonNode.longOr(field: String): Long? =
        get(field)?.asText("")?.trim()?.toLongOrNull()

    private fun extractYearFrom(raw: String): Int? =
        Regex("""\b(19\d{2}|20\d{2})\b""").find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun JsonNode.doubleOr(field: String): Double? =
        get(field)?.asText("")?.trim()?.replace(',', '.')?.toDoubleOrNull()

    private fun splitList(raw: String?): List<String> =
        raw.orEmpty().split(',', ';', '|', '/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(12)

    companion object {
        const val DEFAULT_CERT_SHA256 =
            "9381e4d77c1d42a3d02472331249bed8e76a8df6af7082214ea8fcfc30aa653d"
        const val DEFAULT_PACKAGE_NAME = "com.pelisjuanita.app"
        const val DEFAULT_APP_VERSION = "9"
        const val DEFAULT_AES_KEY = "TuClaveSecretaSuperSeguraParaSer"
        const val DEFAULT_AES_IV = "1234567890123456"

        /**
         * UA por defecto del canal /tv/app cuando no hay agente del sistema disponible
         * (p.ej. tests JVM). Réplica del `http.agent` de un Android real con modelo de
         * dispositivo corriente, que es lo que la app oficial envía en cada petición.
         */
        const val DEFAULT_APP_USER_AGENT = "Dalvik/2.1.0 (Linux; U; Android 14; SM-A536B)"

        /** Accept-Language de respaldo, mismo formato que CapacitorHttpUrlConnection. */
        private const val DEFAULT_ACCEPT_LANGUAGE = "es-MX,es;q=0.5"

        /**
         * UA del canal /tv/app. La app real NO manda un UA de navegador: sus `fetch()` van
         * por CapacitorHttp (HttpURLConnection), que envía el agente del sistema
         * (`Dalvik/2.1.0 (Linux; U; Android <versión>; <modelo real>)`). `System.getProperty("http.agent")`
         * devuelve exactamente ese mismo valor en el dispositivo del usuario, de modo que cada
         * instalación de la extensión termina con un UA distinto y con el modelo real, igual
         * que la app oficial. [override] permite fijar otro UA desde Ajustes.
         */
        fun appChannelUserAgent(override: String = ""): String {
            val configured = override.trim()
            if (configured.isNotEmpty()) return configured
            val sys = runCatching { System.getProperty("http.agent") }.getOrNull()?.trim().orEmpty()
            if (sys.startsWith("Dalvik/", ignoreCase = true)) return sys
            return DEFAULT_APP_USER_AGENT
        }

        /** Accept-Language del canal app, con el mismo formato que usa la app real (locale del dispositivo). */
        fun appChannelAcceptLanguage(): String {
            val locale = runCatching { java.util.Locale.getDefault() }.getOrNull()
                ?: return DEFAULT_ACCEPT_LANGUAGE
            val lang = locale.language.lowercase().ifBlank { return DEFAULT_ACCEPT_LANGUAGE }
            val country = locale.country.uppercase()
            return if (country.isBlank()) "$lang;q=0.5" else "$lang-$country,$lang;q=0.5"
        }

        private const val APP_BASE = "${PelisJuanitaMarkup.MAIN_URL}/tv/app"
        private const val VERSION_URL = "$APP_BASE/version.php"
        private const val SEED_TTL_MS = 4 * 60_000L
        private const val CATALOG_TTL_MS = 60_000L

        /** Peticiones simultáneas máximas contra /tv/app (la app oficial también dispara en paralelo). */
        private const val MAX_INFLIGHT_REQUESTS = 6

        /** Vigencia del caché de fichas de serie y temporadas (memoria y disco). */
        private const val NODE_CACHE_TTL_MS = 6 * 60 * 60_000L
    }
}
