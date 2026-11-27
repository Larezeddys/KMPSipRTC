package com.eddyslarez.kmpsiprtc.services.sip

import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.random.Random

/**
 * Filtro por cuenta por el que pasa todo REGISTER (alta, respuesta a un desafío y baja) antes de
 * salir al socket.
 *
 * Guardián, reconexión, renovación, ciclo de vida y la app pueden pedir el mismo REGISTER a la vez,
 * y la respuesta a un 401/407 se reenvía sin espera; con `stale=true` el contador de reintentos de
 * autenticación vuelve a cero y el bucle no tiene fin. Aquí se acota todo eso:
 * - como mucho [MAX_SENDS_PER_WINDOW] altas o bajas en [WINDOW_MS], pida quien pida;
 * - [MAX_CHALLENGE_RESPONSES] respuestas a desafíos por intento; pasado el tope el intento falla;
 * - un alta automática igual a la que sigue en vuelo no sale;
 * - tras un fallo, las altas automáticas esperan un backoff exponencial con jitter o el Retry-After.
 *
 * Durante [GRANT_WINDOW_MS] tras una petición de la app ([grant]) las altas no esperan al backoff
 * ni al envío en vuelo: solo cuentan en la ventana.
 */
internal class RegisterPacer(private val random: Random = Random.Default) {

    enum class Kind { REGISTER, CHALLENGE_RESPONSE, UNREGISTER }

    enum class Verdict { SEND, DROP_RATE, DROP_IN_FLIGHT, DROP_BACKOFF, DROP_CHALLENGE_LIMIT }

    data class Report(val accountKey: String, val sent: Int, val dropped: Int, val periodMs: Long)

    data class Admission(val verdict: Verdict, val report: Report?, val firstDropOfPeriod: Boolean)

    private data class Pace(
        val recentSends: List<Long> = emptyList(),
        val inFlightSignature: String? = null,
        val inFlightUntil: Long = 0L,
        val challengeResponses: Int = 0,
        val failures: Int = 0,
        val notBefore: Long = 0L,
        val grantedUntil: Long = 0L,
        val periodStart: Long = NO_PERIOD,
        val sentInPeriod: Int = 0,
        val droppedInPeriod: Int = 0,
    )

    private val paces = MutableStateFlow<Map<String, Pace>>(emptyMap())

    fun grant(accountKey: String, now: Long) {
        mutate(accountKey) { it.copy(grantedUntil = now + GRANT_WINDOW_MS) to Unit }
    }

    fun admit(accountKey: String, kind: Kind, signature: String, now: Long): Admission =
        mutate(accountKey) { current ->
            val (pace, report) = rollPeriod(accountKey, current, now)
            val recent = pace.recentSends.filter { now - it < WINDOW_MS }
            val verdict = verdictFor(pace, recent, kind, signature, now)
            val next = if (verdict == Verdict.SEND) {
                afterSend(pace, recent, kind, signature, now)
            } else {
                afterDrop(pace, recent, verdict, now)
            }
            next to Admission(verdict, report, verdict != Verdict.SEND && next.droppedInPeriod == 1)
        }

    fun onResponse(accountKey: String, statusCode: Int, retryAfterSeconds: Int?, now: Long) {
        mutate(accountKey) { pace ->
            val next = when {
                statusCode < 200 -> pace
                statusCode == 401 || statusCode == 407 -> pace.copy(inFlightUntil = now + IN_FLIGHT_TIMEOUT_MS)
                statusCode < 300 -> pace.copy(inFlightSignature = null, inFlightUntil = 0L, failures = 0, notBefore = 0L)
                statusCode == 423 -> pace.copy(inFlightSignature = null, inFlightUntil = 0L)
                else -> failed(pace, retryAfterSeconds, now)
            }
            next to Unit
        }
    }

    fun onTransportReset() {
        while (true) {
            val current = paces.value
            val next = current.mapValues { (_, pace) -> pace.copy(inFlightSignature = null, inFlightUntil = 0L) }
            if (paces.compareAndSet(current, next)) return
        }
    }

    fun backoffMs(failures: Int): Long {
        val raw = minOf(BACKOFF_BASE_MS shl (failures - 1).coerceIn(0, 10), BACKOFF_CAP_MS)
        val jitter = (raw * BACKOFF_JITTER * (random.nextDouble() * 2 - 1)).toLong()
        return (raw + jitter).coerceIn(0L, BACKOFF_CAP_MS)
    }

