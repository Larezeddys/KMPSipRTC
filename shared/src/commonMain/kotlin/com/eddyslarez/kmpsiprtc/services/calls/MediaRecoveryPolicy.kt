package com.eddyslarez.kmpsiprtc.services.calls

import kotlin.concurrent.Volatile

/**
 * Recuperación de los medios de una llamada cuando la red cambia (Wi-Fi ↔ datos): la IP local
 * cambia, ICE no se recupera solo y hace falta una PeerConnection nueva y un re-INVITE.
 *
 * Apagada por defecto; la enciende la plataforma que la usa (iOS, al activar el audio
 * gestionado por CallKit), para no cambiar el comportamiento de Android ni escritorio.
 */
object MediaRecoveryPolicy {
    @Volatile
    var enabled: Boolean = false

    /** DISCONNECTED puede ser un corte breve que ICE resuelve solo. */
    const val DISCONNECTED_GRACE_MS = 4_000L

    /** Espera máxima a que el socket SIP vuelva y la cuenta registre en la red nueva. */
    const val SIGNALING_WAIT_MS = 20_000L

    /** Plazo para el 200 OK del re-INVITE antes de volver a intentarlo. */
    const val ANSWER_WAIT_MS = 4_000L

    const val MAX_ATTEMPTS = 3
}
