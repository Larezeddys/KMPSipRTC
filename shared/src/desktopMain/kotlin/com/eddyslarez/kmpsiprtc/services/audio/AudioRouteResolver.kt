package com.eddyslarez.kmpsiprtc.services.audio

import com.eddyslarez.kmpsiprtc.platform.LibraryLogBridge
import com.eddyslarez.kmpsiprtc.platform.LogRedactor
import com.eddyslarez.kmpsiprtc.platform.SipLogConfig
import com.eddyslarez.kmpsiprtc.platform.SipLogLevel

internal data class RouteCandidate(val id: String, val name: String, val isSystemDefault: Boolean)

internal enum class RouteReason {
    NO_PREFERENCE,
    PREFERRED_IS_SYSTEM_DEFAULT,
    PREFERRED,
    PREFERRED_MISSING,
}

internal sealed interface RouteDecision {
    val reason: RouteReason

    /** El ADM se queda en su dispositivo por defecto nativo (en Windows, el de comunicaciones). */
    data class FollowSystem(override val reason: RouteReason, val systemDefault: RouteCandidate?) : RouteDecision

    data class UseDevice(val device: RouteCandidate, override val reason: RouteReason) : RouteDecision
}

/**
 * Qué dispositivo debe usar un ADM de WebRTC.
 *
 * Un ADM que nunca recibió `setRecordingDevice`/`setPlayoutDevice` sigue al dispositivo por defecto
 * del sistema cada vez que abre el audio, como hacía la versión original. En cuanto recibe uno queda
 * fijado a un índice de la lista del sistema y webrtc-java no permite devolverlo al modo por defecto;
 * por eso solo se fija cuando el usuario eligió un dispositivo presente y distinto del predeterminado,
 * y un ADM ya fijado se lleva explícitamente al predeterminado cuando falta la elección.
 */
internal object AudioRouteResolver {
    fun resolve(
        preferred: String?,
        candidates: List<RouteCandidate>,
        admPinned: Boolean,
        currentId: String?,
    ): RouteDecision {
        val systemDefault = candidates.firstOrNull { it.isSystemDefault }
        val query = preferred?.takeIf { it.isNotBlank() }
        val wanted = query?.let { AudioDeviceNameMatcher.resolve(it, candidates, { c -> c.id }, { c -> c.name }) }
        val reason = when {
            query == null -> RouteReason.NO_PREFERENCE
            wanted == null -> RouteReason.PREFERRED_MISSING
            wanted.isSystemDefault -> RouteReason.PREFERRED_IS_SYSTEM_DEFAULT
            else -> return RouteDecision.UseDevice(wanted, RouteReason.PREFERRED)
        }
        if (!admPinned) return RouteDecision.FollowSystem(reason, systemDefault)
        val fallback = systemDefault
            ?: candidates.firstOrNull { it.id == currentId }
            ?: candidates.firstOrNull()
            ?: return RouteDecision.FollowSystem(reason, null)
        return RouteDecision.UseDevice(fallback, reason)
    }
}

/**
 * Líneas de diagnóstico de audio que deben llegar al log de soporte aunque el nivel de la librería
 * sea WARN (el de producción). No llevan secretos: nombres e ids de dispositivos y estados.
 */
internal object DesktopAudioLog {
    const val TAG = "AudioRoute"
    const val LIFECYCLE_TAG = "AudioLifecycle"

    fun info(message: String) = write(TAG, message)

    /** Creación y liberación de módulos de audio y apertura y cierre de dispositivos, con su id. */
    fun lifecycle(message: String) = write(LIFECYCLE_TAG, message)

    private fun write(tag: String, message: String) {
        if (SipLogConfig.minLevel == SipLogLevel.NONE) return
        val msg = LogRedactor.redact(message)
        println("INFO  [$tag]: $msg")
        LibraryLogBridge.onLog("INFO", tag, msg)
    }

    fun describe(name: String?, id: String?): String = "\"${name.orEmpty()}\" (id=${id.orEmpty()})"
}
