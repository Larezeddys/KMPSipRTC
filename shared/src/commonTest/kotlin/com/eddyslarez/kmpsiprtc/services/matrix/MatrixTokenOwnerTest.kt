package com.eddyslarez.kmpsiprtc.services.matrix

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MatrixTokenOwnerTest {
    private val whoami = "@c-1-u-2:matrix.example.eu"

    @Test
    fun parteLocalSinServidorValeConCualquierHomeserver() {
        assertTrue(tokenOwnerMatches("c-1-u-2", whoami))
        assertTrue(tokenOwnerMatches("@c-1-u-2", whoami))
        assertTrue(tokenOwnerMatches(" c-1-u-2 ", whoami))
    }

    @Test
    fun otraParteLocalNoVale() {
        assertFalse(tokenOwnerMatches("c-1-u-3", whoami))
        assertFalse(tokenOwnerMatches("c-1-u", whoami))
        assertFalse(tokenOwnerMatches("@", whoami))
    }

    @Test
    fun conServidorTieneQueCoincidirEntero() {
        assertTrue(tokenOwnerMatches("@c-1-u-2:matrix.example.eu", whoami))
        assertTrue(tokenOwnerMatches("c-1-u-2:matrix.example.eu", whoami))
        assertFalse(tokenOwnerMatches("@c-1-u-2:m.example.ru", whoami))
    }

    @Test
    fun mayusculasNoCambianLaCuenta() {
        assertTrue(tokenOwnerMatches("C-1-U-2", whoami))
        assertTrue(tokenOwnerMatches("@C-1-u-2:Matrix.Example.EU", whoami))
    }

    @Test
    fun vacioNoReclamaCuenta() {
        assertTrue(tokenOwnerMatches("", whoami))
        assertTrue(tokenOwnerMatches("  ", whoami))
    }
}
