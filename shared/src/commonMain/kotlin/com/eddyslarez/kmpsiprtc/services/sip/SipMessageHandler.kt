package com.eddyslarez.kmpsiprtc.services.sip

import com.eddyslarez.kmpsiprtc.core.SipCoreManager
import com.eddyslarez.kmpsiprtc.data.models.AccountInfo
import com.eddyslarez.kmpsiprtc.data.models.CallData
import com.eddyslarez.kmpsiprtc.data.models.CallDataNormalizer
import com.eddyslarez.kmpsiprtc.data.models.CallDirections
import com.eddyslarez.kmpsiprtc.data.models.CallErrorReason
import com.eddyslarez.kmpsiprtc.data.models.CallState
import com.eddyslarez.kmpsiprtc.data.models.SdpType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.eddyslarez.kmpsiprtc.utils.generateId
import com.eddyslarez.kmpsiprtc.platform.log
import com.eddyslarez.kmpsiprtc.services.calls.CallMediaGate
import com.eddyslarez.kmpsiprtc.services.calls.CallStateManager
import com.eddyslarez.kmpsiprtc.services.calls.MultiCallManager
import com.eddyslarez.kmpsiprtc.services.calls.incomingCallSystemAudio
import kotlinx.coroutines.IO
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.ExperimentalTime

class SipMessageHandler(private val sipCoreManager: SipCoreManager) {

    private val TAG = "SipMessageHandler"
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    internal val mediaGate = CallMediaGate()

    /**
     * Maximo de reintentos de autenticacion para evitar loops infinitos.
     * Si el servidor rechaza credenciales N veces seguidas, dejar de intentar.
     */
    private val MAX_AUTH_RETRIES = 3
    private val REGISTER_WARN_PER_PERIOD = 20
    private val DEFAULT_GRANTED_EXPIRES_SECONDS = 3600
    internal val registerPacer = RegisterPacer()

    private class DeferredRegister(
        val accountInfo: AccountInfo,
        val isAppInBackground: Boolean,
        val reason: RegisterPacer.Reason,
    )

    private val deferredRegisters = MutableStateFlow<Map<String, DeferredRegister>>(emptyMap())

    private suspend fun sendViaSharedWebSocket(message: String): Boolean {
        return sipCoreManager.sharedWebSocketManager.sendMessage(message)
    }

    private suspend fun sendAdmittedRegister(message: String): Boolean {
        return sipCoreManager.sharedWebSocketManager.sendMessage(message, admittedRegister = true)
    }

    private fun nowMs(): Long = RegisterClock.nowMs()

    internal fun grantRegister(accountKey: String) = registerPacer.grant(accountKey, nowMs())

    internal fun isRegisterInFlight(accountKey: String): Boolean =
        sipCoreManager.registerPacingEnabled && registerPacer.isInFlight(accountKey, nowMs())

    internal fun registerBreakerRemainingMs(accountKey: String): Long =
        registerPacer.breakerRemainingMs(accountKey, nowMs())

    internal fun onClockJump() = registerPacer.onTransportReset()

    internal fun forgetAccount(accountKey: String) {
        deferredRegisters.update { it - accountKey }
        registerPacer.onAccountRemoved(accountKey)
    }

    internal fun registerSentWithoutResponseSince(accountKey: String, since: Long): Boolean =
        registerPacer.sentWithoutResponseSince(accountKey, since)

    private fun admitRegister(
        accountInfo: AccountInfo,
        kind: RegisterPacer.Kind,
        signature: String = "",
        stale: Boolean = false,
        reason: RegisterPacer.Reason = RegisterPacer.Reason.AUTOMATIC,
    ): RegisterPacer.Verdict {
        if (!sipCoreManager.registerPacingEnabled) return RegisterPacer.Verdict.SEND
        val accountKey = "${accountInfo.username}@${accountInfo.domain}"
        val admission = registerPacer.admit(accountKey, kind, signature, nowMs(), stale, reason)
        admission.report?.let { report ->
            val line = "[REG-RATE] $accountKey: ${report.sent} REGISTER enviados y ${report.dropped} descartados " +
                "en ${report.periodMs / 1000}s"
            if (report.dropped > 0 || report.sent > REGISTER_WARN_PER_PERIOD) {
                log.w(tag = TAG) { line }
            } else {
                log.i(tag = TAG) { line }
            }
        }
        admission.breakerPauseMs?.let { pauseMs ->
            log.w(tag = TAG) {
                "[REG-RATE] $accountKey: al menos ${RegisterPacer.LONG_WINDOW_MAX_SENDS} REGISTER en " +
                    "${RegisterPacer.LONG_WINDOW_MS / 1000}s; altas automáticas en pausa ${pauseMs / 1000}s"
            }
        }
        if (admission.firstDropOfPeriod) {
            log.w(tag = TAG) { "[REG-RATE] $kind de $accountKey descartado (${admission.verdict}); los siguientes solo se cuentan" }
        }
        return admission.verdict
    }

    private fun deferRegister(
        accountKey: String,
        accountInfo: AccountInfo,
        isAppInBackground: Boolean,
        reason: RegisterPacer.Reason,
    ) {
        val entry = DeferredRegister(accountInfo, isAppInBackground, reason)
        var alreadyWaiting = false
        deferredRegisters.update { current ->
            alreadyWaiting = current.containsKey(accountKey)
            current + (accountKey to entry)
        }
        log.d(tag = TAG) { "[REG-RATE] REGISTER de $accountKey aplazado: sale solo cuando el limitador lo admita" }
        if (!alreadyWaiting) scope.launch { releaseDeferredWhenIdle(accountKey) }
    }

    private fun takeDeferredRegister(accountKey: String): DeferredRegister? {
        var taken: DeferredRegister? = null
        deferredRegisters.update { current ->
            taken = current[accountKey]
            current - accountKey
        }
        return taken
    }

    private suspend fun sendDeferredRegister(accountKey: String) {
        val deferred = takeDeferredRegister(accountKey) ?: return
        sendRegister(deferred.accountInfo, deferred.isAppInBackground, deferred.reason)
    }

    private suspend fun releaseDeferredWhenIdle(accountKey: String) {
        while (deferredRegisters.value.containsKey(accountKey)) {
            delay(RegisterPacer.IN_FLIGHT_TIMEOUT_MS)
            if (!registerPacer.isInFlight(accountKey, nowMs())) {
                sendDeferredRegister(accountKey)
                return
            }
        }
    }

    /**
     * Maneja mensajes SIP entrantes
     */
    suspend fun handleSipMessage(message: String, accountInfo: AccountInfo) {
        try {
            SipMessageParser.logIncomingMessage(message)

            val lines = message.split("\r\n")
            val firstLine = lines.firstOrNull() ?: return

            when {
                // Respuestas SIP
                firstLine.startsWith("SIP/2.0") -> handleSipResponse(firstLine, lines, accountInfo)

                // Requests SIP
                firstLine.startsWith("INVITE") -> handleInviteRequest(lines, accountInfo)
                firstLine.startsWith("BYE") -> handleByeRequest(lines, accountInfo)
                firstLine.startsWith("CANCEL") -> handleCancelRequest(lines, accountInfo)
                firstLine.startsWith("ACK") -> handleAckRequest(lines, accountInfo)
                firstLine.startsWith("INFO") -> handleInfoRequest(lines, accountInfo)
                firstLine.startsWith("OPTIONS") -> handleOptionsRequest(lines, accountInfo)

                else -> {
                    log.d(tag = TAG) { "Unknown SIP message type: $firstLine" }
                }
            }
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error handling SIP message: ${e.message}" }
        }
    }

    /**
     * Maneja respuestas SIP
     */
    private suspend fun handleSipResponse(
        firstLine: String,
        lines: List<String>,
        accountInfo: AccountInfo
    ) {
        val statusCode = extractStatusCode(firstLine)
        val method = SipMessageParser.extractMethodFromCSeq(firstLine, lines)

        log.d(tag = TAG) { "Handling SIP response: $statusCode for method: $method" }

        when (method) {
            "REGISTER" -> handleRegisterResponse(statusCode, lines, accountInfo)
            "INVITE" -> handleInviteResponse(statusCode, lines, accountInfo)
            "BYE" -> handleByeResponse(statusCode, lines, accountInfo)
            "CANCEL" -> handleCancelResponse(statusCode, lines, accountInfo)
            "ACK" -> handleAckResponse(statusCode, lines, accountInfo)
            else -> {
                log.d(tag = TAG) { "Unhandled response for method: $method" }
            }
        }
    }

