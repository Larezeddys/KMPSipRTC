package com.eddyslarez.kmpsiprtc.services.audio

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * Recursos de audio que retiene el proceso. Si el sonido deja de funcionar hasta reiniciar la
 * aplicación, el log dice qué quedó vivo: módulos de audio de WebRTC sin liberar, contextos de
 * PulseAudio (un hilo `threaded-ml` por contexto) o manejadores de `/dev/snd` (líneas de JavaSound
 * sobre ALSA directo, que dejan el dispositivo ocupado para el resto del sistema).
 *
 * Cada módulo lleva un id (`adm#N`) que aparece en su creación, en su liberación y en la apertura y
 * el cierre de su micrófono; el hilo dice si se creó en el de la interfaz (`AWT-EventQueue`).
 */
internal object DesktopAudioLifecycle {
    private const val PULSE_LOOP_THREAD = "threaded-ml"

    private val liveModules = AtomicInteger(0)
    private val moduleIds = AtomicInteger(0)
    private val linux = System.getProperty("os.name").orEmpty().lowercase().contains("linux")

    /** Devuelve el id con el que se registran su liberación y la de su micrófono. */
    fun moduleCreated(owner: String, detail: String = ""): Int {
        val id = moduleIds.incrementAndGet()
        DesktopAudioLog.lifecycle(
            "adm#$id created owner=$owner live=${liveModules.incrementAndGet()} thread=${threadName()}$detail"
        )
        return id
    }

    fun moduleDisposed(owner: String, id: Int) {
        val live = liveModules.updateAndGet { if (it > 0) it - 1 else 0 }
        DesktopAudioLog.lifecycle("adm#$id disposed owner=$owner live=$live thread=${threadName()}")
    }

    fun microphone(id: Int, owner: String, event: String) {
        DesktopAudioLog.lifecycle("adm#$id microphone $event owner=$owner")
    }

    fun snapshot(trigger: String, owner: String? = null) {
        val who = owner?.let { " owner=$it" }.orEmpty()
        val detail = if (linux) " pulseContexts=${threadCount(PULSE_LOOP_THREAD)} sndHandles=${sndHandles()}" else ""
        DesktopAudioLog.info("audio resources trigger=$trigger$who modules=${liveModules.get()}$detail")
    }

    private fun threadName(): String = Thread.currentThread().name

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
