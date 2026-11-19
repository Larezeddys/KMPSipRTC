package com.eddyslarez.kmpsiprtc.services.conference

/**
 * Gestor de WebRTC (factoría y módulo de audio) aparcado entre intentos de reconexión. Todo lo que
 * se sustituye o se descarta pasa por [release]: un módulo que se pierde sin liberarse deja su
 * contexto de PulseAudio vivo hasta cerrar la aplicación.
 */
internal class ParkedAudioModule<T : Any>(private val release: (T) -> Unit) {
    private var parked: T? = null

    /** Con [keep] guarda [current] para el intento siguiente; sin él lo libera junto con lo aparcado. */
    fun park(current: T?, keep: Boolean) {
        if (!keep) {
            try {
                current?.takeIf { it !== parked }?.let(release)
            } finally {
                releaseParked()
            }
            return
        }
        if (current == null || current === parked) return
        releaseParked()
        parked = current
    }

    /** Lo aparcado pasa a quien lo usa: deja de estar a cargo de este objeto. */
    fun take(): T? = parked.also { parked = null }

    fun releaseParked() {
        val module = parked ?: return
        parked = null
        release(module)
    }
}
