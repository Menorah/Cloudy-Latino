package com.sololatino.plugin

import org.json.JSONArray
import org.json.JSONObject

/**
 * Parseo del reproductor propio del sitio (`player.pelisserieshoy.com`).
 *
 * Flujo (reconstruido del JS del reproductor y verificado contra HTML real):
 *
 *  1. La página incrusta el token de sesión `_t`, el identificador de
 *     contenido `_qc` y el token firmado repartido en 4 fragmentos `_qk`
 *     (se recompone como shards[1]+shards[3]+shards[0]+shards[2]).
 *  2. `POST /s.php` con `a=1` lista los servidores agrupados por idioma
 *     (`langs_s`, cada servidor es [etiqueta, id]).
 *  3. `POST /s.php` con `a=click&ts=1` marca la reproducción (opcional).
 *  4. `POST /s.php` con `a=2&v=<id>` resuelve un servidor a
 *     `{u: <m3u8/mp4>, sig: <firma>, type: <tipo>}`.
 *  5. El stream se reproduce a través del proxy del propio reproductor:
 *     `/p.php?url=<u>&sig=<sig>` (la URL directa rechaza peticiones).
 */
object PlayerPlanSolver {

    private val SESSION_REGEX = Regex("""_t\s*=\s*'([^']+)'""")
    private val CONTENT_REGEX = Regex("""_qc\s*=\s*"([^"]*)"""")
    private val SHARDS_REGEX = Regex("""_qk\s*=\s*\[([^\]]*)]""")

    /** Reconstruye el "plan" de reproducción a partir del HTML del player. */
    fun parsePlan(html: String): PlayerPlan? {
        val sessionToken = SESSION_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val contentId = CONTENT_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val shardsRaw = SHARDS_REGEX.find(html)?.groupValues?.get(1) ?: return null
        val shards = shardsRegexShards(shardsRaw)
        if (shards.size < 4) return null
        val signedToken = shards[1] + shards[3] + shards[0] + shards[2]
        val proof = SoloLatinoShield.fnv1a("$signedToken|clk|$contentId")
        return PlayerPlan(sessionToken, contentId, signedToken, proof)
    }

    private fun shardsRegexShards(raw: String): List<String> =
        raw.split(",").map { it.trim().trim('"', '\'').trim() }.filter { it.isNotEmpty() }

    /** Servidores por idioma de la respuesta de `a=1` (`langs_s` o `s`). */
    fun parseServerList(json: String): List<PlayerServer> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val result = ArrayList<PlayerServer>()
        val byLang = root.optJSONObject("langs_s")
        if (byLang != null && byLang.length() > 0) {
            for (lang in byLang.keys()) {
                val servers = byLang.optJSONArray(lang) ?: continue
                for (i in 0 until servers.length()) {
                    val server = servers.optJSONArray(i) ?: continue
                    val id = server.optString(1)
                    if (id.isBlank()) continue
                    result.add(
                        PlayerServer(
                            lang = lang,
                            label = server.optString(0).ifBlank { "Principal" },
                            id = id,
                        )
                    )
                }
            }
            if (result.isNotEmpty()) return result
        }
        val fallback = root.optJSONArray("s") ?: return result
        for (i in 0 until fallback.length()) {
            val server = fallback.optJSONArray(i) ?: continue
            val id = server.optString(1)
            if (id.isBlank()) continue
            result.add(PlayerServer("LAT", server.optString(0).ifBlank { "Principal" }, id))
        }
        return result
    }

    /** Resultado de `a=2` para un servidor concreto. */
    fun parseResolved(json: String): PlayerResolved? {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val url = root.optString("u")
        val sig = root.optString("sig")
        val type = root.optString("type")
        if (url.isBlank()) {
            // Un iframe anidado se devuelve en "url".
            val nested = root.optString("url")
            if (nested.isBlank()) return null
            return PlayerResolved(nested, sig, "iframe")
        }
        return PlayerResolved(url, sig, type)
    }

    /** URL del proxy del reproductor para un m3u8 firmado. */
    fun proxyUrl(playerOrigin: String, resolved: PlayerResolved): String =
        "$playerOrigin/p.php" +
            "?url=${java.net.URLEncoder.encode(resolved.url, "UTF-8")}" +
            "&sig=${java.net.URLEncoder.encode(resolved.sig, "UTF-8")}"

    /** Cabeceras que exige el reproductor para las peticiones POST /s.php. */
    fun postHeaders(playerUrl: String): Map<String, String> {
        val origin = runCatching {
            val uri = java.net.URI(playerUrl)
            "${uri.scheme}://${uri.authority}/"
        }.getOrDefault("https://player.pelisserieshoy.com/")
        return mapOf(
            "Referer" to playerUrl,
            "Origin" to origin,
            "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
        )
    }
}
