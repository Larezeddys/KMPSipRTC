package com.eddyslarez.kmpsiprtc.platform

import kotlin.concurrent.Volatile

enum class SipLogLevel(internal val priority: Int) {
    DEBUG(0),
    INFO(1),
    WARN(2),
    ERROR(3),
    NONE(4)
}

/**
 * Configuración de logs de la librería. La aplica el logger de escritorio; los loggers de
 * Android/iOS mantienen su comportamiento.
 *
 * Dos salidas con filtro propio:
 * - consola (stdout/stderr): [minLevel] y [logFullSipMessages]; por defecto WARN y sin mensajes
 *   SIP completos.
 * - [LibraryLogBridge] (listener de la app, p. ej. el log que se envía a desarrolladores, y los
 *   ficheros de `setLogFileEnabled`): [bridgeMinLevel] y [bridgeFullSipMessages]; por defecto todo,
 *   como la versión original.
 *
 * Ambas salidas pasan siempre por [LogRedactor.redactSecrets].
 */
object SipLogConfig {
    @Volatile
    var minLevel: SipLogLevel = SipLogLevel.WARN

    /** Con `false` un mensaje SIP completo se reduce a método/estado, CSeq y hash del Call-ID. */
    @Volatile
    var logFullSipMessages: Boolean = false

    @Volatile
    var bridgeMinLevel: SipLogLevel = SipLogLevel.DEBUG

    /** Como [logFullSipMessages], para lo que llega a [LibraryLogBridge]. */
    @Volatile
    var bridgeFullSipMessages: Boolean = true

    fun isEnabled(level: SipLogLevel): Boolean = passes(level, minLevel)

    fun isBridgeEnabled(level: SipLogLevel): Boolean = passes(level, bridgeMinLevel)

    private fun passes(level: SipLogLevel, threshold: SipLogLevel): Boolean =
        level != SipLogLevel.NONE && level.priority >= threshold.priority
}
