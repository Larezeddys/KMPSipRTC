package com.eddyslarez.kmpsiprtc.core

import com.eddyslarez.kmpsiprtc.data.models.AccountInfo
import com.eddyslarez.kmpsiprtc.data.models.AudioDevice
import com.eddyslarez.kmpsiprtc.data.models.CallData
import com.eddyslarez.kmpsiprtc.data.models.CallDirections
import com.eddyslarez.kmpsiprtc.data.models.CallErrorReason
import com.eddyslarez.kmpsiprtc.data.models.CallState
import com.eddyslarez.kmpsiprtc.data.models.CallTypes
import com.eddyslarez.kmpsiprtc.data.models.DtmfRequest
import com.eddyslarez.kmpsiprtc.data.models.WebRtcConnectionState
import com.eddyslarez.kmpsiprtc.platform.KFile
import com.eddyslarez.kmpsiprtc.platform.calculateMD5
import com.eddyslarez.kmpsiprtc.platform.log
import com.eddyslarez.kmpsiprtc.services.calls.CallHoldManager
import com.eddyslarez.kmpsiprtc.services.calls.CallStateManager
import com.eddyslarez.kmpsiprtc.services.calls.MediaRecoveryPolicy
import com.eddyslarez.kmpsiprtc.services.calls.MultiCallManager
import com.eddyslarez.kmpsiprtc.services.matrix.MatrixManager
import com.eddyslarez.kmpsiprtc.services.sip.SipMessageHandler
import com.eddyslarez.kmpsiprtc.services.sip.SipMessageParser
import com.eddyslarez.kmpsiprtc.services.unified.CallType
import com.eddyslarez.kmpsiprtc.services.webrtc.WebRtcManager
import com.eddyslarez.kmpsiprtc.utils.generateId
import com.eddyslarez.kmpsiprtc.utils.generateSipTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.time.ExperimentalTime