    /**
     * Maneja respuestas de REGISTER
     */
    private suspend fun handleRegisterResponse(
        statusCode: Int,
        lines: List<String>,
        accountInfo: AccountInfo
    ) {
        val accountKey = "${accountInfo.username}@${accountInfo.domain}"
        val fullResponse = lines.joinToString("\r\n")
        val reason = SipMessageParser.extractStatusReason(fullResponse)
        val unregister = sipCoreManager.sharedWebSocketManager.isUnregisterTransaction(fullResponse)
        val grantedExpires = if (statusCode in 200..299 && !unregister) {
            SipMessageParser.grantedExpiresSeconds(
                fullResponse,
                "${accountInfo.localContactId}@${accountInfo.localContactHost}"
            )
        } else {
            null
        }
        val transactionClosed = registerPacer.onResponse(
            accountKey,
            statusCode,
            SipMessageParser.parseRetryAfter(fullResponse),
            nowMs(),
            grantedExpires,
            forUnregister = unregister,
        )
        if (transactionClosed) scope.launch { sendDeferredRegister(accountKey) }

        if (unregister) {
            handleUnregisterResponse(statusCode, lines, accountInfo)
            return
        }

        when (statusCode) {
            200 -> {
                scope.launch {
                    try {
                        confirmRegistration(accountKey, accountInfo, grantedExpires)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.e(tag = TAG) { "Error procesando el 200 OK de REGISTER de $accountKey: ${e.message}" }
                    }
                }
            }

            401, 407 -> {
                log.d(tag = TAG) { "Authentication required for registration: $statusCode" }
                handleAuthenticationChallenge(lines, accountInfo, "REGISTER")
            }

            403 -> {
                scope.launch {
                    log.e(tag = TAG) { "Registration forbidden: $reason" }
                    accountInfo.registerAuthRetryCount.value = 0
                    sipCoreManager.handleRegistrationError(
                        accountInfo,
                        "Forbidden: $reason"
                    )
                }
            }

            423 -> {
                // RFC 3261 Section 10.2.8: 423 Interval Too Brief
                // El servidor rechaza nuestro Expires por ser muy corto.
                // Debemos reintentar con el valor Min-Expires que indica el servidor.
                scope.launch {
                    val minExpiresHeader = lines.find {
                        it.startsWith("Min-Expires:", ignoreCase = true)
                    }?.substringAfter(":")?.trim()?.toIntOrNull()

                    if (minExpiresHeader != null && minExpiresHeader > 0) {
                        if (
                            accountInfo.registrationUsesPush.value &&
                            minExpiresHeader > SipMessageBuilder.MAX_PUSH_REGISTRATION_EXPIRES_SECONDS
                        ) {
                            val maximum = SipMessageBuilder.MAX_PUSH_REGISTRATION_EXPIRES_SECONDS
                            log.e(tag = TAG) {
                                "Push registration rejected: OpenSIPS requires Min-Expires=${minExpiresHeader}s, " +
                                    "above the configured maximum ${maximum}s for $accountKey"
                            }
                            accountInfo.registerAuthRetryCount.value = 0
                            sipCoreManager.handleRegistrationError(
                                accountInfo,
                                "Push registration requires ${minExpiresHeader}s but maximum is ${maximum}s"
                            )
                            return@launch
                        }

                        // Cada reintento sube el plazo pedido: un 423 con un mínimo ya aplicado no se repite.
                        if (minExpiresHeader <= accountInfo.minRegisterExpires.value) {
                            log.e(tag = TAG) { "423 repetido con Min-Expires=$minExpiresHeader ya aplicado para $accountKey" }
                            sipCoreManager.handleRegistrationError(
                                accountInfo,
                                "Interval Too Brief: server requires $minExpiresHeader"
                            )
                        } else {
                            accountInfo.minRegisterExpires.value = minExpiresHeader
                            log.w(tag = TAG) {
                                "423 Interval Too Brief: $accountKey vuelve a registrarse pidiendo al menos ${minExpiresHeader}s"
                            }
                            sendRegister(accountInfo, accountInfo.registrationUsesPush.value)
                        }
                    } else {
                        log.e(tag = TAG) {
                            "423 Interval Too Brief but no Min-Expires header found"
                        }
                        sipCoreManager.handleRegistrationError(
                            accountInfo,
                            "Interval Too Brief: $reason"
                        )
                    }
                }
            }

            in 400..499 -> {
                scope.launch {
                    log.e(tag = TAG) { "Registration client error: $statusCode - $reason" }
                    val retryAfterMs = SipMessageParser.parseRetryAfter(fullResponse)?.times(1000L)
                    sipCoreManager.handleRegistrationError(
                        accountInfo,
                        "Client error: $reason",
                    )
                }
            }

            in 500..599 -> {
                scope.launch {
                    log.e(tag = TAG) { "Registration server error: $statusCode - $reason" }
                    // Error del servidor. Se debe reintentar, pero usando el encabezado Retry-After si está presente.
                    val retryAfterMs = SipMessageParser.parseRetryAfter(fullResponse)?.times(1000L)

                    // Lógica simple para diferenciar errores temporales vs. graves
                    val isTemporaryServerError = statusCode == 503 || statusCode == 504

                    sipCoreManager.handleRegistrationError(
                        accountInfo,
                        "Server error: $reason",
                    )
                }
            }

            else -> {
                scope.launch {
                    log.w(tag = TAG) { "Unhandled registration response: $statusCode" }
                    // Para códigos no manejados, se asume un error temporal y se reintenta.
                    sipCoreManager.handleRegistrationError(
                        accountInfo,
                        "Unhandled status: $statusCode",
                    )
                }
            }
        }
    }

    private suspend fun confirmRegistration(accountKey: String, accountInfo: AccountInfo, grantedExpires: Int?) {
        log.d(tag = TAG) { "Registration successful for $accountKey" }
        accountInfo.registerAuthRetryCount.value = 0

        if (!sipCoreManager.requestedAccounts.isRequested(accountKey)) {
            log.w(tag = TAG) { "200 OK de REGISTER de $accountKey tras retirarla la app: se da de baja el binding" }
            if (sipCoreManager.sharedWebSocketManager.isConnected()) sendUnregister(accountInfo)
            return
        }

        sipCoreManager.handleRegistrationSuccess(accountInfo)

        // Para push no planificar una renovacion mas alla del maximo solicitado por politica (dos dias).
        val expiresValue = grantedExpires ?: DEFAULT_GRANTED_EXPIRES_SECONDS
        val renewalExpires = if (accountInfo.registrationUsesPush.value) {
            minOf(expiresValue, SipMessageBuilder.MAX_PUSH_REGISTRATION_EXPIRES_SECONDS)
        } else {
            expiresValue
        }
        if (renewalExpires != expiresValue) {
            log.w(tag = TAG) {
                "Push registration expiry from server (${expiresValue}s) exceeds client maximum; " +
                    "renewal is capped at ${renewalExpires}s for $accountKey"
            }
        }
        log.d(tag = TAG) { "Registration expires in ${expiresValue}s for $accountKey" }

        sipCoreManager.sharedWebSocketManager.scheduleRegistrationRenewal(accountKey, renewalExpires)
    }

    private suspend fun handleUnregisterResponse(statusCode: Int, lines: List<String>, accountInfo: AccountInfo) {
        val accountKey = "${accountInfo.username}@${accountInfo.domain}"
        when (statusCode) {
            401, 407 -> handleAuthenticationChallenge(lines, accountInfo, "REGISTER", unregister = true)
            in 200..299 -> {
                accountInfo.registerAuthRetryCount.value = 0
                log.d(tag = TAG) { "Baja confirmada para $accountKey" }
            }
            else -> log.w(tag = TAG) { "Baja de $accountKey respondida con $statusCode" }
        }
    }

