package com.eddyslarez.kmpsiprtc.services.sip

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RenewalPlanTest {
    private class Loop(val name: String) {
        var alive = true
    }

    private val account = "101@mcn.ru"

    private fun plan() = RenewalPlan<Loop> { it.alive }

    @Test
    fun el200OkSoloMueveElPlazoDelBucleQueYaCorre() {
        val plan = plan()
        val first = assertNotNull(plan.schedule(account, 1_000) { Loop("a") }.started)
        val again = plan.schedule(account, 5_000) { Loop("b") }
        assertNull(again.started)
        assertNull(again.replaced)
        assertEquals(5_000L, plan.deadlineFor(account, first))
    }

    @Test
    fun unPlazoQueSeAdelantaArrancaOtroBucleYElViejoDejaDeTenerPlazo() {
        val plan = plan()
        val first = assertNotNull(plan.schedule(account, 5_000) { Loop("a") }.started)
        val earlier = plan.schedule(account, 1_000) { Loop("b") }
        val second = assertNotNull(earlier.started)
        assertSame(first, earlier.replaced)
        assertNull(plan.deadlineFor(account, first))
        assertEquals(1_000L, plan.deadlineFor(account, second))
    }

    @Test
    fun unBucleMuertoSeSustituye() {
        val plan = plan()
        val first = assertNotNull(plan.schedule(account, 1_000) { Loop("a") }.started)
        first.alive = false
        val second = assertNotNull(plan.schedule(account, 5_000) { Loop("b") }.started)
        assertNull(plan.deadlineFor(account, first))
        assertEquals(5_000L, plan.deadlineFor(account, second))
    }

    @Test
    fun elReintentoNoPisaElPlazoQueTrajoUn200OkMientrasSeRenovaba() {
        val plan = plan()
        val loop = assertNotNull(plan.schedule(account, 1_000) { Loop("a") }.started)
        plan.schedule(account, 600_000) { Loop("b") }
        plan.afterAttempt(account, loop, actedOn = 1_000, retryAt = 31_000)
        assertEquals(600_000L, plan.deadlineFor(account, loop))
        plan.afterAttempt(account, loop, actedOn = 600_000, retryAt = 630_000)
        assertEquals(630_000L, plan.deadlineFor(account, loop))
    }

    @Test
    fun ningunaRafagaDe200OkDejaMasDeUnBucleVivoPorCuenta() {
        val plan = plan()
        val started = mutableListOf<Loop>()
        repeat(100) { i ->
            val scheduled = plan.schedule(account, 1_000L + (i % 7) * 100) { Loop("l$i").also { started += it } }
            scheduled.replaced?.alive = false
        }
        val owning = started.filter { plan.deadlineFor(account, it) != null }
        assertEquals(1, owning.size)
        assertTrue(owning.single().alive)
    }

    @Test
    fun cancelarTodoDevuelveLosBuclesYBorraLosPlazos() {
        val plan = plan()
        val loop = assertNotNull(plan.schedule(account, 1_000) { Loop("a") }.started)
        val cancelled = plan.cancelAll()
        assertSame(loop, cancelled[account])
        assertNull(plan.deadlineFor(account, loop))
        assertTrue(plan.deadlines().isEmpty())
    }

    @Test
    fun unaCuentaRetiradaTerminaSuBucle() {
        val plan = plan()
        val loop = assertNotNull(plan.schedule(account, 1_000) { Loop("a") }.started)
        plan.finish(account, loop)
        assertNull(plan.deadlineFor(account, loop))
        assertNotNull(plan.schedule(account, 2_000) { Loop("b") }.started)
    }

    @Test
    fun soloLaCuentaConBucleVivoRenuevaSolaPorElSocketNuevo() {
        val plan = plan()
        assertFalse(plan.hasLiveLoop(account))
        val loop = assertNotNull(plan.schedule(account, 1_000) { Loop("a") }.started)
        assertTrue(plan.hasLiveLoop(account))
        loop.alive = false
        assertFalse(plan.hasLiveLoop(account))
    }

    @Test
    fun alRetirarLaCuentaSeDevuelveSuBucleYLaSiguienteAltaEmpiezaOtro() {
        val plan = plan()
        val loop = assertNotNull(plan.schedule(account, 1_000) { Loop("a") }.started)
        assertSame(loop, plan.cancel(account))
        assertNull(plan.deadlineFor(account, loop))
        assertTrue(plan.deadlines().isEmpty())
        assertNull(plan.cancel(account))
        assertNotNull(plan.schedule(account, 9_000) { Loop("b") }.started)
    }

    @Test
    fun unSocketNuevoAdelantaLaRenovacionSinCambiarDeBucleNiRetrasarLaQueYaVencia() {
        val plan = plan()
        val loop = assertNotNull(plan.schedule(account, 240_000) { Loop("a") }.started)
        val other = assertNotNull(plan.schedule("102@mcn.ru", 5_000) { Loop("b") }.started)
        plan.expediteAll(10_000)
        assertEquals(10_000L, plan.deadlineFor(account, loop))
        assertEquals(5_000L, plan.deadlineFor("102@mcn.ru", other))
        val again = plan.schedule(account, 250_000) { Loop("c") }
        assertNull(again.started)
        assertEquals(250_000L, plan.deadlineFor(account, loop))
    }

    @Test
    fun elReposoSeMidePorLoQueElRelojDeParedAvanzaDeMas() {
        assertEquals(0L, RenewalPlan.sleptMs(lastMonotonic = 0, lastWall = 1_000, monotonic = 30_000, wall = 31_000))
        assertEquals(3_600_000L, RenewalPlan.sleptMs(lastMonotonic = 0, lastWall = 1_000, monotonic = 30_000, wall = 3_631_000))
    }

    @Test
    fun unCambioDeHoraHaciaAtrasNoCuentaComoReposoNiMueveElPlazo() {
        assertEquals(0L, RenewalPlan.sleptMs(lastMonotonic = 0, lastWall = 9_000_000, monotonic = 30_000, wall = 1_000))
        val plan = plan()
        val loop = assertNotNull(plan.schedule(account, 240_000) { Loop("a") }.started)
        assertEquals(240_000L, plan.deadlineFor(account, loop))
    }
}
