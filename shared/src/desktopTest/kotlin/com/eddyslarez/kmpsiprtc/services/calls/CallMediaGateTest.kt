package com.eddyslarez.kmpsiprtc.services.calls

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CallMediaGateTest {

    private class Calls {
        val active = mutableListOf<String>()
    }

    private fun gate(calls: Calls) = CallMediaGate { calls.active.toList() }

    @Test
    fun liberaSiNoQuedaNingunaLlamada() = runBlocking {
        val calls = Calls()
        var released = 0
        assertTrue(gate(calls).runIfNoCalls(null, "test") { released++ })
        assertEquals(1, released)
    }

    @Test
    fun laLlamadaQueTerminaNoCuenta() = runBlocking {
        val calls = Calls().apply { active += "a" }
        var released = 0
        assertTrue(gate(calls).runIfNoCalls("a", "test") { released++ })
        assertEquals(1, released)
    }

    @Test
    fun segundaLineaQueFallaNoLiberaLaQueSigueActiva() = runBlocking {
        val calls = Calls().apply { active += listOf("en-espera", "fallida") }
        var released = 0
        assertFalse(gate(calls).runIfNoCalls("fallida", "test") { released++ })
        assertEquals(0, released)
    }

    @Test
    fun noLiberaMientrasOtraLlamadaSePrepara() = runBlocking {
        val calls = Calls()
        val gate = gate(calls)
        var released = 0
        gate.beginPreparation()
        assertFalse(gate.runIfNoCalls("vieja", "test") { released++ })
        gate.endPreparation()
        assertTrue(gate.runIfNoCalls("vieja", "test") { released++ })
        assertEquals(1, released)
    }

    @Test
    fun terminarPreparacionDeMasNoDejaElContadorNegativo() = runBlocking {
        val calls = Calls()
        val gate = gate(calls)
        gate.endPreparation()
        gate.beginPreparation()
        assertFalse(gate.runIfNoCalls(null, "test") {})
        gate.endPreparation()
        assertTrue(gate.runIfNoCalls(null, "test") {})
    }

    @Test
    fun prepararEsperaAQueTermineUnaLiberacionEnCurso() = runBlocking {
        val calls = Calls()
        val gate = gate(calls)
        val releasing = CompletableDeferred<Unit>()
        val finishRelease = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val release = launch(Dispatchers.Default) {
            gate.runIfNoCalls(null, "test") {
                releasing.complete(Unit)
                runBlocking { finishRelease.await() }
                synchronized(order) { order += "liberado" }
            }
        }
        releasing.await()
        val preparation = async(Dispatchers.Default) {
            gate.beginPreparation()
            synchronized(order) { order += "preparando" }
        }
        yield()
        finishRelease.complete(Unit)
        withTimeout(5_000) {
            release.join()
            preparation.await()
        }
        assertEquals(listOf("liberado", "preparando"), order)
    }

    @Test
    fun alPrepararSinOtrasLlamadasSueltaLosRestosDeLaAnterior() = runBlocking {
        val calls = Calls().apply { active += "entrante" }
        val gate = gate(calls)
        var leftovers = 0
        gate.beginPreparation("entrante") { leftovers++ }
        assertEquals(1, leftovers)
    }

    @Test
    fun conOtraLlamadaActivaNoTocaSusMedios() = runBlocking {
        val calls = Calls().apply { active += "en-espera" }
        val gate = gate(calls)
        var leftovers = 0
        gate.beginPreparation(null) { leftovers++ }
        assertEquals(0, leftovers)
    }

    @Test
    fun dosPreparacionesALaVezNoSeSueltanEntreSi() = runBlocking {
        val gate = gate(Calls())
        var leftovers = 0
        gate.beginPreparation(null) { leftovers++ }
        gate.beginPreparation(null) { leftovers++ }
        assertEquals(1, leftovers)
    }

    @Test
    fun unFalloAlSoltarNoDejaElContadorBloqueado() = runBlocking {
        val gate = gate(Calls())
        gate.beginPreparation(null) { throw IllegalStateException("nativo") }
        gate.endPreparation()
        assertTrue(gate.runIfNoCalls(null, "test") {})
    }

    @Test
    fun decisionPura() {
        assertTrue(CallMediaGate.canRelease(0, emptyList()))
        assertFalse(CallMediaGate.canRelease(1, emptyList()))
        assertFalse(CallMediaGate.canRelease(0, listOf("b")))
    }
}
