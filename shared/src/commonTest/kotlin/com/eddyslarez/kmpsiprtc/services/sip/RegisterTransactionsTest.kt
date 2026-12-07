package com.eddyslarez.kmpsiprtc.services.sip

import com.eddyslarez.kmpsiprtc.services.sip.RegisterTransactions.Kind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegisterTransactionsTest {
    private val callId = "1795074406584-708162-420484@kmp-21923047-15882"

    private fun register(cseq: Int, expires: Int = 259200, push: Boolean = false) = listOf(
        "REGISTER sip:mcn.ru SIP/2.0",
        "Via: SIP/2.0/WS abc.invalid;branch=z9hG4bK1",
        "From: <sip:101@mcn.ru>;tag=1",
        "To: <sip:101@mcn.ru>",
        "Call-ID: $callId",
        "CSeq: $cseq REGISTER",
        "Contact: <sip:id@abc.invalid" + (if (push) ";pn-prid=t;pn-provider=fcm" else "") + ";transport=ws;ob>;expires=$expires",
        "Expires: $expires",
        "Content-Length: 0",
        "",
        "",
    ).joinToString("\r\n")

    private fun response(status: String, cseq: Int, method: String = "REGISTER") = listOf(
        "SIP/2.0 $status",
        "From: <sip:101@mcn.ru>;tag=1",
        "To: <sip:101@mcn.ru>;tag=as1",
        "Call-ID: $callId",
        "CSeq: $cseq $method",
        "Content-Length: 0",
        "",
        "",
    ).joinToString("\r\n")

    @Test
    fun cadaRespuestaSeCasaConSuPeticionYSabeSiEsDeUnaBaja() {
        val transactions = RegisterTransactions<String>()
        transactions.track(register(45, expires = 0), "cuenta")
        transactions.track(register(46, push = true), "cuenta")
        assertEquals(Kind.UNREGISTER, transactions.pending(response("401 Unauthorized", 45))?.kind)
        val alta = transactions.pending(response("200 OK", 46))
        assertEquals(Kind.REGISTER, alta?.kind)
        assertEquals(true, alta?.usesPush)
        assertEquals("cuenta", alta?.owner)
    }

    @Test
    fun unaRespuestaSinPeticionPendienteEsHuerfana() {
        val transactions = RegisterTransactions<String>()
        transactions.track(register(46), "cuenta")
        val orphan = response("200 OK", 44)
        assertTrue(RegisterTransactions.isRegisterResponse(orphan))
        assertNull(transactions.pending(orphan))
    }

    @Test
    fun laRespuestaFinalCierraLaTransaccionYUnaProvisionalNo() {
        val transactions = RegisterTransactions<String>()
        transactions.track(register(46), "cuenta")
        transactions.complete(response("100 Trying", 46))
        assertEquals(Kind.REGISTER, transactions.pending(response("200 OK", 46))?.kind)
        transactions.complete(response("401 Unauthorized", 46))
        assertNull(transactions.pending(response("200 OK", 46)))
    }

    @Test
    fun unSocketNuevoOlvidaLasTransaccionesDelAnterior() {
        val transactions = RegisterTransactions<String>()
        transactions.track(register(46), "cuenta")
        transactions.clear()
        assertNull(transactions.pending(response("200 OK", 46)))
    }

    @Test
    fun lasPeticionesSinRespuestaNoSeAcumulanSinTopeYLasRecientesSiguenPendientes() {
        val transactions = RegisterTransactions<String>()
        val total = RegisterTransactions.MAX_PENDING + 10
        (1..total).forEach { transactions.track(register(it), "cuenta") }
        assertNull(transactions.pending(response("200 OK", 1)))
        assertEquals(Kind.REGISTER, transactions.pending(response("200 OK", 11))?.kind)
        assertEquals(Kind.REGISTER, transactions.pending(response("200 OK", total))?.kind)
    }

    @Test
    fun soloSeConsideranRespuestasYPeticionesRegister() {
        assertFalse(RegisterTransactions.isRegisterResponse(response("200 OK", 3, method = "INVITE")))
        assertTrue(RegisterTransactions.isRegisterRequest(register(1)))
        assertFalse(RegisterTransactions.isRegisterRequest(response("200 OK", 1)))
        assertEquals(401, RegisterTransactions.statusCode(response("401 Unauthorized", 1)))
    }

    @Test
    fun elPlazoConcedidoEsElDeNuestroContactYNuncaCero() {
        val own = "id@abc.invalid"
        val ok = listOf(
            "SIP/2.0 200 OK",
            "CSeq: 46 REGISTER",
            "Contact: <sip:otro@phone.invalid;transport=ws>;expires=0, " +
                "<sip:id@abc.invalid;transport=ws;ob>;expires=300;received=\"sip:192.0.2.1:5060;transport=wss\"",
            "Content-Length: 0",
        ).joinToString("\r\n")
        assertEquals(300, SipMessageParser.grantedExpiresSeconds(ok, own))

        val otherFirst = listOf(
            "SIP/2.0 200 OK",
            "Contact: <sip:otro@phone.invalid>;expires=3",
            "Contact: <sip:id@abc.invalid;transport=ws;ob>;expires=600",
        ).joinToString("\r\n")
        assertEquals(600, SipMessageParser.grantedExpiresSeconds(otherFirst, own))

        val onlyHeader = listOf("SIP/2.0 200 OK", "Min-Expires: 60", "Expires: 120").joinToString("\r\n")
        assertEquals(120, SipMessageParser.grantedExpiresSeconds(onlyHeader, own))

        val zeros = listOf("SIP/2.0 200 OK", "Expires: 0", "Contact: <sip:id@abc.invalid>;expires=0").joinToString("\r\n")
        assertNull(SipMessageParser.grantedExpiresSeconds(zeros, own))
    }

    @Test
    fun elPlazoSeLeeAunqueDetrasVayaUnParametroEntreComillasConAngulos() {
        val own = "id@abc.invalid"
        val instanceLast = listOf(
            "SIP/2.0 200 OK",
            "Contact: \"Ana <a>\" <sip:id@abc.invalid;transport=ws;ob>;expires=240;+sip.instance=\"<urn:uuid:1>\"",
        ).joinToString("\r\n")
        assertEquals(240, SipMessageParser.grantedExpiresSeconds(instanceLast, own))

        val uriParam = listOf(
            "SIP/2.0 200 OK",
            "Contact: <sip:id@abc.invalid;expires=5;transport=ws>;+sip.instance=\"<urn:uuid:1>\";expires=77",
        ).joinToString("\r\n")
        assertEquals(77, SipMessageParser.grantedExpiresSeconds(uriParam, own))
    }

    @Test
    fun sinNingunPlazoEnLaRespuestaNoSeInventaUno() {
        val bare = listOf("SIP/2.0 200 OK", "CSeq: 46 REGISTER", "Content-Length: 0").joinToString("\r\n")
        assertNull(SipMessageParser.grantedExpiresSeconds(bare, "id@abc.invalid"))
    }

    @Test
    fun unaRespuestaConCallIdCompactoNoSeTrataComoHuerfana() {
        val compact = listOf("SIP/2.0 200 OK", "i: abc", "CSeq: 46 REGISTER", "", "").joinToString("\r\n")
        assertFalse(RegisterTransactions.isRegisterResponse(compact))
    }
}
