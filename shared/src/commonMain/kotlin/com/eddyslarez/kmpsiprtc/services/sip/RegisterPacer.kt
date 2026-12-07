package com.eddyslarez.kmpsiprtc.services.sip

import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.random.Random

/**
 * Filtro por cuenta por el que pasa todo REGISTER (alta, respuesta a un desafío y baja) antes de
 * construirse y salir al socket.
 *
 * Guardián, reconexión, renovación, ciclo de vida y la app pueden pedir el mismo REGISTER a la vez, y
 * dos transacciones solapadas de una cuenta se invalidan el nonce una a otra hasta el infinito
 * (`stale=true`). Aquí se acota todo eso:
 * - una transacción por cuenta: un alta igual a la que sigue en vuelo se funde con ella y una distinta
 *   se aplaza ([Verdict.DEFER_IN_FLIGHT]) hasta la respuesta final o [IN_FLIGHT_TIMEOUT_MS];
 * - por intento, una respuesta a un desafío normal y otra a uno `stale`;
 * - tras un 200 OK, un alta automática igual a la confirmada espera [minGapAfterOkMs];
 * - como mucho [MAX_SENDS_PER_WINDOW] altas o bajas en [WINDOW_MS], y [LONG_WINDOW_MAX_SENDS]
 *   mensajes de cualquier tipo en [LONG_WINDOW_MS]: pasado este último tope las altas automáticas se
 *   cortan con una pausa creciente desde [BREAKER_BASE_MS] hasta [BREAKER_CAP_MS]; durante la pausa
 *   sale un alta por cada [LONG_WINDOW_MS] sin ningún mensaje, para que el registro no caduque;
 * - tras un fallo, las altas automáticas esperan un backoff exponencial con jitter o el Retry-After.
 *
 * Siempre salen la baja, la respuesta al desafío permitida, el primer alta tras una petición de la
 * app ([grant]) y el primer alta de cada cuenta tras un cambio de transporte o de red
 * ([onTransportReset]); solo [MAX_SENDS_PER_WINDOW] frena a estas dos últimas.
 *
 * Tres altas automáticas tienen exención propia y acotada de todo salvo la transacción en vuelo y
 * [MAX_SENDS_PER_WINDOW] ([Reason]): la de convergencia del guardián (una por cuenta cada
 * [CONVERGENCE_INTERVAL_MS]), la de cambio de modo (una por cuenta cada [MODE_CHANGE_INTERVAL_MS] y
 * solo si cambia la firma) y la renovación programada (una por plazo concedido desde el último 200 OK).
 *
 * Los instantes son de un reloj monótono ([RegisterClock]): un cambio de hora no mueve ningún plazo.
 */
internal class RegisterPacer(private val random: Random = Random.Default) {

    enum class Kind { REGISTER, CHALLENGE_RESPONSE, UNREGISTER }

    enum class Reason { AUTOMATIC, CONVERGENCE, MODE_CHANGE, RENEWAL }

    enum class Verdict {
        SEND,
        DEFER_IN_FLIGHT,
        DROP_RATE,
        DROP_IN_FLIGHT,
        DROP_BACKOFF,
        DROP_CHALLENGE_LIMIT,
        DROP_TOO_SOON_AFTER_OK,
        DROP_BREAKER,
    }

    data class Report(val accountKey: String, val sent: Int, val dropped: Int, val periodMs: Long)

    data class Admission(
        val verdict: Verdict,
        val report: Report?,
        val firstDropOfPeriod: Boolean,
        val breakerPauseMs: Long? = null,
    )

    private data class Pace(
        val recentSends: List<Long> = emptyList(),
        val minuteSends: List<Long> = emptyList(),
        val inFlightSignature: String? = null,
        val inFlightUntil: Long = 0L,
        val normalChallengeUsed: Boolean = false,
        val staleChallengeUsed: Boolean = false,
        val failures: Int = 0,
        val notBefore: Long = 0L,
        val grantedUntil: Long = 0L,
        val transportAllowance: Boolean = false,
        val lastSignature: String? = null,
        val okAt: Long = NO_TIME,
        val okSignature: String? = null,
        val okGapMs: Long = 0L,
        val okRenewalMs: Long = 0L,
        val lastConvergenceAt: Long = NO_TIME,
        val lastModeChangeAt: Long = NO_TIME,
        val lastSendAt: Long = NO_TIME,
        val lastResponseAt: Long = NO_TIME,
        val breakerUntil: Long = 0L,
        val breakerTrips: Int = 0,
        val lastTripAt: Long = NO_TIME,
        val periodStart: Long = NO_TIME,
        val sentInPeriod: Int = 0,
        val droppedInPeriod: Int = 0,
    )

