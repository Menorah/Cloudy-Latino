package com.menorah.cloudyhub

import kotlinx.coroutines.CancellationException

/**
 * Estrategia de búsqueda compartida por el agregador.
 *
 * Los complementos modernos implementan `search(query, page)`; la versión de un solo argumento
 * quedó obsoleta y lanza `NotImplementedError` en varios de ellos (PelisJuanita entre otros). Por
 * eso se consulta primero la búsqueda paginada y solo si no devuelve nada se recurre a la antigua.
 *
 * Se mantiene sin dependencias del SDK de CloudStream para poder probarse en la JVM.
 */
internal object CloudyHubSearch {

    suspend fun <T> results(
        paged: suspend () -> List<T>?,
        legacy: suspend () -> List<T>?,
    ): List<T> {
        val fromPaged = attempt(paged)
        if (fromPaged.isNotEmpty()) return fromPaged
        return attempt(legacy)
    }

    private suspend fun <T> attempt(block: suspend () -> List<T>?): List<T> =
        try {
            block() ?: emptyList()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        }
}

/**
 * Presupuestos de tiempo por etapa del agregado.
 *
 * Cada complemento declara sus propios tiempos (`searchTimeoutMs`, `loadTimeoutMs`,
 * `loadLinksTimeoutMs`). CloudyHub usa el mayor entre el ajuste del usuario y lo declarado:
 * PelisJuanita, por ejemplo, necesita hasta 60 s para resolver sus fuentes y con el ajuste por
 * defecto (10 s) se quedaba sin enlaces en CloudyHub aunque funcionara sola.
 */
internal object CloudyHubBudget {

    /** Tope duro por etapa: ningún complemento puede colgar el agregado completo. */
    const val MAX_STAGE_TIMEOUT_MS = 180_000L

    private const val MIN_STAGE_TIMEOUT_MS = 4_000L

    fun stageTimeoutMs(defaultMs: Long, vararg declaredMs: Long?): Long {
        val declared = declaredMs.filterNotNull().maxOrNull() ?: 0L
        return maxOf(defaultMs, declared).coerceIn(MIN_STAGE_TIMEOUT_MS, MAX_STAGE_TIMEOUT_MS)
    }
}
