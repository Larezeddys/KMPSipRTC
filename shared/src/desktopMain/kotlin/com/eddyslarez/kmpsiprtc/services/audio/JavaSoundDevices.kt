package com.eddyslarez.kmpsiprtc.services.audio

import com.eddyslarez.kmpsiprtc.platform.log
import java.util.concurrent.atomic.AtomicInteger
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.LineEvent
import javax.sound.sampled.LineListener
import javax.sound.sampled.Mixer
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine

/**
 * Abre líneas de JavaSound en el mezclador que corresponde al dispositivo elegido en WebRTC, para
 * que el tono de llamada y la grabación usen el mismo dispositivo que la llamada.
 *
 * Emparejamiento: se buscan los mezcladores con líneas del tipo pedido y se elige el de mayor
 * [AudioDeviceNameMatcher.score] con el nombre del dispositivo de WebRTC, exigiendo al menos 50
 * (mitad de las palabras en común). En Windows (DirectSound) y macOS los nombres suelen coincidir.
 * En Linux JavaSound ve ALSA y WebRTC ve PulseAudio: los mezcladores `hw:`/`plughw:` abren la
 * tarjeta sin pasar por PulseAudio/PipeWire y la bloquean para el resto del sistema (también para
 * la llamada), así que allí nunca se eligen y la línea sale del dispositivo por defecto del sistema.
 *
 * Cada línea lleva un id (`line#N`) en el log `[AudioLifecycle]` al abrirse y al cerrarse.
 */
internal object JavaSoundDevices {
    private const val TAG = "JavaSoundDevices"
    private const val MIN_SCORE = 50
    private val linux = System.getProperty("os.name").orEmpty().lowercase().contains("linux")
    private val directHardware = Regex("\\[(plug)?hw:[^\\]]*]", RegexOption.IGNORE_CASE)
    private val lineIds = AtomicInteger(0)

    /** Mezclador ALSA que abre la tarjeta directamente (`Device [plughw:1,0]`). */
    fun isDirectHardwareMixer(mixerName: String): Boolean = directHardware.containsMatchIn(mixerName)

    fun findMixer(deviceName: String?, output: Boolean): Mixer.Info? {
        if (deviceName.isNullOrBlank()) return null
        val lineClass = if (output) SourceDataLine::class.java else TargetDataLine::class.java
        val candidates = try {
            AudioSystem.getMixerInfo().filter { info ->
                if (linux && isDirectHardwareMixer(info.name)) return@filter false
                runCatching {
                    val mixer = AudioSystem.getMixer(info)
                    val lines = if (output) mixer.sourceLineInfo else mixer.targetLineInfo
                    lines.any { lineClass.isAssignableFrom(it.lineClass) }
                }.getOrDefault(false)
            }
        } catch (t: Throwable) {
            emptyList()
        }
        return AudioDeviceNameMatcher.bestMatch(deviceName, candidates, MIN_SCORE) { it.name }
    }

    fun openSourceLine(format: AudioFormat, deviceName: String? = DesktopAudioRouting.selectedOutputName): SourceDataLine {
        findMixer(deviceName, output = true)?.let { info ->
            try {
                return traced(AudioSystem.getSourceDataLine(format, info), "output", info.name)
            } catch (t: Throwable) {
                log.w(tag = TAG) { "Salida '${info.name}' no admite el formato; se usa la del sistema" }
            }
        }
        return traced(AudioSystem.getSourceDataLine(format), "output", null)
    }

    fun openTargetLine(format: AudioFormat, deviceName: String? = DesktopAudioRouting.selectedInputName): TargetDataLine {
        findMixer(deviceName, output = false)?.let { info ->
            try {
                return traced(AudioSystem.getTargetDataLine(format, info), "input", info.name)
            } catch (t: Throwable) {
                log.w(tag = TAG) { "Entrada '${info.name}' no admite el formato; se usa la del sistema" }
            }
        }
        return traced(AudioSystem.getTargetDataLine(format), "input", null)
    }

    private fun <T : DataLine> traced(line: T, kind: String, mixerName: String?): T {
        val id = lineIds.incrementAndGet()
        val where = mixerName ?: "system default"
        runCatching {
            line.addLineListener(LineListener { event ->
                when (event.type) {
                    LineEvent.Type.OPEN -> DesktopAudioLog.lifecycle("javasound line#$id $kind opened mixer=\"$where\"")
                    LineEvent.Type.CLOSE -> DesktopAudioLog.lifecycle("javasound line#$id $kind closed")
                    else -> Unit
                }
            })
        }
        return line
    }
}