    /**
     * Maneja respuestas de INVITE
     */
    private suspend fun handleInviteResponse(
        statusCode: Int,
        lines: List<String>,
        accountInfo: AccountInfo
    ) {
        // Extraer Call-ID del mensaje SIP para identificar correctamente la llamada en multi-línea.
        // En multi-línea, accountInfo.currentCallData puede apuntar a otra llamada distinta
        // a la que generó esta respuesta 200 OK.
        val messageCallId = SipMessageParser.extractCallId(lines.joinToString("\r\n"))
        val callData = if (messageCallId.isNotEmpty()) {
            MultiCallManager.getCall(messageCallId) ?: accountInfo.currentCallData.value?.takeIf { it.callId == messageCallId } ?: return
        } else {
            accountInfo.currentCallData.value ?: return
        }

        val cseqHeader = SipMessageParser.extractHeader(lines, "CSeq")
        // Usar estado PER-LLAMADA para determinar si es re-INVITE.
        // El estado global puede reflejar otra llamada (ej: PAUSING de call1 mientras
        // procesamos respuesta de call2), causando detección incorrecta de re-INVITE.
        val perCallStateForIsReInvite = MultiCallManager.getCallState(callData.callId)?.state
        val isReInvite = cseqHeader.contains("INVITE") && (
                perCallStateForIsReInvite == CallState.PAUSING ||
                perCallStateForIsReInvite == CallState.RESUMING ||
                perCallStateForIsReInvite == CallState.STREAMS_RUNNING ||
                perCallStateForIsReInvite == CallState.PAUSED
        )
        when (statusCode) {
            100 -> {
                log.d(tag = TAG) { "Received 100 Trying for ${if (isReInvite) "re-INVITE" else "INVITE"}" }
            }

            180 -> {
                if (!isReInvite) {
                    log.d(tag = TAG) { "Received 180 Ringing" }
                    CallStateManager.outgoingCallRinging(callData.callId, 180)
                    sipCoreManager.audioManager.playOutgoingRingtone()
                    sipCoreManager.notifyCallStateChanged(CallState.OUTGOING_RINGING)
                }
            }

            183 -> {
                if (!isReInvite) {
                    log.d(tag = TAG) { "Received 183 Session Progress" }
                    CallStateManager.outgoingCallProgress(callData.callId, 183)
                    sipCoreManager.notifyCallStateChanged(CallState.OUTGOING_PROGRESS)
                }
            }

            200 -> {
                if (isReInvite) {
                    log.d(tag = TAG) { "Received 200 OK for re-INVITE (hold/resume)" }
                    handle200OKForReInvite(lines, accountInfo, callData)
                } else {
                    log.d(tag = TAG) { "Received 200 OK for INVITE - Call connected" }
                    handle200OKForInvite(lines, accountInfo, callData)
                }
            }

            401, 407 -> {
                log.d(tag = TAG) { "Authentication required for INVITE: $statusCode" }
                handleAuthenticationChallenge(lines, accountInfo, "INVITE")
            }

            486 -> {
                log.d(tag = TAG) { "Received 486 Busy Here" }
                handleCallError(callData, statusCode, "Busy Here", CallErrorReason.BUSY)
            }

            487 -> {
                log.d(tag = TAG) { "Received 487 Request Terminated" }
                handleCallCancelled(callData, lines, accountInfo)
            }

            603 -> {
                log.d(tag = TAG) { "Received 603 Decline" }
                handleCallError(callData, statusCode, "Declined", CallErrorReason.REJECTED)
            }

            408 -> {
                log.d(tag = TAG) { "Received 408 Request Timeout" }
                handleCallError(callData, statusCode, "No Answer", CallErrorReason.NO_ANSWER)
            }

            480 -> {
                log.d(tag = TAG) { "Received 480 Temporarily Unavailable" }
                handleCallError(
                    callData,
                    statusCode,
                    "Temporarily Unavailable",
                    CallErrorReason.TEMPORARILY_UNAVAILABLE
                )
            }

            404 -> {
                log.d(tag = TAG) { "Received 404 Not Found" }
                handleCallError(callData, statusCode, "Not Found", CallErrorReason.NOT_FOUND)
            }

            in 400..499 -> {
                val reason = SipMessageParser.extractStatusReason(lines.joinToString("\r\n"))
                log.e(tag = TAG) { "INVITE client error: $statusCode - $reason" }
                handleCallError(callData, statusCode, reason, CallErrorReason.UNKNOWN)
            }

            in 500..599 -> {
                val reason = SipMessageParser.extractStatusReason(lines.joinToString("\r\n"))
                log.e(tag = TAG) { "INVITE server error: $statusCode - $reason" }
                handleCallError(callData, statusCode, reason, CallErrorReason.SERVER_ERROR)
            }

            else -> {
                log.w(tag = TAG) { "Unhandled INVITE response: $statusCode" }
            }
        }
    }

    /**
     * NUEVO: Maneja 200 OK para re-INVITE (hold/resume)
     */
    private suspend fun handle200OKForReInvite(
        lines: List<String>,
        accountInfo: AccountInfo,
        callData: CallData
    ) {
        try {
            log.d(tag = TAG) { "Processing 200 OK for re-INVITE (callId: ${callData.callId})" }

            val remoteSdp = SipMessageParser.extractSdpContent(lines.joinToString("\r\n"))
            // Usar estado PER-LLAMADA para determinar si este 200 OK es para hold o resume.
            // El estado global (getCurrentState) puede corresponder a otra llamada en multi-línea,
            // causando que se llame callOnHold/callResumed en la llamada equivocada.
            val perCallState = MultiCallManager.getCallState(callData.callId)?.state

            // Enviar ACK para re-INVITE.
            // CRÍTICO: el CSeq del ACK debe coincidir exactamente con el del 200 OK, NO con el
            // cseq global. En multi-llamada, el cseq global puede haber avanzado (otro re-INVITE
            // fue enviado concurrentemente) antes de que llegue este 200 OK, causando que el
            // servidor rechace el ACK y retransmita el 200 OK indefinidamente.
            val responseCSeq = SipMessageParser.extractHeader(lines, "CSeq")
                .trim().split(" ").firstOrNull()?.toIntOrNull() ?: accountInfo.cseq
            val responseContact = SipMessageParser.extractUriFromContact(
                SipMessageParser.extractHeader(lines, "Contact")
            ).takeIf { it.isNotBlank() }
            log.d(tag = TAG) { "ACK para re-INVITE: CSeq=$responseCSeq, Contact=$responseContact" }
            val ack = SipMessageBuilder.buildAckMessage(
                accountInfo, callData,
                explicitCSeq = responseCSeq,
                explicitRequestUri = responseContact
            )
            sendViaSharedWebSocket(ack)

            when (perCallState) {
                CallState.PAUSING -> {
                    // Marcar INMEDIATAMENTE como PAUSED para que los 200 OK retransmitidos
                    // no reentren en este branch y dupliquen la transición de estado.
                    MultiCallManager.updateCallState(callData.callId, CallState.PAUSED)

                    scope.launch {
                        // Completar transición a hold para esta llamada específica
                        CallStateManager.callOnHold(callData.callId)
                        sipCoreManager.notifyCallStateChanged(CallState.PAUSED)
                        log.d(tag = TAG) { "Call ${callData.callId} successfully put on hold" }
                    }
                }

                CallState.RESUMING -> {
                    // Marcar INMEDIATAMENTE como STREAMS_RUNNING en MultiCallManager para que
                    // los 200 OK retransmitidos por el servidor caigan en el branch else.
                    MultiCallManager.updateCallState(callData.callId, CallState.STREAMS_RUNNING)

                    scope.launch {
                        // Multi-llamada: la PC fue recreada en resumeCall() con createOffer(),
                        // por lo que esta en estado have-local-offer y setRemoteDescription(ANSWER)
                        // completara la negociacion ICE/DTLS con el endpoint de esta llamada.
                        // Hold/resume simple: la PC esta en stable, setRemoteDescription falla;
                        // lo capturamos y continuamos (solo necesitamos setAudioEnabled).
                        if (remoteSdp.isNotBlank()) {
                            try {
                                sipCoreManager.webRtcManager.setRemoteDescription(
                                    remoteSdp,
                                    com.eddyslarez.kmpsiprtc.data.models.SdpType.ANSWER
                                )
                                log.d(tag = TAG) { "setRemoteDescription aplicado para resume ${callData.callId}" }
                            } catch (e: Exception) {
                                // Esperado cuando la PC está en estado stable (fix multi-llamada)
                                log.w(tag = TAG) { "setRemoteDescription omitido en resume (PC en stable): ${e.message}" }
                            }
                        }
                        // Siempre re-habilitar audio: el track fue desactivado por alguna parte
                        // del ciclo hold, y la PC sigue activa con la conexión ICE/DTLS intacta.
                        try {
                            sipCoreManager.webRtcManager.setAudioEnabled(true)
                            log.d(tag = TAG) { "Audio re-habilitado para llamada reanudada ${callData.callId}" }
                        } catch (e: Exception) {
                            log.e(tag = TAG) { "Error habilitando audio en resume: ${e.message}" }
                        }
                        // Completar transición a resume para esta llamada específica
                        CallStateManager.callResumed(callData.callId)
                        sipCoreManager.notifyCallStateChanged(CallState.STREAMS_RUNNING)
                        log.d(tag = TAG) { "Call ${callData.callId} successfully resumed" }
                    }
                }

                else -> {
                    log.w(tag = TAG) { "Unexpected re-INVITE 200 OK in state: $perCallState for call ${callData.callId}" }
                }
            }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error processing re-INVITE 200 OK: ${e.message}" }
        }
    }

