package com.eddyslarez.kmpsiprtc.services.conference

/** Lo que la app fija al crear [ConferenceLiveKitManager]. */
data class ConferenceOptions(
    /**
     * Escritorio: una reconexión conserva la factoría y el módulo de audio entre intentos. false: se
     * liberan y se crean de nuevo en cada intento; los reintentos y sus esperas no cambian.
     */
    val keepAudioOnReconnect: Boolean = true,
)
