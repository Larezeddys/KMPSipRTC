package com.eddyslarez.kmpsiprtc.services.audio

/**
 * Audio de llamada gobernado por la telefonía del sistema (CallKit en iOS): la app avisa de la
 * activación y desactivación que decide el sistema y la librería no activa la sesión por su
 * cuenta. En Android y escritorio no hace nada.
 */
expect object SystemCallAudio {
    /** true desde [enableSystemManagedAudio]: el audio de WebRTC solo suena con la sesión del sistema. */
    val isSystemManaged: Boolean

    /** true entre [onSystemAudioActivated] y [onSystemAudioDeactivated]. */
    val isSystemAudioActive: Boolean

    fun enableSystemManagedAudio()

    /** Categoría y modo de llamada, sin activar; antes de reportar o cumplir una acción. */
    fun configureCallCategory(): Boolean

    fun onSystemAudioActivated()

    fun onSystemAudioDeactivated()

    /** Respaldo para una llamada que el sistema no aceptó; true si el audio quedó activo. */
    fun activateWithoutSystem(): Boolean

    fun deactivateWithoutSystem()

    fun diagnose(): String
}