    /**
     * Maneja 200 OK para INVITE
     */
    private fun handle200OKForInvite(
        lines: List<String>,
        accountInfo: AccountInfo,
        callData: CallData
    ) {
        try {
            // CRÍTICO: Detener tono ANTES de cualquier otra operación
            sipCoreManager.audioManager.stopAllRingtones()

            log.d(tag = TAG) { "Procesando 200 OK para call: ${callData.callId}" }

            // Extraer headers y SDP
            val toTag = SipMessageParser.extractTag(SipMessageParser.extractHeader(lines, "To"))
            val contactUri = SipMessageParser.extractUriFromContact(
                SipMessageParser.extractHeader(
                    lines,
                    "Contact"
                )
            )
            val remoteSdp = SipMessageParser.extractSdpContent(lines.joinToString("\r\n"))

            // Validar que tenemos SDP remoto
            if (remoteSdp.isEmpty()) {
                log.e(tag = TAG) { "ERROR: No remote SDP in 200 OK response" }
                handleCallError(callData, 200, "No remote SDP", CallErrorReason.NETWORK_ERROR)
                return
            }

            // Guardar en callData
            callData.inviteToTag = toTag
            callData.remoteContactUri = contactUri
            callData.remoteSdp = remoteSdp

            // Configurar WebRTC ANTES de cambiar estado a CONNECTED
            scope.launch {
                try {
                    // 1. Establecer SDP remoto
                    sipCoreManager.webRtcManager.setRemoteDescription(
                        remoteSdp,
                        SdpType.ANSWER
                    )

                    // 2. Enviar ACK
                    val ack = SipMessageBuilder.buildAckMessage(accountInfo, callData)
                    sendViaSharedWebSocket(ack)
                    log.d(tag = TAG) { "ACK enviado para call: ${callData.callId}" }

                    // 3. Esperar a que se establezca la conexion
                    delay(500)

                    // 4. Activar audio
                    sipCoreManager.webRtcManager.setAudioEnabled(true)
                    sipCoreManager.webRtcManager.setMuted(false)

                    // 5. AHORA cambiar estado (WebRTC ya esta listo)
                    CallStateManager.callConnected(callData.callId, 200)
                    sipCoreManager.notifyCallStateChanged(CallState.CONNECTED)

                    CallStateManager.streamsRunning(callData.callId)
                    sipCoreManager.notifyCallStateChanged(CallState.STREAMS_RUNNING)

                } catch (e: Exception) {
                    log.e(tag = TAG) { "Error en WebRTC tras 200 OK: ${e.message}" }
                    handleCallError(
                        callData,
                        200,
                        "Fallo WebRTC: ${e.message}",
                        CallErrorReason.NETWORK_ERROR
                    )
                }
            }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error procesando 200 OK: ${e.message}" }
            handleCallError(callData, 200, "Error procesando respuesta", CallErrorReason.UNKNOWN)
        }
    }


    /**
     * Maneja errores de llamada
     */
    private fun handleCallError(
        callData: CallData,
        sipCode: Int?,
        reason: String,
        errorReason: CallErrorReason
    ) {
        scope.launch {
            // Detener todos los ringtones
            sipCoreManager.audioManager.stopAllRingtones()

            // Actualizar estado de error
            CallStateManager.callError(callData.callId, sipCode, reason, errorReason)
            sipCoreManager.notifyCallStateChanged(CallState.ERROR)

            // Limpiar recursos
            cleanupCall(callData.callId)
        }
    }

    /**
     * Maneja llamada cancelada (487)
     */
    private fun handleCallCancelled(
        callData: CallData,
        lines: List<String>,
        accountInfo: AccountInfo
    ) {
        scope.launch {

            try {

                log.d(tag = TAG) { "Processing 487 Request Terminated for call: ${callData.callId}" }

                // Detener outgoing ringtone
                sipCoreManager.audioManager.stopOutgoingRingtone()

                // CRÍTICO: Enviar ACK para 487 usando headers correctos
                val ackMessage =
                    SipMessageBuilder.buildAckFor487Response(accountInfo, callData, lines)
                sendViaSharedWebSocket(ackMessage)
                log.d(tag = TAG) { "ACK sent for 487 response" }

                // Actualizar estado
                CallStateManager.callEnded(callData.callId, 487, "Request Terminated")
                sipCoreManager.notifyCallStateChanged(CallState.ENDED)

                // Limpiar recursos
                cleanupCall(callData.callId)

                log.d(tag = TAG) { "Call cancellation completed successfully" }

            } catch (e: Exception) {
                log.e(tag = TAG) { "Error handling call cancellation: ${e.message}" }
            }
        }
    }

