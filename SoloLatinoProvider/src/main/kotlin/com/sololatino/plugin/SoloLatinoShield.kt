package com.sololatino.plugin

import java.security.MessageDigest

/**
 * Primitivas criptográficas que exige sololatino.net.
 *
 * La API del sitio (`POST /api/player-url`) exige la cabecera `X-SL-Render`,
 * que el frontend calcula así (ver `app-*.js`, funciones `_slH` y `_slP`):
 *
 * ```
 * sha256(token + ":" + floor(ahora_ms / 60000) + ":sololatino_render_shield_2026")
 * ```
 *
 * y se queda con los 16 primeros caracteres hexadecimales. El minuto actual
 * forma parte del cálculo, así que el valor caduca cada 60 segundos.
 *
 * El reproductor `player.pelisserieshoy.com` exige además una segunda firma
 * (`tk`): un hash FNV-1a de 32 bits sobre el token firmado que el sitio
 * incrusta en la página del reproductor (función `_qh`).
 */
object SoloLatinoShield {

    /** Sal del "render shield". Cambia con cada rediseño del sitio. */
    private const val SALT = "sololatino_render_shield_2026"

    /** Valor de la cabecera `X-SL-Render` para un token de reproductor. */
    fun render(token: String, nowMillis: Long = System.currentTimeMillis()): String {
        val payload = "$token:${nowMillis / 60000}:$SALT"
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) hex.append(String.format("%02x", b))
        return hex.substring(0, 16)
    }

    /** FNV-1a de 32 bits en hexadecimal, tal y como lo calcula el sitio (`_qh`). */
    fun fnv1a(value: String): String {
        var hash = 2166136261u
        for (c in value) {
            hash = hash xor c.code.toUInt()
            hash = hash * 16777619u
        }
        return hash.toString(16)
    }
}
