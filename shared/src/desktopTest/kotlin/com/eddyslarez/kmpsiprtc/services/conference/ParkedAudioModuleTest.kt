package com.eddyslarez.kmpsiprtc.services.conference

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ParkedAudioModuleTest {

    private class Module(val id: Int)

    /** Mismo ciclo que el gestor de la sala: crear o reutilizar tras el JoinResponse, aparcar o liberar al limpiar. */
    private class Room(private val keepAudio: Boolean) {
        val live = mutableSetOf<Module>()
        var created = 0
        private val parked = ParkedAudioModule<Module> { module ->
            check(live.remove(module)) { "módulo ${module.id} liberado dos veces" }
        }
        private var inUse: Module? = null

        fun joinResponse() {
            if (inUse != null) return
            inUse = parked.take() ?: Module(++created).also { live += it }
        }

        fun cleanup(keep: Boolean = keepAudio) {
            val old = inUse
            inUse = null
            parked.park(old, keep)
        }
    }

    private fun reconnectWithFailures(room: Room, failedAttemptsAfterJoin: Int) {
        room.joinResponse()
        room.cleanup()
        repeat(failedAttemptsAfterJoin) {
            room.joinResponse()
            room.cleanup()
        }
        room.joinResponse()
    }

    @Test
    fun conservandoElAudioLosIntentosFallidosReutilizanElMismoModulo() {
        val room = Room(keepAudio = true)
        reconnectWithFailures(room, failedAttemptsAfterJoin = 5)
        assertEquals(1, room.created)
        assertEquals(1, room.live.size)
        room.cleanup(keep = false)
        assertTrue(room.live.isEmpty())
    }

    @Test
    fun sinConservarElAudioCadaIntentoLiberaElAnterior() {
        val room = Room(keepAudio = false)
        reconnectWithFailures(room, failedAttemptsAfterJoin = 5)
        assertEquals(7, room.created)
        assertEquals(1, room.live.size)
        room.cleanup(keep = false)
        assertTrue(room.live.isEmpty())
    }

    @Test
    fun salirConLaReconexionAMediasNoDejaNadaVivo() {
        listOf(true, false).forEach { keep ->
            val room = Room(keepAudio = keep)
            room.joinResponse()
            room.cleanup()
            room.cleanup(keep = false)
            assertTrue(room.live.isEmpty(), "keepAudio=$keep")
        }
    }

    @Test
    fun unModuloNuevoSustituyeAlAparcadoLiberandolo() {
        val released = mutableListOf<Int>()
        val parked = ParkedAudioModule<Module> { released += it.id }
        parked.park(Module(1), keep = true)
        parked.park(Module(2), keep = true)
        assertEquals(listOf(1), released)
        parked.park(null, keep = false)
        assertEquals(listOf(1, 2), released)
        assertNull(parked.take())
    }

    @Test
    fun aparcarDosVecesElMismoNoLoLibera() {
        val released = mutableListOf<Int>()
        val parked = ParkedAudioModule<Module> { released += it.id }
        val module = Module(1)
        parked.park(module, keep = true)
        parked.park(module, keep = true)
        parked.park(module, keep = false)
        assertEquals(listOf(1), released)
        assertSame(null, parked.take())
    }

    @Test
    fun siFallaLiberarElActualTambienSeLiberaElAparcado() {
        val released = mutableListOf<Int>()
        val parked = ParkedAudioModule<Module> { module ->
            released += module.id
            if (module.id == 2) throw IllegalStateException("nativo")
        }
        parked.park(Module(1), keep = true)
        assertFailsWith<IllegalStateException> { parked.park(Module(2), keep = false) }
        assertEquals(listOf(2, 1), released)
        assertNull(parked.take())
    }
}
