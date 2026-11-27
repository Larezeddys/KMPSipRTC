package com.eddyslarez.kmpsiprtc.services.conference

import android.app.Application
import com.eddyslarez.kmpsiprtc.platform.log
import io.livekit.android.LiveKit
import io.livekit.android.events.DisconnectReason
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.track.CameraPosition
import io.livekit.android.room.track.DataPublishReliability
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.VideoTrack
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*

actual class ConferenceLiveKitManager actual constructor(@Suppress("UNUSED_PARAMETER") options: ConferenceOptions) {

    private val TAG = "ConferenceLkManager"

    @Volatile
    private var room: Room? = null
    // Connect y disconnect modifican este contador exclusivamente en Main.
    private var roomEpoch = 0L
    private var applicationContext: Application? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var roomEventsJob: Job? = null

    // Estado interno
    private val _participants = MutableStateFlow<List<LkParticipant>>(emptyList())
    actual val participants: StateFlow<List<LkParticipant>> = _participants.asStateFlow()

    private val _connectionState = MutableStateFlow(LkConnectionState.IDLE)
    actual val connectionState: StateFlow<LkConnectionState> = _connectionState.asStateFlow()

    private val _lastDisconnectReason = MutableStateFlow<LkDisconnectReason?>(null)
    actual val lastDisconnectReason: StateFlow<LkDisconnectReason?> = _lastDisconnectReason.asStateFlow()

    private val _mediaState = MutableStateFlow(LkMediaState())
    actual val mediaState: StateFlow<LkMediaState> = _mediaState.asStateFlow()

    private val _videoTracks = MutableStateFlow<List<LkVideoTrackHandle>>(emptyList())
    actual val videoTracks: StateFlow<List<LkVideoTrackHandle>> = _videoTracks.asStateFlow()

    private val _chatMessages = MutableStateFlow<List<LkChatMessage>>(emptyList())
    actual val chatMessages: StateFlow<List<LkChatMessage>> = _chatMessages.asStateFlow()

    private val raisedHands = mutableMapOf<String, Long>()
    private var localHandRaised = false

    // Plataforma anunciada por cada participante remoto (identity -> marcador).
    // Se indexa por identity, no por sid, porque es la clave que usa el resto del
    // manager (updateParticipants, raisedHands, video tracks) y la unica que el
    // sobre DataPacket garantiza en las tres plataformas.
    private val platformByIdentity = mutableMapOf<String, String>()
    private val playbackVolumeByIdentity = mutableMapOf<String, Int>()

    private fun handAttributes(raised: Boolean, at: Long): Map<String, String> {
        return if (raised) {
            mapOf(
                "handRaised" to "true",
                "handRaisedAt" to at.toString()
            )
        } else {
            mapOf(
                "handRaised" to "false",
                "handRaisedAt" to ""
            )
        }
    }

    /**
     * Debe llamarse antes de connect() para proveer el contexto Android.
     */
    fun setApplicationContext(context: Application) {
        applicationContext = context
    }

    actual suspend fun connect(url: String, token: String, participantName: String): Unit = withContext(Dispatchers.Main.immediate) {
        val ctx = applicationContext
            ?: throw IllegalStateException("ApplicationContext no configurado. Llamar setApplicationContext() antes de connect()")

        if (_connectionState.value == LkConnectionState.CONNECTED) {
            log.w(tag = TAG) { "Ya conectado a conferencia" }
            return@withContext
        }

        roomEpoch += 1
        val connectionEpoch = roomEpoch
        _connectionState.value = LkConnectionState.CONNECTING
        log.d(tag = TAG) { "Conectando a LiveKit: $url" }

        var connectingRoom: Room? = null
        try {
            // Crear Room con el SDK oficial
            val lkRoom = LiveKit.create(ctx)
            room = lkRoom
            connectingRoom = lkRoom

            // Observar eventos del room
            collectRoomEvents(lkRoom)

            // Conectar
            lkRoom.connect(
                url = url,
                token = token,
            )

            if (roomEpoch != connectionEpoch || room !== lkRoom) throw CancellationException("La sala ya fue reemplazada")
            _connectionState.value = LkConnectionState.CONNECTED
            log.d(tag = TAG) { "Conectado exitosamente a LiveKit" }

            // Actualizar participantes iniciales
            updateParticipants()
            requestHandStateSync()
            // Anuncio de plataforma: repetido, porque el data-channel puede no estar
            // listo justo tras conectar y un anuncio unico se perderia.
            scope.launch { announcePlatformRepeatedly(lkRoom) }

        } catch (e: Exception) {
            if (roomEpoch == connectionEpoch && room === connectingRoom) {
                room = null
                roomEventsJob?.cancel()
                roomEventsJob = null
                if (e !is CancellationException) _connectionState.value = LkConnectionState.ERROR
            }
            runCatching { connectingRoom?.disconnect() }
            if (e !is CancellationException) log.e(tag = TAG) { "Error conectando a LiveKit: ${e.message}" }
            throw e
        }
    }

    actual suspend fun disconnect(): Unit = withContext(Dispatchers.Main.immediate) {
        roomEpoch += 1
        val disconnectEpoch = roomEpoch
        log.d(tag = TAG) { "Desconectando de conferencia" }
        val disconnectingRoom = room
        // Invalidar antes del SDK impide que sus últimos eventos modifiquen otra sesión.
        room = null
        roomEventsJob?.cancel()
        roomEventsJob = null
        try {
            disconnectingRoom?.disconnect()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log.w(tag = TAG) { "Error en disconnect: ${e.message}" }
        } finally {
            if (roomEpoch == disconnectEpoch) {
                room = null
                _connectionState.value = LkConnectionState.DISCONNECTED
                _participants.value = emptyList()
                _videoTracks.value = emptyList()
                _mediaState.value = LkMediaState()
                raisedHands.clear()
                platformByIdentity.clear()
                playbackVolumeByIdentity.clear()
                localHandRaised = false
            }
        }
    }

    actual suspend fun setMicrophoneEnabled(enabled: Boolean) {
        val lp = room?.localParticipant ?: return
        lp.setMicrophoneEnabled(enabled)
        _mediaState.value = _mediaState.value.copy(microphoneEnabled = enabled)
        updateParticipants()
    }

    actual suspend fun setCameraEnabled(enabled: Boolean) {
        val lp = room?.localParticipant ?: return
        lp.setCameraEnabled(enabled)
        _mediaState.value = _mediaState.value.copy(cameraEnabled = enabled)
        updateParticipants()
        updateVideoTracks()
    }

    actual suspend fun setScreenShareEnabled(enabled: Boolean) {
        val lp = room?.localParticipant ?: return
        if (enabled) {
            val captureData = LkScreenCaptureBridge.pendingMediaProjectionData
            if (captureData == null) {
                log.w(tag = TAG) {
                    "setScreenShareEnabled(true) sin MediaProjection data. " +
                    "El composeApp debe llamar LkScreenCaptureBridge.setPendingMediaProjectionData(intent) primero."
                }
                return
            }
            // LiveKit Android 2.x: el Intent se entrega vía ScreenCaptureParams.
            val params = io.livekit.android.room.track.screencapture.ScreenCaptureParams(
                mediaProjectionPermissionResultData = captureData
            )
            lp.setScreenShareEnabled(true, screenCaptureParams = params)
        } else {
            lp.setScreenShareEnabled(false)
            // El data ya no es válido tras stop — el usuario tendrá que reaceptar el dialog.
            LkScreenCaptureBridge.setPendingMediaProjectionData(null)
        }
        _mediaState.value = _mediaState.value.copy(screenShareEnabled = enabled)
        updateParticipants()
        updateVideoTracks()
    }

    actual suspend fun setHandRaised(raised: Boolean) {
        val lkRoom = room ?: return
        val lp = lkRoom.localParticipant
        val identity = lp.identity?.value ?: return
        val name = (lp.name ?: identity).replace("\"", "\\\"")
        val now = System.currentTimeMillis()

        localHandRaised = raised
        if (raised) {
            raisedHands[identity] = now
        } else {
            raisedHands.remove(identity)
        }

        try {
            lp.updateAttributes(handAttributes(raised, now))
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error actualizando atributos de mano: ${e.message}" }
        }

        val type = if (raised) "hand/raise" else "hand/lower"
        val payload = """{"type":"$type","at":$now,"participantIdentity":"$identity","author":"$name"}""".encodeToByteArray()
        // getOrThrow(): publishData() devuelve Result<Unit> y NO lanza si el canal de
        // datos del publisher no está abierto (p.ej. mic/cámara nunca activados, o la
        // negociación del publisher aún no terminó) — sin esto el fallo quedaba
        // invisible: el estado local se actualizaba igual y parecía "enviado" aunque
        // el resto de participantes nunca recibiera nada.
        val publishResult = runCatching {
            lp.publishData(data = payload, reliability = DataPublishReliability.RELIABLE).getOrThrow()
        }
        publishResult.onFailure { e -> log.e(tag = TAG) { "Error enviando estado de mano: ${e.message}" } }

        // El estado local (badge propio) se refleja igual — ya se actualizó arriba —
        // pero propagamos el fallo para que la UI pueda avisar que no se envió.
        updateParticipants()
        publishResult.getOrThrow()
    }

    actual suspend fun setRemotePlaybackVolume(participantIdentity: String, volumePercent: Int) {
        val lkRoom = room ?: return
        val participant = lkRoom.remoteParticipants.values.firstOrNull {
            it.identity?.value == participantIdentity
        } ?: return
        val percent = volumePercent.coerceIn(0, 150)
        playbackVolumeByIdentity[participantIdentity] = percent
        val gain = percent / 100.0
        val audioTracks = participant.audioTrackPublications.mapNotNull { (_, track) -> track as? RemoteAudioTrack }
        withContext(Dispatchers.IO) {
            audioTracks.forEach { remoteTrack ->
                runCatching { remoteTrack.setVolume(gain) }
                    .onFailure { log.w(tag = TAG) { "Error ajustando volumen remoto: ${it.message}" } }
            }
        }
        updateParticipants()
    }

    actual suspend fun loadDevices(): LkDevices {
        // Enumerar dispositivos via Android APIs
        val cameras = mutableListOf<LkDevice>()
        val microphones = mutableListOf<LkDevice>()
        val speakers = mutableListOf<LkDevice>()

        // Camaras: frontal y trasera
        cameras.add(LkDevice("front", "Camara frontal"))
        cameras.add(LkDevice("back", "Camara trasera"))

        // Mic y salidas. La lista era fija, asi que unos auriculares Bluetooth conectados no
        // aparecian siquiera en el selector. Desde API 31 se pueden enumerar de verdad.
        microphones.add(LkDevice("default", "Microfono por defecto"))
        speakers.add(LkDevice(EARPIECE_ID, "Auricular"))
        speakers.add(LkDevice(SPEAKER_ID, "Altavoz"))

        val audioManager = applicationContext
            ?.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
        if (audioManager != null && android.os.Build.VERSION.SDK_INT >= 31) {
            audioManager.availableCommunicationDevices
                .firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                ?.let { speakers.add(LkDevice(BLUETOOTH_ID, it.productName?.toString() ?: "Bluetooth")) }
            audioManager.availableCommunicationDevices
                .firstOrNull {
                    it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                }
                ?.let { speakers.add(LkDevice(HEADSET_ID, it.productName?.toString() ?: "Auriculares")) }
        }

        return LkDevices(
            cameras = cameras,
            microphones = microphones,
            speakers = speakers,
            selectedCameraId = "front",
            selectedMicrophoneId = "default",
            selectedSpeakerId = currentSpeakerId()
        )
    }

    actual suspend fun selectCamera(deviceId: String) {
        val lp = room?.localParticipant ?: return
        val videoTrack = lp.getTrackPublication(Track.Source.CAMERA)?.track as? LocalVideoTrack ?: return
        val position = if (deviceId == "back") CameraPosition.BACK else CameraPosition.FRONT
        videoTrack.switchCamera(position = position)
    }

    actual suspend fun selectMicrophone(deviceId: String) {
        // LiveKit Android SDK gestiona el microfono automaticamente
        log.d(tag = TAG) { "selectMicrophone: $deviceId (gestionado por SDK)" }
    }

    /**
     * Cambia la salida de audio de la conferencia.
     *
     * Antes solo hacia `isSpeakerphoneOn = useSpeaker`. Esa propiedad esta obsoleta desde API 31
     * y, sobre todo, NO gana a una ruta Bluetooth SCO activa: con unos auriculares conectados el
     * boton de altavoz no movia el audio y habia que apagar el Bluetooth. Desde API 31 la via
     * buena es setCommunicationDevice; por debajo se queda el camino antiguo, que ahi si manda.
     */
    actual suspend fun selectSpeaker(deviceId: String) {
        val ctx = applicationContext ?: return
        val audioManager = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
            ?: return

        if (android.os.Build.VERSION.SDK_INT >= 31) {
            val tipos = when (deviceId) {
                SPEAKER_ID -> intArrayOf(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
                BLUETOOTH_ID -> intArrayOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
                HEADSET_ID -> intArrayOf(
                    android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                )
                else -> intArrayOf(android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
            }
            val destino = audioManager.availableCommunicationDevices
                .firstOrNull { it.type in tipos }
            val ok = destino?.let { audioManager.setCommunicationDevice(it) } ?: false
            if (!ok) {
                // Sin el dispositivo pedido, al menos soltar la ruta forzada para que el sistema
                // vuelva a decidir; quedarse con la anterior seria peor.
                audioManager.clearCommunicationDevice()
            }
            log.d(tag = TAG) { "selectSpeaker: $deviceId -> ${destino?.type} ok=$ok" }
            return
        }

        @Suppress("DEPRECATION")
        run {
            audioManager.isSpeakerphoneOn = deviceId == SPEAKER_ID
            if (deviceId == BLUETOOTH_ID) audioManager.startBluetoothSco() else audioManager.stopBluetoothSco()
        }
        log.d(tag = TAG) { "selectSpeaker (API<31): $deviceId" }
    }

    /** Salida que Android esta usando ahora, para que el selector no mienta al abrirse. */
    private fun currentSpeakerId(): String {
        if (android.os.Build.VERSION.SDK_INT < 31) return SPEAKER_ID
        val audioManager = applicationContext
            ?.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
            ?: return SPEAKER_ID
        return when (audioManager.communicationDevice?.type) {
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> BLUETOOTH_ID
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> HEADSET_ID
            android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> EARPIECE_ID
            else -> SPEAKER_ID
        }
    }

    actual suspend fun selectScreenShareSource(deviceId: String) {
        log.d(tag = TAG) { "selectScreenShareSource: $deviceId (gestionado por SDK)" }
    }

    actual fun getVideoTrackHandle(participantIdentity: String): LkVideoTrackHandle? {
        return _videoTracks.value.firstOrNull {
            it.participantIdentity == participantIdentity && !it.isScreenShare
        }
    }

    actual fun getScreenShareTrackHandle(participantIdentity: String): LkVideoTrackHandle? {
        return _videoTracks.value.firstOrNull {
            it.participantIdentity == participantIdentity && it.isScreenShare
        }
    }

    actual suspend fun sendChatMessage(text: String) {
        val lkRoom = room ?: return
        val localIdentity = lkRoom.localParticipant.identity?.value ?: ""
        val localName = lkRoom.localParticipant.name ?: localIdentity

        val json = """{"author":"$localName","message":"$text"}"""
        val bytes = json.encodeToByteArray()

        try {
            // getOrThrow(): publishData() devuelve Result<Unit> y no lanza por sí solo
            // si el canal de datos del publisher no está abierto todavía. Sin esto el
            // mensaje se agregaba abajo al historial local como "enviado" aunque el
            // otro lado nunca lo recibiera.
            lkRoom.localParticipant.publishData(
                data = bytes,
                reliability = DataPublishReliability.RELIABLE
            ).getOrThrow()

            // Agregar mensaje local al historial
            val msg = LkChatMessage(
                id = "local-${System.currentTimeMillis()}",
                senderIdentity = localIdentity,
                senderName = localName,
                text = text,
                timestamp = System.currentTimeMillis(),
                isLocal = true,
                isSystem = false
            )
            _chatMessages.value = _chatMessages.value + msg
            log.d(tag = TAG) { "Chat enviado: $text" }
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error enviando chat: ${e.message}" }
            throw e
        }
    }

    // ==================== INTERNAL ====================

    private fun DisconnectReason.toLkDisconnectReason(): LkDisconnectReason = when (this) {
        DisconnectReason.CLIENT_INITIATED -> LkDisconnectReason.CLIENT_INITIATED
        DisconnectReason.DUPLICATE_IDENTITY -> LkDisconnectReason.DUPLICATE_IDENTITY
        DisconnectReason.SERVER_SHUTDOWN -> LkDisconnectReason.SERVER_SHUTDOWN
        DisconnectReason.PARTICIPANT_REMOVED -> LkDisconnectReason.PARTICIPANT_REMOVED
        DisconnectReason.ROOM_DELETED -> LkDisconnectReason.ROOM_DELETED
        DisconnectReason.ROOM_CLOSED -> LkDisconnectReason.ROOM_CLOSED
        DisconnectReason.STATE_MISMATCH -> LkDisconnectReason.STATE_MISMATCH
        DisconnectReason.JOIN_FAILURE -> LkDisconnectReason.JOIN_FAILURE
        DisconnectReason.SIGNAL_CLOSE -> LkDisconnectReason.SIGNAL_CLOSE
        DisconnectReason.CONNECTION_TIMEOUT -> LkDisconnectReason.CONNECTION_TIMEOUT
        DisconnectReason.MEDIA_FAILURE -> LkDisconnectReason.MEDIA_FAILURE
        else -> LkDisconnectReason.UNKNOWN
    }

    private fun collectRoomEvents(lkRoom: Room) {
        roomEventsJob?.cancel()
        roomEventsJob = scope.launch {
            lkRoom.events.collect { event ->
                if (room !== lkRoom) return@collect
                when (event) {
                    is RoomEvent.ParticipantConnected -> {
                        log.d(tag = TAG) { "Participante conectado: ${event.participant.identity}" }
                        applyParticipantHandAttributes(event.participant)
                        // El canal de datos puede abrirse después del evento de sala.
                        // Reintenta para que el participante nuevo reciba las plataformas.
                        scope.launch { announcePlatformRepeatedly(lkRoom) }
                        if (room !== lkRoom) return@collect
                        updateParticipants()
                    }
                    is RoomEvent.ParticipantDisconnected -> {
                        log.d(tag = TAG) { "Participante desconectado: ${event.participant.identity}" }
                        event.participant.identity?.value?.let {
                            platformByIdentity.remove(it)
                            playbackVolumeByIdentity.remove(it)
                        }
                        // Los clientes restantes vuelven a anunciarse y reintentan mientras
                        // se propaga el evento de salida al resto de la sala.
                        scope.launch { announcePlatformRepeatedly(lkRoom) }
                        if (room !== lkRoom) return@collect
                        updateParticipants()
                        updateVideoTracks()
                    }
                    is RoomEvent.TrackSubscribed -> {
                        val subscribedIdentity = event.participant.identity?.value
                        val savedPercent = subscribedIdentity?.let(playbackVolumeByIdentity::get)
                        if (savedPercent != null) {
                            val audioTrack = event.track as? RemoteAudioTrack
                            if (audioTrack != null) {
                                launch(Dispatchers.IO) {
                                    if (room !== lkRoom) return@launch
                                    runCatching {
                                        audioTrack.setVolume(savedPercent.coerceIn(0, 150) / 100.0)
                                    }
                                }
                            }
                        }
                        log.d(tag = TAG) { "Track suscrito: ${event.track.sid} de ${event.participant.identity}" }
                        updateParticipants()
                        updateVideoTracks()
                    }
                    is RoomEvent.TrackUnsubscribed -> {
                        log.d(tag = TAG) { "Track desuscrito: ${event.track.sid}" }
                        updateParticipants()
                        updateVideoTracks()
                    }
                    is RoomEvent.TrackPublished -> {
                        log.d(tag = TAG) { "Track publicado: ${event.publication.sid}" }
                        updateParticipants()
                        updateVideoTracks()
                    }
                    is RoomEvent.TrackUnpublished -> {
                        log.d(tag = TAG) { "Track despublicado" }
                        updateParticipants()
                        updateVideoTracks()
                    }
                    is RoomEvent.TrackMuted -> {
                        updateParticipants()
                    updateVideoTracks()
                    }
                    is RoomEvent.TrackUnmuted -> {
                        updateParticipants()
                    updateVideoTracks()
                    }
                    is RoomEvent.ActiveSpeakersChanged -> {
                        updateParticipants()
                    }
                    is RoomEvent.ParticipantAttributesChanged -> {
                        applyParticipantHandAttributes(event.participant)
                        updateParticipants()
                    }
                    is RoomEvent.Reconnecting -> {
                        _connectionState.value = LkConnectionState.RECONNECTING
                    }
                    is RoomEvent.Reconnected -> {
                        _connectionState.value = LkConnectionState.CONNECTED
                    }
                    is RoomEvent.DataReceived -> {
                        handleDataReceived(event.data, event.participant)
                    }
                    is RoomEvent.Disconnected -> {
                        playbackVolumeByIdentity.clear()
                        log.w(tag = TAG) { "Room disconnected: reason=${event.reason} error=${event.error?.message}" }
                        _lastDisconnectReason.value = event.reason.toLkDisconnectReason()
                        _connectionState.value = LkConnectionState.DISCONNECTED
                        _participants.value = emptyList()
                        _videoTracks.value = emptyList()
                    }
                    else -> {}
                }
            }
        }
    }

    private fun handleDataReceived(data: ByteArray, participant: Participant?) {
        try {
            val text = data.decodeToString()
            val jsonObj = Json.parseToJsonElement(text).jsonObject
            val type = jsonObj["type"]?.jsonPrimitive?.contentOrNull
            if (type == "hand/raise" || type == "hand/lower" || type == "hand/sync/request" || type == "hand/sync/state") {
                handleHandDataMessage(jsonObj, participant)
                return
            }

            // Orden de parseo: hand -> platform -> chat (igual que la app Android nativa).
            val platformMarker = data.parsePlatformDataMessage()
            if (platformMarker != null) {
                handlePlatformDataMessage(platformMarker, participant)
                return
            }

            val author = jsonObj["author"]?.jsonPrimitive?.contentOrNull ?: participant?.name ?: "?"
            val message = jsonObj["message"]?.jsonPrimitive?.contentOrNull ?: return

            val senderIdentity = participant?.identity?.value ?: ""
            val localIdentity = room?.localParticipant?.identity?.value ?: ""

            // Ignorar mensajes propios (ya agregados en sendChatMessage)
            if (senderIdentity == localIdentity) return

            val msg = LkChatMessage(
                id = "remote-${System.currentTimeMillis()}",
                senderIdentity = senderIdentity,
                senderName = author,
                text = message,
                timestamp = System.currentTimeMillis(),
                isLocal = false,
                isSystem = false
            )
            _chatMessages.value = _chatMessages.value + msg
            log.d(tag = TAG) { "Chat recibido de $author: $message" }
        } catch (e: Exception) {
            log.w(tag = TAG) { "Error parseando data recibida: ${e.message}" }
        }
    }

    /**
     * Guarda la plataforma del emisor y, si es su PRIMER marcador, responde con el
     * nuestro (respond-on-receipt): si su mensaje llego, su canal ya puede recibir
     * el nuestro, asi que el intercambio es fiable aunque hayan entrado en momentos
     * distintos. Solo se responde la primera vez para no entrar en ping-pong.
     */
    private fun handlePlatformDataMessage(marker: String, participant: Participant?) {
        val senderIdentity = participant?.identity?.value ?: return
        val localIdentity = room?.localParticipant?.identity?.value ?: ""
        if (senderIdentity == localIdentity) return

        val isFirstMarker = platformByIdentity.put(senderIdentity, marker) == null
        log.d(tag = TAG) { "Plataforma de $senderIdentity: $marker (primera=$isFirstMarker)" }
        if (isFirstMarker) {
            room?.let { lkRoom -> scope.launch { announcePlatform(lkRoom) } }
        }
        updateParticipants()
    }

    /** Difunde el marcador de plataforma propio a toda la sala. */
    private suspend fun announcePlatform(activeRoom: Room) {
        runCatching {
            activeRoom.localParticipant.publishData(
                data = buildPlatformDataMessageBytes(),
                reliability = DataPublishReliability.RELIABLE,
            ).getOrThrow()
        }.onFailure { error ->
            if (error is CancellationException) throw error
            log.w(tag = TAG) { "Fallo anunciando plataforma: ${error.message}" }
        }
    }

    /**
     * El data-channel puede no estar listo para enviar en el momento de conectar
     * (negociacion del publisher aun en curso), asi que repetimos el anuncio unas
     * pocas veces con intervalo en vez de perderlo.
     */
    private suspend fun announcePlatformRepeatedly(activeRoom: Room) {
        repeat(PLATFORM_ANNOUNCE_ATTEMPTS) {
            if (room !== activeRoom || _connectionState.value != LkConnectionState.CONNECTED) return
            announcePlatform(activeRoom)
            delay(PLATFORM_ANNOUNCE_RETRY_INTERVAL_MS)
        }
    }

    private fun handleHandDataMessage(jsonObj: JsonObject, participant: Participant?) {
        val senderIdentity = participant?.identity?.value ?: return
        val localIdentity = room?.localParticipant?.identity?.value ?: ""
        val type = jsonObj["type"]?.jsonPrimitive?.contentOrNull ?: return
        val at = jsonObj["at"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: System.currentTimeMillis()

        when (type) {
            "hand/raise" -> {
                if (senderIdentity != localIdentity) {
                    raisedHands[senderIdentity] = at
                }
            }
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

        updateParticipants()
    }

    private suspend fun requestHandStateSync() {
        val identity = room?.localParticipant?.identity?.value ?: return
        publishHandData("""{"type":"hand/sync/request","at":${System.currentTimeMillis()},"participantIdentity":"$identity"}""")
        publishLocalHandState()
    }

    private fun publishLocalHandState() {
        scope.launch {
            val lkRoom = room ?: return@launch
            val identity = lkRoom.localParticipant.identity?.value ?: return@launch
            val name = (lkRoom.localParticipant.name ?: identity).replace("\"", "\\\"")
            val at = raisedHands[identity] ?: System.currentTimeMillis()
            publishHandData("""{"type":"hand/sync/state","raised":$localHandRaised,"at":$at,"participantIdentity":"$identity","author":"$name"}""")
        }
    }

    private suspend fun publishHandData(payload: String) {
        // Best-effort: se usa para sincronizar al conectar; no debe tumbar el
        // flujo de connect() si el canal de datos aún no está listo, pero sí
        // queremos verlo en el log en vez de perderlo en silencio.
        runCatching {
            room?.localParticipant?.publishData(
                data = payload.encodeToByteArray(),
                reliability = DataPublishReliability.RELIABLE
            )?.getOrThrow()
        }.onFailure { e -> log.w(tag = TAG) { "publishHandData falló: ${e.message}" } }
    }

    private fun applyParticipantHandAttributes(participant: Participant) {
        val identity = participant.identity?.value ?: return
        val attrs = participant.attributes
        val raised = attrs["handRaised"]?.equals("true", ignoreCase = true) == true
        val at = attrs["handRaisedAt"]?.toLongOrNull() ?: System.currentTimeMillis()

        if (raised) {
            raisedHands[identity] = at
        } else {
            raisedHands.remove(identity)
        }

        if (identity == room?.localParticipant?.identity?.value) {
            localHandRaised = raised
        }
    }

    private fun updateParticipants() {
        val lkRoom = room ?: return
        val allParticipants = mutableListOf<LkParticipant>()

        // Local participant
        lkRoom.localParticipant.let { lp ->
            allParticipants.add(lp.toLkParticipant(isLocal = true))
        }

        // Remote participants
        lkRoom.remoteParticipants.values.forEach { rp ->
            allParticipants.add(rp.toLkParticipant(isLocal = false))
        }

        _participants.value = allParticipants
    }

    private fun updateVideoTracks() {
        val lkRoom = room ?: return
        val tracks = mutableListOf<LkVideoTrackHandle>()

        fun addTracksFrom(participant: Participant) {
            participant.trackPublications.values.forEach { pub ->
                val track = pub.track
                if (track is VideoTrack && track.enabled && !pub.muted &&
                    (pub.source == Track.Source.CAMERA || pub.source == Track.Source.SCREEN_SHARE)) {
                    val isScreen = pub.source == Track.Source.SCREEN_SHARE
                    tracks.add(
                        LkVideoTrackHandle(
                            participantIdentity = participant.identity?.value ?: "",
                            trackSid = pub.sid,
                            nativeTrack = lkRoom to track,
                            isScreenShare = isScreen,
                        )
                    )
                }
            }
        }

        addTracksFrom(lkRoom.localParticipant)
        lkRoom.remoteParticipants.values.forEach { addTracksFrom(it) }

        _videoTracks.value = tracks
    }

    private fun Participant.toLkParticipant(isLocal: Boolean): LkParticipant {
        val identityStr = identity?.value ?: ""
        val nameStr = name ?: identityStr
        val sidStr = sid.value

        val hasAudio = trackPublications.values.any {
            it.source == Track.Source.MICROPHONE && it.track?.enabled == true && !it.muted
        }
        val hasVideo = trackPublications.values.any {
            it.source == Track.Source.CAMERA && it.track is VideoTrack && it.track?.enabled == true && !it.muted
        }
        val hasScreenShare = trackPublications.values.any {
            it.source == Track.Source.SCREEN_SHARE && it.track is VideoTrack && it.track?.enabled == true && !it.muted
        }
        val videoSid = trackPublications.values.firstOrNull {
            it.source == Track.Source.CAMERA && it.track is VideoTrack && it.track?.enabled == true && !it.muted
        }?.sid
        val screenSid = trackPublications.values.firstOrNull {
            it.source == Track.Source.SCREEN_SHARE && it.track is VideoTrack && it.track?.enabled == true && !it.muted
        }?.sid

        return LkParticipant(
            identity = identityStr,
            name = nameStr,
            sid = sidStr,
            isLocal = isLocal,
            isSpeaking = isSpeaking,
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

    companion object {
        // Ids de salida de audio, compartidos por loadDevices/selectSpeaker.
        const val SPEAKER_ID = "speaker"
        const val EARPIECE_ID = "earpiece"
        const val BLUETOOTH_ID = "bluetooth"
        const val HEADSET_ID = "headset"

        private const val PLATFORM_ANNOUNCE_ATTEMPTS = 4
        private const val PLATFORM_ANNOUNCE_RETRY_INTERVAL_MS = 1500L
    }
}
