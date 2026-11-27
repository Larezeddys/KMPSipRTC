package com.eddyslarez.kmpsiprtc.services.sip

import com.eddyslarez.kmpsiprtc.services.sip.RegisterPacer.Kind
import com.eddyslarez.kmpsiprtc.services.sip.RegisterPacer.Verdict
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegisterPacerTest {
    private val account = "101@mcn.ru"
    private val foreground = "false|token|fcm|UA"
    private val push = "true|token|fcm|UA Push"

    private fun pacer() = RegisterPacer(Random(7))

    private fun RegisterPacer.register(now: Long, signature: String = foreground) =
        admit(account, Kind.REGISTER, signature, now).verdict

    @Test
    fun unaRafagaDeAltasAutomaticasIgualesSaleUnaSolaVezMientrasEstaEnVuelo() {
        val pacer = pacer()
        assertEquals(Verdict.SEND, pacer.register(0))
        val verdicts = (1L..500L).map { pacer.register(it) }
        assertTrue(verdicts.all { it == Verdict.DROP_IN_FLIGHT })
    }

    @Test
    fun trasEl200OkLaSiguienteAltaSale() {
        val pacer = pacer()
        pacer.register(0)
        pacer.onResponse(account, 200, null, 50)
        assertEquals(Verdict.SEND, pacer.register(60))
    }

    @Test
    fun unCambioDeModoNoSeDescartaAunqueHayaUnaAltaEnVuelo() {
        val pacer = pacer()
        pacer.register(0, foreground)
        assertEquals(Verdict.SEND, pacer.register(100, push))
    }

    @Test
    fun unSocketNuevoNoHeredaElAltaEnVueloDelAnterior() {
        val pacer = pacer()
        pacer.register(0)
        pacer.onTransportReset()
        assertEquals(Verdict.SEND, pacer.register(2_000))
    }

    @Test
    fun laBajaPreviaYElAltaDeLaRenovacionSalenAmbas() {
        val pacer = pacer()
        assertEquals(Verdict.SEND, pacer.admit(account, Kind.UNREGISTER, "", 0).verdict)
        assertEquals(Verdict.SEND, pacer.register(300))
    }

    @Test
    fun laVentanaLimitaInclusoLoQuePideLaApp() {
        val pacer = pacer()
        pacer.grant(account, 0)
        val sent = (0 until 50).count { pacer.register(it * 10L) == Verdict.SEND }
        assertEquals(RegisterPacer.MAX_SENDS_PER_WINDOW, sent)
        assertEquals(Verdict.DROP_RATE, pacer.register(5_000))
        pacer.grant(account, RegisterPacer.WINDOW_MS + 1_000)
        assertEquals(Verdict.SEND, pacer.register(RegisterPacer.WINDOW_MS + 1_000))
    }

    @Test
    fun elBucleDeDesafiosSeCortaAunqueElServidorDigaStale() {
        val pacer = pacer()
        pacer.register(0)
        val verdicts = (1..10).map {
            pacer.onResponse(account, 401, null, it * 10L)
            pacer.admit(account, Kind.CHALLENGE_RESPONSE, "", it * 10L + 1).verdict
        }
        assertEquals(RegisterPacer.MAX_CHALLENGE_RESPONSES, verdicts.count { it == Verdict.SEND })
        assertEquals(Verdict.DROP_CHALLENGE_LIMIT, verdicts[RegisterPacer.MAX_CHALLENGE_RESPONSES])
        assertEquals(Verdict.DROP_BACKOFF, pacer.register(200))
    }

    @Test
    fun cadaIntentoNuevoTieneSusPropiasRespuestasADesafios() {
        val pacer = pacer()
        pacer.register(0)
        assertEquals(Verdict.SEND, pacer.admit(account, Kind.CHALLENGE_RESPONSE, "", 10).verdict)
        pacer.onResponse(account, 200, null, 20)
        pacer.register(30)
        assertEquals(Verdict.SEND, pacer.admit(account, Kind.CHALLENGE_RESPONSE, "", 40).verdict)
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
    fun loQuePideLaAppNoEsperaAlBackoffNiAlEnvioEnVuelo() {
        val pacer = pacer()
        pacer.register(0)
        pacer.onResponse(account, 503, 300, 10)
        pacer.grant(account, 20)
        assertEquals(Verdict.SEND, pacer.register(20))
        assertEquals(Verdict.SEND, pacer.register(30))
        assertEquals(Verdict.DROP_BACKOFF, pacer.register(20 + RegisterPacer.GRANT_WINDOW_MS))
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
    fun lasCuentasNoSeLimitanEntreSi() {
        val pacer = pacer()
        pacer.register(0)
        assertEquals(Verdict.SEND, pacer.admit("102@mcn.ru", Kind.REGISTER, foreground, 1).verdict)
    }
}
