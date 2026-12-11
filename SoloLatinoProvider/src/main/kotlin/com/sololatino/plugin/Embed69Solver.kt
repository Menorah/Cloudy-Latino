package com.sololatino.plugin

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Resolución del reproductor EMBED69 (`embed69.org/f/<id>`), usado como
 * servidor 2 por sololatino.net.
 *
 * Mecánica (verificada contra HTML real del sitio):
 *
 *  1. La página lleva `let dataLink = [...]`, un array JSON en claro con los
 *     servidores por idioma. Cada enlace va cifrado con AES-256-CBC:
 *     `[{ "file_id": 131761, "video_language": "SUB",
 *         "sortedEmbeds": [{"servername":"vidhide","link":"<base64>","type":"video"}, ...],
 *         "downloadEmbeds": [...] }]`
 *  2. La clave se deriva de `LINK_CHALLENGE` + `LINK_SALT` con SHA-256.
 *  3. El base64 descodificado contiene IV (16 bytes) + texto cifrado.
 *  4. `embed69.org` puede estar protegido con Anubis (proof of work SHA-256)
 *     y hay que resolver el reto antes de leer la página.
 */
object Embed69Solver {

    private val DATA_LINK_REGEX = Regex("""let dataLink\s*=\s*(\[[\s\S]*?\]);""")
    private val CHALLENGE_REGEX = Regex("""LINK_CHALLENGE\s*=\s*'([^']+)'""")
    private val SALT_REGEX = Regex("""LINK_SALT\s*=\s*'([^']+)'""")
    private val ANUBIS_REGEX = Regex("""<script id="anubis_challenge"[^>]*>([\s\S]*?)</script>""")

    /** Nombre canónico de cada servidor externo. */
    private val SERVER_NAMES = mapOf(
        "voe" to "Voe",
        "filemoon" to "Filemoon",
        "doodstream" to "Doodstream",
        "streamwish" to "Streamwish",
        "vidhide" to "VidHide",
        "rapidvideo" to "Rapidvideo",
    )

    /** Reto de Anubis de la página, si lo hay. */
    data class AnubisChallenge(val randomData: String, val difficulty: Int, val id: String)

    /**
     * Extrae, descifra y normaliza los enlaces de la página de EMBED69.
     *
     * Los dominios "rotados" del sitio (morencius.com, hglink.to...) son los
     * que realmente sirven el contenido: los canónicos devuelven 404. Por eso
     * [fixHosts] está a `false` por defecto y se resuelven los dominios tal
     * cual, con el unpacker propio para la familia VidHide.
     */
    fun parseLinks(html: String, fixHosts: Boolean = false): List<Embed69Link> {
        val rawData = DATA_LINK_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val challenge = CHALLENGE_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val salt = SALT_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val key = MessageDigest.getInstance("SHA-256")
            .digest((challenge + salt).toByteArray(Charsets.UTF_8))
        val files = runCatching { JSONArray(rawData) }.getOrNull() ?: return emptyList()

        val links = LinkedHashMap<String, Embed69Link>()
        for (i in 0 until files.length()) {
            val file = files.optJSONObject(i) ?: continue
            val language = file.optString("video_language").ifBlank { "LAT" }
            val servers = file.optJSONArray("sortedEmbeds") ?: continue
            for (j in 0 until servers.length()) {
                val server = servers.optJSONObject(j) ?: continue
                val encrypted = server.optString("link")
                if (encrypted.isBlank()) continue
                val plain = decryptAesCbc(encrypted, key) ?: continue
                val target = (if (fixHosts) fixHost(plain) else plain).replace("`", "").trim()
                if (!target.startsWith("http")) continue
                val serverName = server.optString("servername")
                links.putIfAbsent(
                    target,
                    Embed69Link(
                        lang = language,
                        server = SERVER_NAMES[serverName] ?: serverName.ifBlank { "Server" },
                        url = target,
                    ),
                )
            }
        }
        return links.values.toList()
    }

