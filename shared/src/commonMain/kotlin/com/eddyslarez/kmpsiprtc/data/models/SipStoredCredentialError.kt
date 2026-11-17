package com.eddyslarez.kmpsiprtc.data.models

import com.eddyslarez.kmpsiprtc.platform.log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.concurrent.Volatile

/**
 * Cuenta cuya contraseña guardada no se pudo descifrar (clave de cifrado perdida o dañada). La
 * librería la lee vacía, así que el registro fallará hasta que la app vuelva a pedir la contraseña.
 */
data class SipStoredCredentialError(
    val username: String,
    val domain: String,
)

internal object SipStoredCredentialErrors {
    private val _errors = MutableStateFlow<Set<SipStoredCredentialError>>(emptySet())
    val errors: StateFlow<Set<SipStoredCredentialError>> = _errors.asStateFlow()

    @Volatile
    var listener: ((SipStoredCredentialError) -> Unit)? = null

    /** Solo notifica la primera vez por cuenta: las lecturas de la base se repiten a menudo. */
    fun report(username: String, domain: String) {
        val error = SipStoredCredentialError(username, domain)
        while (true) {
            val current = _errors.value
            if (error in current) return
            if (_errors.compareAndSet(current, current + error)) break
        }
        log.e(tag = TAG) { "La contraseña guardada de una cuenta SIP no se pudo descifrar; hay que volver a iniciar sesión" }
        try {
            listener?.invoke(error)
        } catch (e: Exception) {
            log.w(tag = TAG) { "No se pudo notificar la contraseña ilegible: ${e.message}" }
        }
    }

    fun resolve(username: String, domain: String) {
        _errors.update { it - SipStoredCredentialError(username, domain) }
    }

    private const val TAG = "StoredCredentials"
}