    private val paces = MutableStateFlow<Map<String, Pace>>(emptyMap())

    fun grant(accountKey: String, now: Long) {
        mutate(accountKey) { it.copy(grantedUntil = now + GRANT_WINDOW_MS) to Unit }
    }

    fun admit(
        accountKey: String,
        kind: Kind,
        signature: String,
        now: Long,
        stale: Boolean = false,
        reason: Reason = Reason.AUTOMATIC,
    ): Admission =
        mutate(accountKey) { current ->
            val (rolled, report) = rollPeriod(accountKey, current, now)
            val pace = rolled.copy(
                recentSends = rolled.recentSends.filter { now - it < WINDOW_MS },
                minuteSends = rolled.minuteSends.filter { now - it < LONG_WINDOW_MS },
            )
            val verdict = verdictFor(pace, kind, signature, stale, now, reason)
            val next = when (verdict) {
                Verdict.SEND -> afterSend(pace, kind, signature, stale, now, reason)
                Verdict.DEFER_IN_FLIGHT -> pace
                else -> afterDrop(pace, verdict, now)
            }
            val breakerPause = if (next.lastTripAt != pace.lastTripAt) next.breakerUntil - now else null
            val isDrop = verdict != Verdict.SEND && verdict != Verdict.DEFER_IN_FLIGHT
            next to Admission(verdict, report, isDrop && next.droppedInPeriod == 1, breakerPause)
        }

    /** Devuelve true si la respuesta cierra la transacción en vuelo (respuesta final que no es un desafío). */
    fun onResponse(
        accountKey: String,
        statusCode: Int,
        retryAfterSeconds: Int?,
        now: Long,
        grantedExpiresSeconds: Int? = null,
        forUnregister: Boolean = false,
    ): Boolean =
        mutate(accountKey) { pace ->
            when {
                statusCode < 200 -> pace to false
                statusCode == 401 || statusCode == 407 ->
                    pace.copy(inFlightUntil = now + IN_FLIGHT_TIMEOUT_MS, lastResponseAt = now) to false
                else -> {
                    val settled = when {
                        statusCode < 300 && forUnregister ->
                            pace.copy(failures = 0, notBefore = 0L, okAt = NO_TIME, okSignature = null)
                        statusCode < 300 -> pace.copy(
                            failures = 0,
                            notBefore = 0L,
                            okAt = now,
                            okSignature = pace.lastSignature,
                            okGapMs = minGapAfterOkMs(grantedExpiresSeconds),
                            okRenewalMs = renewalDelayMs(
                                grantedExpiresSeconds?.takeIf { it > 0 } ?: DEFAULT_GRANTED_EXPIRES_SECONDS
                            ),
                        )
                        statusCode == 423 -> pace
                        else -> failed(pace, retryAfterSeconds, now)
                    }
                    settled.copy(inFlightSignature = null, inFlightUntil = 0L, lastResponseAt = now) to true
                }
            }
        }

    /**
     * La cuenta se retira: si vuelve a añadirse empieza sin esperas, cortacircuitos ni exenciones gastadas.
     * Se conservan la transacción en vuelo (su baja) y el recuento de envíos de las ventanas.
     */
    fun onAccountRemoved(accountKey: String) {
        if (!paces.value.containsKey(accountKey)) return
        mutate(accountKey) { pace ->
            pace.copy(
                failures = 0,
                notBefore = 0L,
                grantedUntil = 0L,
                transportAllowance = false,
                lastSignature = null,
                okAt = NO_TIME,
                okSignature = null,
                lastConvergenceAt = NO_TIME,
                lastModeChangeAt = NO_TIME,
                breakerUntil = 0L,
                breakerTrips = 0,
                lastTripAt = NO_TIME,
            ) to Unit
        }
    }

    fun isInFlight(accountKey: String, now: Long): Boolean =
        paces.value[accountKey]?.let { now < it.inFlightUntil } ?: false

    /** True si desde [since] salió por el socket actual un REGISTER de la cuenta y el último sigue sin respuesta. */
    fun sentWithoutResponseSince(accountKey: String, since: Long): Boolean =
        paces.value[accountKey]?.let { it.lastSendAt >= since && it.lastResponseAt < it.lastSendAt } ?: false

