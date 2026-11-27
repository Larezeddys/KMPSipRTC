package com.eddyslarez.kmpsiprtc.services.conference

/**
 * Cuándo reintentar la entrada a la sala tras perderla: esperas que doblan desde [firstDelayMs]
 * hasta [maxDelayMs] (1, 2, 4, 8, 8… s) mientras el intento no pase de [maxAttempts] ni empiece
 * después de [windowMs] desde la primera caída. Un corte de red de varios segundos ya no echa de
 * la reunión, y uno largo termina en la salida de siempre.
 */
internal class ConferenceReconnectPolicy(
    private val firstDelayMs: Long = 1_000L,
    private val maxDelayMs: Long = 8_000L,
    private val windowMs: Long = 45_000L,
    private val maxAttempts: Int = 10,
) {
    /** Espera antes del intento [attempt] (desde 1), o `null` si ya no se reintenta. */
    fun delayBeforeAttempt(attempt: Int, elapsedSinceDropMs: Long): Long? {
        if (attempt < 1 || attempt > maxAttempts) return null
        val delay = (firstDelayMs shl (attempt - 1).coerceAtMost(MAX_SHIFT)).coerceAtMost(maxDelayMs)
        if (elapsedSinceDropMs.coerceAtLeast(0L) + delay > windowMs) return null
        return delay
    }

    private companion object {
        const val MAX_SHIFT = 20
    }
}