    /**
     * Maneja request INVITE entrante con preservación robusta de SDP
     */
    @OptIn(ExperimentalTime::class)
    private suspend fun handleInviteRequest(lines: List<String>, accountInfo: AccountInfo) {
        try {
            log.d(tag = TAG) { "[INVITE] [INVITE] Handling incoming INVITE request" }

            // Detener cualquier ringtone existente
            sipCoreManager.audioManager.stopAllRingtones()

            // === EXTRAER SDP ===
            val fullMessage = lines.joinToString("\r\n")
            val remoteSdp = SipMessageParser.extractSdpContent(fullMessage)

            if (remoteSdp.isBlank()) {
                log.e(tag = TAG) { "[ERROR] FATAL: INVITE without SDP body!" }
                // Enviar error 400
                val viaHeader = SipMessageParser.extractHeader(lines, "Via")
                val fromHeader = SipMessageParser.extractHeader(lines, "From")
                val toHeader = SipMessageParser.extractHeader(lines, "To")
                val callIdHeader = SipMessageParser.extractHeader(lines, "Call-ID")
                val cseqHeader = SipMessageParser.extractHeader(lines, "CSeq")

                val errorResponse = buildString {
                    append("SIP/2.0 400 Bad Request\r\n")
                    append("Via: $viaHeader\r\n")
                    append("From: $fromHeader\r\n")
                    append("To: $toHeader\r\n")
                    append("Call-ID: $callIdHeader\r\n")
                    append("CSeq: $cseqHeader\r\n")
                    append("Content-Length: 0\r\n\r\n")
                }
                sendViaSharedWebSocket(errorResponse)
                return
            }

            log.d(tag = TAG) { "[OK] SDP validated: ${remoteSdp.length} chars" }

            // === EXTRAER HEADERS ===
            val fromHeader = SipMessageParser.extractHeader(lines, "From")
            val toHeader = SipMessageParser.extractHeader(lines, "To")
            val callIdHeader = SipMessageParser.extractHeader(lines, "Call-ID")
            val viaHeader = SipMessageParser.extractHeader(lines, "Via")
            val contactHeader = SipMessageParser.extractHeader(lines, "Contact")
            val cseqHeader = SipMessageParser.extractHeader(lines, "CSeq")
            val paiHeader = SipMessageParser.extractHeader(lines, "P-Asserted-Identity")

            // === PARSEAR CAMPOS ===
            val fromUri = SipMessageParser.extractUriFromHeader(fromHeader)
            val toUri = SipMessageParser.extractUriFromHeader(toHeader)
            val fromUser = SipMessageParser.extractUserFromUri(fromUri)
            val fromTag = SipMessageParser.extractTag(fromHeader)
            val displayName = SipMessageParser.extractDisplayName(fromHeader)
            val remoteContactUri = if (contactHeader.isNotEmpty()) {
                SipMessageParser.extractUriFromContact(contactHeader)
            } else {
                "sip:$fromUser@${accountInfo.domain}"
            }

            // === CREAR CALLDATA UNA SOLA VEZ ===
            val callData = CallData(
                callId = callIdHeader,
                from = fromUser,
                to = accountInfo.username,
                sipName = "${accountInfo.username}@${accountInfo.domain}",
                direction = CallDirections.INCOMING,
                startTime = kotlin.time.Clock.System.now().toEpochMilliseconds(),
                fromTag = fromTag,
                toTag = generateId(),
                remoteContactUri = remoteContactUri,
                remoteDisplayName = displayName,
                remoteSdp = remoteSdp, // [OK] Asignar inmediatamente
                localSdp = "",
                via = viaHeader,
                originalInviteMessage = fullMessage,
                assertedIdentity = paiHeader.takeIf { it.isNotBlank() },
                rawToUri = toUri.takeIf { it.isNotBlank() },
                rawFromUri = fromUri.takeIf { it.isNotBlank() }
            )

            // Extraer CSeq
            val cseqParts = cseqHeader.split(" ")
            if (cseqParts.size >= 2) {
                callData.lastCSeqValue = cseqParts[0].toIntOrNull() ?: 1
            }

            // Call waiting: si esta desactivado y ya hay otra llamada activa, rechazar con
            // 486 Busy Here. Asi el segundo llamante recibe tono de ocupado y NO se reproduce
            // ringtone que interfiera con la conversacion en curso. La comprobacion por callId
            // evita rechazar un re-INVITE in-dialog (mismo Call-ID).
            val existingOtherCalls = MultiCallManager.getActiveCalls()
                .filter { it.callId != callData.callId }
            val isCallWaitingIncoming = existingOtherCalls.any {
                MultiCallManager.getCallState(it.callId)?.state in setOf(
                    CallState.CONNECTED, CallState.STREAMS_RUNNING,
                    CallState.PAUSING, CallState.PAUSED, CallState.RESUMING,
                )
            }
            if (!sipCoreManager.callWaitingEnabled && isCallWaitingIncoming) {
                log.d(tag = TAG) { "[INVITE] Call waiting disabled — rejecting incoming call ${callData.callId} with 486 Busy Here" }
                val busyResponse = SipMessageBuilder.buildBusyHereResponse(accountInfo, callData)
                sendViaSharedWebSocket(busyResponse)
                return
            }

            // Normalizar para callbacks (To con .invalid / transport=ws)
            val normalizedCallData = CallDataNormalizer.normalize(callData)
            // Resolver el reporte nativo antes de callbacks/UI, sin depender del flag
            // global que puede seguir activo por una llamada push anterior.
            incomingCallSystemAudio.bindIncomingCall(
                normalizedCallData.callId, normalizedCallData.from, "${accountInfo.username}@${accountInfo.domain}",
                allowSinglePendingFallback = existingOtherCalls.isEmpty(),
            )

            // [OK] GUARDAR EN UN SOLO LUGAR
            sipCoreManager.currentAccountInfo = accountInfo
            accountInfo.currentCallData.value = normalizedCallData

            // [OK] AGREGAR A MULTICALL MANAGER UNA SOLA VEZ
            MultiCallManager.addCall(normalizedCallData)

            // Actualizar CSeq si corresponde
            SipMessageParser.updateCSeqIfPresent(lines, accountInfo)

            // === CAMBIO DE ESTADO ===
            CallStateManager.incomingCallReceived(normalizedCallData.callId, normalizedCallData.from, normalizedCallData)
            sipCoreManager.sipCallbacks?.onIncomingCall(normalizedCallData)

            // === ENVIAR RESPUESTAS SIP ===
            val tryingResponse = SipMessageBuilder.buildTryingResponse(accountInfo, normalizedCallData)
            sendViaSharedWebSocket(tryingResponse)

            // Aplicar ringtone por cuenta ANTES de reproducir audio de llamada entrante.
            // Esto evita la carrera donde empieza sonando el ringtone global y recién después
            // se actualiza el ringtone específico al llegar callbacks de capa superior.
            runCatching {
                sipCoreManager.applyAccountRingtoneUris(
                    username = accountInfo.username,
                    domain = accountInfo.domain,
                    preferGlobal = false,
                )
            }.onFailure { error ->
                log.w(tag = TAG) {
                    "[INVITE] No se pudo aplicar ringtone por cuenta ${accountInfo.username}@${accountInfo.domain}: ${error.message}"
                }
            }

            // Enviar 180 Ringing de inmediato para que el caller reciba ringback cuanto antes.
            val ringingResponse = SipMessageBuilder.buildRingingResponse(accountInfo, normalizedCallData)
            sendViaSharedWebSocket(ringingResponse)

            startIncomingCallTimeout(accountInfo, normalizedCallData)

            scope.launch {
                delay(200)
                // El usuario pudo responder o rechazar antes de arrancar este aviso.
                if (MultiCallManager.getCallState(normalizedCallData.callId)?.state !=
                    CallState.INCOMING_RECEIVED) return@launch
                // Solo esta llamada puede ceder su audio a CallKit. El flag de
                // registro push de otra llamada no debe silenciar una nueva entrante.
                if (!incomingCallSystemAudio.isManaged(normalizedCallData.callId)) {
                    if (isCallWaitingIncoming) {
                        sipCoreManager.audioManager.playCallWaitingTone()
                    } else {
                        sipCoreManager.audioManager.playIncomingRingtone(syncVibration = true)
                    }
                } else {
                    log.d(tag = TAG) { "CallKit gestiona el audio de ${normalizedCallData.callId}" }
                }
            }

            log.d(tag = TAG) { "[OK] [INVITE] Incoming call setup completed" }

        } catch (e: Exception) {
            log.e(tag = TAG) { "[FATAL] Exception in handleInviteRequest: ${e.message}" }
            log.e(tag = TAG) { e.stackTraceToString() }
            sipCoreManager.audioManager.stopAllRingtones()
        }
    }
    /**
     * Maneja request BYE
     */
    private suspend fun handleByeRequest(lines: List<String>, accountInfo: AccountInfo) {
        log.d(tag = TAG) { "[BYE] Handling BYE request" }

        try {
            // [OK] DETENER RINGTONES INMEDIATAMENTE
            sipCoreManager.audioManager.stopAllRingtones()

            // Enviar 200 OK para BYE
            val okResponse = SipMessageBuilder.buildByeOkResponse(accountInfo, lines)
            sendViaSharedWebSocket(okResponse)
            log.d(tag = TAG) { "[OK] 200 OK sent for BYE" }

            // Extraer Call-ID para identificar la llamada correcta en multi-línea.
            // accountInfo.currentCallData puede apuntar a otra llamada activa distinta.
            val byeCallId = SipMessageParser.extractCallId(lines.joinToString("\r\n"))
            val callData = if (byeCallId.isNotEmpty()) {
                MultiCallManager.getCall(byeCallId) ?: accountInfo.currentCallData.value?.takeIf { it.callId == byeCallId }
            } else {
                accountInfo.currentCallData.value
            }

            if (callData != null) {
                log.d(tag = TAG) { "[BYE] Processing BYE for call: ${callData.callId}" }

                // Finalizar grabación si la llamada activa estaba siendo grabada.
                // Sin esto, cuando el remoto cuelga no se persiste el archivo final.
                if (sipCoreManager.webRtcManager.isRecordingCall()) {
                    try {
                        log.d(tag = TAG) { "[BYE] Stopping call recording for ${callData.callId}" }
                        val recordingResult = sipCoreManager.webRtcManager.stopCallRecording()
                        if (recordingResult?.mixedFile != null) {
                            log.d(tag = TAG) { "[BYE] Recording saved: ${recordingResult.mixedFile}" }
                        }
                    } catch (e: Exception) {
                        log.e(tag = TAG) { "[BYE] Error stopping recording: ${e.message}" }
                    }
                }

                // Registrar en historial ANTES de cambiar el estado a ENDED.
                sipCoreManager.callManager?.registerRemoteHangup(callData)

                // Actualizar estado de ESTA llamada específica
                CallStateManager.callEnded(callData.callId, sipReason = "Remote hangup")
                sipCoreManager.notifyCallStateChanged(CallState.ENDED)

                // Notificar cuenta específica
                val accountKey = "${accountInfo.username}@${accountInfo.domain}"
                sipCoreManager.notifyCallEndedForSpecificAccount(accountKey)

                // LIMPIEZA ASÍNCRONA — solo disponer WebRTC si no quedan otras llamadas activas
                scope.launch {
                    try {
                        delay(1200)

                        if (releaseCallMediaIfIdle(callData.callId, "remote-bye")) {
                            accountInfo.resetCallState()
                        }

                        log.d(tag = TAG) { "[OK] BYE cleanup completed for ${callData.callId}" }
                    } catch (e: Exception) {
                        log.e(tag = TAG) { "Error in BYE cleanup: ${e.message}" }
                    }
                }
            } else {
                log.w(tag = TAG) { "[WARN] No call data found for BYE (Call-ID: $byeCallId)" }
            }

        } catch (e: Exception) {
            log.e(tag = TAG) { "[ERROR] Error handling BYE request: ${e.message}" }
            sipCoreManager.audioManager.stopAllRingtones()
        }
    }