    fun breakerRemainingMs(accountKey: String, now: Long): Long =
        paces.value[accountKey]?.let { (it.breakerUntil - now).coerceAtLeast(0L) } ?: 0L

    fun onTransportReset() {
        while (true) {
            val current = paces.value
            val next = current.mapValues { (_, pace) ->
                pace.copy(
                    inFlightSignature = null,
                    inFlightUntil = 0L,
                    transportAllowance = true,
                    okAt = NO_TIME,
                    okSignature = null,
                    lastSendAt = NO_TIME,
                )
            }
            if (paces.compareAndSet(current, next)) return
        }
    }

    fun backoffMs(failures: Int): Long {
        val raw = minOf(BACKOFF_BASE_MS shl (failures - 1).coerceIn(0, 10), BACKOFF_CAP_MS)
        val jitter = (raw * BACKOFF_JITTER * (random.nextDouble() * 2 - 1)).toLong()
        return (raw + jitter).coerceIn(0L, BACKOFF_CAP_MS)
    }

    private fun verdictFor(
        pace: Pace,
        kind: Kind,
        signature: String,
        stale: Boolean,
        now: Long,
        reason: Reason,
    ): Verdict =
        when (kind) {
            Kind.UNREGISTER -> Verdict.SEND
            Kind.CHALLENGE_RESPONSE -> {
                val used = if (stale) pace.staleChallengeUsed else pace.normalChallengeUsed
                if (used) Verdict.DROP_CHALLENGE_LIMIT else Verdict.SEND
            }
            Kind.REGISTER -> {
                val inFlight = now < pace.inFlightUntil
                val granted = now < pace.grantedUntil
                when {
                    inFlight && !granted && signature == pace.inFlightSignature -> Verdict.DROP_IN_FLIGHT
                    inFlight -> Verdict.DEFER_IN_FLIGHT
                    pace.recentSends.size >= MAX_SENDS_PER_WINDOW -> Verdict.DROP_RATE
                    granted || pace.transportAllowance || isExempt(pace, signature, reason, now) -> Verdict.SEND
                    now < pace.breakerUntil && pace.minuteSends.isNotEmpty() -> Verdict.DROP_BREAKER
                    isTooSoonAfterOk(pace, signature, now) -> Verdict.DROP_TOO_SOON_AFTER_OK
                    now < pace.notBefore -> Verdict.DROP_BACKOFF
                    pace.minuteSends.size >= LONG_WINDOW_MAX_SENDS -> Verdict.DROP_BREAKER
                    else -> Verdict.SEND
                }
            }
        }

    private fun isExempt(pace: Pace, signature: String, reason: Reason, now: Long): Boolean =
        when (reason) {
            Reason.AUTOMATIC -> false
            Reason.CONVERGENCE -> elapsedSince(pace.lastConvergenceAt, now) >= CONVERGENCE_INTERVAL_MS
            Reason.MODE_CHANGE ->
                signature != pace.lastSignature && elapsedSince(pace.lastModeChangeAt, now) >= MODE_CHANGE_INTERVAL_MS
            Reason.RENEWAL -> pace.okAt != NO_TIME && now - pace.okAt >= pace.okRenewalMs
        }

    private fun elapsedSince(at: Long, now: Long): Long = if (at == NO_TIME) Long.MAX_VALUE else now - at

    private fun isTooSoonAfterOk(pace: Pace, signature: String, now: Long): Boolean =
        pace.okAt != NO_TIME && signature == pace.okSignature && now - pace.okAt < pace.okGapMs

    private fun afterSend(
        pace: Pace,
        kind: Kind,
        signature: String,
        stale: Boolean,
        now: Long,
        reason: Reason,
    ): Pace {
        val counted = pace.copy(
            sentInPeriod = pace.sentInPeriod + 1,
            minuteSends = pace.minuteSends + now,
            lastSendAt = now,
        )
        return when (kind) {
            Kind.CHALLENGE_RESPONSE -> counted.copy(
                normalChallengeUsed = pace.normalChallengeUsed || !stale,
                staleChallengeUsed = pace.staleChallengeUsed || stale,
                inFlightUntil = now + IN_FLIGHT_TIMEOUT_MS,
            )
            Kind.UNREGISTER -> counted.copy(
                recentSends = pace.recentSends + now,
                inFlightSignature = null,
                inFlightUntil = now + IN_FLIGHT_TIMEOUT_MS,
                normalChallengeUsed = false,
                staleChallengeUsed = false,
            )
            Kind.REGISTER -> counted.copy(
                recentSends = pace.recentSends + now,
                inFlightSignature = signature,
                inFlightUntil = now + IN_FLIGHT_TIMEOUT_MS,
                normalChallengeUsed = false,
                staleChallengeUsed = false,
                grantedUntil = 0L,
                transportAllowance = false,
                lastSignature = signature,
                lastConvergenceAt = if (reason == Reason.CONVERGENCE) now else pace.lastConvergenceAt,
                lastModeChangeAt = if (reason == Reason.MODE_CHANGE) now else pace.lastModeChangeAt,
            )
        }
    }

