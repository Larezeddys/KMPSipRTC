package com.eddyslarez.kmpsiprtc.services.conference

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ConferenceReconnectPolicyTest {

    private val policy = ConferenceReconnectPolicy()

    @Test
    fun esperasDoblanHastaElTope() {
        val delays = (1..6).map { policy.delayBeforeAttempt(it, elapsedSinceDropMs = 0L) }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 8_000L, 8_000L), delays)
    }

    @Test
    fun ventanaDe45sDaSieteIntentosConIntentosDeMedioSegundo() {
        var elapsed = 0L
        var attempts = 0
        while (true) {
            val wait = policy.delayBeforeAttempt(attempts + 1, elapsed) ?: break
            attempts++
            elapsed += wait + 500L
        }
        assertEquals(7, attempts)
    }

    @Test
    fun noReintentaFueraDeLaVentana() {
        assertNull(policy.delayBeforeAttempt(2, elapsedSinceDropMs = 44_000L))
        assertEquals(1_000L, policy.delayBeforeAttempt(1, elapsedSinceDropMs = 44_000L))
    }

    @Test
    fun noPasaDelMaximoDeIntentos() {
        val short = ConferenceReconnectPolicy(firstDelayMs = 1L, maxDelayMs = 1L, windowMs = Long.MAX_VALUE, maxAttempts = 3)
        assertEquals(1L, short.delayBeforeAttempt(3, 0L))
        assertNull(short.delayBeforeAttempt(4, 0L))
        assertNull(short.delayBeforeAttempt(0, 0L))
    }

    @Test
    fun relojHaciaAtrasNoAmpliaLaVentana() {
        assertEquals(1_000L, policy.delayBeforeAttempt(1, elapsedSinceDropMs = -5_000L))
    }
}