class CallManager(
    private val sipCoreManager: SipCoreManager,
    private val audioManager: SipAudioManager,
    private val webRtcManager: WebRtcManager,
    private val messageHandler: SipMessageHandler
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    // Un CallHoldManager por llamada para soportar multi-línea correctamente
    private val callHoldManagers = mutableMapOf<String, CallHoldManager>()
    private val holdManagersMutex = Mutex()
    private val dtmfQueue = mutableListOf<DtmfRequest>()
    private var isDtmfProcessing = false
    private val dtmfMutex = Mutex()
    private data class CapturedDtmfSender(val callId: String, val generation: Long, val send: (String, Int, Int) -> Boolean)
    private val outgoingDtmfSender = MutableStateFlow<CapturedDtmfSender?>(null)
    private val outgoingDtmfGeneration = atomic(0L)
    private val outgoingDtmfLock = SynchronizedObject()

    private fun invalidateOutgoingDtmfSender(): Long = synchronized(outgoingDtmfLock) {
        val generation = outgoingDtmfGeneration.incrementAndGet()
        outgoingDtmfSender.value = null
        generation
    }
    private var matrixManager: MatrixManager? = null

    // Flag para suprimir handleWebRtcClosed/Connected durante recreación intencional
    // de PeerConnection (multi-llamada). Sin esto, el evento CLOSED dispara el registro
    // de la llamada entrante como MISSED antes de que se pueda contestar.
    @Volatile
    private var isResettingPeerConnection = false

    // Conjunto de callIds cuya PeerConnection fue cerrada al aceptar otra llamada en multi-línea.
    // Cuando se reanude una de estas llamadas, hay que recrear la PC aunque no haya otras llamadas
    // activas en ese momento (p.ej. auto-resume tras BYE remoto de la llamada activa).
    private val callsWithResetPC = mutableSetOf<String>()
    private val resetPCMutex = Mutex()

    fun setMatrixManager(manager: MatrixManager) {
        this.matrixManager = manager
    }

    companion object {
        private const val TAG = "CallManager"
    }

    /**
     * Registrar llamada en historial basandose en el estado actual
     */
    @OptIn(ExperimentalTime::class)
    private fun registerCallInHistory(callData: CallData, finalState: CallState? = null) {
        val endTime = kotlin.time.Clock.System.now().toEpochMilliseconds()
        val state = finalState ?: CallStateManager.getCurrentState().state

        val callType = determineCallType(callData, state)

        log.d(TAG) {
            "Registering call in history: ${callData.callId}, type: $callType, state: $state"
        }

        sipCoreManager.callHistoryManager.addCallLog(callData, callType, endTime)
    }

    /**
     * Metodo publico para registrar llamadas desde otros lugares (como SipMessageHandler)
     */
    fun registerMissedCall(callData: CallData) {
        if (callData.direction == CallDirections.INCOMING) {
            log.d(TAG) { "Registering missed call: ${callData.callId}" }
            registerCallInHistory(callData, CallState.INCOMING_RECEIVED)
        } else {
            log.w(TAG) { "Cannot register missed call for non-incoming direction: ${callData.direction}" }
        }
    }

    /**
     * Registra una llamada conectada que fue cortada por el extremo remoto (BYE remoto).
     * Se llama desde SipMessageHandler ANTES de marcar el estado como ENDED, para evitar
     * que handleWebRtcClosed() omita el registro porque el estado ya es ENDED.
     */
    fun registerRemoteHangup(callData: CallData) {
        log.d(TAG) { "Registering remote hangup for call: ${callData.callId}" }
        registerCallInHistory(callData, CallState.STREAMS_RUNNING)
    }

    /**
     * Determinar tipo de llamada con logica precisa
     */
    private fun determineCallType(callData: CallData, finalState: CallState): CallTypes {
        return when {
            // Llamadas exitosas: conectadas con streams funcionando
            finalState == CallState.STREAMS_RUNNING ||
                    finalState == CallState.CONNECTED -> CallTypes.SUCCESS

            // Llamadas ENTRANTES no contestadas = MISSED
            callData.direction == CallDirections.INCOMING && (
                    finalState == CallState.INCOMING_RECEIVED ||
                            finalState == CallState.ERROR ||
                            finalState == CallState.ENDING ||
                            finalState == CallState.ENDED
                    ) -> CallTypes.MISSED

            // Llamadas SALIENTES no completadas = ABORTED
            callData.direction == CallDirections.OUTGOING && (
                    finalState == CallState.OUTGOING_INIT ||
                            finalState == CallState.OUTGOING_PROGRESS ||
                            finalState == CallState.OUTGOING_RINGING ||
                            finalState == CallState.ERROR ||
                            finalState == CallState.ENDING ||
                            finalState == CallState.ENDED
                    ) -> CallTypes.ABORTED

            else -> {
                // Fallback por direccion
                if (callData.direction == CallDirections.INCOMING) {
                    CallTypes.MISSED
                } else {
                    CallTypes.ABORTED
                }
            }
        }
    }

    fun makeCall(
        phoneNumber: String,
        accountInfo: AccountInfo,
        enableTranslation: Boolean = false,
        recordCall: Boolean = false,
        onCallCreated: ((String) -> Unit)? = null,
    ) {
        val dtmfGeneration = invalidateOutgoingDtmfSender()
        if (!accountInfo.isRegistered.value) {
            log.d(tag = TAG) { "Error: Not registered with SIP server" }
            sipCoreManager.sipCallbacks?.onCallFailed("Not registered with SIP server")
            return
        }

        log.d(tag = TAG) { "Making call to $phoneNumber" }
        audioManager.stopAllRingtones()

        scope.launch {
            messageHandler.mediaGate.beginPreparation(ifNoOtherCalls = releaseLeftoverMedia())
            var preparing = true
            var setupFailed = false
            var createdCallId: String? = null
            try {
                // Asegurar que WebRTC esta inicializado ANTES de continuar
                if (!webRtcManager.isInitialized()) {
                    log.d(TAG) { "WebRTC not initialized, initializing now..." }
                    webRtcManager.initialize()

                    // Esperar confirmacion de inicializacion
                    var attempts = 0
                    while (!webRtcManager.isInitialized() && attempts < 20) {
                        delay(250)
                        attempts++
                    }

                    if (!webRtcManager.isInitialized()) {
                        throw Exception("WebRTC initialization timeout")
                    }

                    log.d(TAG) { "WebRTC initialized successfully" }
                }

                // Preparar audio DESPUES de confirmar inicializacion
                audioManager.prepareAudioForOutgoingCall()

                // Pequeno delay adicional para estabilidad en iOS
                delay(500)

                log.d(TAG) { "Creating SDP offer..." }
                val sdp = audioManager.createOffer()
                log.d(TAG) { "SDP offer created (${sdp.length} chars)" }

                val callId = accountInfo.generateCallId()
                createdCallId = callId
                val md5Hash = calculateMD5(callId)
                val callData = CallData(
                    callId = callId,
                    to = phoneNumber,
                    from = accountInfo.username,
                    sipName = "${accountInfo.username}@${accountInfo.domain}",
                    direction = CallDirections.OUTGOING,
                    inviteFromTag = generateSipTag(),
                    localSdp = sdp,
                    md5Hash = md5Hash
                )

                accountInfo.currentCallData.value = callData
                if (onCallCreated != null && outgoingDtmfGeneration.value == dtmfGeneration) {
                    val sender = webRtcManager.captureDtmfSender()
                    synchronized(outgoingDtmfLock) {
                        if (outgoingDtmfGeneration.value == dtmfGeneration) {
                            outgoingDtmfSender.value = sender?.let { CapturedDtmfSender(callId, dtmfGeneration, it) }
                        }
                    }
                }
                // Identidad exacta de esta petición; nunca deducirla por el número marcado.
                runCatching { onCallCreated?.invoke(callId) }
                    .onFailure { log.w(TAG) { "No se pudo informar la identidad de la llamada" } }
                CallStateManager.startOutgoingCall(callId, phoneNumber, callData)
                // Desde aquí la llamada ya cuenta como activa: una respuesta temprana (486, 603…) libera sus medios.
                preparing = false
                messageHandler.mediaGate.endPreparation()
                sipCoreManager.notifyCallStateChanged(CallState.OUTGOING_INIT)

                if (recordCall) {
                    webRtcManager.startCallRecording(callId)
                    log.d(TAG) { "Recording started for outgoing call $callId" }
                }

                audioManager.playOutgoingRingtone()
                messageHandler.sendInvite(accountInfo, callData)
                CallStateManager.outgoingCallProgress(callId, 100)
                sipCoreManager.notifyCallStateChanged(CallState.OUTGOING_PROGRESS)

            } catch (e: Exception) {
                setupFailed = true
                log.e(tag = TAG) { "Error creating call: ${e.stackTraceToString()}" }
                sipCoreManager.sipCallbacks?.onCallFailed("Error creating call: ${e.message}")

                accountInfo.currentCallData.value?.let { callData ->
                    CallStateManager.callError(
                        callData.callId,
                        errorReason = CallErrorReason.NETWORK_ERROR
                    )
                    registerCallInHistory(callData, CallState.ERROR)
                }
                audioManager.stopOutgoingRingtone()
            } finally {
                if (preparing) messageHandler.mediaGate.endPreparation()
                if (setupFailed) releaseMediaAfterFailedSetup(createdCallId)
            }
        }
    }

    /** Donde los medios nacen con cada llamada (escritorio), una preparación fallida no los deja vivos. */
    private suspend fun releaseMediaAfterFailedSetup(callId: String?) {
        if (sipCoreManager.createsCallMediaAtStartup) return
        messageHandler.mediaGate.runIfNoCalls(callId, "call-setup-failed") { releaseMediaQuietly() }
    }

    /**
     * En escritorio, sin otra llamada en curso, la nueva parte de factoría y módulo de audio nuevos:
     * lo que siga vivo es de una llamada terminada cuya liberación no llegó o aún esperaba (BYE
     * remoto, 1,2 s), y su PeerConnection no sirve para la siguiente.
     */
    private fun releaseLeftoverMedia(): (() -> Unit)? {
        if (sipCoreManager.createsCallMediaAtStartup) return null
        return { if (webRtcManager.isInitialized()) releaseMediaQuietly() }
    }

    /** Cerrar la PeerConnection emite CLOSED: sin la marca, [handleWebRtcClosed] terminaría la llamada en curso. */
    private fun releaseMediaQuietly() {
        isResettingPeerConnection = true
        try {
            webRtcManager.releaseCallResources()
        } finally {
            isResettingPeerConnection = false
        }
    }

    /**
     * Finaliza una llamada activa - despacha por callType
     */
    fun endCall(callId: String? = null) {
        invalidateOutgoingDtmfSender()
        val accountInfo = sipCoreManager.currentAccountInfo

        // Resolver callData desde AccountInfo o MultiCallManager
        val targetCallData = when {
            callId != null -> MultiCallManager.getCall(callId) ?: accountInfo?.currentCallData?.value?.takeIf { it.callId == callId }
            else -> accountInfo?.currentCallData?.value ?: MultiCallManager.getAllCalls().firstOrNull()
        }

        if (targetCallData == null) {
            log.e(tag = TAG) { "No call data available for ending" }
            return
        }

        // Despachar segun callType
        when (targetCallData.callType) {
            CallType.MATRIX_INTERNAL -> endMatrixCall(targetCallData)
            CallType.SIP_EXTERNAL -> endSipCall(targetCallData, sipCoreManager.activeAccounts.ownerOf(targetCallData))
            else -> {}
        }
    }

    /**
     * Finaliza una llamada Matrix
     */
    private fun endMatrixCall(callData: CallData) {
        log.d(tag = TAG) { "Ending Matrix call: ${callData.callId}" }

        audioManager.stopAllRingtones()
        CallStateManager.startEnding(callData.callId)

        scope.launch {
            try {
                matrixManager?.hangupCall(callData.callId)
                delay(500)
                CallStateManager.callEnded(callData.callId)
                sipCoreManager.notifyCallStateChanged(CallState.ENDED)
                sipCoreManager.handleCallTermination()
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error ending Matrix call: ${e.message}" }
                CallStateManager.callEnded(callData.callId, sipReason = "Error: ${e.message}")
            }
        }
    }

    /**
     * Finaliza una llamada SIP (logica original)
     */
    private fun endSipCall(callData: CallData, accountInfo: AccountInfo?) {
        if (accountInfo == null) {
            log.e(tag = TAG) { "No account for ending SIP call" }
            return
        }

        // Usar estado específico de la llamada (no el global) para soportar multi-línea
        val perCallState = MultiCallManager.getCallState(callData.callId)?.state
            ?: CallStateManager.getCurrentState().state

        if (perCallState == CallState.IDLE || perCallState == CallState.ENDED || perCallState == CallState.ERROR) {
            log.w(tag = TAG) { "Call ${callData.callId} already ended, state: $perCallState" }
            return
        }

        val currentState = perCallState
        log.d(tag = TAG) { "Ending SIP call: ${callData.callId}, state: $currentState" }

        audioManager.stopAllRingtones()
        CallStateManager.startEnding(callData.callId)
        clearDtmfQueue()

        scope.launch {
            try {
                when (currentState) {
                    CallState.CONNECTED, CallState.STREAMS_RUNNING,
                    CallState.PAUSED, CallState.PAUSING, CallState.RESUMING -> {
                        log.d(tag = TAG) { "Sending BYE" }
                        messageHandler.sendBye(accountInfo, callData)
                        registerCallInHistory(callData, CallState.STREAMS_RUNNING)
                    }

                    CallState.OUTGOING_INIT, CallState.OUTGOING_PROGRESS, CallState.OUTGOING_RINGING -> {
                        log.d(tag = TAG) { "Sending CANCEL" }
                        messageHandler.sendCancel(accountInfo, callData)
                        registerCallInHistory(callData, currentState)
                    }

                    CallState.INCOMING_RECEIVED -> {
                        log.d(tag = TAG) { "Sending DECLINE" }
                        messageHandler.sendDeclineResponse(accountInfo, callData)
                        registerCallInHistory(callData, CallState.INCOMING_RECEIVED)
                    }

                    else -> {
                        messageHandler.sendBye(accountInfo, callData)
                        registerCallInHistory(callData, currentState)
                    }
                }

                // Limpiar hold manager de esta llamada específica
                holdManagersMutex.withLock { callHoldManagers.remove(callData.callId) }

                // Detener grabación solo si es esta llamada la que grababa
                if (webRtcManager.isRecordingCall()) {
                    log.d(TAG) { "Stopping recording for call ${callData.callId}" }
                    val result = webRtcManager.stopCallRecording()
                    result?.mixedFile?.let { file ->
                        log.d(TAG) { "Saved mixed recording: $file" }
                        saveRecordingMetadata(callData.callId, file)
                    }
                }

                delay(500)
                CallStateManager.callEnded(callData.callId)

                // Verificar si quedan llamadas activas DESPUÉS de marcar esta como terminada
                val remainingCalls = MultiCallManager.getActiveCalls()
                    .filter { it.callId != callData.callId }

                if (remainingCalls.isEmpty()) {
                    // Última llamada: liberar todos los recursos de audio/WebRTC y notificar UI
                    log.d(tag = TAG) { "Last call ended, disposing audio resources" }
                    delay(500)
                    messageHandler.mediaGate.runIfNoCalls(callData.callId, "local-hangup") { audioManager.dispose() }
                    sipCoreManager.notifyCallStateChanged(CallState.ENDED)
                    accountInfo.resetCallState()
                    sipCoreManager.handleCallTermination()
                } else {
                    // Quedan otras llamadas activas: NO disponer audio/PeerConnection
                    log.d(tag = TAG) { "Still ${remainingCalls.size} call(s) active, keeping audio alive" }
                    sipCoreManager.notifyCallStateChanged(CallState.ENDED)
                    // Notificar solo el cambio de esta llamada, sin cerrar la UI
                }

                log.d(tag = TAG) { "Call cleanup completed for ${callData.callId}" }

            } catch (e: Exception) {
                log.e(tag = TAG) { "Error during cleanup: ${e.message}" }
                audioManager.stopAllRingtones()
                if (MultiCallManager.getActiveCalls().none { it.callId != callData.callId }) {
                    accountInfo.resetCallState()
                }
            }
        }
    }

    private fun saveRecordingMetadata(callId: String, file: String) {
        try {
            log.d(TAG) { "Recording saved: $callId -> ${file}" }
        } catch (e: Exception) {
            log.e(TAG) { "Error saving metadata: ${e.message}" }
        }
    }

    /**
     * Acepta una llamada entrante - despacha por callType
     */
    fun acceptCall(callId: String? = null, recordCall: Boolean = false) {
        invalidateOutgoingDtmfSender()

        // Resolver callData desde AccountInfo o MultiCallManager
        val accountInfo = sipCoreManager.currentAccountInfo
        val targetCallData = when {
            callId != null -> MultiCallManager.getCall(callId) ?: accountInfo?.currentCallData?.value?.takeIf { it.callId == callId }
            else -> accountInfo?.currentCallData?.value ?: MultiCallManager.getAllCalls().firstOrNull { it.direction == CallDirections.INCOMING }
        }

        if (targetCallData == null) {
            log.e(tag = TAG) { "No call data available for accepting" }
            return
        }

        // Despachar segun callType
        when (targetCallData.callType) {
            CallType.MATRIX_INTERNAL -> acceptMatrixCall(targetCallData)
            CallType.SIP_EXTERNAL -> acceptSipCall(targetCallData, sipCoreManager.activeAccounts.ownerOf(targetCallData), recordCall)
            else -> {}
        }
    }

    /**
     * Acepta una llamada Matrix entrante
     */
    private fun acceptMatrixCall(callData: CallData) {
        log.d(tag = TAG) { "Accepting Matrix call: ${callData.callId}" }

        audioManager.stopAllRingtones()

        scope.launch {
            try {
                val result = matrixManager?.answerCall(callData.callId)
                if (result?.isSuccess == true) {
                    log.d(tag = TAG) { "Matrix call accepted successfully: ${callData.callId}" }
                } else {
                    log.e(tag = TAG) { "Error accepting Matrix call: ${result?.exceptionOrNull()?.message}" }
                    CallStateManager.callError(callData.callId, errorReason = CallErrorReason.MEDIA_ERROR)
                }
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error accepting Matrix call: ${e.message}" }
                CallStateManager.callError(callData.callId, errorReason = CallErrorReason.MEDIA_ERROR)
            }
        }
    }

    /**
     * Acepta una llamada SIP entrante (logica original)
     */
    private fun acceptSipCall(callData: CallData, accountInfo: AccountInfo?, recordCall: Boolean) {
        if (accountInfo == null) {
            log.e(tag = TAG) { "No current account for SIP accept" }
            return
        }

        if (callData.direction != CallDirections.INCOMING) {
            log.w(tag = TAG) { "Cannot accept - not incoming" }
            return
        }

        // Usar estado PER-LLAMADA (no el estado global) para soportar multi-línea.
        // El estado global puede estar en PAUSING/PAUSED (por el hold de otra llamada)
        // mientras que esta llamada específica sigue en INCOMING_RECEIVED.
        val perCallState = MultiCallManager.getCallState(callData.callId)?.state
        if (perCallState != CallState.INCOMING_RECEIVED) {
            log.w(tag = TAG) { "Cannot accept - estado inválido para llamada ${callData.callId}: $perCallState" }
            return
        }

        val remoteSdp = callData.remoteSdp

        if (remoteSdp.isBlank()) {
            log.e(tag = TAG) { "FATAL: remoteSdp is blank!" }

            CallStateManager.callError(
                callData.callId,
                errorReason = CallErrorReason.MEDIA_ERROR
            )
            registerCallInHistory(callData, CallState.ERROR)
            sipCoreManager.sipCallbacks?.onCallFailed("Remote SDP not available")
            return
        }

        log.d(tag = TAG) { "Accepting SIP call: ${callData.callId}" }

        audioManager.stopAllRingtones()

        scope.launch {
            messageHandler.mediaGate.beginPreparation(callData.callId, releaseLeftoverMedia())
            var setupFailed = false
            try {
                // PASO 1: Inicializar WebRTC PRIMERO
                if (!webRtcManager.isInitialized()) {
                    webRtcManager.initialize()

                    // Esperar inicializacion con timeout
                    var attempts = 0
                    while (!webRtcManager.isInitialized() && attempts < 40) {
                        delay(250)
                        attempts++
                    }

                    if (!webRtcManager.isInitialized()) {
                        throw Exception("WebRTC initialization timeout after ${attempts * 250}ms")
                    }
                }

                // PASO 2: Preparar Audio Session (iOS CallKit / Android AudioController)
                audioManager.prepareAudioForIncomingCall()

                // Delay para que audio session se estabilice
                delay(200)

                // PASO 2.5: En multi-línea, la PeerConnection activa pertenece a otra llamada
                // (call1 en hold) y tiene ICE candidatos distintos al endpoint de media de call2.
                // Cerrarla garantiza que createAnswer crea una PeerConnection limpia para call2,
                // evitando la pérdida de audio causada por re-negociación ICE fallida.
                val otherActiveCalls = MultiCallManager.getActiveCalls()
                    .filter { it.callId != callData.callId }
                val hasOtherActiveCalls = otherActiveCalls.isNotEmpty()
                if (hasOtherActiveCalls) {
                    log.d(tag = TAG) { "Multi-llamada: reiniciando PeerConnection para ${callData.callId}" }
                    // Registrar qué llamadas tienen su PC cerrada: al reanudarlas después
                    // (incluso si la otra llamada ya terminó) se forzará recreación de PC.
                    resetPCMutex.withLock {
                        otherActiveCalls.forEach { callsWithResetPC.add(it.callId) }
                    }
                    // Suprimir handleWebRtcClosed durante el cierre intencional para que
                    // call2 no quede registrada como MISSED antes de conectarse.
                    isResettingPeerConnection = true
                    try {
                        webRtcManager.closePeerConnection()
                        delay(300)
                    } finally {
                        isResettingPeerConnection = false
                    }
                }

                // PASO 3: Crear Answer SDP (con PeerConnection limpia para multi-llamada)
                val answerSdp = audioManager.createAnswer(remoteSdp)
                callData.localSdp = answerSdp

                // PASO 4: Iniciar grabacion ANTES de conectar audio
                if (recordCall) {
                    webRtcManager.startCallRecording(callData.callId)
                    delay(300) // Dar tiempo al recorder para iniciar
                }

                // PASO 5: Enviar 200 OK
                messageHandler.sendInviteOkResponse(accountInfo, callData)

                // PASO 6: Actualizar estado a CONNECTED
                CallStateManager.callConnected(callData.callId, 200)
                sipCoreManager.notifyCallStateChanged(CallState.CONNECTED)

                // PASO 7: Habilitar audio INMEDIATAMENTE tras enviar 200 OK
                // (antes se esperaba 1s al ACK, pero el ACK llega en ms y el delay
                // causaba que el interlocutor no escuchara al usuario por ~2.6s)
                audioManager.setAudioEnabled(true)

                // PASO 8: Breve espera para estabilizacion y verificar mute
                delay(300)

                if (audioManager.isMuted()) {
                    audioManager.toggleMute()
                }

            } catch (e: Exception) {
                setupFailed = true
                log.e(tag = TAG) { "Error accepting SIP call: ${e.message}" }
                log.e(tag = TAG) { e.stackTraceToString() }

                CallStateManager.callError(
                    callData.callId,
                    errorReason = CallErrorReason.MEDIA_ERROR
                )

                registerCallInHistory(callData, CallState.ERROR)
                sipCoreManager.sipCallbacks?.onCallFailed("Failed to accept: ${e.message}")

                try {
                    declineCall(callData.callId)
                } catch (declineError: Exception) {
                    log.e(tag = TAG) { "Error declining after failure: ${declineError.message}" }
                }
            } finally {
                messageHandler.mediaGate.endPreparation()
                if (setupFailed) releaseMediaAfterFailedSetup(callData.callId)
            }
        }
    }

    /**
     * Rechaza una llamada entrante - despacha por callType
     */
    fun declineCall(callId: String? = null) {
        val accountInfo = sipCoreManager.currentAccountInfo

        // Resolver callData desde AccountInfo o MultiCallManager
        val targetCallData = when {
            callId != null -> {
                val accountCallData = accountInfo?.currentCallData?.value
                if (accountCallData?.callId == callId) {
                    accountCallData
                } else {
                    MultiCallManager.getCall(callId)
                }
            }
            else -> {
                accountInfo?.currentCallData?.value
            }
        }

        if (targetCallData == null) {
            log.e(tag = TAG) { "No call data available for declining" }
            return
        }

        // Despachar segun callType
        when (targetCallData.callType) {
            CallType.MATRIX_INTERNAL -> declineMatrixCall(targetCallData)
            CallType.SIP_EXTERNAL -> declineSipCall(targetCallData, sipCoreManager.activeAccounts.ownerOf(targetCallData))
            else -> {}
        }
    }

    /**
     * Rechaza una llamada Matrix entrante
     */
    private fun declineMatrixCall(callData: CallData) {
        log.d(tag = TAG) { "Declining Matrix call: ${callData.callId}" }

        audioManager.stopAllRingtones()

        scope.launch {
            try {
                matrixManager?.hangupCall(callData.callId)
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error declining Matrix call: ${e.message}" }
            }
        }

        CallStateManager.callEnded(callData.callId, sipReason = "Declined")
        sipCoreManager.notifyCallStateChanged(CallState.ENDED)

        log.d(tag = TAG) { "Matrix call declined successfully: ${callData.callId}" }
    }

    /**
     * Rechaza una llamada SIP entrante (logica original)
     */
    private fun declineSipCall(callData: CallData, accountInfo: AccountInfo?) {
        if (accountInfo == null) {
            log.e(tag = TAG) { "No current account available for declining SIP call" }
            return
        }

        if (callData.direction != CallDirections.INCOMING) {
            log.w(tag = TAG) { "Cannot decline call - not incoming" }
            return
        }

        log.d(tag = TAG) { "Declining SIP call: ${callData.callId}" }

        if (callData.toTag.isNullOrEmpty()) {
            callData.toTag = generateId()
        }

        audioManager.stopAllRingtones()

        // Enviar respuesta de rechazo
        scope.launch {
            messageHandler.sendDeclineResponse(accountInfo, callData)
        }

        // Registrar como DECLINED (no como MISSED)
        registerCallInHistory(callData, CallState.INCOMING_RECEIVED)

        // Actualizar estado
        CallStateManager.callEnded(callData.callId, sipReason = "Declined")
        sipCoreManager.notifyCallStateChanged(CallState.ENDED)

        // Limpiar recursos
        if (accountInfo.currentCallData.value?.callId == callData.callId) {
            scope.launch {
                accountInfo.resetCallState()
            }
        }

        log.d(tag = TAG) { "SIP call declined successfully: ${callData.callId}" }
    }

    fun toggleMute(): Boolean = audioManager.toggleMute()
    fun isMuted(): Boolean = audioManager.isMuted()

    fun holdCall(callId: String? = null) {
        invalidateOutgoingDtmfSender()
        val targetCallData = if (callId != null) {
            MultiCallManager.getCall(callId)
        } else {
            sipCoreManager.currentAccountInfo?.currentCallData?.value
        } ?: return
        val accountInfo = sipCoreManager.activeAccounts.ownerOf(targetCallData) ?: return

        // Usar estado específico de la llamada (no el estado global) para soportar multi-línea
        val targetState = MultiCallManager.getCallState(targetCallData.callId)?.state
            ?: CallStateManager.getCurrentState().state
        if (targetState != CallState.STREAMS_RUNNING &&
            targetState != CallState.CONNECTED
        ) {
            log.w(tag = TAG) { "Cannot hold call ${targetCallData.callId} in state: $targetState" }
            return
        }

        scope.launch {
            try {
                CallStateManager.startHold(targetCallData.callId)
                sipCoreManager.notifyCallStateChanged(CallState.PAUSING)

                val holdManager = holdManagersMutex.withLock {
                    callHoldManagers.getOrPut(targetCallData.callId) { CallHoldManager(webRtcManager) }
                }
                holdManager.holdCall(targetCallData.localSdp.takeIf { it.isNotBlank() })?.let { holdSdp ->
                    targetCallData.localSdp = holdSdp
                    targetCallData.isOnHold = true
                    messageHandler.sendReInvite(accountInfo, targetCallData, holdSdp)

                    delay(1000)
                    CallStateManager.callOnHold(targetCallData.callId)
                    sipCoreManager.notifyCallStateChanged(CallState.PAUSED)
                }
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error holding call: ${e.message}" }
            }
        }
    }

    fun resumeCall(callId: String? = null) {
        invalidateOutgoingDtmfSender()
        val targetCallData = if (callId != null) {
            MultiCallManager.getCall(callId)
        } else {
            sipCoreManager.currentAccountInfo?.currentCallData?.value
        } ?: return
        val accountInfo = sipCoreManager.activeAccounts.ownerOf(targetCallData) ?: return

        // Usar estado específico de la llamada (no el estado global) para soportar multi-línea
        val targetState = MultiCallManager.getCallState(targetCallData.callId)?.state
            ?: CallStateManager.getCurrentState().state
        if (targetState != CallState.PAUSED) {
            log.w(tag = TAG) { "Cannot resume call ${targetCallData.callId} in state: $targetState" }
            return
        }

        scope.launch {
            try {
                CallStateManager.startResume(targetCallData.callId)
                sipCoreManager.notifyCallStateChanged(CallState.RESUMING)

                // Necesidad de recrear la PC:
                // (A) Hay otras llamadas activas: la PC activa pertenece a otra llamada → recrear.
                // (B) La PC de esta llamada fue cerrada al aceptar otra llamada (ver acceptSipCall),
                //     y aunque esa otra llamada ya terminó (hasOtherCalls=false), la PC sigue muerta
                //     → también recrear (auto-resume tras BYE remoto de la llamada activa).
                val hasOtherCalls = MultiCallManager.getActiveCalls()
                    .any { it.callId != targetCallData.callId }
                val pcWasReset = resetPCMutex.withLock {
                    callsWithResetPC.remove(targetCallData.callId)
                }
                val needsPCRecreation = hasOtherCalls || pcWasReset

                val resumeSdp: String
                if (needsPCRecreation) {
                    // Al cerrar la PC compartida, todas las demás llamadas activas/pausadas
                    // también quedan sin PC válida. Registrarlas para que su próximo resume
                    // también recree la PC (caso auto-resume tras BYE remoto de la llamada activa).
                    val otherCalls = MultiCallManager.getActiveCalls()
                        .filter { it.callId != targetCallData.callId }
                    if (otherCalls.isNotEmpty()) {
                        resetPCMutex.withLock {
                            otherCalls.forEach { callsWithResetPC.add(it.callId) }
                        }
                        log.d(tag = TAG) { "PC cerrada: registrando ${otherCalls.size} llamada(s) para recreación futura: ${otherCalls.map { it.callId }}" }
                    }

                    log.d(tag = TAG) { "Recreando PeerConnection para resumir ${targetCallData.callId} (hasOtherCalls=$hasOtherCalls, pcWasReset=$pcWasReset)" }
                    // Suprimir handleWebRtcClosed durante el cierre intencional de la PC
                    isResettingPeerConnection = true
                    try {
                        webRtcManager.closePeerConnection()
                        delay(300)
                    } finally {
                        isResettingPeerConnection = false
                    }
                    // createOffer: crea nueva PC + inicia audioController + retorna SDP con ICE
                    resumeSdp = audioManager.createOffer()
                    // Resetear el holdManager para esta llamada: al haber recreado la PC,
                    // el estado interno de isCallOnHold quedó obsoleto. Sin este reset, el
                    // próximo holdCall() retorna el SDP antiguo en lugar del SDP actualizado,
                    // enviando a=sendrecv en el RE-INVITE de hold y rompiendo la pausa.
                    holdManagersMutex.withLock {
                        callHoldManagers.remove(targetCallData.callId)
                    }
                } else {
                    val holdManager = holdManagersMutex.withLock {
                        callHoldManagers.getOrPut(targetCallData.callId) { CallHoldManager(webRtcManager) }
                    }
                    resumeSdp = holdManager.resumeCall(
                        targetCallData.localSdp.takeIf { it.isNotBlank() }
                    ) ?: run {
                        log.e(tag = TAG) { "No se pudo obtener SDP de resume para ${targetCallData.callId}" }
                        return@launch
                    }
                }

                targetCallData.isOnHold = false
                targetCallData.localSdp = resumeSdp
                messageHandler.sendReInvite(accountInfo, targetCallData, resumeSdp)

                // callResumed se llamará desde handle200OKForReInvite cuando llegue el 200 OK.
                // Este delay es solo fallback en caso de que el 200 OK tarde más de 2s.
                delay(2000)
                val currentPerCallState = MultiCallManager.getCallState(targetCallData.callId)?.state
                if (currentPerCallState == CallState.RESUMING) {
                    log.w(tag = TAG) { "Resume timeout: forcing callResumed para ${targetCallData.callId}" }
                    webRtcManager.setAudioEnabled(true)
                    CallStateManager.callResumed(targetCallData.callId)
                    sipCoreManager.notifyCallStateChanged(CallState.STREAMS_RUNNING)
                }
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error resuming call: ${e.message}" }
            }
        }
    }

    /**
     * Envío directo por identidad, utilizado por secuencias de pausas.
     * Se verifica al consumir el tono y no se guarda en la cola de la llamada actual.
     */
    fun clearDtmfSenderForCall(callId: String) = synchronized(outgoingDtmfLock) {
        if (outgoingDtmfSender.value?.callId == callId) {
            outgoingDtmfSender.value = null
            outgoingDtmfGeneration.incrementAndGet()
        }
    }

    fun sendDtmfForCall(callId: String, digit: Char, duration: Int = 160): Boolean =
        synchronized(outgoingDtmfLock) {
            if (digit !in "0123456789*#ABCDabcd") return@synchronized false
            val captured = outgoingDtmfSender.value?.takeIf {
                it.callId == callId && it.generation == outgoingDtmfGeneration.value
            } ?: return@synchronized false
            val currentCall = sipCoreManager.currentAccountInfo?.currentCallData?.value
                ?: return@synchronized false
            val callState = CallStateManager.getStateForCall(callId)
            val connectedCalls = MultiCallManager.getActiveCalls().filter {
                CallStateManager.getStateForCall(it.callId)?.isConnected() == true
            }
            if (currentCall.callId != callId || callState?.isConnected() != true ||
                connectedCalls.size != 1 || connectedCalls.single().callId != callId ||
                currentCall.isOnHold == true || isResettingPeerConnection
            ) return@synchronized false

            // No se suspende: el envío y la invalidación pertenecen a la misma sección breve.
            try { captured.send(digit.uppercaseChar().toString(), duration, 100) }
            catch (_: Exception) { false }
        }

    fun sendDtmf(digit: Char, duration: Int = 160): Boolean {
        val validDigits = setOf(
            '0', '1', '2', '3', '4', '5', '6', '7', '8', '9',
            '*', '#', 'A', 'B', 'C', 'D', 'a', 'b', 'c', 'd'
        )

        if (!validDigits.contains(digit)) return false

        val request = DtmfRequest(digit, duration)
        scope.launch {
            dtmfMutex.withLock {
                dtmfQueue.add(request)
            }
            processDtmfQueue()
        }

        return true
    }

    fun sendDtmfSequence(digits: String, duration: Int = 160): Boolean {
        if (digits.isEmpty()) return false
        digits.forEach { digit -> sendDtmf(digit, duration) }
        return true
    }

    private suspend fun processDtmfQueue(): Unit = withContext(Dispatchers.IO) {
        val shouldProcess = dtmfMutex.withLock {
            if (isDtmfProcessing || dtmfQueue.isEmpty()) false
            else {
                isDtmfProcessing = true
                true
            }
        }
        if (!shouldProcess) return@withContext

        try {
            while (true) {
                val request: DtmfRequest? = dtmfMutex.withLock {
                    if (dtmfQueue.isNotEmpty()) dtmfQueue.removeAt(0) else null
                }

                if (request == null) break

                val success = sendSingleDtmf(request.digit, request.duration)
                if (success) delay(150)
            }
        } finally {
            val hasRemaining = dtmfMutex.withLock {
                isDtmfProcessing = false
                dtmfQueue.isNotEmpty()
            }
            // Un tono pudo llegar después de observar la cola vacía y antes de liberar al dueño.
            if (hasRemaining) scope.launch { processDtmfQueue() }
        }
    }

    private suspend fun sendSingleDtmf(digit: Char, duration: Int): Boolean {
        val currentAccount = sipCoreManager.currentAccountInfo
        val callData = currentAccount?.currentCallData?.value

        if (currentAccount == null || callData == null ||
            !CallStateManager.getCurrentState().isConnected()
        ) {
            return false
        }

        return try {
            webRtcManager.sendDtmfTones(
                tones = digit.toString().uppercase(),
                duration = duration,
                gap = 100
            )
        } catch (e: Exception) {
            false
        }
    }

    internal fun clearDtmfQueue() {
        scope.launch {
            dtmfMutex.withLock {
                dtmfQueue.clear()
                // El consumidor anterior conserva la propiedad hasta su bloque finally.
            }
        }
    }

    fun getAudioDevices() = audioManager.getAudioDevices()
    fun changeAudioDevice(device: AudioDevice) = audioManager.changeAudioDevice(device)
    fun hasActiveCall(): Boolean = CallStateManager.getCurrentState().isActive()
    fun hasConnectedCall(): Boolean = CallStateManager.getCurrentState().isConnected()

    fun dispose() {
        invalidateOutgoingDtmfSender()
        scope.cancel()
    }

    private var mediaRecoveryJob: Job? = null

    /**
     * La PeerConnection perdió la ruta de medios. Con [MediaRecoveryPolicy.enabled], una sola
     * llamada activa y sin espera, se rehace la PeerConnection y se envía un re-INVITE con la
     * oferta nueva, por el mismo camino que la reanudación con PC recreada. Con `failed=false`
     * (DISCONNECTED) se espera antes por si ICE se recupera solo.
     */
    fun handleWebRtcMediaLost(failed: Boolean) {
        if (!MediaRecoveryPolicy.enabled || isResettingPeerConnection) return
        if (mediaRecoveryJob?.isActive == true) return
        mediaRecoveryJob = scope.launch {
            if (!failed) delay(MediaRecoveryPolicy.DISCONNECTED_GRACE_MS)
            repeat(MediaRecoveryPolicy.MAX_ATTEMPTS) { attempt ->
                if (webRtcManager.getConnectionState() == WebRtcConnectionState.CONNECTED) return@launch
                val call = recoverableCall() ?: return@launch
                if (!awaitSignaling(call)) {
                    log.w(TAG) { "[MEDIA] sin señalización SIP para renegociar ${call.callId}" }
                    return@launch
                }
                log.w(TAG) { "[MEDIA] renegociando ${call.callId} tras perder la red (intento ${attempt + 1})" }
                renegotiateMedia(call)
                delay(MediaRecoveryPolicy.ANSWER_WAIT_MS)
                if (MultiCallManager.getCallState(call.callId)?.state == CallState.RESUMING) {
                    MultiCallManager.updateCallState(call.callId, CallState.STREAMS_RUNNING)
                }
            }
        }
    }

    private fun recoverableCall(): CallData? {
        val active = MultiCallManager.getActiveCalls()
        if (active.size != 1) return null
        val call = active.first()
        if (call.callType == CallType.MATRIX_INTERNAL || call.isOnHold == true) return null
        val state = MultiCallManager.getCallState(call.callId)?.state
        return call.takeIf { state == CallState.STREAMS_RUNNING || state == CallState.CONNECTED }
    }

    private suspend fun awaitSignaling(call: CallData): Boolean {
        var waited = 0L
        while (waited < MediaRecoveryPolicy.SIGNALING_WAIT_MS) {
            val registered = sipCoreManager.activeAccounts.ownerOf(call)?.isRegistered?.value == true
            val socketUp = runCatching { sipCoreManager.sharedWebSocketManager.isConnected() }.getOrDefault(false)
            if (registered && socketUp) return true
            delay(500)
            waited += 500
        }
        return false
    }

    private suspend fun renegotiateMedia(call: CallData) {
        val accountInfo = sipCoreManager.activeAccounts.ownerOf(call) ?: return
        // RESUMING solo por llamada (sin notificar a la UI): el 200 OK del re-INVITE aplica la
        // respuesta en ese estado y devuelve la llamada a STREAMS_RUNNING.
        MultiCallManager.updateCallState(call.callId, CallState.RESUMING)
        val route = runCatching { webRtcManager.getActiveAudioRoute() }.getOrNull()
        isResettingPeerConnection = true
        try {
            webRtcManager.closePeerConnection()
            delay(300)
        } finally {
            isResettingPeerConnection = false
        }
        val offer = audioManager.createOffer()
        // La PeerConnection nueva vuelve a la ruta por defecto: conservar altavoz o Bluetooth.
        route?.let { runCatching { webRtcManager.setActiveAudioRoute(it) } }
        holdManagersMutex.withLock { callHoldManagers.remove(call.callId) }
        call.localSdp = offer
        messageHandler.sendReInvite(accountInfo, call, offer)
    }

    /**
     * handleWebRtcConnected - con guard para llamadas Matrix y recreación intencional de PC
     */
    @OptIn(ExperimentalTime::class)
    fun handleWebRtcConnected() {
        if (!isResettingPeerConnection) mediaRecoveryJob?.cancel()
        // Guard: ignorar eventos durante recreación intencional de PeerConnection
        if (isResettingPeerConnection) {
            log.d(TAG) { "handleWebRtcConnected: ignorando evento durante recreación de PC" }
            return
        }

        // Guard: si la llamada activa es Matrix, el estado ya fue manejado por MatrixManager
        val activeCallData = sipCoreManager.currentAccountInfo?.currentCallData?.value
            ?: MultiCallManager.getAllCalls().firstOrNull()
        if (activeCallData?.callType == CallType.MATRIX_INTERNAL) {
            log.d(TAG) { "handleWebRtcConnected: skipping for Matrix call ${activeCallData.callId}" }
            return
        }

        sipCoreManager.callStartTimeMillis = kotlin.time.Clock.System.now().toEpochMilliseconds()

        if (activeCallData == null) {
            log.w(TAG) { "handleWebRtcConnected: no active call found for STREAMS_RUNNING" }
            return
        }

        CallStateManager.streamsRunning(activeCallData.callId)
        sipCoreManager.notifyCallStateChanged(CallState.STREAMS_RUNNING)
    }

    /**
     * handleWebRtcClosed - con guard para llamadas Matrix y recreación intencional de PC
     * Solo para llamadas YA conectadas. Para llamadas perdidas, el registro ya se hizo en endCall/declineCall
     */
    fun handleWebRtcClosed() {
        invalidateOutgoingDtmfSender()
        // Guard: ignorar eventos durante recreación intencional de PeerConnection.
        // En multi-llamada cerramos la PC explícitamente para recrearla con ICE frescos;
        // ese evento CLOSED NO debe tratarse como fin de llamada.
        if (isResettingPeerConnection) {
            log.d(TAG) { "handleWebRtcClosed: ignorando evento durante recreación de PC" }
            return
        }

        // Guard: si la llamada activa es Matrix, el estado ya fue manejado por MatrixManager
        val activeCallData = sipCoreManager.currentAccountInfo?.currentCallData?.value
            ?: MultiCallManager.getAllCalls().firstOrNull()
        if (activeCallData?.callType == CallType.MATRIX_INTERNAL) {
            log.d(TAG) { "handleWebRtcClosed: skipping for Matrix call ${activeCallData?.callId}" }
            return
        }

        val callData = sipCoreManager.currentAccountInfo?.currentCallData?.value

        if (callData == null) {
            log.w(tag = TAG) { "WebRTC closed but no active call data found" }
            return
        }

        val currentState = CallStateManager.getCurrentState()
        val perCallState = MultiCallManager.getCallState(callData.callId)?.state
            ?: currentState.state
        log.d(TAG) {
            "Handling WebRTC closed for call: ${callData.callId}, state: $perCallState"
        }

        if (perCallState == CallState.ENDED || perCallState == CallState.ERROR) {
            log.w(TAG) { "WebRTC closed for already terminal call: ${callData.callId}" }
            return
        }

        // Solo registrar si la llamada estuvo conectada
        val wasConnected = perCallState == CallState.CONNECTED ||
                perCallState == CallState.STREAMS_RUNNING ||
                perCallState == CallState.PAUSED

        if (wasConnected) {
            registerCallInHistory(callData, perCallState)
            log.d(TAG) { "Registered connected call in history: ${callData.callId}" }
        } else {
            log.d(TAG) {
                "Skipping history registration (call was not connected or already registered)"
            }
        }

        CallStateManager.callEnded(callData.callId)
        sipCoreManager.notifyCallStateChanged(CallState.ENDED)
    }
}
