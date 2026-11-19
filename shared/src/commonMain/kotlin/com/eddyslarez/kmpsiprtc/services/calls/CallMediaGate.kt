package com.eddyslarez.kmpsiprtc.services.calls

import com.eddyslarez.kmpsiprtc.platform.log
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Los medios de las llamadas (en escritorio, la factoría y el módulo de audio) los comparten todas
 * las líneas: solo se cierran o se liberan cuando no queda ninguna llamada activa ni otra
 * preparándose. Preparar y liberar se excluyen, así una llamada nueva nunca arranca sobre una
 * factoría a medio liberar.
 */
internal class CallMediaGate(
    private val activeCallIds: () -> Collection<String> = {
        MultiCallManager.getActiveCalls().map { it.callId }
    },
) {
    private val mutex = Mutex()
    private var preparing = 0

    /**
     * Se empareja con [endPreparation] en un `finally`. [ifNoOtherCalls] corre bajo el mismo candado
     * cuando esta es la única preparación y, sin contar [callId], no hay llamadas activas: ahí los
     * medios que queden vivos son de una llamada que ya terminó.
     */
    suspend fun beginPreparation(callId: String? = null, ifNoOtherCalls: (() -> Unit)? = null) {
        mutex.withLock {
            preparing++
            if (ifNoOtherCalls != null && preparing == 1 && activeCallIds().none { it != callId }) {
                try {
                    ifNoOtherCalls()
                } catch (t: Throwable) {
                    log.w(tag = TAG) { "[AudioLifecycle] no se pudieron soltar los medios anteriores: ${t::class.simpleName}" }
                }
            }
        }
    }

    suspend fun endPreparation() {
        withContext(NonCancellable) {
            mutex.withLock { if (preparing > 0) preparing-- }
        }
    }

    /**
     * Ejecuta [action] solo si, sin contar [endedCallId], no queda ninguna llamada activa ni en
     * preparación. Devuelve si se ejecutó.
     */
    suspend fun runIfNoCalls(endedCallId: String?, reason: String, action: () -> Unit): Boolean =
        mutex.withLock {
            val others = activeCallIds().filter { it != endedCallId }
            if (!canRelease(preparing, others)) {
                log.w(tag = TAG) {
                    "[AudioLifecycle] $reason: medios conservados (otras activas=${others.size}, preparando=$preparing)"
                }
                return@withLock false
            }
            action()
            true
        }

    internal companion object {
        private const val TAG = "CallMediaGate"

        fun canRelease(preparing: Int, otherActiveCalls: Collection<String>): Boolean =
            preparing == 0 && otherActiveCalls.isEmpty()
    }
}
