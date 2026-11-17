package com.eddyslarez.kmpsiprtc.services.audio

/** Registro `[AudioRoute]` para lo que coordina la app (conferencia y llamada a la vez). */
object DesktopAudioDiagnostics {
    fun info(message: String) {
        DesktopAudioLog.info(message)
    }

    /** Módulos de audio vivos y, en Linux, contextos de PulseAudio y manejadores de `/dev/snd`. */
    fun snapshot(trigger: String) {
        DesktopAudioLifecycle.snapshot(trigger)
    }
}