    /**
     * Cierra la entrante si nadie la responde a tiempo.
     *
     * Red de seguridad: normalmente el llamante o el proxy envian CANCEL, pero si la red se
     * cae o el servidor se calla, sin esto el INVITE se queda sonando para siempre y bloquea
     * cualquier llamada posterior. Equivale al `inc_timeout` de Linphone.
     *
     * No hace falta cancelar el temporizador al responder o rechazar: al dispararse comprueba
     * el estado y no hace nada si la llamada ya salio de INCOMING_RECEIVED.
     */
    private fun startIncomingCallTimeout(accountInfo: AccountInfo, callData: CallData) {
        val timeoutSeconds = sipCoreManager.incomingCallTimeoutSeconds
        if (timeoutSeconds <= 0) return

        scope.launch {
            delay(timeoutSeconds * 1000L)

            if (MultiCallManager.getCallState(callData.callId)?.state != CallState.INCOMING_RECEIVED) {
                return@launch
            }

            log.w(tag = TAG) {
                "[TIMEOUT] Incoming call ${callData.callId} unanswered after ${timeoutSeconds}s"
            }
            try {
                sendViaSharedWebSocket(
                    SipMessageBuilder.buildTemporarilyUnavailableResponse(accountInfo, callData)
                )
                sipCoreManager.callManager?.registerMissedCall(callData)
                sipCoreManager.sipCallbacks?.onIncomingCallTimeout(
                    callId = callData.callId,
                    callerNumber = callData.from,
                    callerName = callData.remoteDisplayName.takeIf { it.isNotBlank() },
                    targetAccount = callData.to
                )
                CallStateManager.callEnded(callData.callId, 480, "Temporarily Unavailable")
                sipCoreManager.audioManager.stopAllRingtones()
                accountInfo.resetCallState()
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error in incoming call timeout: ${e.message}" }
            }
        }
    }

    /**
     * Maneja request CANCEL
     */
    /**
     * Maneja request CANCEL
     */
    private suspend fun handleCancelRequest(lines: List<String>, accountInfo: AccountInfo) {
        log.d(tag = TAG) { "[CANCEL] Handling CANCEL request" }

        try {
            // [OK] Detener ringtones inmediatamente
            sipCoreManager.audioManager.stopAllRingtones()

            // Extraer Call-ID del CANCEL para identificar la llamada correcta en multi-línea
            val cancelCallId = SipMessageParser.extractCallId(lines.joinToString("\r\n"))
            val callData = if (cancelCallId.isNotEmpty()) {
                MultiCallManager.getCall(cancelCallId) ?: accountInfo.currentCallData.value?.takeIf { it.callId == cancelCallId }
            } else {
                accountInfo.currentCallData.value
            }

            if (callData == null) {
                log.w(tag = TAG) { "[ERROR] No call data for CANCEL" }
            }

            // Enviar 200 OK para CANCEL
            val cancelOkResponse = SipMessageBuilder.buildCancelOkResponse(accountInfo, lines)
            sendViaSharedWebSocket(cancelOkResponse)
            log.d(tag = TAG) { "[OK] 200 OK sent for CANCEL" }

            // CANCEL solo aplica a INVITE aun no finalizado.
            // Si la llamada ya esta CONNECTED/STREAMS_RUNNING, no debe tumbar la llamada.
            callData?.let {
                val perCallState = MultiCallManager.getCallState(it.callId)?.state
                val isPendingInvite = perCallState == CallState.INCOMING_RECEIVED

                // Un CANCEL sobre una llamada ya establecida no debe tumbarla (RFC 3261).
                val isEstablished = perCallState in setOf(
                    CallState.CONNECTED,
                    CallState.STREAMS_RUNNING,
                    CallState.PAUSING,
                    CallState.PAUSED,
                    CallState.RESUMING
                )
                if (isEstablished) {
                    log.w(tag = TAG) {
                        "[CANCEL] Ignored for call ${it.callId} in state=$perCallState (already answered)"
                    }
                    return@let
                }

                // Fuera de esos dos casos la llamada ya no puede prosperar. Antes se hacia
                // `return@let` en silencio y la entrada quedaba viva en MultiCallManager para
                // siempre: la app la seguia viendo sonando y rechazaba toda llamada nueva
                // hasta reiniciar el proceso. Se limpia igual, solo sin registrar perdida.
                if (!isPendingInvite) {
                    log.w(tag = TAG) {
                        "[CANCEL] Call ${it.callId} in state=$perCallState; cleaning up without missed-call log"
                    }
                    CallStateManager.callEnded(it.callId, 487, "Request Terminated")
                    scope.launch {
                        sipCoreManager.audioManager.stopAllRingtones()
                        accountInfo.resetCallState()
                    }
                    return@let
                }

                // Solo en estado pendiente se registra como perdida y se termina INVITE con 487.
                if (it.direction == CallDirections.INCOMING) {
                    log.d(tag = TAG) { "[LOG] Registering MISSED call from CANCEL: ${it.callId}" }
                    sipCoreManager.callManager?.registerMissedCall(it)
                }

                // Enviar 487 Request Terminated para INVITE original
                val requestTerminatedResponse =
                    SipMessageBuilder.buildRequestTerminatedResponse(accountInfo, it)
                sendViaSharedWebSocket(requestTerminatedResponse)
                log.d(tag = TAG) { "[OK] 487 Request Terminated sent" }

                // Avisar a la app de que el INVITE entrante murio. Sin esto,
                // IncomingCallListener.onIncomingCallCancelled nunca se disparaba y la llamada
                // se quedaba sonando en la UI indefinidamente.
                sipCoreManager.sipCallbacks?.onIncomingCallCancelled(
                    callId = it.callId,
                    callerNumber = it.from,
                    callerName = it.remoteDisplayName.takeIf { name -> name.isNotBlank() },
                    targetAccount = it.to
                )

                // Actualizar estado
                CallStateManager.callEnded(it.callId, 487, "Request Terminated")
                sipCoreManager.notifyCallStateChanged(CallState.ENDED)

                // Notificar cuenta específica
                val accountKey = "${accountInfo.username}@${accountInfo.domain}"
                sipCoreManager.notifyCallEndedForSpecificAccount(accountKey)

                // [OK] Limpieza asíncrona
                scope.launch {
                    try {
                        sipCoreManager.audioManager.stopAllRingtones()
                        delay(1200)
                        accountInfo.resetCallState()
                        log.d(tag = TAG) { "[OK] CANCEL cleanup completed" }
                    } catch (e: Exception) {
                        log.e(tag = TAG) { "Error in CANCEL cleanup: ${e.message}" }
                    }
                }
            } ?: run {
                log.w(tag = TAG) { "[WARN] No call data found for CANCEL" }
            }

        } catch (e: Exception) {
            log.e(tag = TAG) { "[ERROR] Error handling CANCEL request: ${e.message}" }
            sipCoreManager.audioManager.stopAllRingtones()
        }
    }


    /**
     * Maneja request ACK
     */
    private fun handleAckRequest(lines: List<String>, accountInfo: AccountInfo) {
        log.d(tag = TAG) { "Handling ACK request" }

        // Extraer Call-ID para identificar la llamada correcta en multi-línea.
        // En multi-línea, accountInfo.currentCallData puede apuntar a otra llamada.
        val messageCallId = SipMessageParser.extractCallId(lines.joinToString("\r\n"))
        val callData = if (messageCallId.isNotEmpty()) {
            MultiCallManager.getCall(messageCallId) ?: accountInfo.currentCallData.value?.takeIf { it.callId == messageCallId }
        } else {
            accountInfo.currentCallData.value
        } ?: return

        // ACK confirma que la llamada está establecida — usar estado PER-LLAMADA.
        // El estado global puede ser de otra llamada (ej: PAUSED por call1 en hold),
        // bloqueando la transición CONNECTED → STREAMS_RUNNING de call2.
        val perCallState = MultiCallManager.getCallState(callData.callId)?.state
        if (perCallState == CallState.CONNECTED) {
            // Transición a streams running para esta llamada específica
            CallStateManager.streamsRunning(callData.callId)
            sipCoreManager.notifyCallStateChanged(CallState.STREAMS_RUNNING)
            log.d(tag = TAG) { "Call ${callData.callId} reached STREAMS_RUNNING via ACK" }
        } else {
            log.d(tag = TAG) { "ACK received for call ${callData.callId} in state $perCallState (no transition needed)" }
        }
    }

    /**
     * Maneja request INFO (para DTMF)
     */
    private suspend fun handleInfoRequest(lines: List<String>, accountInfo: AccountInfo) {
        log.d(tag = TAG) { "Handling INFO request" }

        try {
            // Enviar 200 OK para INFO
            val okResponse = buildInfoOkResponse(lines)
            sendViaSharedWebSocket(okResponse)

            // Procesar contenido DTMF si existe
            val contentType = SipMessageParser.extractHeader(lines, "Content-Type")
            if (contentType.contains("application/dtmf-relay", ignoreCase = true)) {
                val content = SipMessageParser.extractSdpContent(lines.joinToString("\r\n"))
                processDtmfContent(content, accountInfo)
            }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error handling INFO request: ${e.message}" }
        }
    }

    /**
     * Maneja request OPTIONS
     */
    private suspend fun handleOptionsRequest(lines: List<String>, accountInfo: AccountInfo) {
        log.d(tag = TAG) { "Handling OPTIONS request" }

        try {
            val optionsResponse = buildOptionsResponse(lines)
            sendViaSharedWebSocket(optionsResponse)
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error handling OPTIONS request: ${e.message}" }
        }
    }

