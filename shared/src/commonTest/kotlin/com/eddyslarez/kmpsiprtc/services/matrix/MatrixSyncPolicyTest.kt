package com.eddyslarez.kmpsiprtc.services.matrix

import net.folivo.trixnity.clientserverapi.client.SyncState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Mismo nombre simple que el error de la JVM al no cargar un nativo; commonTest no la tiene. */
private class UnsatisfiedLinkError(message: String) : Error(message)

class MatrixSyncPolicyTest {

    private val now = 1_000_000_000L

    @Test
    fun runningConRespuestaRecienteEstaConectado() {
        val state = MatrixSyncPolicy.connectionState(SyncState.RUNNING, false, true, now - 20_000, now)
        assertEquals(MatrixConnectionState.Connected, state)
    }

    @Test
    fun runningSinRespuestaEnElPlazoDeLaPeticionEsReconexion() {
        val state = MatrixSyncPolicy.connectionState(SyncState.RUNNING, false, true, now - 80_000, now)
        assertEquals(MatrixConnectionState.Connecting, state)
    }

    @Test
    fun errorPasajeroConDatosFrescosSigueConectado() {
        val state = MatrixSyncPolicy.connectionState(SyncState.ERROR, false, true, now - 10_000, now)
        assertEquals(MatrixConnectionState.Connected, state)
    }

    @Test
    fun errorSinRespuestaFrescaYaNoSeVeConectado() {
        assertEquals(
            MatrixConnectionState.Connecting,
            MatrixSyncPolicy.connectionState(SyncState.ERROR, false, true, now - 50_000, now),
        )
        assertEquals(
            MatrixConnectionState.Connecting,
            MatrixSyncPolicy.connectionState(SyncState.STARTED, false, true, null, now),
        )
    }

    @Test
    fun primerSyncSeVeConectando() {
        val state = MatrixSyncPolicy.connectionState(SyncState.INITIAL_SYNC, false, true, null, now)
        assertEquals(MatrixConnectionState.Connecting, state)
    }

    @Test
    fun detenidoSoloEsDesconectadoSiNadieQuiereSincronizar() {
        assertEquals(
            MatrixConnectionState.Connecting,
            MatrixSyncPolicy.connectionState(SyncState.STOPPED, false, true, now - 1_000, now),
        )
        assertEquals(
            MatrixConnectionState.Disconnected,
            MatrixSyncPolicy.connectionState(SyncState.STOPPED, false, false, now - 1_000, now),
        )
    }

    @Test
    fun sesionCerradaPorElServidorPideTokenNuevo() {
        val state = MatrixSyncPolicy.connectionState(SyncState.RUNNING, true, true, now, now)
        assertTrue(state is MatrixConnectionState.Error)
        assertTrue("M_UNKNOWN_TOKEN" in (state as MatrixConnectionState.Error).message)
    }

    @Test
    fun peticionColgadaSeDetectaPorTiempoSinRespuesta() {
        assertFalse(MatrixSyncPolicy.isStalled(SyncState.RUNNING, now - 60_000, now))
        assertTrue(MatrixSyncPolicy.isStalled(SyncState.RUNNING, now - 76_000, now))
        assertTrue(MatrixSyncPolicy.isStalled(SyncState.ERROR, now - 76_000, now))
    }

    @Test
    fun primerSyncTieneSuPropioPlazo() {
        assertFalse(MatrixSyncPolicy.isStalled(SyncState.INITIAL_SYNC, now - 5 * 60_000, now))
        assertTrue(MatrixSyncPolicy.isStalled(SyncState.INITIAL_SYNC, now - 7 * 60_000, now))
    }

    @Test
    fun bucleDetenidoSeReiniciaEnSegundos() {
        assertFalse(MatrixSyncPolicy.isStalled(SyncState.STOPPED, now - 5_000, now))
        assertTrue(MatrixSyncPolicy.isStalled(SyncState.STOPPED, now - 11_000, now))
    }

