package com.eddyslarez.kmpsiprtc.services.audio

actual object SystemCallAudio {
    actual val isSystemManaged: Boolean get() = false
    actual val isSystemAudioActive: Boolean get() = false

    actual fun enableSystemManagedAudio() = Unit
    actual fun configureCallCategory(): Boolean = true
    actual fun onSystemAudioActivated() = Unit
    actual fun onSystemAudioDeactivated() = Unit
    actual fun activateWithoutSystem(): Boolean = true
    actual fun deactivateWithoutSystem() = Unit
    actual fun diagnose(): String = "SystemCallAudio: no aplica en escritorio"
}
