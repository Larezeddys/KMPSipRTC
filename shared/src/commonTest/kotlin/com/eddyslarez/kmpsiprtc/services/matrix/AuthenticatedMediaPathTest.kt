package com.eddyslarez.kmpsiprtc.services.matrix

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AuthenticatedMediaPathTest {

    @Test
    fun mxcValidoVaAlEndpointAutenticado() {
        assertEquals(
            "/_matrix/client/v1/media/download/m.mcn.hu/AbCd_123-x",
            authenticatedMediaPath("mxc://m.mcn.hu/AbCd_123-x"),
        )
    }

    @Test
    fun servidorConPuertoSeConserva() {
        assertEquals(
            "/_matrix/client/v1/media/download/localhost:8448/id",
            authenticatedMediaPath("mxc://localhost:8448/id"),
        )
    }

    @Test
    fun uriNoValidaNoDaRuta() {
        assertNull(authenticatedMediaPath("https://m.mcn.hu/id"))
        assertNull(authenticatedMediaPath("mxc://m.mcn.hu"))
        assertNull(authenticatedMediaPath("mxc://m.mcn.hu/"))
        assertNull(authenticatedMediaPath("mxc:///id"))
        assertNull(authenticatedMediaPath("mxc://m.mcn.hu/a/b"))
    }
}
