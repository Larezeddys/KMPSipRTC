package com.eddyslarez.kmpsiprtc.services.conference

import cocoapods.LiveKitClient.ConnectionStateConnected
import cocoapods.LiveKitClient.ConnectionStateConnecting
import cocoapods.LiveKitClient.ConnectionStateDisconnected
import cocoapods.LiveKitClient.ConnectionStateReconnecting
import cocoapods.LiveKitClient.LocalParticipant
import cocoapods.MCNLiveKitDataBridge.LKBroadcastBridge
import cocoapods.MCNLiveKitDataBridge.LKDataPublisher
import cocoapods.MCNLiveKitDataBridge.LKRemoteAudioTrackVolumeBridge
import cocoapods.LiveKitClient.LocalTrackPublication
import cocoapods.LiveKitClient.LocalVideoTrack
import cocoapods.LiveKitClient.Participant
import cocoapods.LiveKitClient.RemoteAudioTrack
import cocoapods.LiveKitClient.RemoteParticipant
import cocoapods.LiveKitClient.RemoteTrackPublication
import cocoapods.LiveKitClient.RemoteVideoTrack
import cocoapods.LiveKitClient.Room
import cocoapods.LiveKitClient.RoomDelegateProtocol
import cocoapods.LiveKitClient.TrackPublication
import cocoapods.LiveKitClient.TrackSourceCamera
import cocoapods.LiveKitClient.TrackSourceMicrophone
import cocoapods.LiveKitClient.TrackSourceScreenShareVideo
import cocoapods.LiveKitClient.addDelegate
import cocoapods.LiveKitClient.removeAllDelegates
import cocoapods.LiveKitClient.setCameraWithEnabled
import cocoapods.LiveKitClient.setMicrophoneWithEnabled
import cocoapods.LiveKitClient.setScreenShareWithEnabled
import com.eddyslarez.kmpsiprtc.platform.log
import platform.AVFAudio.*
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.dataUsingEncoding
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.*
import platform.darwin.NSObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Implementacion iOS real para conferencias LiveKit usando el CocoaPod LiveKitClient.
 */
