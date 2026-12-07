package com.eddyslarez.kmpsiprtc.core

import com.eddyslarez.kmpsiprtc.data.models.AccountInfo
import com.eddyslarez.kmpsiprtc.data.models.CallData
import com.eddyslarez.kmpsiprtc.data.models.CallDirections
import com.eddyslarez.kmpsiprtc.services.sip.SipMessageBuilder
import com.eddyslarez.kmpsiprtc.services.sip.SipMessageParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class SipAccountRoutingTest {
    private val first = AccountInfo("device-a", "", "pbx.example")
    private val second = AccountInfo("device-b", "", "pbx.example")
    private val accounts = listOf(first, second).associateBy { "${it.username}@${it.domain}" }

    private fun contact(a: AccountInfo) = "sip:${a.localContactId}@${a.localContactHost};transport=ws;ob"
    private fun request(uri: String, to: String, id: String, method: String = "INVITE") =
        "$method $uri SIP/2.0\r\nf: <sip:140@pbx.example>\r\nt: <$to>\r\ni: $id\r\nCSeq: 102 $method\r\n\r\n"

    @Test fun dosInvitesDesdeElMismoLlamanteUsanSusContactosRegistrados() {
        for (line in listOf(first, second, first)) {
            val msg = request(contact(line), contact(line), "call-${line.username}")
            assertSame(line, resolveSipAccount(msg, accounts, first) { null })
        }
    }

    @Test fun conservaElDialogoAunqueCambienLaCuentaActualYElDestinoDelAck() {
        val call = CallData(callId = "second-call", from = "140", to = second.username,
            sipName = "${second.username}@${second.domain}", direction = CallDirections.INCOMING)
        val lookup = { id: String -> call.takeIf { it.callId == id } }
        for (method in listOf("ACK", "BYE", "INVITE")) {
            val msg = request(contact(first), contact(second), call.callId, method)
            assertSame(second, resolveSipAccount(msg, accounts, first, lookup))
        }
        assertSame(second, accounts.ownerOf(call))
        assertNull(mapOf("${first.username}@${first.domain}" to first).ownerOf(call))
    }

    @Test fun alContestarSeAnunciaElMismoContactoQueRecibioLaLlamada() {
        for ((index, line) in listOf(first, second).withIndex()) {
            val id = "incoming-$index"
            val invite = request(contact(line), contact(line), id)
            val owner = assertNotNull(resolveSipAccount(invite, accounts, first) { null })
            val call = CallData(callId = id, from = "140", to = owner.username,
                sipName = "${owner.username}@${owner.domain}", direction = CallDirections.INCOMING)
            val answering = assertNotNull(accounts.ownerOf(call))
            val responses = listOf(SipMessageBuilder.buildRingingResponse(owner, call),
                SipMessageBuilder.buildInviteOkResponse(answering, call))
            for (response in responses) {
                assertEquals("<${contact(line)}>", SipMessageParser.extractHeader(response.lines(), "Contact"))
                assertEquals(id, SipMessageParser.extractCallId(response))
            }
            assertEquals(line.username, call.getLocalParty())
        }
    }

    @Test fun unAliasSeResuelvePorToYUnDestinoDesconocidoNoTomaLaLineaSeleccionada() {
        val alias = "sip:extension@proxy.example"
        assertSame(second, resolveSipAccount(request(alias, "sip:device-b@PBX.EXAMPLE", "a"), accounts, first) { null })
        val unknown = request(alias, alias, "b").replace("140@pbx.example", "device-a@pbx.example")
        assertNull(resolveSipAccount(unknown, accounts, first) { null })
        assertSame(first, resolveSipAccount(unknown, mapOf("device-a@pbx.example" to first), null) { null })
    }

    @Test fun respuestaSalienteUsaLaIdentidadLocalAunqueSeLlameALaOtraLinea() {
        val msg = "SIP/2.0 180 Ringing\r\nTo: <sip:device-a@pbx.example>\r\nFrom: <sip:device-b@pbx.example>;tag=b\r\nCall-ID: out\r\nCSeq: 1 INVITE\r\n\r\n"
        assertSame(second, resolveSipAccount(msg, accounts, first) { null })
    }
}
