package com.eddyslarez.kmpsiprtc.core

import com.eddyslarez.kmpsiprtc.data.database.entities.SipAccountEntity
import com.eddyslarez.kmpsiprtc.data.models.RegistrationState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RequestedAccountsTest {
    private fun row(username: String, domain: String = "mcn.ru") = SipAccountEntity(
        id = "$username@$domain",
        username = username,
        password = "",
        domain = domain,
        registrationState = RegistrationState.OK,
    )

    // Lo que queda en la base tras apagar el equipo con las cuatro cuentas registradas alguna vez.
    private val rowsLeftRegistered = listOf(row("101"), row("102"), row("103"), row("104"))

    @Test
    fun alArrancarNingunaFilaRegistradaEsRecuperable() {
        val requested = RequestedAccounts()
        assertTrue(requested.recoverable(rowsLeftRegistered).isEmpty())
        assertFalse(requested.isRequested("101@mcn.ru"))
    }

    @Test
    fun soloSeRecuperaLaCuentaQueLaAppPidio() {
        val requested = RequestedAccounts()
        requested.request("102@mcn.ru")
        assertEquals(listOf("102"), requested.recoverable(rowsLeftRegistered).map { it.username })
    }

    @Test
    fun trasRetirarTodasSoloVuelvenLasQueLaAppPideDeNuevo() {
        val requested = RequestedAccounts()
        rowsLeftRegistered.forEach { requested.request("${it.username}@${it.domain}") }
        requested.withdrawAll()
        requested.request("101@mcn.ru")
        assertEquals(listOf("101"), requested.recoverable(rowsLeftRegistered).map { it.username })
        assertFalse(requested.isRequested("103@mcn.ru"))
    }

    @Test
    fun retirarUnaCuentaNoAfectaALasDemas() {
        val requested = RequestedAccounts()
        requested.request("101@mcn.ru")
        requested.request("102@mcn.ru")
        requested.withdraw("102@mcn.ru")
        assertTrue(requested.isRequested("101@mcn.ru"))
        assertFalse(requested.isRequested("102@mcn.ru"))
        assertEquals(listOf("101"), requested.recoverable(rowsLeftRegistered).map { it.username })
    }

    @Test
    fun sinFiltroTodaFilaValeComoAntes() {
        val requested = RequestedAccounts(enforced = false)
        assertEquals(rowsLeftRegistered, requested.recoverable(rowsLeftRegistered))
        assertTrue(requested.isRequested("103@mcn.ru"))
        requested.withdrawAll()
        assertTrue(requested.isRequested("103@mcn.ru"))
    }

    @Test
    fun laMismaExtensionEnOtroDominioEsOtraCuenta() {
        val requested = RequestedAccounts()
        requested.request("101@mcn.ru")
        val rows = listOf(row("101"), row("101", domain = "kompaas.tech"))
        assertEquals(listOf("mcn.ru"), requested.recoverable(rows).map { it.domain })
    }
}