    /** Descifra AES-256-CBC con IV = primeros 16 bytes del base64. */
    fun decryptAesCbc(encryptedBase64: String, key: ByteArray): String? = runCatching {
        val raw = java.util.Base64.getDecoder().decode(encryptedBase64)
        require(raw.size > 16) { "ciphertext demasiado corto" }
        val iv = raw.copyOfRange(0, 16)
        val ciphertext = raw.copyOfRange(16, raw.size)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key.copyOfRange(0, 32), "AES"), IvParameterSpec(iv))
        String(cipher.doFinal(ciphertext), Charsets.UTF_8).replace("`", "").trim()
    }.getOrNull()

    /**
     * Reescribe los dominios rotados a los canónicos que conocen los
     * extractores de CloudStream. Solo como último recurso: los canónicos
     * pueden devolver 404 para archivos recientes.
     */
    fun fixHost(url: String): String = url
        .replaceFirst("https://morencius.com", "https://vidhidepro.com")
        .replaceFirst("https://minochinos.com", "https://vidhidepro.com")
        .replaceFirst("https://mivalyo.com", "https://vidhidepro.com")
        .replaceFirst("https://dinisglows.com", "https://vidhidepro.com")
        .replaceFirst("https://dhtpre.com", "https://vidhidepro.com")
        .replaceFirst("https://hglink.to", "https://streamwish.to")
        .replaceFirst("https://swdyu.com", "https://streamwish.to")
        .replaceFirst("https://cybervynx.com", "https://streamwish.to")
        .replaceFirst("https://dumbalag.com", "https://streamwish.to")
        .replaceFirst("https://filemoon.link", "https://filemoon.sx")
        .replaceFirst("https://sblona.com", "https://watchsb.com")
        .replaceFirst("https://lulu.st", "https://lulustream.com")
        .replaceFirst("https://uqload.io", "https://uqload.com")
        .replaceFirst("https://do7go.com", "https://dood.la")

    // ------------------------------------------------------------------ Anubis

    /** Detecta el reto de Anubis en la página (si existe). */
    fun parseAnubisChallenge(html: String): AnubisChallenge? {
        val raw = ANUBIS_REGEX.find(html)?.groupValues?.get(1) ?: return null
        return runCatching {
            val root = JSONObject(raw)
            val challenge = root.getJSONObject("challenge")
            AnubisChallenge(
                randomData = challenge.getString("randomData"),
                difficulty = challenge.getInt("difficulty"),
                id = challenge.getString("id"),
            )
        }.getOrNull()
    }

    /**
     * Proof of work de Anubis: busca un nonce cuyo SHA-256 de
     * `randomData + nonce` empiece con `difficulty` bits a cero.
     * Devuelve (hash hexadecimal, nonce).
     */
    fun solveAnubis(randomData: String, difficulty: Int): Pair<String, Int> {
        val fullBytes = difficulty / 8
        val halfByte = difficulty % 8 != 0
        val digest = MessageDigest.getInstance("SHA-256")
        var nonce = 0
        while (true) {
            digest.reset()
            val bytes = digest.digest((randomData + nonce).toByteArray(Charsets.UTF_8))
            var valid = true
            for (i in 0 until fullBytes) {
                if (bytes[i].toInt() != 0) {
                    valid = false
                    break
                }
            }
            if (valid && halfByte && ((bytes[fullBytes].toInt() and 0xFF) shr 4) != 0) {
                valid = false
            }
            if (valid) {
                return bytes.joinToString("") { "%02x".format(it) } to nonce
            }
            nonce++
        }
    }

    /** URL del endpoint de Anubis que valida el reto. */
    fun anubisPassUrl(origin: String, id: String, hash: String, nonce: Int, redirect: String, elapsed: Long): String =
        "$origin/.within.website/x/cmd/anubis/api/pass-challenge" +
            "?id=$id&response=$hash&nonce=$nonce" +
            "&redir=${java.net.URLEncoder.encode(redirect, "UTF-8")}" +
            "&elapsedTime=$elapsed"
}