    /**
     * Maneja respuestas de BYE
     */
    private fun handleByeResponse(statusCode: Int, lines: List<String>, accountInfo: AccountInfo) {
        when (statusCode) {
            200 -> {
                log.d(tag = TAG) { "BYE confirmed with 200 OK" }
                val byeCallId = SipMessageParser.extractCallId(lines.joinToString("\r\n"))
                    .ifEmpty { accountInfo.currentCallData.value?.callId.orEmpty() }
                if (byeCallId.isNotEmpty()) cleanupCall(byeCallId)
            }

            else -> {
                log.w(tag = TAG) { "Unexpected BYE response: $statusCode" }
            }
        }
    }

    /**
     * Maneja respuestas de CANCEL
     */
    private fun handleCancelResponse(
        statusCode: Int,
        lines: List<String>,
        accountInfo: AccountInfo
    ) {
        when (statusCode) {
            200 -> {
                log.d(tag = TAG) { "CANCEL confirmed with 200 OK" }
                // El 487 debería llegar por separado
            }

            else -> {
                log.w(tag = TAG) { "Unexpected CANCEL response: $statusCode" }
            }
        }
    }

    /**
     * Maneja respuestas de ACK
     */
    private fun handleAckResponse(statusCode: Int, lines: List<String>, accountInfo: AccountInfo) {
        // ACK no debería tener respuestas normalmente
        log.d(tag = TAG) { "Received unexpected ACK response: $statusCode" }
    }

    /**
     * Maneja desafio de autenticacion (401/407).
     * Diferencia correctamente entre Authorization y Proxy-Authorization
     * segun RFC 3261 Sections 22.1-22.3.
     * Incluye proteccion contra loops infinitos de auth-retry.
     */
    private suspend fun handleAuthenticationChallenge(
        lines: List<String>,
        accountInfo: AccountInfo,
        method: String,
        unregister: Boolean = false,
    ) {
        try {
            log.d(tag = TAG) { "Handling authentication challenge for $method" }

            // PROBLEMA 7: Proteccion contra auth-retry infinito
            val retryCounter = if (method == "REGISTER") accountInfo.registerAuthRetryCount else accountInfo.authRetryCount
            val currentRetryCount = retryCounter.value
            if (currentRetryCount >= MAX_AUTH_RETRIES) {
                log.e(tag = TAG) {
                    "Max auth retries ($MAX_AUTH_RETRIES) reached for $method. " +
                    "Stopping to prevent infinite loop. Possible wrong credentials."
                }
                retryCounter.value = 0 // Reset para futuros intentos manuales
                if (method == "REGISTER" && !unregister) {
                    sipCoreManager.handleRegistrationError(
                        accountInfo,
                        "Authentication failed after $MAX_AUTH_RETRIES attempts"
                    )
                }
                return
            }

            val authData = AuthenticationHandler.extractAuthenticationData(lines)

            if (authData == null) {
                log.e(tag = TAG) { "Failed to extract authentication data" }
                return
            }

            // Guardar el tipo de challenge para que SipMessageBuilder use el header correcto
            accountInfo.lastChallengeType.value = authData.challengeType
            log.d(tag = TAG) {
                "Challenge type: ${authData.challengeType}, qop: ${authData.qop ?: "none"}, " +
                "stale: ${authData.stale}, retry: ${currentRetryCount + 1}/$MAX_AUTH_RETRIES"
            }

            // En REGISTER el stale también cuenta, con o sin limitador: si no, dos transacciones que
            // se invalidan el nonce mutuamente reinician el contador sin fin.
            if (authData.stale && method != "REGISTER") {
                retryCounter.value = 0
            } else {
                retryCounter.value = currentRetryCount + 1
            }

            val authResult =
                AuthenticationHandler.calculateAuthResponseWithDetails(accountInfo, authData, method)
            AuthenticationHandler.updateAccountAuthInfo(accountInfo, authData, authResult, method)

            // Reenviar request con autenticacion usando el header correcto
            when (method) {
                "REGISTER" -> {
                    val accountKey = "${accountInfo.username}@${accountInfo.domain}"
                    if (!unregister && !sipCoreManager.requestedAccounts.isRequested(accountKey)) {
                        log.w(tag = TAG) { "Desafío de REGISTER sin responder: la app ya no pide registrar $accountKey" }
                        return
                    }
                    val verdict = admitRegister(accountInfo, RegisterPacer.Kind.CHALLENGE_RESPONSE, stale = authData.stale)
                    if (verdict != RegisterPacer.Verdict.SEND) {
                        accountInfo.registerAuthRetryCount.value = 0
                        if (!unregister) {
                            sipCoreManager.handleRegistrationError(accountInfo, "Too many authentication challenges")
                        }
                        return
                    }
                    val authenticatedRequest = if (unregister) {
                        SipMessageBuilder.buildUnregisterMessage(
                            accountInfo,
                            accountInfo.callId.value ?: generateId(),
                            accountInfo.fromTag.value ?: generateId(),
                        )
                    } else {
                        SipMessageBuilder.buildAuthenticatedRegisterMessage(
                            accountInfo = accountInfo,
                            isAppInBackground = accountInfo.registrationUsesPush.value,
                            pushProduction = sipCoreManager.pushProduction,
                            apnsPushParam = sipCoreManager.apnsPushParam,
                        )
                    }
                    sipCoreManager.sharedWebSocketManager.trackRegistrationTransaction(
                        authenticatedRequest,
                        accountInfo
                    )
                    sendAdmittedRegister(authenticatedRequest)
                }

                "INVITE" -> {
                    accountInfo.currentCallData.value?.let { callData ->
                        val authenticatedInvite = SipMessageBuilder.buildAuthenticatedInviteMessage(
                            accountInfo,
                            callData,
                            callData.localSdp
                        )
                        callData.originalCallInviteMessage = authenticatedInvite
                        sendViaSharedWebSocket(authenticatedInvite)
                    }
                }
            }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error handling authentication challenge: ${e.message}" }
        }
    }

    /** Libera los medios compartidos solo si no queda otra llamada activa ni en preparación. */
    private suspend fun releaseCallMediaIfIdle(endedCallId: String, reason: String): Boolean =
        mediaGate.runIfNoCalls(endedCallId, reason) { sipCoreManager.webRtcManager.releaseCallResources() }

    /**
     * Limpia recursos de llamada
     */
    private fun cleanupCall(callId: String) {
        scope.launch {
            try {
                // Detener todos los ringtones
                sipCoreManager.audioManager.stopAllRingtones()

                val released = releaseCallMediaIfIdle(callId, "call-cleanup")

                // Limpiar datos de cuenta
                val account = sipCoreManager.currentAccountInfo
                if (released || account?.currentCallData?.value?.callId == callId) {
                    account?.resetCallState()
                }

                // Limpiar DTMF
                sipCoreManager.callManager?.clearDtmfQueue()

                log.d(tag = TAG) { "Call cleanup completed for $callId" }

            } catch (e: Exception) {
                log.e(tag = TAG) { "Error during call cleanup: ${e.message}" }
            }
        }
    }

    /**
     * Procesa contenido DTMF
     */
    private fun processDtmfContent(content: String, accountInfo: AccountInfo) {
        try {
            val lines = content.split("\r\n")
            var signal: Char? = null
            var duration: Int = 160

            lines.forEach { line ->
                when {
                    line.startsWith("Signal=") -> {
                        signal = line.substringAfter("Signal=").firstOrNull()
                    }

                    line.startsWith("Duration=") -> {
                        duration = line.substringAfter("Duration=").toIntOrNull() ?: 160
                    }
                }
            }

            signal?.let { digit ->
                log.d(tag = TAG) { "Received DTMF: $digit (duration: $duration)" }
                // Aquí puedes notificar al callback de DTMF recibido
            }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error processing DTMF content: ${e.message}" }
        }
    }

    /**
     * Construye respuesta OK para INFO
     */
    private fun buildInfoOkResponse(lines: List<String>): String {
        val viaHeader = SipMessageParser.extractHeader(lines, "Via")
        val fromHeader = SipMessageParser.extractHeader(lines, "From")
        val toHeader = SipMessageParser.extractHeader(lines, "To")
        val callId = SipMessageParser.extractHeader(lines, "Call-ID")
        val cseqHeader = SipMessageParser.extractHeader(lines, "CSeq")

        return buildString {
            append("SIP/2.0 200 OK\r\n")
            append("Via: $viaHeader\r\n")
            append("From: $fromHeader\r\n")
            append("To: $toHeader\r\n")
            append("Call-ID: $callId\r\n")
            append("CSeq: $cseqHeader\r\n")
            append("Content-Length: 0\r\n\r\n")
        }
    }

