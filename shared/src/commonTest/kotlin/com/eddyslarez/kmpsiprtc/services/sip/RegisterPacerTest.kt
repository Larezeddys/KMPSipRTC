package com.eddyslarez.kmpsiprtc.services.sip

import com.eddyslarez.kmpsiprtc.services.sip.RegisterPacer.Kind
import com.eddyslarez.kmpsiprtc.services.sip.RegisterPacer.Reason
import com.eddyslarez.kmpsiprtc.services.sip.RegisterPacer.Verdict
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegisterPacerTest {
    private val account = "101@mcn.ru"
    private val foreground = "false|token|fcm|UA"
    private val push = "true|token|fcm|UA Push"
    private val gap = RegisterPacer.MIN_GAP_AFTER_OK_MS

    private fun pacer() = RegisterPacer(Random(7))

    private fun RegisterPacer.register(now: Long, signature: String = foreground, reason: Reason = Reason.AUTOMATIC) =
        admit(account, Kind.REGISTER, signature, now, reason = reason).verdict

    private fun RegisterPacer.challenge(now: Long, stale: Boolean = false) =
        admit(account, Kind.CHALLENGE_RESPONSE, "", now, stale).verdict

    private fun RegisterPacer.ok(now: Long, expires: Int? = 600) =
        onResponse(account, 200, null, now, expires)

    @Test
    fun unaRafagaDeAltasAutomaticasIgualesSaleUnaSolaVezMientrasEstaEnVuelo() {
        val pacer = pacer()
        assertEquals(Verdict.SEND, pacer.register(0))
        val verdicts = (1L..500L).map { pacer.register(it) }
        assertTrue(verdicts.all { it == Verdict.DROP_IN_FLIGHT })
    }

    @Test
    fun tras200OkUnAltaAutomaticaIgualNoSaleHastaElIntervaloMinimo() {
        val pacer = pacer()
        pacer.register(0)
        pacer.challenge(10)
        pacer.ok(20)
        assertEquals(Verdict.DROP_TOO_SOON_AFTER_OK, pacer.register(30))
        assertEquals(Verdict.DROP_TOO_SOON_AFTER_OK, pacer.register(20 + gap - 1))
        assertEquals(Verdict.SEND, pacer.register(20 + gap))
    }

    @Test
    fun elBucle200OkYAltaInmediataSeCortaEnUnaAltaPorIntervalo() {
        val pacer = pacer()
        var now = 0L
        var sent = 0
        repeat(1_000) {
            if (pacer.register(now) == Verdict.SEND) {
                sent++
                pacer.onResponse(account, 401, null, now + 1)
                pacer.challenge(now + 2)
                pacer.ok(now + 3)
            }
            now += 300
        }
        val windowMs = now
        assertTrue(sent <= windowMs / gap + 1, "sent=$sent en ${windowMs}ms")
    }

    @Test
    fun conUnPlazoCortoElIntervaloSeAcortaParaNoBloquearLaRenovacion() {
        assertEquals(10_000L, RegisterPacer.minGapAfterOkMs(40))
        assertEquals(gap, RegisterPacer.minGapAfterOkMs(600))
        assertEquals(gap, RegisterPacer.minGapAfterOkMs(0))
        assertEquals(gap, RegisterPacer.minGapAfterOkMs(null))
    }

    @Test
    fun laRenovacionProgramadaNuncaCaeDentroDelIntervaloMinimo() {
        for (expires in 1..200_000) {
            val renewal = RegisterPacer.renewalDelayMs(expires)
            assertTrue(renewal >= RegisterPacer.minGapAfterOkMs(expires), "expires=$expires renewal=$renewal")
            assertTrue(renewal < expires * 1000L || expires * 1000L <= RegisterPacer.MIN_RENEWAL_DELAY_MS, "expires=$expires")
        }
    }

    @Test
    fun laRenovacionAlPlazoProgramadoSaleTrasEl200Ok() {
        val pacer = pacer()
        pacer.register(0)
        pacer.ok(100, expires = 600)
        assertEquals(Verdict.SEND, pacer.register(100 + RegisterPacer.renewalDelayMs(600)))
    }

    @Test
    fun unCambioDeModoTras200OkSale() {
        val pacer = pacer()
        pacer.register(0, foreground)
        pacer.ok(10)
        assertEquals(Verdict.SEND, pacer.register(20, push))
    }

    @Test
    fun loQuePideLaAppTras200OkSaleUnaVez() {
        val pacer = pacer()
        pacer.register(0)
        pacer.ok(10)
        pacer.grant(account, 20)
        assertEquals(Verdict.SEND, pacer.register(20))
        pacer.ok(30)
        assertEquals(Verdict.DROP_TOO_SOON_AFTER_OK, pacer.register(40))
    }

    @Test
    fun unSocketNuevoPermiteUnAltaPorCuentaAunqueAcabeDeLlegarUn200Ok() {
        val pacer = pacer()
        pacer.register(0)
        pacer.ok(10)
        pacer.onTransportReset()
        assertEquals(Verdict.SEND, pacer.register(20))
        pacer.ok(30)
        assertEquals(Verdict.DROP_TOO_SOON_AFTER_OK, pacer.register(40))
    }

    @Test
    fun unSocketNuevoNoHeredaElAltaEnVueloDelAnterior() {
        val pacer = pacer()
        pacer.register(0)
        pacer.onTransportReset()
        assertEquals(Verdict.SEND, pacer.register(2_000))
    }

    @Test
    fun unAltaDistintaMientrasOtraEstaEnVueloSeAplazaHastaLaRespuestaFinal() {
        val pacer = pacer()
        pacer.register(0, foreground)
        assertEquals(Verdict.DEFER_IN_FLIGHT, pacer.register(100, push))
        assertTrue(pacer.isInFlight(account, 100))
        assertFalse(pacer.onResponse(account, 401, null, 150))
        assertEquals(Verdict.DEFER_IN_FLIGHT, pacer.register(160, push))
        assertTrue(pacer.ok(200))
        assertFalse(pacer.isInFlight(account, 200))
        assertEquals(Verdict.SEND, pacer.register(210, push))
    }

    @Test
    fun loQuePideLaAppTambienEsperaALaTransaccionEnVuelo() {
        val pacer = pacer()
        pacer.register(0)
        pacer.grant(account, 10)
        assertEquals(Verdict.DEFER_IN_FLIGHT, pacer.register(10))
        pacer.ok(50)
        assertEquals(Verdict.SEND, pacer.register(60))
    }

    @Test
    fun sinRespuestaElAltaEnVueloCaducaYLaAplazadaPuedeSalir() {
        val pacer = pacer()
        pacer.register(0, foreground)
        assertEquals(Verdict.DEFER_IN_FLIGHT, pacer.register(100, push))
        assertFalse(pacer.isInFlight(account, RegisterPacer.IN_FLIGHT_TIMEOUT_MS))
        assertEquals(Verdict.SEND, pacer.register(RegisterPacer.IN_FLIGHT_TIMEOUT_MS, push))
    }

    @Test
    fun laBajaSaleSiempreYUnAltaPosteriorEsperaASuRespuesta() {
        val pacer = pacer()
        repeat(30) { assertEquals(Verdict.SEND, pacer.admit(account, Kind.UNREGISTER, "", it.toLong()).verdict) }
        assertEquals(Verdict.DEFER_IN_FLIGHT, pacer.register(100))
        assertTrue(pacer.onResponse(account, 200, null, 150, forUnregister = true))
        assertEquals(Verdict.DROP_RATE, pacer.register(160))
    }

    @Test
    fun el200OkDeUnaBajaNoFrenaElAltaSiguiente() {
        val pacer = pacer()
        pacer.register(0)
        pacer.ok(10)
        pacer.admit(account, Kind.UNREGISTER, "", 20)
        pacer.onResponse(account, 200, null, 30, forUnregister = true)
        assertEquals(Verdict.SEND, pacer.register(40))
    }

    @Test
    fun porIntentoSaleUnaRespuestaADesafioNormalYOtraStale() {
        val pacer = pacer()
        pacer.register(0)
        assertEquals(Verdict.SEND, pacer.challenge(10))
        assertEquals(Verdict.SEND, pacer.challenge(20, stale = true))
        assertEquals(Verdict.DROP_CHALLENGE_LIMIT, pacer.challenge(30, stale = true))
        assertEquals(Verdict.DROP_BACKOFF, pacer.register(40))
    }

    @Test
    fun elPingPongDeStaleEntreDosTransaccionesSeCorta() {
        val pacer = pacer()
        pacer.register(0)
        val verdicts = (1..20).map {
            pacer.onResponse(account, 401, null, it * 10L)
            pacer.challenge(it * 10L + 1, stale = true)
        }
        assertEquals(1, verdicts.count { it == Verdict.SEND })
        assertEquals(Verdict.DROP_CHALLENGE_LIMIT, verdicts[1])
    }

    @Test
    fun unaSegundaRespuestaADesafioNormalEnElMismoIntentoSeDescarta() {
        val pacer = pacer()
        pacer.register(0)
        assertEquals(Verdict.SEND, pacer.challenge(10))
        assertEquals(Verdict.DROP_CHALLENGE_LIMIT, pacer.challenge(20))
    }

    @Test
    fun cadaIntentoNuevoTieneSusPropiasRespuestasADesafios() {
        val pacer = pacer()
        pacer.register(0)
        assertEquals(Verdict.SEND, pacer.challenge(10))
        pacer.ok(20)
        assertEquals(Verdict.SEND, pacer.register(20 + gap))
        assertEquals(Verdict.SEND, pacer.challenge(30 + gap))
    }

    @Test
    fun laBajaTambienTieneSusPropiasRespuestasADesafios() {
        val pacer = pacer()
        pacer.register(0)
        pacer.challenge(10)
        pacer.ok(20)
        pacer.admit(account, Kind.UNREGISTER, "", 30)
        assertEquals(Verdict.SEND, pacer.challenge(40))
    }

    @Test
    fun trasUnFalloLasAltasAutomaticasEsperanElBackoff() {
        val pacer = pacer()
        pacer.register(0)
        pacer.onResponse(account, 503, null, 100)
        assertEquals(Verdict.DROP_BACKOFF, pacer.register(1_000))
        assertEquals(Verdict.SEND, pacer.register(100 + RegisterPacer.BACKOFF_CAP_MS))
    }

    @Test
    fun seRespetaElRetryAfterDelServidor() {
        val pacer = pacer()
        pacer.register(0)
        pacer.onResponse(account, 503, 30, 0)
        assertEquals(Verdict.DROP_BACKOFF, pacer.register(29_000))
        assertEquals(Verdict.SEND, pacer.register(30_001))
    }

    @Test
    fun loQuePideLaAppNoEsperaAlBackoff() {
        val pacer = pacer()
        pacer.register(0)
        pacer.onResponse(account, 503, 300, 10)
        pacer.grant(account, 20)
        assertEquals(Verdict.SEND, pacer.register(20))
        pacer.onResponse(account, 503, 300, 30)
        assertEquals(Verdict.DROP_BACKOFF, pacer.register(40))
    }

    @Test
    fun laVentanaLimitaInclusoLoQuePideLaApp() {
        val pacer = pacer()
        val sent = (0 until 50).count {
            val now = it * 10L
            pacer.grant(account, now)
            val verdict = pacer.register(now)
            pacer.ok(now + 1)
            verdict == Verdict.SEND
        }
        assertEquals(RegisterPacer.MAX_SENDS_PER_WINDOW, sent)
        pacer.grant(account, RegisterPacer.WINDOW_MS + 1_000)
        assertEquals(Verdict.SEND, pacer.register(RegisterPacer.WINDOW_MS + 1_000))
    }

    @Test
    fun elCortacircuitosParaLasAltasAutomaticasConPausaCreciente() {
        val pacer = pacer()
        repeat(RegisterPacer.LONG_WINDOW_MAX_SENDS) {
            pacer.admit(account, Kind.UNREGISTER, "", it * 1_000L)
            pacer.onResponse(account, 200, null, it * 1_000L + 1, forUnregister = true)
        }
        val tripAt = 20_000L
        val first = pacer.admit(account, Kind.REGISTER, foreground, tripAt)
        assertEquals(Verdict.DROP_BREAKER, first.verdict)
        assertEquals(RegisterPacer.BREAKER_BASE_MS, first.breakerPauseMs)
        assertEquals(Verdict.DROP_BREAKER, pacer.register(tripAt + 1))
        assertEquals(RegisterPacer.BREAKER_BASE_MS - 1, pacer.breakerRemainingMs(account, tripAt + 1))

        val reopen = tripAt + RegisterPacer.BREAKER_BASE_MS
        assertEquals(Verdict.SEND, pacer.register(reopen))
        pacer.ok(reopen + 1)
        repeat(RegisterPacer.LONG_WINDOW_MAX_SENDS) {
            pacer.admit(account, Kind.UNREGISTER, "", reopen + 2 + it)
            pacer.onResponse(account, 200, null, reopen + 2 + it, forUnregister = true)
        }
        val second = pacer.admit(account, Kind.REGISTER, push, reopen + RegisterPacer.WINDOW_MS + 20)
        assertEquals(Verdict.DROP_BREAKER, second.verdict)
        assertEquals(RegisterPacer.BREAKER_BASE_MS * 2, second.breakerPauseMs)
    }

    @Test
    fun conElCortacircuitosAbiertoPasanLaBajaElDesafioLaAppYElSocketNuevo() {
        val pacer = pacer()
        repeat(RegisterPacer.LONG_WINDOW_MAX_SENDS) {
            pacer.admit(account, Kind.UNREGISTER, "", it * 1_000L)
            pacer.onResponse(account, 200, null, it * 1_000L + 1, forUnregister = true)
        }
        assertEquals(Verdict.DROP_BREAKER, pacer.register(20_000))
        assertEquals(Verdict.SEND, pacer.admit(account, Kind.UNREGISTER, "", 21_000).verdict)
        pacer.onResponse(account, 200, null, 21_001, forUnregister = true)
        pacer.grant(account, 22_000)
        assertEquals(Verdict.SEND, pacer.register(22_000))
        assertEquals(Verdict.SEND, pacer.challenge(22_010))
        pacer.ok(22_020)
        pacer.onTransportReset()
        assertEquals(Verdict.SEND, pacer.register(23_000, push))
        pacer.ok(23_010)
        assertEquals(Verdict.DROP_BREAKER, pacer.register(24_000, foreground))
    }

    @Test
    fun conElCortacircuitosAbiertoSaleUnAltaTrasUnMinutoEnSilencio() {
        val pacer = pacer()
        repeat(RegisterPacer.LONG_WINDOW_MAX_SENDS) {
            pacer.admit(account, Kind.UNREGISTER, "", it * 1_000L)
            pacer.onResponse(account, 200, null, it * 1_000L + 1, forUnregister = true)
        }
        assertEquals(Verdict.DROP_BREAKER, pacer.register(20_000))
        assertEquals(Verdict.SEND, pacer.register(80_000))
        pacer.ok(80_001)
        repeat(RegisterPacer.LONG_WINDOW_MAX_SENDS) {
            pacer.admit(account, Kind.UNREGISTER, "", 80_002L + it)
            pacer.onResponse(account, 200, null, 80_002L + it, forUnregister = true)
        }
        val second = pacer.admit(account, Kind.REGISTER, push, 90_020)
        assertEquals(RegisterPacer.BREAKER_BASE_MS * 2, second.breakerPauseMs)
        val lastSend = 80_002L + RegisterPacer.LONG_WINDOW_MAX_SENDS - 1
        val quiet = lastSend + RegisterPacer.LONG_WINDOW_MS

        assertEquals(Verdict.DROP_BREAKER, pacer.register(quiet - 1, push))
        assertTrue(pacer.breakerRemainingMs(account, quiet) > 0)
        assertEquals(Verdict.SEND, pacer.register(quiet, push))
        pacer.ok(quiet + 10)
        assertEquals(Verdict.DROP_BREAKER, pacer.register(quiet + 20, foreground))
    }

    @Test
    fun unaHoraDeRenovacionesNoDisparaNingunFreno() {
        for (expires in listOf(30, 60, 300, 3_600)) {
            val pacer = pacer()
            var now = 0L
            while (now < 3_600_000L) {
                assertEquals(Verdict.SEND, pacer.register(now), "expires=$expires now=$now")
                pacer.onResponse(account, 401, null, now + 50)
                assertEquals(Verdict.SEND, pacer.challenge(now + 51), "expires=$expires now=$now")
                pacer.ok(now + 100, expires)
                now += 100 + RegisterPacer.renewalDelayMs(expires)
            }
        }
    }

    @Test
    fun elProxyQueResponde200SinDesafioNoFrenaLaRenovacionSiguiente() {
        val pacer = pacer()
        var now = 0L
        repeat(20) {
            assertEquals(Verdict.SEND, pacer.register(now))
            pacer.ok(now + 5, expires = 300)
            now += 5 + RegisterPacer.renewalDelayMs(300)
        }
    }

    @Test
    fun tras423ElReintentoInmediatoSale() {
        val pacer = pacer()
        pacer.register(0)
        assertTrue(pacer.onResponse(account, 423, null, 50))
        assertEquals(Verdict.SEND, pacer.register(60))
    }

    @Test
    fun unFalloPosteriorAl200OkQuitaElIntervaloTrasOk() {
        val pacer = pacer()
        pacer.register(0)
        pacer.ok(10)
        pacer.grant(account, 20)
        assertEquals(Verdict.SEND, pacer.register(20))
        pacer.onResponse(account, 503, null, 30)
        assertEquals(Verdict.SEND, pacer.register(3_000))
    }

    @Test
    fun trasUnReposoLargoElAltaSaleAunqueElUltimo200OkSeaElMismo() {
        val pacer = pacer()
        pacer.register(0)
        pacer.ok(10, expires = 172_800)
        assertEquals(Verdict.SEND, pacer.register(10 + 8 * 3_600_000L))
    }

    @Test
    fun elPlazoDeDiasNoDesbordaNiRenuevaEnSegundos() {
        assertEquals(138_240_000L, RegisterPacer.renewalDelayMs(172_800))
        assertEquals(1_717_986_917_600L, RegisterPacer.renewalDelayMs(Int.MAX_VALUE))
    }

    @Test
    fun elAltaDeConvergenciaSaleUnaVezPorIntervaloAunqueHayaEspera() {
        val pacer = pacer()
        val interval = RegisterPacer.CONVERGENCE_INTERVAL_MS
        pacer.register(0)
        pacer.onResponse(account, 503, 600, 10)
        assertEquals(Verdict.DROP_BACKOFF, pacer.register(1_000))
        assertEquals(Verdict.SEND, pacer.register(1_000, reason = Reason.CONVERGENCE))
        pacer.onResponse(account, 503, 600, 1_010)
        assertEquals(Verdict.DROP_BACKOFF, pacer.register(2_000, reason = Reason.CONVERGENCE))
        assertEquals(Verdict.DROP_BACKOFF, pacer.register(1_000 + interval - 1, reason = Reason.CONVERGENCE))
        assertEquals(Verdict.SEND, pacer.register(1_000 + interval, reason = Reason.CONVERGENCE))
    }

    @Test
    fun laConvergenciaInsistenteContraUnServidorCaidoNoPasaDeUnAltaPorIntervalo() {
        val pacer = pacer()
        var sent = 0
        var now = 0L
        while (now < 600_000L) {
            if (pacer.register(now, reason = Reason.CONVERGENCE) == Verdict.SEND) {
                sent++
                pacer.onResponse(account, 503, 600, now + 5)
            }
            now += 100
        }
        assertTrue(sent in 9..11, "sent=$sent")
    }

    @Test
    fun laConvergenciaSaltaElCortacircuitosPeroNoLaTransaccionEnVuelo() {
        val pacer = pacer()
        repeat(RegisterPacer.LONG_WINDOW_MAX_SENDS) {
            pacer.admit(account, Kind.UNREGISTER, "", it * 1_000L)
            pacer.onResponse(account, 200, null, it * 1_000L + 1, forUnregister = true)
        }
        assertEquals(Verdict.DROP_BREAKER, pacer.register(20_000))
        assertEquals(Verdict.SEND, pacer.register(20_100, reason = Reason.CONVERGENCE))
        assertEquals(Verdict.DROP_IN_FLIGHT, pacer.register(20_200, reason = Reason.CONVERGENCE))
    }

    @Test
    fun elCambioDeModoSaleAunEnEsperaPeroUnoPorIntervaloYSoloSiCambiaLaFirma() {
        val pacer = pacer()
        val interval = RegisterPacer.MODE_CHANGE_INTERVAL_MS
        pacer.register(0, foreground)
        pacer.onResponse(account, 503, 600, 10)
        assertEquals(Verdict.DROP_BACKOFF, pacer.register(1_000, foreground, Reason.MODE_CHANGE))
        assertEquals(Verdict.SEND, pacer.register(1_000, push, Reason.MODE_CHANGE))
        pacer.onResponse(account, 503, 600, 1_010)
        assertEquals(Verdict.DROP_BACKOFF, pacer.register(2_000, foreground, Reason.MODE_CHANGE))
        assertEquals(Verdict.SEND, pacer.register(1_000 + interval, foreground, Reason.MODE_CHANGE))
    }

    @Test
    fun conUnPlazoDeSegundosElPresupuestoNoEstrangulaLasRenovacionesProgramadas() {
        val pacer = pacer()
        var now = 0L
        repeat(100) {
            assertEquals(Verdict.SEND, pacer.register(now, reason = Reason.RENEWAL), "now=$now")
            pacer.onResponse(account, 401, null, now + 5)
            assertEquals(Verdict.SEND, pacer.challenge(now + 6), "now=$now")
            pacer.ok(now + 10, expires = 8)
            now += 10 + RegisterPacer.renewalDelayMs(8)
        }
        assertEquals(Verdict.DROP_BREAKER, pacer.register(now))
    }

    @Test
    fun laRenovacionSoloTieneExencionCuandoHaPasadoElPlazo() {
        val pacer = pacer()
        pacer.register(0)
        pacer.ok(10, expires = 600)
        assertEquals(Verdict.DROP_TOO_SOON_AFTER_OK, pacer.register(20, reason = Reason.RENEWAL))
        pacer.onResponse(account, 503, 600, 30)
        assertEquals(Verdict.DROP_BACKOFF, pacer.register(10 + RegisterPacer.renewalDelayMs(600), reason = Reason.RENEWAL))
    }

    @Test
    fun unRegisterSinNingunaRespuestaSeDistingueDeUnoRespondidoODeUnoQueNoSalio() {
        val pacer = pacer()
        assertFalse(pacer.sentWithoutResponseSince(account, 0))
        pacer.register(100)
        assertTrue(pacer.sentWithoutResponseSince(account, 100))
        assertFalse(pacer.sentWithoutResponseSince(account, 101))
        pacer.onResponse(account, 401, null, 150)
        assertFalse(pacer.sentWithoutResponseSince(account, 100))
        pacer.challenge(160)
        assertTrue(pacer.sentWithoutResponseSince(account, 100))
        pacer.onResponse(account, 503, null, 200)
        assertFalse(pacer.sentWithoutResponseSince(account, 100))
        assertEquals(Verdict.DROP_BACKOFF, pacer.register(300))
        assertFalse(pacer.sentWithoutResponseSince(account, 250))
    }

    @Test
    fun loEnviadoPorElSocketAnteriorNoCuentaComoSinRespuestaEnElNuevo() {
        val pacer = pacer()
        pacer.register(100)
        assertTrue(pacer.sentWithoutResponseSince(account, 100))
        pacer.onTransportReset()
        assertFalse(pacer.sentWithoutResponseSince(account, 100))
    }

    @Test
    fun unaCuentaRetiradaVuelveSinEsperasNiCortacircuitosPeroSuBajaSigueEnVuelo() {
        val pacer = pacer()
        repeat(RegisterPacer.LONG_WINDOW_MAX_SENDS) {
            pacer.admit(account, Kind.UNREGISTER, "", it * 1_000L)
            pacer.onResponse(account, 200, null, it * 1_000L + 1, forUnregister = true)
        }
        assertEquals(Verdict.DROP_BREAKER, pacer.register(20_000))
        assertTrue(pacer.breakerRemainingMs(account, 20_001) > 0)
        pacer.onResponse(account, 503, 600, 20_002)
        pacer.admit(account, Kind.UNREGISTER, "", 80_000)

        pacer.onAccountRemoved(account)

        assertEquals(0L, pacer.breakerRemainingMs(account, 80_001))
        assertEquals(Verdict.DEFER_IN_FLIGHT, pacer.register(80_010))
        assertTrue(pacer.onResponse(account, 200, null, 80_020, forUnregister = true))
        assertEquals(Verdict.SEND, pacer.register(80_030))
        assertEquals(Verdict.SEND, pacer.challenge(80_040))
    }

    @Test
    fun retirarUnaCuentaDesconocidaNoCreaEstado() {
        val pacer = pacer()
        pacer.onAccountRemoved(account)
        assertFalse(pacer.isInFlight(account, 0))
        assertEquals(Verdict.SEND, pacer.register(0))
    }

    @Test
    fun el423SubeElPlazoPedidoSoloEnPrimerPlano() {
        assertEquals(259_200, SipMessageBuilder.registerExpires(isPush = false, minExpires = 0))
        assertEquals(259_200, SipMessageBuilder.registerExpires(isPush = false, minExpires = 600))
        assertEquals(300_000, SipMessageBuilder.registerExpires(isPush = false, minExpires = 300_000))
        assertEquals(172_800, SipMessageBuilder.registerExpires(isPush = true, minExpires = 300_000))
    }

    @Test
    fun elBackoffCreceConTopeYJitter() {
        val pacer = pacer()
        repeat(200) {
            for (failures in 1..12) {
                val raw = minOf(RegisterPacer.BACKOFF_BASE_MS shl (failures - 1).coerceAtMost(10), RegisterPacer.BACKOFF_CAP_MS)
                val delay = pacer.backoffMs(failures)
                assertTrue(delay >= (raw * (1 - RegisterPacer.BACKOFF_JITTER)).toLong(), "f=$failures d=$delay")
                assertTrue(delay <= RegisterPacer.BACKOFF_CAP_MS, "f=$failures d=$delay")
            }
        }
    }

    @Test
    fun elContadorPorMinutoSeEntregaAlCambiarDePeriodo() {
        val pacer = pacer()
        pacer.register(0)
        repeat(9) { pacer.register(it + 1L) }
        val first = pacer.admit(account, Kind.REGISTER, foreground, 1_000)
        assertNull(first.report)
        val rolled = pacer.admit(account, Kind.REGISTER, foreground, RegisterPacer.REPORT_PERIOD_MS)
        val report = assertNotNull(rolled.report)
        assertEquals(1, report.sent)
        assertEquals(10, report.dropped)
    }

    @Test
    fun soloElPrimerDescarteDelPeriodoSeAvisa() {
        val pacer = pacer()
        pacer.register(0)
        assertTrue(pacer.admit(account, Kind.REGISTER, foreground, 1).firstDropOfPeriod)
        assertTrue(!pacer.admit(account, Kind.REGISTER, foreground, 2).firstDropOfPeriod)
    }

    @Test
    fun unAplazamientoNoCuentaComoDescarte() {
        val pacer = pacer()
        pacer.register(0, foreground)
        assertFalse(pacer.admit(account, Kind.REGISTER, push, 1).firstDropOfPeriod)
        assertTrue(pacer.admit(account, Kind.REGISTER, foreground, 2).firstDropOfPeriod)
    }

    @Test
    fun lasCuentasNoSeLimitanEntreSi() {
        val pacer = pacer()
        pacer.register(0)
        pacer.ok(10)
        assertEquals(Verdict.SEND, pacer.admit("102@mcn.ru", Kind.REGISTER, foreground, 20).verdict)
    }
}
