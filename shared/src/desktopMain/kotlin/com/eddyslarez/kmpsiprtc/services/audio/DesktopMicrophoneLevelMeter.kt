package com.eddyslarez.kmpsiprtc.services.audio

import dev.onvoid.webrtc.media.audio.AudioDeviceModule
import dev.onvoid.webrtc.media.audio.AudioLayer
import dev.onvoid.webrtc.media.audio.AudioSink
import kotlin.math.abs
import dev.onvoid.webrtc.media.audio.AudioDevice as RtcAudioDevice

/**
 * Nivel del micrófono medido por el mismo camino que las llamadas: un ADM de WebRTC con la misma
 * capa de audio y la misma regla de elección de dispositivo ([AudioRouteResolver]), así que la prueba
 * de ajustes oye exactamente el micrófono que oiría una llamada.
 */
class DesktopMicrophoneLevelMeter {
    private val lock = Any()
    private var module: AudioDeviceModule? = null
    private var moduleId = 0

    /**
     * Abre la captura en [deviceId] (id estable o nombre; `null` o el predeterminado = el del sistema).
     * [onLevel] recibe 0..1 cada 10 ms desde un hilo de audio. Lanza la causa si WebRTC no puede capturar.
     */
    fun start(deviceId: String?, onLevel: (Float) -> Unit) {
        synchronized(lock) {
            stopLocked()
            val adm = AudioDeviceModule(audioLayer())
            try {
                val devices = runCatching { adm.recordingDevices.orEmpty().filterNotNull() }.getOrDefault(emptyList())
                val systemDefault = DesktopAudioDevices.defaultCaptureDevice()
                val candidates = devices.map {
                    RouteCandidate(DesktopAudioDevices.idOf(it), it.name.orEmpty(), DesktopAudioDevices.isDefault(it, systemDefault))
                }
                val decision = AudioRouteResolver.resolve(deviceId, candidates, admPinned = false, currentId = null)
                val chosen: RtcAudioDevice? = (decision as? RouteDecision.UseDevice)
                    ?.let { use -> devices.firstOrNull { DesktopAudioDevices.idOf(it) == use.device.id } }
                chosen?.let { adm.setRecordingDevice(it) }
                adm.setAudioSink(LevelSink(onLevel))
                adm.initRecording()
                adm.startRecording()
                module = adm
                moduleId = DesktopAudioLifecycle.moduleCreated("meter")
                DesktopAudioLog.info(
                    "microphone test started on " +
                        (chosen?.let { DesktopAudioLog.describe(it.name, DesktopAudioDevices.idOf(it)) }
                            ?: "system default ${DesktopAudioLog.describe(systemDefault?.name, systemDefault?.let { DesktopAudioDevices.idOf(it) })}") +
                        " reason=${decision.reason}"
                )
            } catch (t: Throwable) {
                runCatching { adm.stopRecording() }
                runCatching { adm.dispose() }
                DesktopAudioLog.info("microphone test FAILED to open capture: ${t::class.simpleName}: ${t.message}")
                throw t
            }
        }
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun stopLocked() {
        val adm = module ?: return
        module = null
        runCatching { adm.stopRecording() }
        runCatching { adm.dispose() }
        DesktopAudioLifecycle.moduleDisposed("meter", moduleId)
        DesktopAudioLifecycle.snapshot("mic-test-stop")
    }

    private fun audioLayer(): AudioLayer {
        val isLinux = System.getProperty("os.name").orEmpty().lowercase().contains("linux")
        return if (isLinux) AudioLayer.kLinuxPulseAudio else AudioLayer.kPlatformDefaultAudio
    }

    private class LevelSink(private val onLevel: (Float) -> Unit) : AudioSink {
        override fun onRecordedData(
            audioSamples: ByteArray,
            nSamples: Int,
            nBytesPerSample: Int,
            nChannels: Int,
            samplesPerSec: Int,
            totalDelayMS: Int,
            clockDrift: Int,
        ) {
            onLevel(pcm16Level(audioSamples, nSamples * nChannels.coerceAtLeast(1)))
        }
    }

    internal companion object {
        /** Media del valor absoluto de PCM 16 bits little-endian, escalada a 0..1. */
        fun pcm16Level(bytes: ByteArray, sampleCount: Int): Float {
            val count = minOf(sampleCount, bytes.size / 2)
            if (count <= 0) return 0f
            var sum = 0L
            for (i in 0 until count) {
                val lo = bytes[2 * i].toInt() and 0xFF
                val hi = bytes[2 * i + 1].toInt()
                sum += abs((hi shl 8) or lo)
            }
            return (sum.toDouble() / count / 32768.0).coerceIn(0.0, 1.0).toFloat()
        }
    }
}