    /**
     * Construye respuesta para OPTIONS
     */
    private fun buildOptionsResponse(lines: List<String>): String {
        val viaHeader = SipMessageParser.extractHeader(lines, "Via")
        val fromHeader = SipMessageParser.extractHeader(lines, "From")
        val toHeader = SipMessageParser.extractHeader(lines, "To")
        val callId = SipMessageParser.extractHeader(lines, "Call-ID")
        val cseqHeader = SipMessageParser.extractHeader(lines, "CSeq")

        return buildString {
            append("SIP/2.0 200 OK\r\n")
            append("Via: $viaHeader\r\n")
            append("From: $fromHeader\r\n")
            append("To: $toHeader\r\n")
            append("Call-ID: $callId\r\n")
            append("CSeq: $cseqHeader\r\n")
            append("Allow: INVITE, ACK, CANCEL, BYE, INFO, OPTIONS\r\n")
            append("Accept: application/sdp, application/dtmf-relay\r\n")
            append("Content-Length: 0\r\n\r\n")
        }
    }

    /**
     * Extrae código de estado de la primera línea
     */
    private fun extractStatusCode(firstLine: String): Int {
        return try {
            val parts = firstLine.split(" ")
            if (parts.size >= 2) {
                parts[1].toInt()
            } else {
                0
            }
        } catch (e: Exception) {
            0
        }
    }

    // === MÉTODOS PARA ENVIAR MENSAJES ===

    /**
     * Envía mensaje REGISTER
     */
    suspend fun sendRegister(accountInfo: AccountInfo, isAppInBackground: Boolean) {
        sendRegister(accountInfo, isAppInBackground, RegisterPacer.Reason.AUTOMATIC)
    }

    internal suspend fun sendRegister(
        accountInfo: AccountInfo,
        isAppInBackground: Boolean,
        reason: RegisterPacer.Reason,
    ) {
        val accountKey = "${accountInfo.username}@${accountInfo.domain}"
        if (!sipCoreManager.requestedAccounts.isRequested(accountKey)) {
            log.w(tag = TAG) { "REGISTER omitido: la app no ha pedido registrar $accountKey" }
            return
        }
        val signature = "$isAppInBackground|${accountInfo.token.value}|${accountInfo.provider.value}|${accountInfo.userAgent.value}"
        when (val verdict = admitRegister(accountInfo, RegisterPacer.Kind.REGISTER, signature, reason = reason)) {
            RegisterPacer.Verdict.SEND -> Unit
            RegisterPacer.Verdict.DEFER_IN_FLIGHT -> {
                deferRegister(accountKey, accountInfo, isAppInBackground, reason)
                return
            }
            RegisterPacer.Verdict.DROP_IN_FLIGHT -> return
            else -> {
                // Un cambio de modo descartado queda pendiente; otro descarte no deja IN_PROGRESS colgado.
                val waitable = verdict != RegisterPacer.Verdict.DROP_TOO_SOON_AFTER_OK
                if (reason == RegisterPacer.Reason.MODE_CHANGE && waitable) {
                    deferRegister(accountKey, accountInfo, isAppInBackground, reason)
                } else {
                    sipCoreManager.settleUnsentRegister(accountKey)
                }
                return
            }
        }
        accountInfo.registerAuthRetryCount.value = 0
        try {
            // El 401/407 puede llegar cuando el ciclo de vida global ya cambio.
            // Guardar el modo de esta transaccion evita perder los parametros push.
            accountInfo.registrationUsesPush.value = isAppInBackground

            val callId = accountInfo.callId.value ?: generateId()
            val fromTag = accountInfo.fromTag.value ?: generateId()

            accountInfo.callId.value = callId
            accountInfo.fromTag.value = fromTag

            val registerMessage = SipMessageBuilder.buildRegisterMessage(
                accountInfo = accountInfo,
                callId = callId,
                fromTag = fromTag,
                isAppInBackground = isAppInBackground,
                pushProduction = sipCoreManager.pushProduction,
                apnsPushParam = sipCoreManager.apnsPushParam,
            )

            sipCoreManager.sharedWebSocketManager.trackRegistrationTransaction(
                registerMessage,
                accountInfo
            )
            sendAdmittedRegister(registerMessage)
            log.d(tag = TAG) { "REGISTER sent for ${accountInfo.username}@${accountInfo.domain}" }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error sending REGISTER: ${e.message}" }
        }
    }

    /**
     * Envía mensaje UNREGISTER
     */
    suspend fun sendUnregister(accountInfo: AccountInfo) {
        if (admitRegister(accountInfo, RegisterPacer.Kind.UNREGISTER) != RegisterPacer.Verdict.SEND) return
        accountInfo.registerAuthRetryCount.value = 0
        try {
            val callId = accountInfo.callId.value ?: generateId()
            val fromTag = accountInfo.fromTag.value ?: generateId()

            val unregisterMessage = SipMessageBuilder.buildUnregisterMessage(
                accountInfo, callId, fromTag
            )

            sipCoreManager.sharedWebSocketManager.trackRegistrationTransaction(unregisterMessage, accountInfo)
            sendAdmittedRegister(unregisterMessage)
            log.d(tag = TAG) { "UNREGISTER sent for ${accountInfo.username}@${accountInfo.domain}" }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error sending UNREGISTER: ${e.message}" }
        }
    }

    /**
     * Envía mensaje INVITE
     */
    suspend fun sendInvite(accountInfo: AccountInfo, callData: CallData) {
        accountInfo.authRetryCount.value = 0
        try {
            val inviteMessage = SipMessageBuilder.buildInviteMessage(
                accountInfo, callData, callData.localSdp
            )

            callData.originalCallInviteMessage = inviteMessage
            sendViaSharedWebSocket(inviteMessage)

            log.d(tag = TAG) { "INVITE sent for call ${callData.callId}" }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error sending INVITE: ${e.message}" }
        }
    }

    /**
     * Envía mensaje BYE
     */
    suspend fun sendBye(accountInfo: AccountInfo, callData: CallData) {
        try {
            val byeMessage = SipMessageBuilder.buildByeMessage(accountInfo, callData)
            sendViaSharedWebSocket(byeMessage)

            log.d(tag = TAG) { "BYE sent for call ${callData.callId}" }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error sending BYE: ${e.message}" }
        }
    }

    /**
     * Envía mensaje CANCEL
     */
    suspend fun sendCancel(accountInfo: AccountInfo, callData: CallData) {
        try {
            val cancelMessage = SipMessageBuilder.buildCancelMessage(accountInfo, callData)
            sendViaSharedWebSocket(cancelMessage)

            log.d(tag = TAG) { "CANCEL sent for call ${callData.callId}" }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error sending CANCEL: ${e.message}" }
        }
    }

    /**
     * Envía respuesta 200 OK para INVITE
     */
   suspend fun sendInviteOkResponse(accountInfo: AccountInfo, callData: CallData) {
        try {
            val okResponse = SipMessageBuilder.buildInviteOkResponse(accountInfo, callData)
            sendViaSharedWebSocket(okResponse)

            log.d(tag = TAG) { "200 OK sent for INVITE ${callData.callId}" }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error sending INVITE OK response: ${e.message}" }
        }
    }

    /**
     * Envía respuesta de rechazo
     */
    suspend fun sendDeclineResponse(accountInfo: AccountInfo, callData: CallData) {
        try {
            val declineResponse = SipMessageBuilder.buildDeclineResponse(accountInfo, callData)
            sendViaSharedWebSocket(declineResponse)

            log.d(tag = TAG) { "603 Decline sent for call ${callData.callId}" }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error sending decline response: ${e.message}" }
        }
    }

    /**
     * Envía re-INVITE para hold/resume
     */
    suspend fun sendReInvite(accountInfo: AccountInfo, callData: CallData, sdp: String) {
        try {
            accountInfo.authRetryCount.value = 0
            val reInviteMessage = SipMessageBuilder.buildReInviteMessage(accountInfo, callData, sdp)
            sendViaSharedWebSocket(reInviteMessage)

            log.d(tag = TAG) { "Re-INVITE sent for call ${callData.callId}" }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error sending re-INVITE: ${e.message}" }
        }
    }

    /**
     * Envía mensaje INFO para DTMF
     */
    suspend fun sendDtmfInfo(accountInfo: AccountInfo, callData: CallData, digit: Char, duration: Int) {
        try {
            val infoMessage = SipMessageBuilder.buildDtmfInfoMessage(
                accountInfo, callData, digit, duration
            )
            sendViaSharedWebSocket(infoMessage)

            log.d(tag = TAG) { "DTMF INFO sent: $digit (duration: $duration)" }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error sending DTMF INFO: ${e.message}" }
        }
    }

    fun dispose() {
        scope.cancel()
    }
}
