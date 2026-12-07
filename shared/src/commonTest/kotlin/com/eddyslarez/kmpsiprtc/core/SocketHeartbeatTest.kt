package com.eddyslarez.kmpsiprtc.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SocketHeartbeatTest {
    @Test
    fun reconnectAfterBackgroundDoesNotInheritExpiredPong() {
        val heartbeat = SocketHeartbeat()
        heartbeat.onPong(1_000L)
        assertFalse(heartbeat.isFresh(1_331_000L, 30_000L))
        // Reconexion voluntaria, sin onClose/onError del transporte anterior.
        heartbeat.reset()
        assertTrue(heartbeat.isFresh(1_332_000L, 30_000L))
        heartbeat.onPong(1_333_000L)
        assertTrue(heartbeat.isFresh(1_362_000L, 30_000L))
        assertFalse(heartbeat.isFresh(1_393_000L, 30_000L))
    }

    @Test
    fun conLlamadaActivaElSocketNoSeReabrePorSospechaHastaElLimiteDeSilencio() {
        val limit = SocketHeartbeat.CALL_SOCKET_SILENCE_LIMIT_MS
        assertTrue(SocketHeartbeat.keepsSocketForCall(connected = true, callActive = true, silentForMs = 0))
        assertTrue(SocketHeartbeat.keepsSocketForCall(connected = true, callActive = true, silentForMs = limit - 1))
        assertFalse(SocketHeartbeat.keepsSocketForCall(connected = true, callActive = true, silentForMs = limit))
        assertFalse(SocketHeartbeat.keepsSocketForCall(connected = true, callActive = false, silentForMs = 0))
        assertFalse(SocketHeartbeat.keepsSocketForCall(connected = false, callActive = true, silentForMs = 0))
    }

    @Test
    fun cualquierSenalDeVidaReiniciaElSilencio() {
        val heartbeat = SocketHeartbeat()
        heartbeat.onActivity(10_000L)
        assertTrue(heartbeat.silentForMs(200_000L) >= SocketHeartbeat.CALL_SOCKET_SILENCE_LIMIT_MS)
        heartbeat.onActivity(195_000L)
        assertTrue(heartbeat.silentForMs(200_000L) < SocketHeartbeat.CALL_SOCKET_SILENCE_LIMIT_MS)
    }
}