    private fun afterDrop(pace: Pace, verdict: Verdict, now: Long): Pace {
        val counted = pace.copy(droppedInPeriod = pace.droppedInPeriod + 1)
        return when {
            verdict == Verdict.DROP_CHALLENGE_LIMIT -> failed(counted, null, now)
            verdict == Verdict.DROP_BREAKER && now >= pace.breakerUntil -> tripBreaker(counted, now)
            else -> counted
        }
    }

    private fun tripBreaker(pace: Pace, now: Long): Pace {
        val recentTrip = pace.lastTripAt != NO_TIME && now - pace.lastTripAt < BREAKER_RESET_MS
        val trips = if (recentTrip) pace.breakerTrips + 1 else 1
        val pause = minOf(BREAKER_BASE_MS shl (trips - 1).coerceIn(0, 10), BREAKER_CAP_MS)
        return pace.copy(breakerUntil = now + pause, breakerTrips = trips, lastTripAt = now)
    }

    private fun failed(pace: Pace, retryAfterSeconds: Int?, now: Long): Pace {
        val failures = pace.failures + 1
        val retryAfterMs = ((retryAfterSeconds ?: 0).coerceAtLeast(0) * 1000L).coerceAtMost(MAX_RETRY_AFTER_MS)
        return pace.copy(
            inFlightSignature = null,
            inFlightUntil = 0L,
            failures = failures,
            notBefore = now + maxOf(backoffMs(failures), retryAfterMs),
            okAt = NO_TIME,
            okSignature = null,
        )
    }

    private fun rollPeriod(accountKey: String, pace: Pace, now: Long): Pair<Pace, Report?> {
        if (pace.periodStart == NO_TIME) return pace.copy(periodStart = now) to null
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
        const val LONG_WINDOW_MS = 60_000L
        const val LONG_WINDOW_MAX_SENDS = 12
        const val IN_FLIGHT_TIMEOUT_MS = 10_000L
        const val BACKOFF_BASE_MS = 2_000L
        const val BACKOFF_CAP_MS = 60_000L
        const val BACKOFF_JITTER = 0.2
        const val MAX_RETRY_AFTER_MS = 600_000L
        const val REPORT_PERIOD_MS = 60_000L
        const val GRANT_WINDOW_MS = 30_000L
        const val MIN_GAP_AFTER_OK_MS = 30_000L
        const val BREAKER_BASE_MS = 60_000L
        const val BREAKER_CAP_MS = 15 * 60_000L
        const val BREAKER_RESET_MS = 30 * 60_000L
        const val MIN_RENEWAL_DELAY_MS = 5_000L
        const val CONVERGENCE_INTERVAL_MS = 60_000L
        const val MODE_CHANGE_INTERVAL_MS = 30_000L
        const val DEFAULT_GRANTED_EXPIRES_SECONDS = 3_600
        private const val NO_TIME = Long.MIN_VALUE

        /**
         * Intervalo mínimo entre un 200 OK y el siguiente alta automática igual: 30 s, o la cuarta
         * parte del plazo concedido si es más corto, para que [renewalDelayMs] nunca caiga dentro.
         */
        fun minGapAfterOkMs(grantedExpiresSeconds: Int?): Long {
            val expires = grantedExpiresSeconds?.takeIf { it > 0 } ?: return MIN_GAP_AFTER_OK_MS
            return minOf(MIN_GAP_AFTER_OK_MS, expires * 250L)
        }

        /** Renovación al 80 % del plazo concedido. */
        fun renewalDelayMs(expiresSeconds: Int): Long =
            maxOf(expiresSeconds * 800L, MIN_RENEWAL_DELAY_MS)
    }
}
