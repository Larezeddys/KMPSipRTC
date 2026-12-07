package com.eddyslarez.kmpsiprtc.services.sip

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Transacciones REGISTER pendientes por Call-ID y CSeq: de quién es cada respuesta y si contesta a un
 * alta o a una baja. Una respuesta a REGISTER sin transacción pendiente es huérfana.
 */
internal class RegisterTransactions<T : Any> {

    enum class Kind { REGISTER, UNREGISTER }

    data class Entry<T>(val owner: T, val kind: Kind, val usesPush: Boolean)

    private val entries = MutableStateFlow<Map<String, Entry<T>>>(emptyMap())

    fun track(request: String, owner: T) {
        val key = keyOf(request) ?: return
        val kind = if (isUnregister(request)) Kind.UNREGISTER else Kind.REGISTER
        val entry = Entry(owner, kind, request.contains(";pn-prid=", ignoreCase = true))
        entries.update { current ->
            val next = current + (key to entry)
            if (next.size <= MAX_PENDING) next else next.entries.drop(next.size - MAX_PENDING).associate { it.key to it.value }
        }
    }

    fun pending(message: String): Entry<T>? = keyOf(message)?.let { entries.value[it] }

    fun complete(response: String) {
        val status = statusCode(response) ?: return
        if (status < 200) return
        val key = keyOf(response) ?: return
        entries.update { it - key }
    }

    fun clear() {
        entries.value = emptyMap()
    }

    companion object {
        const val MAX_PENDING = 64

        fun keyOf(message: String): String? {
            val lines = message.split("\r\n")
            val cseq = lines.firstOrNull { it.startsWith("CSeq:", ignoreCase = true) }
                ?.substringAfter(":")?.trim()?.split(Regex("\\s+"))
                ?: return null
            if (cseq.size < 2 || !cseq[1].equals("REGISTER", ignoreCase = true)) return null
            val callId = lines.firstOrNull { it.startsWith("Call-ID:", ignoreCase = true) }
                ?.substringAfter(":")?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null
            return "$callId:${cseq[0]}"
        }

        fun isRegisterRequest(message: String): Boolean = message.startsWith("REGISTER ")

        fun isRegisterResponse(message: String): Boolean = message.startsWith("SIP/2.0") && keyOf(message) != null

        fun statusCode(message: String): Int? =
            message.substringBefore("\r\n").split(' ').getOrNull(1)?.toIntOrNull()

        private fun isUnregister(request: String): Boolean =
            request.split("\r\n").any { line ->
                line.startsWith("Expires:", ignoreCase = true) && line.substringAfter(':').trim() == "0"
            }
    }
}
