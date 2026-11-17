package com.eddyslarez.kmpsiprtc.services.audio

import WebRTC.RTCAudioSession
import WebRTC.RTCAudioSessionConfiguration
import com.eddyslarez.kmpsiprtc.platform.log
import com.eddyslarez.kmpsiprtc.services.calls.MediaRecoveryPolicy
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.delay
import platform.AVFAudio.*
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSProcessInfo
import kotlin.concurrent.Volatile

/**
 * Único punto que configura y activa la `AVAudioSession` de las llamadas SIP en iOS.
 *
 * Con CallKit la sesión la activa el sistema y avisa por `provider(_:didActivate:)`. Si la
 * librería la activara por su cuenta (al arrancar, al crear la oferta o al grabar), la unidad
 * de audio de WebRTC arrancaría antes de tiempo y, con la pantalla bloqueada, quedaría muda.
 * Por eso, una vez llamado [enableSystemManagedAudio], WebRTC pasa a modo manual y solo produce
 * audio entre [onSystemAudioActivated] y [onSystemAudioDeactivated].
 *
 * Sin CallKit (consumidores que no lo llaman) todo sigue como antes: la librería activa la
 * sesión al empezar la llamada.
 */
@OptIn(ExperimentalForeignApi::class)
object IosCallAudioSession {
    private const val TAG = "IosCallAudioSession"

    // Valores crudos de AVAudioSessionInterruptionType/Options: evitan depender de cómo el
    // interop exponga esos NS_ENUM (enum de Kotlin o constantes).
    private const val INTERRUPTION_BEGAN = 1uL
    private const val INTERRUPTION_ENDED = 0uL
    private const val INTERRUPTION_SHOULD_RESUME = 1uL
    private const val AUDIO_POLL_MS = 100L

    @Volatile
    var isSystemManaged: Boolean = false
        private set

    @Volatile
    var isSystemAudioActive: Boolean = false
        private set

    @Volatile
    private var isSelfActivated: Boolean = false

    /**
     * Segundos de `systemUptime` (monótono) de la última activación de la sesión de llamada;
     * el control de rutas la usa como arranque. Negativo = nunca.
     */
    @Volatile
    var lastActivationUptime: Double = -1.0
        private set

    @Volatile
    private var observersInstalled = false

    @Volatile
    private var webRtcDefaultsApplied = false

    /** Lo llama la app al crear su `CXProvider`, antes de reportar ninguna llamada. */
    fun enableSystemManagedAudio() {
        installObservers()
        applyWebRtcDefaults()
        if (isSystemManaged) return
        isSystemManaged = true
        MediaRecoveryPolicy.enabled = true
        // Una activación propia anterior (algo arrancó WebRTC antes) dejaría la sesión activa
        // y la música del usuario cortada; con CallKit no puede haber llamada todavía.
        if (isSelfActivated && !isSystemAudioActive) {
            log.w(TAG) { "[CallFlow] sesión activada antes del modo CallKit: se libera" }
            deactivateSelf()
        }
        withRtcSession("modo manual") { rtc ->
            rtc.useManualAudio = true
            rtc.isAudioEnabled = isSystemAudioActive
        }
        log.i(TAG) { "[CallFlow] audio de WebRTC en modo manual: lo activa CallKit" }
    }

    /**
     * Categoría y modo de voz, sin activar. CallKit exige tenerlos puestos antes de
     * `reportNewIncomingCall`/`fulfill` para que la sesión que activa sea ya de llamada.
     */
    fun configureCallCategory(): Boolean = try {
        val session = AVAudioSession.sharedInstance()
        val categorySet = session.setCategory(
            AVAudioSessionCategoryPlayAndRecord,
            AVAudioSessionCategoryOptionAllowBluetooth or AVAudioSessionCategoryOptionAllowBluetoothA2DP,
            null
        )
        val modeSet = session.setMode(AVAudioSessionModeVoiceChat, null)
        if (!categorySet || !modeSet) {
            log.w(TAG) { "No se pudo fijar playAndRecord/voiceChat (category=$categorySet, mode=$modeSet)" }
        }
        categorySet && modeSet
    } catch (e: Exception) {
        log.e(TAG) { "Error configurando la categoría de llamada: ${e.message}" }
        false
    }

