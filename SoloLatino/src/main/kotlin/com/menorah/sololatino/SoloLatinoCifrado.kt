package com.menorah.sololatino

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Descifrado que usan los reproductores de embed69 (y sus espejos morencius / hglink).
 *
 * 1. La página trae `dataLink` con los enlaces de cada mirror en base64 (`iv` de 16 bytes +
 *    ciphertext AES-CBC). La clave es `SHA-256(LINK_CHALLENGE + LINK_SALT)`, y las dos constantes
 *    están en la propia página.
 * 2. Los reproductores de cada mirror publican su `master.m3u8` dentro de un JS empaquetado con el
 *    *packer* de Dean Edwards (`eval(function(p,a,c,k,e,d){…})`). Aquí se desempaqueta sin ejecutar
 *    nada: se sustituyen los tokens por las palabras del diccionario.
 */
internal object SoloLatinoCifrado {
    private const val DIGITOS = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

    private val PACKER = Regex(
        """eval\(function\(p,a,c,k,e,d\)\{.*?\}\('((?:[^'\\]|\\.)*)',(\d+),(\d+),'((?:[^'\\]|\\.)*)'\.split\('\|'\)""",
        RegexOption.DOT_MATCHES_ALL,
    )

    /** Clave AES de embed69: `SHA-256(challenge + salt)`. */
    fun claveEmbed69(challenge: String, salt: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest((challenge + salt).toByteArray(Charsets.UTF_8))

    /** Descifra `base64(iv + ciphertext)` con AES-CBC; `null` si el texto no cuadra. */
    fun aesCbc(base64: String, clave: ByteArray): String? = runCatching {
        val crudo = Base64.getDecoder().decode(base64.replace("\\/", "/").replace("\\n", "").trim())
        if (crudo.size <= 16) return null
        val cifrado = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cifrado.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(clave, "AES"),
            IvParameterSpec(crudo.copyOfRange(0, 16)),
        )
        val texto = String(cifrado.doFinal(crudo.copyOfRange(16, crudo.size)), Charsets.UTF_8)
        texto.replace("`", "").trim()
    }.getOrNull()

    /** Devuelve el código desempaquetado o `null` si no había empaquetado. */
    fun desempaquetar(fuente: String): String? {
        val m = PACKER.find(fuente) ?: return null
        var cuerpo = m.groupValues[1]
        val radix = m.groupValues[2].toIntOrNull() ?: 62
        val total = m.groupValues[3].toIntOrNull() ?: return null
        val diccionario = m.groupValues[4].split('|')
        for (i in total - 1 downTo 0) {
            val palabra = diccionario.getOrNull(i)?.takeIf { it.isNotEmpty() } ?: continue
            val token = enBase(i, radix) ?: continue
            cuerpo = Regex("""\b${Regex.escape(token)}\b""").replace(cuerpo, Regex.escapeReplacement(palabra))
        }
        return cuerpo
    }

    private fun enBase(valor: Int, radix: Int): String? {
        if (radix < 2 || radix > 62) return null
        if (valor == 0) return "0"
        var n = valor
        val sb = StringBuilder()
        while (n > 0) {
            sb.insert(0, DIGITOS[n % radix])
            n /= radix
        }
        return sb.toString()
    }
}
