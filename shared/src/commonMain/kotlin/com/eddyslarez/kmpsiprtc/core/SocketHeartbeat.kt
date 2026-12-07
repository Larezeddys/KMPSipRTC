package com.eddyslarez.kmpsiprtc.core

/** El pong pertenece al transporte actual, nunca a una conexion sustituida. */
internal class SocketHeartbeat {
    var lastPongTimestamp: Long = 0L
        private set

    /** Última señal de vida del socket (apertura, mensaje o pong), en milisegundos de reloj monótono. */
    var lastActivityAt: Long = 0L
        private set

    fun reset() { lastPongTimestamp = 0L }
    fun onPong(now: Long) { lastPongTimestamp = now }
    fun onActivity(monotonicNow: Long) { lastActivityAt = monotonicNow }
    fun silentForMs(monotonicNow: Long): Long = monotonicNow - lastActivityAt

    fun isFresh(now: Long, pingIntervalMs: Long): Boolean =
        lastPongTimestamp == 0L || now - lastPongTimestamp < pingIntervalMs * 2

    companion object {
        const val CALL_SOCKET_SILENCE_LIMIT_MS = 180_000L

        /**
         * Con una llamada activa el socket abierto no se reabre por sospecha, salvo que lleve
         * [CALL_SOCKET_SILENCE_LIMIT_MS] sin ninguna señal de vida: esa llamada ya perdió su señalización
         * y un estado de llamada colgado no puede bloquear la recuperación para siempre.
         */
        fun keepsSocketForCall(connected: Boolean, callActive: Boolean, silentForMs: Long): Boolean =
            connected && callActive && silentForMs < CALL_SOCKET_SILENCE_LIMIT_MS
    }
}
