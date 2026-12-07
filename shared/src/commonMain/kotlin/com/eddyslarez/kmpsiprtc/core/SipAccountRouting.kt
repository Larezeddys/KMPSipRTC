package com.eddyslarez.kmpsiprtc.core

import com.eddyslarez.kmpsiprtc.data.models.AccountInfo
import com.eddyslarez.kmpsiprtc.data.models.CallData
import com.eddyslarez.kmpsiprtc.services.sip.SipMessageParser

/** La llamada conserva la cuenta completa, incluso si otra línea pasa a primer plano. */
internal fun Map<String, AccountInfo>.ownerOf(call: CallData): AccountInfo? {
    if ('@' in call.sipName) return this[call.sipName]
    return values.singleOrNull { it.currentCallData.value?.callId == call.callId }
        ?: values.singleOrNull { it.username == call.sipName.ifEmpty { call.getLocalParty() } }
}

private val dialogMethods = setOf("INVITE", "ACK", "BYE", "CANCEL", "INFO", "UPDATE", "PRACK", "REFER", "NOTIFY")
private val sipAddress = Regex("""^sips?:([^@\s<>]+)@([^;?\s<>]+)""", RegexOption.IGNORE_CASE)

/** El Contact anunciado en REGISTER puede no contener el usuario ni el dominio de la cuenta. */
internal fun resolveSipAccount(
    message: String,
    accounts: Map<String, AccountInfo>,
    current: AccountInfo?,
    findCall: (String) -> CallData?,
): AccountInfo? {
    val lines = message.lineSequence().takeWhile { it.isNotBlank() }.toList()
    val first = lines.firstOrNull() ?: return null
    val response = first.startsWith("SIP/2.0 ", ignoreCase = true)
    val method = if (response) SipMessageParser.extractHeader(lines, "CSeq").substringAfterLast(' ')
        else first.substringBefore(' ')
    val dialog = method.uppercase() in dialogMethods
    if (dialog) {
        val callId = SipMessageParser.extractHeader(lines, "Call-ID")
        if (callId.isNotEmpty()) findCall(callId)?.let { return accounts.ownerOf(it) }
    }

    fun addressOwner(value: String): AccountInfo? {
        val uri = value.substringAfter('<').trim()
        val match = sipAddress.find(uri) ?: return null
        val (_, user, host) = match.groupValues
        return accounts.values.singleOrNull {
            (it.localContactId == user && it.localContactHost.equals(host, ignoreCase = true)) ||
                (it.username == user && it.domain.equals(host, ignoreCase = true))
        }
    }

    fun header(name: String) = addressOwner(SipMessageParser.extractHeader(lines, name))
    if (!response) {
        addressOwner(first.substringAfter(' ').trimStart().substringBefore(' '))?.let { return it }
        header("To")?.let { return it }
    } else {
        // En una respuesta, From es la identidad local que originó la petición.
        header("From")?.let { return it }
    }
    if (dialog) return accounts.values.singleOrNull()
    return header(if (response) "To" else "From") ?: current ?: accounts.values.firstOrNull()
}