    @Test
    fun esperaCreceHastaUnTopeYNoSeAgota() {
        assertEquals(0L, MatrixSyncPolicy.backoffMs(1))
        assertEquals(5_000L, MatrixSyncPolicy.backoffMs(2))
        assertEquals(120_000L, MatrixSyncPolicy.backoffMs(7))
        assertEquals(120_000L, MatrixSyncPolicy.backoffMs(500))
    }

    @Test
    fun cadaCuatroIntentosSeRehaceElCliente() {
        val recoveries = (1..8).map { MatrixSyncPolicy.recoveryFor(it, canRecreate = true) }
        assertEquals(
            listOf(
                MatrixSyncRecovery.RESTART_SYNC, MatrixSyncRecovery.RESTART_SYNC, MatrixSyncRecovery.RESTART_SYNC,
                MatrixSyncRecovery.RECREATE_CLIENT,
                MatrixSyncRecovery.RESTART_SYNC, MatrixSyncRecovery.RESTART_SYNC, MatrixSyncRecovery.RESTART_SYNC,
                MatrixSyncRecovery.RECREATE_CLIENT,
            ),
            recoveries,
        )
        assertEquals(MatrixSyncRecovery.RESTART_SYNC, MatrixSyncPolicy.recoveryFor(4, canRecreate = false))
    }

    @Test
    fun saltoDeRelojEsDespertar() {
        assertFalse(MatrixSyncPolicy.isWake(now - 6_000, now))
        assertTrue(MatrixSyncPolicy.isWake(now - 31_000, now))
    }

    @Test
    fun almacenBloqueadoOSinNativoUsaMemoria() {
        assertEquals(
            MatrixStoreProblem.UNAVAILABLE,
            matrixStoreProblem(IllegalStateException("wrap", RuntimeException("Error code: 5, message: database is locked"))),
        )
        assertEquals(
            MatrixStoreProblem.UNAVAILABLE,
            matrixStoreProblem(UnsatisfiedLinkError("no sqliteJni in java.library.path")),
        )
    }

    @Test
    fun almacenDanadoSeAparta() {
        assertEquals(
            MatrixStoreProblem.DAMAGED,
            matrixStoreProblem(RuntimeException("Error code: 11, message: database disk image is malformed")),
        )
        assertEquals(
            MatrixStoreProblem.DAMAGED,
            matrixStoreProblem(IllegalStateException("A migration from 3 to 4 was required but not found.")),
        )
    }

    @Test
    fun fallosDeRedNoTocanElAlmacen() {
        assertNull(matrixStoreProblem(RuntimeException("Connection refused")))
        assertNull(matrixStoreProblem(UnsatisfiedLinkError("Unable to load library 'olm'")))
    }

    @Test
    fun descripcionLlevaCausasYOcultaTokens() {
        val error = IllegalStateException(
            "GET https://bo.example/_matrix/media?access_token=secreto",
            RuntimeException("Bearer abc.def"),
        )
        val text = describeMatrixFailure(error)
        assertTrue("IllegalStateException" in text)
        assertTrue("RuntimeException" in text)
        assertFalse("secreto" in text)
        assertFalse("abc.def" in text)
    }

    @Test
    fun tokenRevocadoSeVuelveCierreSuaveSinBorrarElAlmacen() {
        val rewritten = softLogoutErrorBody("""{"errcode":"M_UNKNOWN_TOKEN","error":"Unknown access token"}""")
        assertTrue(rewritten != null && "\"soft_logout\":true" in rewritten && "M_UNKNOWN_TOKEN" in rewritten)
        assertNull(softLogoutErrorBody("""{"errcode":"M_UNKNOWN_TOKEN","soft_logout":true}"""))
        assertNull(softLogoutErrorBody("""{"errcode":"M_MISSING_TOKEN"}"""))
        assertNull(softLogoutErrorBody("<html>401</html>"))
    }
}
