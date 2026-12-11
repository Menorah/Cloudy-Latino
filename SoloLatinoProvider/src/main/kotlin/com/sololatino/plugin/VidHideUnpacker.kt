package com.sololatino.plugin

/**
 * Unpacker de JavaScript comprimido (`eval(function(p,a,c,k,e,d)...)`) para
 * reproductores tipo VidHide/Streamwish, tal y como los sirve sololatino.net
 * en dominios rotados (morencius.com, etc.).
 *
 * Verificado contra una página viva del host:
 *
 * ```js
 * var links = {
 *   "hls2": "https://<cdn>.../master.m3u8?t=...",
 *   "hls3": "https://<cdn>.../master.txt",
 *   "hls4": "/stream/<token>/.../master.m3u8"
 * };
 * jwplayer("vplayer").setup({sources:[{file:links.hls4||links.hls3||links.hls2, type:"hls"}], ...});
 * ```
 *
 * `hls2` es absoluto y funciona directamente; `hls4` es relativo al dominio
 * del embed y está reservado a la sesión del navegador (devuelve 403).
 */
object VidHideUnpacker {

    private val HLS_REGEX = Regex(""""hls(\d)"\s*:\s*"((?:[^"\\]|\\.)*)"""")

    /** Marcadores del script empaquetado. */
    private const val EVAL_MARKER = "eval(function(p,a,c,k,e,d)"
    private const val SPLIT_MARKER = "'.split('|')"
    private const val SPLIT_MARKER_LEGACY = "'.split('|'),0,{})"

    /**
     * Descomprime el primer script empaquetado de la página.
     *
     * Se parsea por posiciones de cadena (los separadores son fijos:
     * `}('PAYLOAD',RADIX,COUNT,'KEYS'.split('|'))`) en lugar de con una
     * expresión regular sobre el documento completo, que desborda la pila
     * del motor de Java en scripts de más de ~10 KB.
     */
    fun unpack(html: String): String? {
        val evalIdx = html.indexOf(EVAL_MARKER)
        if (evalIdx < 0) return null

        val openIdx = html.indexOf("}('", evalIdx)
        if (openIdx < 0) return null
        val payloadStart = openIdx + 3

        // El bloque termina en '.split('|') (o en la variante ',0,{}').
        val splitIdx = html.indexOf(SPLIT_MARKER, openIdx)
        val splitLegacyIdx = html.indexOf(SPLIT_MARKER_LEGACY, openIdx)
        val endIdx = when {
            splitIdx < 0 && splitLegacyIdx < 0 -> return null
            splitIdx < 0 -> splitLegacyIdx
            splitLegacyIdx < 0 -> splitIdx
            else -> minOf(splitIdx, splitLegacyIdx)
        }

        // KEYS: entre la última ",'" anterior al marcador y el propio marcador.
        val keysStart = html.lastIndexOf(",'", endIdx)
        if (keysStart < payloadStart) return null
        val keys = html.substring(keysStart + 2, endIdx)
            .replace("\\'", "'")
            .split('|')

        // ",RADIX,COUNT,'" ocupa como mucho ~30 caracteres justo antes de KEYS.
        val paramsStart = (keysStart - 30).coerceAtLeast(payloadStart)
        val paramsSlice = html.substring(paramsStart, keysStart + 2)
        val m = Regex(",(\\d+),(\\d+),'$").find(paramsSlice) ?: return null
        if (m.groupValues.size < 3) return null
        val radix = m.groupValues[1].toIntOrNull()
        val count = m.groupValues[2].toIntOrNull()
        if (radix == null || count == null) return null

        // PAYLOAD: desde payloadStart hasta la comilla de apertura de ",RADIX".
        val payload = html.substring(payloadStart, paramsStart + m.range.first - 1)
            .replace("\\'", "'")

        return unpackPayload(payload, radix, count, keys)
    }

    /** Sustituye los tokens base-`radix` menores que `count` por su clave. */
    private fun unpackPayload(payload: String, radix: Int, count: Int, keys: List<String>): String {
        if (radix !in 2..36) return payload
        return Regex("""\b[a-zA-Z0-9]+\b""").replace(payload) { match ->
            val index = runCatching { match.value.toIntOrNull(radix) }.getOrNull()
            if (index != null && index in 0 until count && keys.getOrNull(index)?.isNotEmpty() == true) {
                keys[index]
            } else {
                match.value
            }
        }
    }

    /**
     * Extrae las URLs HLS del JS descomprimido. Devuelve pares
     * (orden, url): 2 -> hls2, 3 -> hls3...
     */
    fun extractHlsLinks(unpacked: String): List<Pair<Int, String>> {
        val result = ArrayList<Pair<Int, String>>()
        for (m in HLS_REGEX.findAll(unpacked)) {
            val order = m.groupValues[1].toIntOrNull() ?: continue
            val url = m.groupValues[2].replace("\\/", "/")
            if (url.isNotBlank()) result.add(order to url)
        }
        return result.sortedBy { it.first }
    }

    /**
     * Cadena completa: recibe el HTML del embed y devuelve la URL preferida
     * del m3u8 (`hls2` absoluto primero; `hls4` se absolutiza contra el
     * dominio del embed como respaldo).
     */
    fun extractStreamUrl(html: String, embedUrl: String): String? {
        val unpacked = unpack(html) ?: return null
        val links = extractHlsLinks(unpacked)
        if (links.isEmpty()) return null
        // Absolutos primero (hls2/hls3 van a CDNs con token propio).
        links.firstOrNull { it.second.startsWith("http") }?.let { return it.second }
        val relative = links.first().second
        return if (relative.startsWith("/")) {
            val origin = Regex("""^(https?://[^/]+)""").find(embedUrl)?.groupValues?.get(1)
                ?: return null
            origin + relative
        } else {
            relative
        }
    }
}
