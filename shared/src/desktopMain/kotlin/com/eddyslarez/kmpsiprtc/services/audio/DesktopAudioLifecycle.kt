package com.eddyslarez.kmpsiprtc.services.audio

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * Recursos de audio que retiene el proceso. Si el sonido deja de funcionar hasta reiniciar la
 * aplicación, el log dice qué quedó vivo: módulos de audio de WebRTC sin liberar, contextos de
 * PulseAudio (un hilo `threaded-ml` por contexto) o manejadores de `/dev/snd` (líneas de JavaSound
 * sobre ALSA directo, que dejan el dispositivo ocupado para el resto del sistema).
 */
internal object DesktopAudioLifecycle {
    private const val PULSE_LOOP_THREAD = "threaded-ml"

    private val liveModules = AtomicInteger(0)
    private val linux = System.getProperty("os.name").orEmpty().lowercase().contains("linux")

    fun moduleCreated(owner: String) {
        DesktopAudioLog.info("audio module created owner=$owner live=${liveModules.incrementAndGet()}")
    }

    fun moduleDisposed(owner: String) {
        val live = liveModules.updateAndGet { if (it > 0) it - 1 else 0 }
        DesktopAudioLog.info("audio module disposed owner=$owner live=$live")
    }

    fun snapshot(trigger: String) {
        val detail = if (linux) " pulseContexts=${threadCount(PULSE_LOOP_THREAD)} sndHandles=${sndHandles()}" else ""
        DesktopAudioLog.info("audio resources trigger=$trigger modules=${liveModules.get()}$detail")
    }

    private fun threadCount(comm: String): Int =
        try {
            File("/proc/self/task").listFiles().orEmpty().count { task ->
                runCatching { File(task, "comm").readText().trim() == comm }.getOrDefault(false)
            }
        } catch (_: Throwable) {
            -1
        }

    private fun sndHandles(): String =
        try {
            val open = File("/proc/self/fd").listFiles().orEmpty()
                .mapNotNull { fd -> runCatching { Files.readSymbolicLink(fd.toPath()).toString() }.getOrNull() }
                .filter { it.startsWith("/dev/snd/") }
            if (open.isEmpty()) "none" else open.groupingBy { it }.eachCount().entries.joinToString(",") { "${it.key}x${it.value}" }
        } catch (_: Throwable) {
            "unreadable"
        }
}