    private fun verdictFor(pace: Pace, recent: List<Long>, kind: Kind, signature: String, now: Long): Verdict =
        when (kind) {
            Kind.CHALLENGE_RESPONSE ->
                if (pace.challengeResponses >= MAX_CHALLENGE_RESPONSES) Verdict.DROP_CHALLENGE_LIMIT else Verdict.SEND
            Kind.UNREGISTER -> if (recent.size >= MAX_SENDS_PER_WINDOW) Verdict.DROP_RATE else Verdict.SEND
            Kind.REGISTER -> when {
                recent.size >= MAX_SENDS_PER_WINDOW -> Verdict.DROP_RATE
                now < pace.grantedUntil -> Verdict.SEND
                now < pace.notBefore -> Verdict.DROP_BACKOFF
                pace.inFlightSignature == signature && now < pace.inFlightUntil -> Verdict.DROP_IN_FLIGHT
                else -> Verdict.SEND
            }
        }

    private fun afterSend(pace: Pace, recent: List<Long>, kind: Kind, signature: String, now: Long): Pace {
        val counted = pace.copy(sentInPeriod = pace.sentInPeriod + 1)
        return when (kind) {
            Kind.CHALLENGE_RESPONSE -> counted.copy(
                recentSends = recent,
                challengeResponses = pace.challengeResponses + 1,
                inFlightUntil = now + IN_FLIGHT_TIMEOUT_MS,
            )
            Kind.UNREGISTER -> counted.copy(recentSends = recent + now, challengeResponses = 0)
            Kind.REGISTER -> counted.copy(
                recentSends = recent + now,
                inFlightSignature = signature,
                inFlightUntil = now + IN_FLIGHT_TIMEOUT_MS,
                challengeResponses = 0,
            )
        }
    }

    private fun afterDrop(pace: Pace, recent: List<Long>, verdict: Verdict, now: Long): Pace {
        val counted = pace.copy(recentSends = recent, droppedInPeriod = pace.droppedInPeriod + 1)
        return if (verdict == Verdict.DROP_CHALLENGE_LIMIT) failed(counted, null, now) else counted
    }

    private fun failed(pace: Pace, retryAfterSeconds: Int?, now: Long): Pace {
        val failures = pace.failures + 1
        val retryAfterMs = ((retryAfterSeconds ?: 0).coerceAtLeast(0) * 1000L).coerceAtMost(MAX_RETRY_AFTER_MS)
        return pace.copy(
            inFlightSignature = null,
            inFlightUntil = 0L,
            failures = failures,
            notBefore = now + maxOf(backoffMs(failures), retryAfterMs),
        )
    }

    private fun rollPeriod(accountKey: String, pace: Pace, now: Long): Pair<Pace, Report?> {
        if (pace.periodStart == NO_PERIOD) return pace.copy(periodStart = now) to null
        if (now - pace.periodStart < REPORT_PERIOD_MS) return pace to null
        val report = if (pace.sentInPeriod > 0 || pace.droppedInPeriod > 0) {
            Report(accountKey, pace.sentInPeriod, pace.droppedInPeriod, now - pace.periodStart)
        } else {
            null
        }
        return pace.copy(periodStart = now, sentInPeriod = 0, droppedInPeriod = 0) to report
    }

    private inline fun <R> mutate(accountKey: String, transform: (Pace) -> Pair<Pace, R>): R {
        while (true) {
            val current = paces.value
            val (next, result) = transform(current[accountKey] ?: Pace())
            if (paces.compareAndSet(current, current + (accountKey to next))) return result
        }
    }

    companion object {
        const val WINDOW_MS = 10_000L
        const val MAX_SENDS_PER_WINDOW = 10
        const val MAX_CHALLENGE_RESPONSES = 3
        const val IN_FLIGHT_TIMEOUT_MS = 10_000L
        const val BACKOFF_BASE_MS = 2_000L
        const val BACKOFF_CAP_MS = 60_000L
        const val BACKOFF_JITTER = 0.2
        const val MAX_RETRY_AFTER_MS = 600_000L
        const val REPORT_PERIOD_MS = 60_000L
        const val GRANT_WINDOW_MS = 30_000L
        private const val NO_PERIOD = Long.MIN_VALUE
    }
}
