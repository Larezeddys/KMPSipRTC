package com.eddyslarez.kmpsiprtc.platform

import kotlin.concurrent.Volatile

/**
 * Puente de logs entre la librería KMPSipRTC y la app consumidora.
 * La app puede configurar un listener para recibir todos los logs internos
 * del SIP stack y mostrarlos en su LogWindowManager, y opcionalmente un
 * `persister` para escribirlos a disco con rotación.
 *
 * En escritorio lo que llega aquí lo filtra [SipLogConfig.bridgeMinLevel], no
 * [SipLogConfig.minLevel], y siempre sin secretos (ver [LogRedactor]).
 */
object LibraryLogBridge {
    @Volatile
    var listener: ((level: String, tag: String, message: String) -> Unit)? = null

    @Volatile
    internal var persister: LogFilePersister? = null

    internal fun hasSinks(): Boolean = listener != null || persister != null

    // Un fallo del listener de la app no debe llegar al código que escribió el log, y registrarlo
    // aquí volvería a entrar en el puente.
    internal fun onLog(level: String, tag: String, message: String) {
        try {
            listener?.invoke(level, tag, message)
        } catch (_: Exception) {
        }
        try {
            persister?.write(level, tag, message)
        } catch (_: Exception) {
        }
    }
}
