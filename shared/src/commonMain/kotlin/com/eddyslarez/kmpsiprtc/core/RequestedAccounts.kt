package com.eddyslarez.kmpsiprtc.core

import com.eddyslarez.kmpsiprtc.data.database.entities.SipAccountEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Cuentas que la app pidió registrar en este proceso y no ha retirado: las únicas que la librería
 * puede registrar por su cuenta (guardián, reconexión, recuperación desde la base, renovación).
 *
 * Una fila de la base en `OK` no basta: queda así si el proceso muere sin desregistrar o si la
 * cuenta se deshabilita sin estar en memoria, y la app puede no quererla ya.
 *
 * Con [enforced] en false (`SipConfig.onlyRequestedAccounts`) no filtra nada: toda cuenta vale, como antes.
 */
internal class RequestedAccounts(private val enforced: Boolean = true) {
    private val keys = MutableStateFlow<Set<String>>(emptySet())

    fun request(accountKey: String) {
        keys.update { it + accountKey }
    }

    fun withdraw(accountKey: String) {
        keys.update { it - accountKey }
    }

    fun withdrawAll() {
        keys.value = emptySet()
    }

    fun isRequested(accountKey: String): Boolean = !enforced || accountKey in keys.value

    fun recoverable(rows: List<SipAccountEntity>): List<SipAccountEntity> {
        if (!enforced) return rows
        val requested = keys.value
        return rows.filter { "${it.username}@${it.domain}" in requested }
    }
}
