package com.eddyslarez.kmpsiprtc.services.audio

actual object SystemCallAudio {
    actual val isSystemManaged: Boolean get() = IosCallAudioSession.isSystemManaged
    actual val isSystemAudioActive: Boolean get() = IosCallAudioSession.isSystemAudioActive

    actual fun enableSystemManagedAudio() = IosCallAudioSession.enableSystemManagedAudio()
    actual fun configureCallCategory(): Boolean = IosCallAudioSession.configureCallCategory()
    actual fun onSystemAudioActivated() = IosCallAudioSession.onSystemAudioActivated()
    actual fun onSystemAudioDeactivated() = IosCallAudioSession.onSystemAudioDeactivated()
    actual fun activateWithoutSystem(): Boolean = IosCallAudioSession.activateWithoutSystem()
    actual fun deactivateWithoutSystem() = IosCallAudioSession.deactivateWithoutSystem()
    actual fun diagnose(): String = IosCallAudioSession.diagnose()
}