@OptIn(ExperimentalForeignApi::class)
actual class ConferenceLiveKitManager actual constructor(@Suppress("UNUSED_PARAMETER") options: ConferenceOptions) {

    private val tag = "ConferenceLkManager"

    private var room: Room? = null
    // Connect y disconnect modifican este contador exclusivamente en Main.
    private var roomEpoch = 0L
    private var roomDelegate: IosRoomDelegate? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var roomCallbacksJob: Job? = null
    private var stateRefreshJob: Job? = null
    private var broadcastPending = false
    private var broadcastTimeoutJob: Job? = null

    private val raisedHands = mutableMapOf<String, Long>()
    private var localHandRaised = false

    // Plataforma anunciada por cada participante remoto (identity -> marcador).
    // Se indexa por identity, la misma clave que usan raisedHands y los tracks.
    private val platformByIdentity = mutableMapOf<String, String>()
    private val playbackVolumeByIdentity = mutableMapOf<String, Int>()

    private val _participants = MutableStateFlow<List<LkParticipant>>(emptyList())
    actual val participants: StateFlow<List<LkParticipant>> = _participants.asStateFlow()

    private val _connectionState = MutableStateFlow(LkConnectionState.IDLE)
    actual val connectionState: StateFlow<LkConnectionState> = _connectionState.asStateFlow()

    // El wrapper expone NSError. La cancelación tiene dominio y código propios;
    // el resto conserva UNKNOWN mientras no haya una razón estructurada disponible.
    private val _lastDisconnectReason = MutableStateFlow<LkDisconnectReason?>(null)
    actual val lastDisconnectReason: StateFlow<LkDisconnectReason?> = _lastDisconnectReason.asStateFlow()

    private val _mediaState = MutableStateFlow(LkMediaState())
    actual val mediaState: StateFlow<LkMediaState> = _mediaState.asStateFlow()

    private val _videoTracks = MutableStateFlow<List<LkVideoTrackHandle>>(emptyList())
    actual val videoTracks: StateFlow<List<LkVideoTrackHandle>> = _videoTracks.asStateFlow()

    private val _chatMessages = MutableStateFlow<List<LkChatMessage>>(emptyList())
    actual val chatMessages: StateFlow<List<LkChatMessage>> = _chatMessages.asStateFlow()

    actual suspend fun connect(url: String, token: String, participantName: String): Unit = withContext(Dispatchers.Main.immediate) {
        if (_connectionState.value == LkConnectionState.CONNECTED) {
            log.w(tag = tag) { "Ya conectado a conferencia iOS" }
            return@withContext
        }

        if (url.isBlank() || token.isBlank()) {
            stopStateRefreshLoop()
            _connectionState.value = LkConnectionState.ERROR
            throw LiveKitIosException("LiveKit URL/token vacio para iOS")
        }

        roomEpoch += 1
        val connectionEpoch = roomEpoch
        _connectionState.value = LkConnectionState.CONNECTING
        log.d(tag = tag) { "Conectando a LiveKit iOS: $url, participant=$participantName" }

        roomCallbacksJob?.cancel()
        roomCallbacksJob = SupervisorJob(scope.coroutineContext[Job])
        val delegate = IosRoomDelegate(this@ConferenceLiveKitManager)
        val lkRoom = Room(delegate = delegate, connectOptions = null, roomOptions = null)
        roomDelegate = delegate
        room = lkRoom

        try {
            awaitNSError { completion ->
                lkRoom.connectWithUrl(
                    url = url,
                    token = token,
                    connectOptions = null,
                    roomOptions = null,
                    completionHandler = completion,
                )
            }
            if (roomEpoch != connectionEpoch || room !== lkRoom) throw CancellationException("La sala ya fue reemplazada")
            _connectionState.value = LkConnectionState.CONNECTED
            refreshRoomState()
            requestHandStateSync()
            announcePlatformRepeatedly()
            if (roomEpoch != connectionEpoch || room !== lkRoom) throw CancellationException("La sala ya fue reemplazada")
            startStateRefreshLoop()
            log.d(tag = tag) { "Conectado exitosamente a LiveKit iOS" }
        } catch (error: Throwable) {
            if (roomEpoch == connectionEpoch && room === lkRoom) {
                room = null
                roomDelegate = null
                roomCallbacksJob?.cancel()
                roomCallbacksJob = null
                stopStateRefreshLoop()
                LKBroadcastBridge.stopObserving()
                broadcastTimeoutJob?.cancel()
                broadcastTimeoutJob = null
                broadcastPending = false
                raisedHands.clear()
                platformByIdentity.clear()
                playbackVolumeByIdentity.clear()
                localHandRaised = false
                _participants.value = emptyList()
                _videoTracks.value = emptyList()
                _chatMessages.value = emptyList()
                _mediaState.value = LkMediaState()
                // LiveKit puede cancelar su operación sin cancelar el Job llamador.
                // La sala ya está cerrándose: nunca debe conservar CONNECTING.
                if (error is CancellationException) {
                    _lastDisconnectReason.value = LkDisconnectReason.CLIENT_INITIATED
                    _connectionState.value = LkConnectionState.DISCONNECTED
                } else {
                    _lastDisconnectReason.value = LkDisconnectReason.UNKNOWN
                    _connectionState.value = LkConnectionState.ERROR
                }
            }
            lkRoom.removeAllDelegates()
            lkRoom.disconnectWithCompletionHandler {}
            if (error !is CancellationException) log.e(tag = tag) { "Error conectando a LiveKit iOS: ${error.message}" }
            throw error
        }
    }

    actual suspend fun disconnect(): Unit = withContext(Dispatchers.Main.immediate) {
        roomEpoch += 1
        val disconnectEpoch = roomEpoch
        val lkRoom = room
        // Los delegates pueden llegar al hilo principal después de completar la desconexión.
        room = null
        roomDelegate = null
        roomCallbacksJob?.cancel()
        roomCallbacksJob = null
        stopStateRefreshLoop()
        // El observador Darwin es global al proceso: si no se suelta aqui, sobrevive a la sala
        // y una transmision posterior le llegaria a un manager ya muerto.
        LKBroadcastBridge.stopObserving()
        broadcastTimeoutJob?.cancel()
        broadcastTimeoutJob = null
        broadcastPending = false
        log.d(tag = tag) { "Desconectando de conferencia iOS" }
        try {
            if (lkRoom != null) {
                lkRoom.removeAllDelegates()
                suspendCancellableCoroutine { continuation ->
                    lkRoom.disconnectWithCompletionHandler {
                        if (continuation.isActive) continuation.resume(Unit)
                    }
                }
            }
        } finally {
            if (roomEpoch == disconnectEpoch) {
                room = null
                roomDelegate = null
                raisedHands.clear()
                platformByIdentity.clear()
                playbackVolumeByIdentity.clear()
                localHandRaised = false
                stopStateRefreshLoop()
                _connectionState.value = LkConnectionState.DISCONNECTED
                _participants.value = emptyList()
                _videoTracks.value = emptyList()
                _chatMessages.value = emptyList()
                _mediaState.value = LkMediaState()
            }
        }
    }

    actual suspend fun setMicrophoneEnabled(enabled: Boolean) {
        val lp = room?.localParticipant() ?: return
        awaitPublication { completion ->
            lp.setMicrophoneWithEnabled(
                enabled = enabled,
                captureOptions = null,
                publishOptions = null,
                completionHandler = completion,
            )
        }
        _mediaState.value = _mediaState.value.copy(microphoneEnabled = enabled)
        refreshRoomState()
    }

    actual suspend fun setCameraEnabled(enabled: Boolean) {
        val lp = room?.localParticipant() ?: return
        awaitPublication { completion ->
            lp.setCameraWithEnabled(
                enabled = enabled,
                captureOptions = null,
                publishOptions = null,
                completionHandler = completion,
            )
        }
        _mediaState.value = _mediaState.value.copy(cameraEnabled = enabled)
        refreshRoomState()
    }

    /**
     * Comparte la pantalla COMPLETA del telefono, no solo la ventana de la app.
     *
     * El flujo de iOS no se parece al de Android:
     *  1. Se publica el track de broadcast y el SDK abre el RPSystemBroadcastPickerView.
     *  2. La llamada vuelve YA. Nadie sabe todavia si el usuario va a aceptar.
     *  3. Cuando pulsa "Iniciar transmision", el appex arranca y su LKSampleHandler postea
     *     el Darwin iOS_BroadcastStarted (LKSampleHandler.swift:54).
     *  4. Al parar (boton in-app, pildora roja o Centro de Control) llega
     *     iOS_BroadcastStopped (LKSampleHandler.swift:68).
     *
     * Por eso aqui NO se marca screenShareEnabled sino screenSharePending, y se espera al
     * paso 3. Si nunca llega, el timeout despublica para no dejar un rectangulo negro
     * colgado en la sala.
     */
    actual suspend fun setScreenShareEnabled(enabled: Boolean): Unit = withContext(Dispatchers.Main.immediate) {
        val lkRoom = room ?: return@withContext

        if (!enabled) {
            stopBroadcastScreenShare(lkRoom)
            return@withContext
        }

        if (!LKBroadcastBridge.isConfigured()) {
            throw ScreenShareUnavailableException(
                "Falta RTCAppGroupIdentifier o RTCScreenSharingExtension en el Info.plist, " +
                    "o el App Group no es accesible: la extension de transmision no esta disponible."
            )
        }

        observeBroadcastLifecycle(lkRoom)
        broadcastPending = true
        _mediaState.value = _mediaState.value.copy(screenSharePending = true)

        try {
            awaitNSError { completion ->
                LKBroadcastBridge.setBroadcastScreenShareWithRoom(
                    room = lkRoom as objcnames.classes.Room,
                    enabled = true,
                    fps = BROADCAST_FPS,
                    maxWidth = BROADCAST_WIDTH,
                    maxHeight = BROADCAST_HEIGHT,
                    completion = completion,
                )
            }
        } catch (error: Throwable) {
            stopBroadcastScreenShare(lkRoom)
            throw error
        }

        if (room !== lkRoom) throw CancellationException("La sala ya fue reemplazada")
        armBroadcastTimeout(lkRoom)
        refreshRoomState()
    }

    private fun observeBroadcastLifecycle(lkRoom: Room) {
        LKBroadcastBridge.startObservingWithOnStarted(
            started = {
                launchRoomCallback(lkRoom) {
                    broadcastTimeoutJob?.cancel()
                    broadcastTimeoutJob = null
                    broadcastPending = false
                    _mediaState.value = _mediaState.value.copy(
                        screenShareEnabled = true,
                        screenSharePending = false,
                    )
                    log.d(tag = tag) { "Broadcast iniciado: llegan frames de la pantalla" }
                    refreshRoomState()
                }
            },
            onStopped = {
                // El usuario paro desde la pildora roja o el Centro de Control. Sin esto el
                // boton se quedaria encendido y el track publicado en negro.
                launchRoomCallback(lkRoom) {
                    log.d(tag = tag) { "Broadcast detenido desde el sistema" }
                    stopBroadcastScreenShare(lkRoom)
                }
            },
        )
    }

    private suspend fun stopBroadcastScreenShare(lkRoom: Room) {
        if (room !== lkRoom) return
        broadcastTimeoutJob?.cancel()
        broadcastTimeoutJob = null
        broadcastPending = false
        LKBroadcastBridge.stopObserving()

        // Al despublicar se cierra el socket; el appex lo detecta en su didClose y llama a
        // finishBroadcastWithError (LKSampleHandler.swift:82-93), asi que la transmision del
        // sistema tambien se corta. No hay nada mas que hacer desde la app.
        runCatching {
            awaitNSError { completion ->
                LKBroadcastBridge.setBroadcastScreenShareWithRoom(
                    room = lkRoom as objcnames.classes.Room,
                    enabled = false,
                    fps = BROADCAST_FPS,
                    maxWidth = BROADCAST_WIDTH,
                    maxHeight = BROADCAST_HEIGHT,
                    completion = completion,
                )
            }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            log.w(tag = tag) { "Error despublicando broadcast: ${error.message}" }
        }

        // La espera nativa pudo completar después de abandonar o reemplazar la sala.
        if (room !== lkRoom) return
        _mediaState.value = _mediaState.value.copy(
            screenShareEnabled = false,
            screenSharePending = false,
        )
        refreshRoomState()
    }

    /** Si el usuario cierra la hoja sin transmitir no llega ningun Darwin y el track se
     *  quedaria publicado en negro. */
    private fun armBroadcastTimeout(lkRoom: Room) {
        broadcastTimeoutJob?.cancel()
        broadcastTimeoutJob = launchRoomCallback(lkRoom) {
            delay(BROADCAST_START_TIMEOUT_MS)
            if (room !== lkRoom) return@launchRoomCallback
            if (broadcastPending) {
                // El timeout no debe cancelarse a sí mismo antes del await de despublicación.
                broadcastTimeoutJob = null
                log.w(tag = tag) { "El broadcast no arranco en $BROADCAST_START_TIMEOUT_MS ms" }
                stopBroadcastScreenShare(lkRoom)
            }
        }
    }

    actual suspend fun setHandRaised(raised: Boolean) {
        val lkRoom = room ?: return
        val lp = lkRoom.localParticipant()
        val identity = lp.identity()?.stringValue() ?: return
        val name = (lp.name() ?: identity).replace("\"", "\\\"")
        val now = nowMs()

        localHandRaised = raised
        if (raised) {
            raisedHands[identity] = now
        } else {
            raisedHands.remove(identity)
        }

        val type = if (raised) "hand/raise" else "hand/lower"
        val payload = """{"type":"$type","at":$now,"participantIdentity":"$identity","author":"$name"}"""
        publishData(payload)
        refreshRoomState()
    }

    /**
     * La lista de salidas era fija -- solo altavoz y auricular -- asi que un Bluetooth conectado
     * ni siquiera aparecia en el selector. Ahora se anade cuando iOS expone su puerto HFP.
     */
    actual suspend fun setRemotePlaybackVolume(participantIdentity: String, volumePercent: Int) {
        val participant = room?.remoteParticipants()?.values
            ?.mapNotNull { it as? RemoteParticipant }
            ?.firstOrNull { it.identity()?.stringValue() == participantIdentity }
            ?: return
        val percent = volumePercent.coerceIn(0, 150)
        playbackVolumeByIdentity[participantIdentity] = percent
        applyRemotePlaybackVolume(participant, percent)
        updateParticipants()
    }

    actual suspend fun loadDevices(): LkDevices {
        val session = AVAudioSession.sharedInstance()
        val bluetooth = session.bluetoothHfpPort()
        val speakers = buildList {
            add(LkDevice(SPEAKER_ID, "Speaker"))
            add(LkDevice(EARPIECE_ID, "Earpiece"))
            bluetooth?.let { add(LkDevice(BLUETOOTH_ID, it.portName)) }
        }
        return LkDevices(
            cameras = listOf(
                LkDevice("front", "Front camera"),
                LkDevice("back", "Back camera"),
            ),
            microphones = listOf(LkDevice("default", "Default microphone")),
            speakers = speakers,
            selectedCameraId = "front",
            selectedMicrophoneId = "default",
            selectedSpeakerId = currentSpeakerId(session),
        )
    }

    private companion object {
        // Por defecto ScreenShareCaptureOptions es 1080p/30fps: demasiado ancho de banda y
        // bateria para un movil, y demasiada presion sobre el limite de 50 MB de la appex, que
        // codifica cada frame a JPEG.
        const val BROADCAST_FPS = 15L
        const val BROADCAST_WIDTH = 1280
        const val BROADCAST_HEIGHT = 720
        const val BROADCAST_START_TIMEOUT_MS = 120_000L

        const val SPEAKER_ID = "speaker"
        const val EARPIECE_ID = "earpiece"
        const val BLUETOOTH_ID = "bluetooth"
    }

    actual suspend fun selectCamera(deviceId: String) {
        log.d(tag = tag) { "selectCamera iOS: $deviceId" }
    }

    actual suspend fun selectMicrophone(deviceId: String) {
        log.d(tag = tag) { "selectMicrophone iOS: $deviceId (gestionado por AVAudioSession/LiveKit)" }
    }

    /**
     * Cambia la salida de audio de la conferencia.
     *
     * Antes esto solo escribia un log "gestionado por AVAudioSession/LiveKit", y no lo gestionaba
     * nadie: con unos auriculares Bluetooth conectados el boton de altavoz no hacia nada y la
     * unica forma de sacar el audio del Bluetooth era apagarlo. Es la misma logica que ya usaba
     * la parte de llamadas SIP en IosAudioController.setActiveRoute.
     */
    actual suspend fun selectSpeaker(deviceId: String) {
        val session = AVAudioSession.sharedInstance()
        val ok = runCatching {
            when (deviceId) {
                // Lo que de verdad saca el audio del Bluetooth o del auricular.
                SPEAKER_ID -> session.overrideOutputAudioPort(AVAudioSessionPortOverrideSpeaker, null)

                BLUETOOTH_ID -> {
                    session.overrideOutputAudioPort(AVAudioSessionPortOverrideNone, null)
                    // Sin setPreferredInput iOS puede dejar la ruta en el camino interno aunque
                    // el Bluetooth este disponible.
                    session.bluetoothHfpPort()?.let { session.setPreferredInput(it, null) }
                }

                else -> session.overrideOutputAudioPort(AVAudioSessionPortOverrideNone, null)
            }
        }.isSuccess
        log.d(tag = tag) { "selectSpeaker iOS: $deviceId aplicado=$ok" }
    }

    /** Puerto HFP del Bluetooth, o null si no hay ninguno emparejado y activo. */
    private fun AVAudioSession.bluetoothHfpPort(): AVAudioSessionPortDescription? =
        availableInputs
            ?.mapNotNull { it as? AVAudioSessionPortDescription }
            ?.firstOrNull { it.portType == AVAudioSessionPortBluetoothHFP }

    /** Salida que iOS esta usando ahora mismo, para que el selector no mienta al abrirse. */
    private fun currentSpeakerId(session: AVAudioSession): String {
        val salida = session.currentRoute.outputs
            .mapNotNull { it as? AVAudioSessionPortDescription }
            .firstOrNull()
            ?.portType
        return when (salida) {
            AVAudioSessionPortBluetoothHFP, AVAudioSessionPortBluetoothA2DP -> BLUETOOTH_ID
            AVAudioSessionPortBuiltInReceiver -> EARPIECE_ID
            else -> SPEAKER_ID
        }
    }

    actual suspend fun selectScreenShareSource(deviceId: String) {
        log.d(tag = tag) { "selectScreenShareSource iOS: $deviceId (in-app capture)" }
    }

    actual fun getVideoTrackHandle(participantIdentity: String): LkVideoTrackHandle? =
        _videoTracks.value.firstOrNull {
            it.participantIdentity == participantIdentity && !it.isScreenShare
        }

    actual fun getScreenShareTrackHandle(participantIdentity: String): LkVideoTrackHandle? =
        _videoTracks.value.firstOrNull {
            it.participantIdentity == participantIdentity && it.isScreenShare
        }

    actual suspend fun sendChatMessage(text: String) {
        val lkRoom = room ?: return
        val localIdentity = lkRoom.localParticipant().identity()?.stringValue() ?: ""
        val localName = lkRoom.localParticipant().name() ?: localIdentity
        val safeAuthor = localName.replace("\"", "\\\"")
        val safeText = text.replace("\"", "\\\"")
        val payload = """{"author":"$safeAuthor","message":"$safeText"}"""

        publishData(payload)

        val msg = LkChatMessage(
            id = "local-${nowMs()}",
            senderIdentity = localIdentity,
            senderName = localName,
            text = text,
            timestamp = nowMs(),
            isLocal = true,
            isSystem = false,
        )
        _chatMessages.value = _chatMessages.value + msg
    }

    /** Valida al recibir el delegate y otra vez al ejecutar su corrutina. */
    private fun launchRoomCallback(sourceRoom: Room, action: suspend () -> Unit): Job? {
        if (room !== sourceRoom) return null
        val callbackJob = roomCallbacksJob ?: return null
        return scope.launch(callbackJob) {
            if (room !== sourceRoom || !callbackJob.isActive) return@launch
            action()
        }
    }

    fun onConnectionStateChanged(sourceRoom: Room, state: Long) {
        launchRoomCallback(sourceRoom) {
            _connectionState.value = when (state) {
                ConnectionStateConnecting -> LkConnectionState.CONNECTING
                ConnectionStateReconnecting -> LkConnectionState.RECONNECTING
                ConnectionStateConnected -> LkConnectionState.CONNECTED
                ConnectionStateDisconnected -> LkConnectionState.DISCONNECTED
                else -> _connectionState.value
            }
            if (_connectionState.value == LkConnectionState.CONNECTED) {
                startStateRefreshLoop()
            } else if (_connectionState.value == LkConnectionState.DISCONNECTED || _connectionState.value == LkConnectionState.ERROR) {
                stopStateRefreshLoop()
            }
            refreshRoomState()
        }
    }

    fun onRoomContentChanged(sourceRoom: Room) {
        launchRoomCallback(sourceRoom) { refreshRoomState() }
    }

    /** Un remoto acaba de entrar: re-anunciamos la plataforma para que la reciba. */
    fun onRemoteParticipantConnected(sourceRoom: Room) {
        launchRoomCallback(sourceRoom) {
            announcePlatformRepeatedly()
            if (room !== sourceRoom) return@launchRoomCallback
            refreshRoomState()
        }
    }

    fun onRemoteParticipantDisconnected(sourceRoom: Room, participant: RemoteParticipant?) {
        launchRoomCallback(sourceRoom) {
            participant?.identity()?.stringValue()?.let {
                platformByIdentity.remove(it)
                playbackVolumeByIdentity.remove(it)
            }
            // Los clientes que permanecen en la sala vuelven a anunciar su plataforma;
            // asi el estado de presencia se resincroniza despues de cada salida.
            announcePlatformRepeatedly()
            if (room !== sourceRoom) return@launchRoomCallback
            refreshRoomState()
        }
    }

    fun onRemotePlaybackTrackSubscribed(sourceRoom: Room, participant: RemoteParticipant) {
        launchRoomCallback(sourceRoom) {
            val identity = participant.identity()?.stringValue() ?: return@launchRoomCallback
            playbackVolumeByIdentity[identity]?.let { applyRemotePlaybackVolume(participant, it) }
            if (room !== sourceRoom) return@launchRoomCallback
            refreshRoomState()
        }
    }

    private suspend fun applyRemotePlaybackVolume(participant: RemoteParticipant, percent: Int) {
        val gain = percent.coerceIn(0, 150) / 100.0
        val audioTracks = participant.trackPublications().values.mapNotNull { publicationAny ->
            val publication = publicationAny as? TrackPublication ?: return@mapNotNull null
            if (publication.source() != TrackSourceMicrophone) return@mapNotNull null
            publication.track() as? RemoteAudioTrack
        }
        withContext(Dispatchers.Default) {
            audioTracks.forEach { track ->
                runCatching {
                    // LiveKit publica el volumen como propiedad Swift sin exponer su setter
                    // a Objective-C; se aplica mediante el puente Swift del pod local.
                    LKRemoteAudioTrackVolumeBridge.setRemoteAudioTrackVolume(
                        track = track as objcnames.classes.RemoteAudioTrack,
                        volume = gain,
                    )
                }
            }
        }
    }

    fun onRoomDisconnected(sourceRoom: Room, error: NSError?) {
        launchRoomCallback(sourceRoom) {
            val cancelled = error?.isLiveKitCancellation() == true
            if (error != null && !cancelled) {
                log.w(tag = tag) { "LiveKit iOS desconectado: ${error.localizedDescription} [${error.domain}/${error.code}]" }
            }
            _lastDisconnectReason.value = if (error != null && !cancelled) LkDisconnectReason.UNKNOWN else LkDisconnectReason.CLIENT_INITIATED
            stopStateRefreshLoop()
            _connectionState.value = LkConnectionState.DISCONNECTED
            playbackVolumeByIdentity.clear()
            _participants.value = emptyList()
            _videoTracks.value = emptyList()
        }
    }

    fun onRoomFailed(sourceRoom: Room, error: NSError?) {
        launchRoomCallback(sourceRoom) {
            stopStateRefreshLoop()
            if (error?.isLiveKitCancellation() == true) {
                _lastDisconnectReason.value = LkDisconnectReason.CLIENT_INITIATED
                _connectionState.value = LkConnectionState.DISCONNECTED
            } else {
                log.e(tag = tag) { "LiveKit iOS fallo de conexion: ${error?.localizedDescription} [${error?.domain}/${error?.code}]" }
                _lastDisconnectReason.value = LkDisconnectReason.UNKNOWN
                _connectionState.value = LkConnectionState.ERROR
            }
        }
    }

    fun onDataReceived(sourceRoom: Room, data: NSData, participant: RemoteParticipant?) {
        if (room !== sourceRoom) return
        val text = NSString.create(data = data, encoding = NSUTF8StringEncoding)?.toString() ?: return
        launchRoomCallback(sourceRoom) { handleDataReceived(text, participant) }
    }

    private suspend fun publishData(text: String) {
        val lkRoom = room ?: return
        val data = (NSString.create(string = text) as NSString).dataUsingEncoding(NSUTF8StringEncoding) ?: return
        // DataPublishOptions(reliable = true) no es construible desde
        // Kotlin/Native (su init no esta @objc). Se publica via el puente
        // Swift MCNLiveKitDataBridge, que si puede construirla y llama al SDK
        // — mismo comportamiento que Android, que fuerza DataPublishReliability.RELIABLE.
        //
        // El cast a objcnames.classes.Room es necesario: MCNLiveKitDataBridge
        // y LiveKitClient se cinterop-ean por separado, asi que el header
        // ObjC generado del bridge solo tiene un forward-declare de `Room`
        // (no lo importa), y Kotlin/Native no unifica ese tipo con el
        // cocoapods.LiveKitClient.Room ya conocido — lo ve como un tipo
        // opaco propio. Ambos representan la misma clase ObjC en runtime,
        // asi que el cast es seguro (patron documentado de Kotlin/Native
        // para tipos de otro framework no expuestos en este cinterop).
        awaitNSError { completion ->
            LKDataPublisher.publishReliableWithRoom(
                room = lkRoom as objcnames.classes.Room,
                data = data,
                topic = null,
                completion = completion,
            )
        }
    }

    private fun startStateRefreshLoop() {
        if (stateRefreshJob?.isActive == true) return
        val sourceRoom = room ?: return
        val callbackJob = roomCallbacksJob ?: return
        stateRefreshJob = scope.launch(callbackJob) {
            while (room === sourceRoom && _connectionState.value == LkConnectionState.CONNECTED) {
                refreshRoomState()
                delay(500)
            }
        }
    }

    private fun stopStateRefreshLoop() {
        stateRefreshJob?.cancel()
        stateRefreshJob = null
    }

    private fun refreshRoomState() {
        updateParticipants()
        updateVideoTracks()
    }

    private fun updateParticipants() {
        val lkRoom = room ?: return
        val allParticipants = mutableListOf<LkParticipant>()
        allParticipants.add(lkRoom.localParticipant().toLkParticipant(isLocal = true))
        lkRoom.remoteParticipants().values.forEach { participant ->
            (participant as? RemoteParticipant)?.let {
                allParticipants.add(it.toLkParticipant(isLocal = false))
            }
        }
        _participants.value = allParticipants
    }

    private fun updateVideoTracks() {
        val lkRoom = room ?: return
        val tracks = mutableListOf<LkVideoTrackHandle>()

        fun addTracksFrom(participant: Participant) {
            participant.trackPublications().values.forEach { publicationAny ->
                val publication = publicationAny as? TrackPublication ?: return@forEach
                if (publication.isMuted() || (publication.source() != TrackSourceCamera &&
                    publication.source() != TrackSourceScreenShareVideo)) return@forEach
                val track = publication.track() ?: return@forEach
                val isVideoTrack = track is LocalVideoTrack || track is RemoteVideoTrack
                if (!isVideoTrack) return@forEach

                val identity = participant.identity()?.stringValue() ?: ""
                val sid = publication.sid().stringValue()
                tracks.add(
                    LkVideoTrackHandle(
                        participantIdentity = identity,
                        trackSid = sid,
                        nativeTrack = track,
                        isScreenShare = publication.source() == TrackSourceScreenShareVideo,
                    )
                )
            }
        }

        addTracksFrom(lkRoom.localParticipant())
        lkRoom.remoteParticipants().values.forEach { participant ->
            (participant as? RemoteParticipant)?.let(::addTracksFrom)
        }

        _videoTracks.value = tracks
    }

    private fun Participant.toLkParticipant(isLocal: Boolean): LkParticipant {
        val identityStr = identity()?.stringValue() ?: ""
        val nameStr = name() ?: identityStr
        val sidStr = sid()?.stringValue() ?: ""

        val publications = trackPublications().values.mapNotNull { it as? TrackPublication }
        val hasAudio = publications.any {
            it.source() == TrackSourceMicrophone && !it.isMuted()
        }
        val hasVideo = publications.any {
            it.source() == TrackSourceCamera && !it.isMuted()
        }
        val hasScreenShare = publications.any {
            it.source() == TrackSourceScreenShareVideo && !it.isMuted()
        }
        val videoSid = publications.firstOrNull {
            it.source() == TrackSourceCamera && !it.isMuted()
        }?.sid()?.stringValue()
        val screenSid = publications.firstOrNull {
            it.source() == TrackSourceScreenShareVideo && !it.isMuted()
        }?.sid()?.stringValue()

        return LkParticipant(
            identity = identityStr,
            name = nameStr,
            sid = sidStr,
            isLocal = isLocal,
            isSpeaking = isSpeaking(),
            isAudioEnabled = hasAudio,
            isVideoEnabled = hasVideo,
            isScreenSharing = hasScreenShare,
            isHandRaised = if (isLocal) localHandRaised else raisedHands.containsKey(identityStr),
            handRaisedAt = raisedHands[identityStr],
            videoTrackSid = videoSid,
            screenShareTrackSid = screenSid,
            playbackVolumePercent = playbackVolumeByIdentity[identityStr] ?: 100,
            canAdjustPlaybackVolume = !isLocal,
            platform = if (isLocal) currentPlatformMarker() else platformByIdentity[identityStr],
        )
    }

    private fun handleDataReceived(text: String, participant: RemoteParticipant?) {
        try {
            val jsonObj = Json.parseToJsonElement(text).jsonObject
            val type = jsonObj["type"]?.jsonPrimitive?.contentOrNull
            if (type == "hand/raise" || type == "hand/lower" || type == "hand/sync/request" || type == "hand/sync/state") {
                handleHandDataMessage(jsonObj, participant)
                return
            }

            // Orden de parseo: hand -> platform -> chat (igual que la app Android nativa).
            val platformMarker = parsePlatformDataMessage(text)
            if (platformMarker != null) {
                handlePlatformDataMessage(platformMarker, participant)
                return
            }

            val senderIdentity = participant?.identity()?.stringValue() ?: ""
            if (participant == null) {
                // Diagnóstico: si el SDK entrega el data packet sin participant (payload
                // "broadcast" del servidor), senderIdentity queda "" — no debería
                // filtrarse como eco propio salvo que localIdentity también esté vacío.
                log.w(tag = tag) { "onDataReceived: participant=null, payload=$text" }
            }
            val localIdentity = room?.localParticipant()?.identity()?.stringValue() ?: ""
            if (senderIdentity == localIdentity) return

            val author = jsonObj["author"]?.jsonPrimitive?.contentOrNull
                ?: participant?.name()
                ?: "?"
            val message = jsonObj["message"]?.jsonPrimitive?.contentOrNull ?: return

            val msg = LkChatMessage(
                id = "remote-${nowMs()}",
                senderIdentity = senderIdentity,
                senderName = author,
                text = message,
                timestamp = nowMs(),
                isLocal = false,
                isSystem = false,
            )
            _chatMessages.value = _chatMessages.value + msg
        } catch (error: Throwable) {
            log.w(tag = tag) { "Error parseando data LiveKit iOS: ${error.message}" }
        }
    }

    private fun handleHandDataMessage(jsonObj: JsonObject, participant: RemoteParticipant?) {
        val senderIdentity = participant?.identity()?.stringValue() ?: return
        val localIdentity = room?.localParticipant()?.identity()?.stringValue() ?: ""
        val type = jsonObj["type"]?.jsonPrimitive?.contentOrNull ?: return
        val at = jsonObj["at"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: nowMs()

        when (type) {
            "hand/raise" -> if (senderIdentity != localIdentity) raisedHands[senderIdentity] = at
            "hand/lower" -> {
                val target = jsonObj["target"]?.jsonPrimitive?.contentOrNull
                if (target == localIdentity) {
                    localHandRaised = false
                    raisedHands.remove(localIdentity)
                } else {
                    raisedHands.remove(target ?: senderIdentity)
                }
            }
            "hand/sync/request" -> publishLocalHandState()
            "hand/sync/state" -> {
                val target = jsonObj["participantIdentity"]?.jsonPrimitive?.contentOrNull ?: senderIdentity
                val raised = jsonObj["raised"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) == true
                if (target == localIdentity) {
                    localHandRaised = raised
                }
                if (raised) {
                    raisedHands[target] = at
                } else {
                    raisedHands.remove(target)
                }
            }
        }
        refreshRoomState()
    }

    /**
     * Guarda la plataforma del emisor y, si es su PRIMER marcador, responde con el
     * nuestro (respond-on-receipt): si su mensaje llego, su canal ya puede recibir
     * el nuestro, asi que el intercambio es fiable aunque hayan entrado en momentos
     * distintos. Solo se responde la primera vez para no entrar en ping-pong.
     */
    private fun handlePlatformDataMessage(marker: String, participant: RemoteParticipant?) {
        val senderIdentity = participant?.identity()?.stringValue() ?: return
        val localIdentity = room?.localParticipant()?.identity()?.stringValue() ?: ""
        if (senderIdentity == localIdentity) return

        val isFirstMarker = platformByIdentity.put(senderIdentity, marker) == null
        log.d(tag = tag) { "Plataforma de $senderIdentity: $marker (primera=$isFirstMarker)" }
        if (isFirstMarker) {
            val sourceRoom = room ?: return
            launchRoomCallback(sourceRoom) { announcePlatform() }
        }
        refreshRoomState()
    }

    /** Difunde el marcador de plataforma propio a toda la sala. */
    private suspend fun announcePlatform() {
        // No debe tumbar el flujo que lo invoca si el canal aun no esta listo.
        runCatching { publishData(buildPlatformDataMessagePayload()) }
            .onFailure { error ->
                if (error is CancellationException) throw error
                log.w(tag = tag) { "Fallo anunciando plataforma: ${error.message}" }
            }
    }

    /**
     * El data channel puede no estar listo justo tras conectar, asi que repetimos
     * el anuncio unas pocas veces con intervalo en vez de perderlo.
     */
    private fun announcePlatformRepeatedly() {
        val sourceRoom = room ?: return
        launchRoomCallback(sourceRoom) {
            repeat(PLATFORM_ANNOUNCE_ATTEMPTS) {
                if (room !== sourceRoom || _connectionState.value != LkConnectionState.CONNECTED) return@launchRoomCallback
                announcePlatform()
                delay(PLATFORM_ANNOUNCE_RETRY_INTERVAL_MS)
            }
        }
    }

    private fun requestHandStateSync() {
        val sourceRoom = room ?: return
        launchRoomCallback(sourceRoom) {
            val identity = sourceRoom.localParticipant().identity()?.stringValue() ?: return@launchRoomCallback
            publishData("""{"type":"hand/sync/request","at":${nowMs()},"participantIdentity":"$identity"}""")
            if (room !== sourceRoom) return@launchRoomCallback
            publishLocalHandState()
        }
    }

    private fun publishLocalHandState() {
        val sourceRoom = room ?: return
        launchRoomCallback(sourceRoom) {
            val lp = sourceRoom.localParticipant()
            val identity = lp.identity()?.stringValue() ?: return@launchRoomCallback
            val name = (lp.name() ?: identity).replace("\"", "\\\"")
            val at = raisedHands[identity] ?: nowMs()
            publishData("""{"type":"hand/sync/state","raised":$localHandRaised,"at":$at,"participantIdentity":"$identity","author":"$name"}""")
        }
    }

    private suspend fun awaitNSError(
        block: (completion: (NSError?) -> Unit) -> Unit,
    ) {
        suspendCancellableCoroutine { continuation ->
            block { error ->
                if (!continuation.isActive) return@block
                if (error != null) {
                    continuation.resumeWithException(error.toConferenceException())
                } else {
                    continuation.resume(Unit)
                }
            }
        }
    }

    private suspend fun awaitPublication(
        block: (completion: (LocalTrackPublication?, NSError?) -> Unit) -> Unit,
    ): LocalTrackPublication? = suspendCancellableCoroutine { continuation ->
        block { publication, error ->
            if (!continuation.isActive) return@block
            if (error != null) {
                continuation.resumeWithException(error.toConferenceException())
            } else {
                continuation.resume(publication)
            }
        }
    }

    /** Errors.swift de LiveKit: LiveKitErrorType.cancelled es 100 en este dominio. */
    private fun NSError.isLiveKitCancellation(): Boolean =
        domain == LIVEKIT_ERROR_DOMAIN && code == LIVEKIT_CANCELLED_ERROR_CODE

    private fun NSError.toConferenceException(): Throwable =
        if (isLiveKitCancellation()) {
            CancellationException(localizedDescription)
        } else {
            LiveKitIosException(localizedDescription, domain = domain, code = code)
        }

    private fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()
}

private const val PLATFORM_ANNOUNCE_ATTEMPTS = 4
private const val PLATFORM_ANNOUNCE_RETRY_INTERVAL_MS = 1500L
private const val LIVEKIT_ERROR_DOMAIN = "io.livekit.swift-sdk"
private const val LIVEKIT_CANCELLED_ERROR_CODE = 100L

@OptIn(ExperimentalForeignApi::class)
private class IosRoomDelegate(
    private val manager: ConferenceLiveKitManager,
) : NSObject(), RoomDelegateProtocol {

    
    @ObjCSignatureOverride
    override fun room(room: Room, didUpdateConnectionState: Long, from: Long) {
        manager.onConnectionStateChanged(room, didUpdateConnectionState)
    }

    override fun roomDidConnect(room: Room) {
        manager.onConnectionStateChanged(room, ConnectionStateConnected)
    }

    override fun roomIsReconnecting(room: Room) {
        manager.onConnectionStateChanged(room, ConnectionStateReconnecting)
    }

    override fun roomDidReconnect(room: Room) {
        manager.onConnectionStateChanged(room, ConnectionStateConnected)
    }

    
    @ObjCSignatureOverride
    override fun room(room: Room, didFailToConnectWithError: cocoapods.LiveKitClient.LiveKitError?) {
        manager.onRoomFailed(room, didFailToConnectWithError)
    }

    
    @ObjCSignatureOverride
    override fun room(room: Room, didDisconnectWithError: cocoapods.LiveKitClient.LiveKitError?) {
        manager.onRoomDisconnected(room, didDisconnectWithError)
    }

    
    @ObjCSignatureOverride
    override fun room(room: Room, participantDidConnect: RemoteParticipant) {
        manager.onRemoteParticipantConnected(room)
    }


    @ObjCSignatureOverride
    override fun room(room: Room, participantDidDisconnect: RemoteParticipant) {
        manager.onRemoteParticipantDisconnected(room, participantDidDisconnect)
    }

    
    @ObjCSignatureOverride
    override fun room(room: Room, didUpdateSpeakingParticipants: List<*>) {
        manager.onRoomContentChanged(room)
    }

    
    @ObjCSignatureOverride
    override fun room(room: Room, localParticipant: LocalParticipant, didPublishTrack: LocalTrackPublication) {
        manager.onRoomContentChanged(room)
    }

    
    @ObjCSignatureOverride
    override fun room(room: Room, localParticipant: LocalParticipant, didUnpublishTrack: LocalTrackPublication) {
        manager.onRoomContentChanged(room)
    }

    
    @ObjCSignatureOverride
    override fun room(room: Room, remoteParticipant: RemoteParticipant, didPublishTrack: RemoteTrackPublication) {
        manager.onRoomContentChanged(room)
    }

    
    @ObjCSignatureOverride
    override fun room(room: Room, remoteParticipant: RemoteParticipant, didUnpublishTrack: RemoteTrackPublication) {
        manager.onRoomContentChanged(room)
    }

    
    @ObjCSignatureOverride
    override fun room(room: Room, participant: RemoteParticipant, didSubscribeTrack: RemoteTrackPublication) {
        manager.onRemotePlaybackTrackSubscribed(room, participant)
    }

    
    @ObjCSignatureOverride
    override fun room(room: Room, participant: RemoteParticipant, didUnsubscribeTrack: RemoteTrackPublication) {
        manager.onRoomContentChanged(room)
    }

    
    @ObjCSignatureOverride
    override fun room(room: Room, participant: Participant, trackPublication: TrackPublication, didUpdateIsMuted: Boolean) {
        manager.onRoomContentChanged(room)
    }

    
    @ObjCSignatureOverride
    override fun room(room: Room, participant: RemoteParticipant?, didReceiveData: NSData, forTopic: String) {
        manager.onDataReceived(room, didReceiveData, participant)
    }
}

private class LiveKitIosException(
    message: String,
    val domain: String? = null,
    val code: Long? = null,
) : RuntimeException(
    if (domain != null && code != null) "$message [$domain/$code]" else message,
)

private class ScreenShareUnavailableException(message: String) : RuntimeException(message)
