package com.eddyslarez.kmpsiprtc.services.sip

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Un único bucle de renovación por cuenta y su plazo, bajo exclusión mutua.
 *
 * Un 200 OK nuevo solo mueve el plazo y no toca el bucle, así que una renovación nunca se corta a
 * medias. Solo se arranca un bucle nuevo si no hay ninguno vivo o si el plazo se adelanta: el
 * sustituido estaba durmiendo hasta el plazo anterior, deja de recibir plazo y termina.
 */
internal class RenewalPlan<L : Any>(private val isAlive: (L) -> Boolean) {

    data class Scheduled<L>(val started: L?, val replaced: L?)

    private val lock = SynchronizedObject()
    private val loops = mutableMapOf<String, L>()
    private val deadlines = mutableMapOf<String, Long>()

    fun schedule(accountKey: String, deadline: Long, start: () -> L): Scheduled<L> = synchronized(lock) {
        val previous = deadlines[accountKey]
        deadlines[accountKey] = deadline
        val running = loops[accountKey]?.takeIf(isAlive)
        if (running != null && previous != null && deadline >= previous) {
            Scheduled<L>(null, null)
        } else {
            val started = start()
            loops[accountKey] = started
            Scheduled(started, running)
        }
    }

    fun deadlineFor(accountKey: String, loop: L): Long? = synchronized(lock) {
        if (loops[accountKey] === loop) deadlines[accountKey] else null
    }

    fun afterAttempt(accountKey: String, loop: L, actedOn: Long, retryAt: Long) {
        synchronized(lock) {
            if (loops[accountKey] === loop && deadlines[accountKey] == actedOn) deadlines[accountKey] = retryAt
        }
    }

    fun finish(accountKey: String, loop: L) {
        synchronized(lock) {
            if (loops[accountKey] === loop) {
                loops.remove(accountKey)
                deadlines.remove(accountKey)
            }
        }
    }

    fun hasLiveLoop(accountKey: String): Boolean = synchronized(lock) {
        val loop = loops[accountKey]
        loop != null && isAlive(loop)
    }

    /** Retira el bucle y el plazo de una cuenta que deja de registrarse; devuelve el bucle a cancelar. */
    fun cancel(accountKey: String): L? = synchronized(lock) {
        deadlines.remove(accountKey)
        loops.remove(accountKey)
    }

    fun cancelAll(): Map<String, L> = synchronized(lock) {
        val all = loops.toMap()
        loops.clear()
        deadlines.clear()
        all
    }

    /** Adelanta a [now] el plazo de todos los bucles vivos: tras un socket nuevo cada cuenta renueva ya. */
    fun expediteAll(now: Long) {
        synchronized(lock) {
            deadlines.keys.toList().forEach { key -> deadlines[key] = minOf(deadlines[key] ?: now, now) }
        }
    }

    fun deadlines(): Map<String, Long> = synchronized(lock) { deadlines.toMap() }

    companion object {
        /**
         * Tiempo de reposo que el reloj monótono no contó entre dos lecturas: lo que avanzó el reloj
         * de pared de más. Un cambio de hora hacia atrás da 0.
         */
        fun sleptMs(lastMonotonic: Long, lastWall: Long, monotonic: Long, wall: Long): Long =
            ((wall - lastWall) - (monotonic - lastMonotonic)).coerceAtLeast(0L)
    }
}