    /**
     * Prepara la sesión para una llamada de la librería. Con CallKit solo configura; sin CallKit
     * además la activa, como hacía la librería hasta ahora.
     */
    fun prepareForCall(): Boolean {
        applyWebRtcDefaults()
        val configured = configureCallCategory()
        if (isSystemManaged) return configured
        return activateSelf() && configured
    }

    /** Tono de entrante propio, solo sin CallKit: por el altavoz, como antes. */
    fun prepareForRingtone() {
        if (isSystemManaged) return
        try {
            AVAudioSession.sharedInstance().setCategory(AVAudioSessionCategoryPlayback, null)
            activateSelf()
        } catch (e: Exception) {
            log.w(TAG) { "No se pudo preparar la sesión para el tono: ${e.message}" }
        }
    }

    /**
     * Con CallKit, espera a que el sistema active la sesión antes de un tono propio (ringback):
     * un `AVAudioPlayer` que suena sobre una sesión inactiva la activa por su cuenta.
     */
    suspend fun awaitCallAudio(timeoutMs: Long) {
        if (!isSystemManaged) return
        var waited = 0L
        while (!isSystemAudioActive && !isSelfActivated && waited < timeoutMs) {
            delay(AUDIO_POLL_MS)
            waited += AUDIO_POLL_MS
        }
    }

    fun onSystemAudioActivated() {
        isSystemAudioActive = true
        isSelfActivated = false
        lastActivationUptime = NSProcessInfo.processInfo.systemUptime
        withRtcSession("didActivate") { rtc ->
            rtc.audioSessionDidActivate(AVAudioSession.sharedInstance())
            rtc.isAudioEnabled = true
        }
        log.i(TAG) { "[CallFlow] audio activado por CallKit; WebRTC habilitado" }
    }

    fun onSystemAudioDeactivated() {
        isSystemAudioActive = false
        withRtcSession("didDeactivate") { rtc ->
            rtc.isAudioEnabled = false
            rtc.audioSessionDidDeactivate(AVAudioSession.sharedInstance())
        }
        log.i(TAG) { "[CallFlow] audio desactivado por CallKit; WebRTC en pausa" }
    }

    /**
     * Red de seguridad para una llamada que CallKit no aceptó: sin esto, en modo manual, la
     * llamada conectaría muda. Solo actúa si CallKit no tiene la sesión activa.
     */
    fun activateWithoutSystem(): Boolean {
        if (isSystemAudioActive) return true
        if (isSelfActivated) return true
        val ok = configureCallCategory() && activateSelf()
        if (ok) {
            lastActivationUptime = NSProcessInfo.processInfo.systemUptime
            withRtcSession("activación propia") { rtc ->
                rtc.audioSessionDidActivate(AVAudioSession.sharedInstance())
                rtc.isAudioEnabled = true
            }
            log.w(TAG) { "[CallFlow] audio activado SIN CallKit (llamada no reportada al sistema)" }
        }
        return ok
    }

    fun deactivateWithoutSystem() {
        if (!isSelfActivated || isSystemAudioActive) return
        withRtcSession("desactivación propia") { rtc ->
            if (isSystemManaged) rtc.isAudioEnabled = false
            rtc.audioSessionDidDeactivate(AVAudioSession.sharedInstance())
        }
        deactivateSelf()
    }

    /** Fin de la última llamada fuera de CallKit. Con CallKit, la desactiva el sistema. */
    fun releaseAfterCall() {
        if (isSystemManaged) {
            deactivateWithoutSystem()
            return
        }
        deactivateSelf()
    }

    fun diagnose(): String = buildString {
        val session = AVAudioSession.sharedInstance()
        appendLine("System managed (CallKit): $isSystemManaged")
        appendLine("CallKit audio active: $isSystemAudioActive")
        appendLine("Self activated: $isSelfActivated")
        appendLine("Category: ${session.category} / Mode: ${session.mode}")
        withRtcSession("diagnóstico") { rtc ->
            appendLine("RTCAudioSession manual=${rtc.useManualAudio} enabled=${rtc.isAudioEnabled}")
        }
    }

    /**
     * WebRTC reaplica su propia configuración al arrancar la unidad de audio; sin esto pisaba
     * las opciones de Bluetooth que fija [configureCallCategory].
     */
    private fun applyWebRtcDefaults() {
        if (webRtcDefaultsApplied) return
        webRtcDefaultsApplied = true
        try {
            val configuration = RTCAudioSessionConfiguration.webRTCConfiguration()
            AVAudioSessionCategoryPlayAndRecord?.let { configuration.category = it }
            configuration.categoryOptions =
                AVAudioSessionCategoryOptionAllowBluetooth or AVAudioSessionCategoryOptionAllowBluetoothA2DP
            AVAudioSessionModeVoiceChat?.let { configuration.mode = it }
            RTCAudioSessionConfiguration.setWebRTCConfiguration(configuration)
        } catch (e: Exception) {
            log.w(TAG) { "No se pudo fijar la configuración de audio de WebRTC: ${e.message}" }
        }
    }

    private fun activateSelf(): Boolean = try {
        val ok = AVAudioSession.sharedInstance().setActive(true, null)
        if (ok) isSelfActivated = true else log.w(TAG) { "setActive(true) rechazado" }
        ok
    } catch (e: Exception) {
        log.e(TAG) { "Error activando la sesión de audio: ${e.message}" }
        false
    }

    private fun deactivateSelf() {
        if (!isSelfActivated) return
        isSelfActivated = false
        try {
            AVAudioSession.sharedInstance().setActive(
                false,
                AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation,
                null
            )
        } catch (e: Exception) {
            log.w(TAG) { "Error desactivando la sesión de audio: ${e.message}" }
        }
    }

    private inline fun withRtcSession(step: String, block: (RTCAudioSession) -> Unit) {
        try {
            val rtc = RTCAudioSession.sharedInstance()
            rtc.lockForConfiguration()
            try {
                block(rtc)
            } finally {
                rtc.unlockForConfiguration()
            }
        } catch (e: Exception) {
            log.e(TAG) { "RTCAudioSession ($step): ${e.message}" }
        }
    }

    private fun installObservers() {
        if (observersInstalled) return
        observersInstalled = true
        val center = NSNotificationCenter.defaultCenter

        center.addObserverForName(AVAudioSessionInterruptionNotification, null, null) { notification ->
            val info = notification?.userInfo ?: return@addObserverForName
            val type = (info[AVAudioSessionInterruptionTypeKey] as? NSNumber)?.unsignedLongValue
            val options = (info[AVAudioSessionInterruptionOptionKey] as? NSNumber)?.unsignedLongValue ?: 0uL
            when (type) {
                INTERRUPTION_BEGAN -> log.i(TAG) { "[CallFlow] interrupción de audio (Siri, alarma u otra llamada)" }
                INTERRUPTION_ENDED -> onInterruptionEnded((options and INTERRUPTION_SHOULD_RESUME) != 0uL)
            }
        }

        center.addObserverForName(AVAudioSessionMediaServicesWereResetNotification, null, null) { _ ->
            log.w(TAG) { "[CallFlow] servicios de audio reiniciados por iOS; reconfigurando la categoría" }
            configureCallCategory()
            if (isSystemManaged) {
                withRtcSession("reinicio de servicios") { rtc ->
                    rtc.useManualAudio = true
                    rtc.isAudioEnabled = isSystemAudioActive || isSelfActivated
                }
            }
        }
    }

    /**
     * Tras Siri o una alarma CallKit no repite `didActivate`: la sesión vuelve sola y la unidad
     * de audio de WebRTC hay que rearrancarla, que es lo que hace alternar `isAudioEnabled`.
     */
    private fun onInterruptionEnded(shouldResume: Boolean) {
        log.i(TAG) { "[CallFlow] fin de interrupción (shouldResume=$shouldResume)" }
        if (isSystemManaged) {
            if (!isSystemAudioActive && !isSelfActivated) return
            withRtcSession("fin de interrupción") { rtc ->
                rtc.isAudioEnabled = false
                rtc.isAudioEnabled = true
            }
            return
        }
        if (shouldResume && isSelfActivated) activateSelf()
    }
}
