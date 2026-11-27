package com.eddyslarez.kmpsiprtc.services.conference

import com.eddyslarez.kmpsiprtc.data.models.AudioDevice
import com.eddyslarez.kmpsiprtc.data.models.IceServerInfo
import com.eddyslarez.kmpsiprtc.data.models.SdpType
import com.eddyslarez.kmpsiprtc.data.models.WebRtcConnectionState
import com.eddyslarez.kmpsiprtc.platform.log
import com.eddyslarez.kmpsiprtc.services.audio.DesktopAudioLifecycle
import com.eddyslarez.kmpsiprtc.services.audio.DesktopAudioLog
import com.eddyslarez.kmpsiprtc.services.screencapture.DesktopScreenCaptureSupport
import com.eddyslarez.kmpsiprtc.services.screencapture.PortalScreenCastSession
import com.eddyslarez.kmpsiprtc.services.screencapture.ScreenShareUnavailableException
import com.eddyslarez.kmpsiprtc.services.webrtc.LocalTrackIds
import com.eddyslarez.kmpsiprtc.services.webrtc.PORTAL_SOURCE_ID
import com.eddyslarez.kmpsiprtc.services.livekit.*
import com.eddyslarez.kmpsiprtc.services.webrtc.DesktopWebRtcManager
import com.eddyslarez.kmpsiprtc.services.webrtc.WebRtcEventListener
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Implementacion Desktop de ConferenceLiveKitManager usando signaling custom + webrtc-java.
 *
 * Reutiliza LiveKitSignalingClient y LiveKitProto existentes de la SIP lib para la
 * comunicacion WebSocket con el servidor LiveKit, y WebRtcManager para los PeerConnections.
 *
 * Flujo:
 * 1. connect(url, token) → LiveKitSignalingClient conecta WebSocket
 * 2. Recibe JoinResponse → configura publisher y subscriber PeerConnections
 * 3. Publica audio (y opcionalmente video) via publisher
 * 4. Suscribe tracks remotos via subscriber
 * 5. Mapea participantes y tracks a modelos de conference
 */
actual class ConferenceLiveKitManager actual constructor(private val options: ConferenceOptions) {

    private val TAG = "ConferenceLkDesktop"
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    // Signaling (reutiliza implementacion existente)
    private val signalingClient = LiveKitSignalingClient()

    // WebRTC PeerConnections
    private var publisherWebRtc: DesktopWebRtcManager? = null
    @Volatile private var subscriberWebRtc: DesktopWebRtcManager? = null
    // Factoría y módulo de audio que sobreviven a una reconexión, con la conexión ya cerrada.
    private val parkedPublisher = ParkedAudioModule<DesktopWebRtcManager> { it.dispose() }
    private val parkedSubscriber = ParkedAudioModule<DesktopWebRtcManager> { it.dispose() }

    @Volatile private var joinResponse: LiveKitJoinResponse? = null
    private var localIdentity: String = ""
    private var localName: String = ""
    @Volatile private var subscriberReady = false
    private val pendingOffers = ConcurrentLinkedQueue<String>()
    private val subscriberOfferMutex = Mutex()
    private val publisherSdpMutex = Mutex()
    private val rtcLifecycleMutex = Mutex()
    private val pendingPublisherTrickles = ConcurrentLinkedQueue<LiveKitTrickle>()
    private val pendingSubscriberTrickles = ConcurrentLinkedQueue<LiveKitTrickle>()
    @Volatile private var publisherIceReady = false
    @Volatile private var subscriberIceReady = false
    private var selectedScreenShareSourceId: String? = null
    private var selectedCameraId: String? = null
    private var selectedMicrophoneId: String? = null

    /**
     * Serializa TODO lo que toca el mute del micro.
     *
     * Sin esto hay una carrera real, no teorica: onTrackPublished llega por la corrutina que lee
     * el WebSocket (Dispatchers.Default) mientras setMicrophoneEnabled corre en el hilo de la
     * interfaz, y ambos hacen leer-decidir-enviar-escribir sobre los mismos campos. Como se entra
     * a la sala en mute (LkMediaState.microphoneEnabled arranca en false), la primera accion del
     * usuario casi siempre es des-mutear, y justo cae en esa ventana: si el envio tardio gana,
     * el SFU se queda con muted=true, la interfaz local muestra el micro abierto, y el guardia de
     * redundancia impide corregirlo hasta pulsar el boton dos veces.
     *
     * El candado tiene que cubrir tambien el envio, no solo los campos: sendMuteTrack suspende, y
     * si se suelta antes se vuelve a colar otra intencion en medio.
     */
    private val micMuteMutex = Mutex()

    /** cid que mandamos en el AddTrackRequest de audio; sirve para casar el TrackPublished. */
    @Volatile
    private var localAudioCid: String? = null

    /** SID que asigna el SFU al track de audio local. Sin el no hay MuteTrackRequest posible. */
    @Volatile
    private var localAudioTrackSid: String? = null

    /** Ultimo valor que el servidor conoce, para no repetir mensajes identicos. */
    @Volatile
    private var serverKnownMicMuted: Boolean? = null

    /** Sids de PARTICIPANTE que el SFU marca como hablando (livekit.SpeakerInfo). */
    private val activeSpeakerSids = ConcurrentHashMap.newKeySet<String>()
    private var selectedSpeakerId: String? = null

    // Reconexión automática ante caídas inesperadas de la señalización o del publicador (ver
    // startReconnection). El servidor a veces cierra el WebSocket sin que haya un error visible
    // del lado del cliente; en vez de expulsar al usuario al catálogo, se reintenta con el mismo
    // url/token según ConferenceReconnectPolicy. Los intentos se cuentan desde la primera caída
    // hasta volver a CONNECTED.
    @Volatile private var lastConnectUrl: String? = null
    @Volatile private var lastConnectToken: String? = null
    private var reconnectAttempts = 0
    private var reconnectStartedAtMs = 0L
    private val reconnectPolicy = ConferenceReconnectPolicy()
    private val reconnecting = AtomicBoolean(false)
    @Volatile private var reconnectJob: Job? = null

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

    private val jsonParser = Json { ignoreUnknownKeys = true }

    // Tracking de participantes remotos (del signaling)
    private val remoteParticipants = ConcurrentHashMap<String, LkParticipant>()
    private val raisedHands = ConcurrentHashMap<String, Long>()
    private val remoteMediaLock = Any()
    private val remoteVideoRegistry = DesktopRemoteVideoRegistry()
    private var localHandRaised = false

    // Plataforma anunciada por cada participante remoto (identity -> marcador).
    // Se indexa por identity porque es lo unico que el sobre DataPacket del SFU
    // garantiza: el sid del emisor no viaja en el paquete de datos.
    private val platformByIdentity = ConcurrentHashMap<String, String>()

    // Volumen local por identity durante la sesión; sobrevive a reconexiones y se borra al salir.
    private val playbackVolumes = ConcurrentHashMap<String, Int>()
    private val remoteAudioSidsByIdentity = ConcurrentHashMap<String, Set<String>>()
    private val audioGainLock = Any()
    private val audioGains = HashMap<String, DesktopRemoteAudioGain>()
    // Bajo audioGainLock: desde que se sueltan las ganancias hasta el subscriber nuevo, sus pistas
    // pueden ser de un PeerConnection que se está cerrando.
    @Volatile private var remoteAudioClosing = false

    @OptIn(ExperimentalTime::class)
    private fun currentTimeMs(): Long = Clock.System.now().toEpochMilliseconds()

    /**
     * Mapea el valor numerico crudo del campo protobuf
     * `livekit.DisconnectReason` (leido tal cual del varint del wire, sin
     * generar clases protobuf completas) al enum compartido de dominio.
     */
    private fun Int.toLkDisconnectReason(): LkDisconnectReason = when (this) {
        1 -> LkDisconnectReason.CLIENT_INITIATED
        2 -> LkDisconnectReason.DUPLICATE_IDENTITY
        3 -> LkDisconnectReason.SERVER_SHUTDOWN
        4 -> LkDisconnectReason.PARTICIPANT_REMOVED
        5 -> LkDisconnectReason.ROOM_DELETED
        6 -> LkDisconnectReason.STATE_MISMATCH
        7 -> LkDisconnectReason.JOIN_FAILURE
        9 -> LkDisconnectReason.SIGNAL_CLOSE
        10 -> LkDisconnectReason.ROOM_CLOSED
        14 -> LkDisconnectReason.CONNECTION_TIMEOUT
        15 -> LkDisconnectReason.MEDIA_FAILURE
        else -> LkDisconnectReason.UNKNOWN
    }

    actual suspend fun connect(url: String, token: String, participantName: String) {
        if (_connectionState.value == LkConnectionState.CONNECTED) {
            log.w(tag = TAG) { "Ya conectado a conferencia" }
            return
        }

        reconnectJob?.cancel()
        reconnectAttempts = 0
        lastConnectUrl = url
        lastConnectToken = token
        _connectionState.value = LkConnectionState.CONNECTING
        localName = participantName
        log.d(tag = TAG) { "Conectando a LiveKit Desktop: $url" }

        try {
            connectSignaling(url, token, participantName)
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error conectando Desktop: ${e.message}" }
            _connectionState.value = LkConnectionState.ERROR
            cleanup()
            throw e
        }
    }

    /**
     * Abre la señalización y espera el JoinResponse. Falla en cuanto el WebSocket no conecta o se
     * cierra, sin agotar los 15 s: la reconexión cuenta con eso para reintentar a tiempo.
     */
    private suspend fun connectSignaling(url: String, token: String, participantName: String) {
        setupSignalingListener()

        // Conectar WebSocket (el URL ya tiene el token)
        signalingClient.connect(url, token)

        withTimeout(15_000) {
            while (joinResponse == null) {
                when (val signaling = signalingClient.connectionState.value) {
                    is LiveKitConnectionState.Error,
                    LiveKitConnectionState.Disconnected -> {
                        log.w(tag = TAG) { "Señalización caída antes del JoinResponse: $signaling" }
                        throw SignalingClosedException()
                    }
                    else -> delay(50)
                }
            }
        }

        // NO marcar CONNECTED aquí — solo el handshake de signaling terminó.
        // El estado pasa a CONNECTED cuando el publisher PeerConnection llegue a
        // WebRtcConnectionState.CONNECTED (ver listener en setupPublisher).
        localIdentity = joinResponse?.participantIdentity ?: participantName
        if (localName.isEmpty()) localName = joinResponse?.participantName ?: participantName
        log.d(tag = TAG) { "Signaling listo (Identity: $localIdentity, name: $localName). Esperando publisher RTC..." }

        rebuildParticipantList()
    }

    private fun isCurrentSession(url: String, token: String): Boolean =
        lastConnectUrl == url && lastConnectToken == token

    /**
     * Rehace la entrada a la sala tras perder la señalización o el publicador, con el mismo
     * url/token. Las conexiones se cierran; con `keepAudioOnReconnect` factoría y módulo de audio se
     * aparcan para el intento siguiente ([ParkedAudioModule]). Solo corre un bucle a la vez;
     * [disconnect] lo cancela.
     */
    private fun startReconnection(reason: String) {
        val url = lastConnectUrl
        val token = lastConnectToken
        if (url == null || token == null) return
        if (!reconnecting.compareAndSet(false, true)) return
        if (reconnectAttempts == 0) reconnectStartedAtMs = currentTimeMs()
        val name = localName
        reconnectJob = scope.launch {
            var cancelled = false
            try {
                reconnectLoop(url, token, name, reason)
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } finally {
                reconnecting.set(false)
                val stillWanted = !cancelled && isCurrentSession(url, token) &&
                    _connectionState.value == LkConnectionState.RECONNECTING && !signalingClient.isConnected()
                if (stillWanted) startReconnection("señalización caída durante la reconexión")
            }
        }
    }

    private suspend fun reconnectLoop(url: String, token: String, name: String, reason: String) {
        _connectionState.value = LkConnectionState.RECONNECTING
        closeSignalingQuietly()
        cleanup(keepAudio = options.keepAudioOnReconnect)
        _participants.value = emptyList()
        _videoTracks.value = emptyList()
        while (true) {
            val attempt = reconnectAttempts + 1
            val wait = reconnectPolicy.delayBeforeAttempt(attempt, currentTimeMs() - reconnectStartedAtMs) ?: break
            reconnectAttempts = attempt
            log.w(tag = TAG) { "Reconexión automática $attempt ($reason) en $wait ms…" }
            delay(wait)
            if (!isCurrentSession(url, token)) return
            try {
                connectSignaling(url, token, name)
                if (!signalingClient.isConnected()) throw IllegalStateException("WebSocket cerrado tras el JoinResponse")
                log.w(tag = TAG) { "Reconexión automática $attempt: señalización recuperada" }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.w(tag = TAG) { "Reconexión automática $attempt falló: ${e.message}" }
                closeSignalingQuietly()
                // El intento pudo llegar al JoinResponse y crear gestores: se aparcan (o se liberan sin
                // conservar el audio) y se olvida ese JoinResponse, o el siguiente intento lo daría por suyo.
                cleanup(keepAudio = options.keepAudioOnReconnect)
                if (!isCurrentSession(url, token)) return
            }
        }
        log.e(tag = TAG) { "Reconexión agotada tras $reconnectAttempts intentos: se sale de la sala" }
        _lastDisconnectReason.value = LkDisconnectReason.SIGNAL_CLOSE
        cleanup()
        reconnectAttempts = 0
        _connectionState.value = LkConnectionState.DISCONNECTED
        _participants.value = emptyList()
        _videoTracks.value = emptyList()
        _mediaState.value = LkMediaState()
    }

    private suspend fun closeSignalingQuietly() {
        try {
            signalingClient.disconnect()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(tag = TAG) { "Error cerrando la señalización: ${e.message}" }
        }
    }

    actual suspend fun disconnect() {
        log.d(tag = TAG) { "Desconectando de conferencia Desktop" }
        // IMPORTANTE: el estado se marca DISCONNECTED *antes* de cerrar el WebSocket.
        // signalingClient.disconnect() dispara el mismo callback onDisconnected() que
        // usamos para detectar una caída de red inesperada; ese handler decide si fue
        // un corte accidental mirando si _connectionState seguía en CONNECTED/CONNECTING.
        // Si lo dejamos para después (como estaba antes), un simple "colgar" del usuario
        // se confundía con una pérdida de conexión real y lo devolvía al catálogo con
        // un error "se perdió la conexión" que no correspondía.
        _connectionState.value = LkConnectionState.DISCONNECTED
        // Salida intencional: no debe disparar un reintento automático de reconexión.
        lastConnectUrl = null
        lastConnectToken = null
        reconnectJob?.cancel()
        reconnectAttempts = 0
        try {
            signalingClient.disconnect()
        } catch (e: Exception) {
            log.w(tag = TAG) { "Error en disconnect signaling: ${e.message}" }
        }
        cleanup()
        playbackVolumes.clear()
        _participants.value = emptyList()
        _videoTracks.value = emptyList()
        _chatMessages.value = emptyList()
        _mediaState.value = LkMediaState()
        // cleanup() ya resetea raisedHands, joinResponse, subscriberReady, pendingOffers, etc.
        // Conservamos selectedCameraId / selectedMicrophoneId / selectedSpeakerId /
        // selectedScreenShareSourceId para que la próxima conferencia respete las prefs.
    }

    actual suspend fun setMicrophoneEnabled(enabled: Boolean) {
        publisherWebRtc?.setMuted(!enabled)  // corta el audio local
        _mediaState.value = _mediaState.value.copy(microphoneEnabled = enabled)
        rebuildParticipantList()
        // Sin esto el resto de la sala no se entera nunca: setMuted es una operacion local de
        // WebRTC, el RTP sigue fluyendo en silencio y el SFU no cambia el estado del track.
        // Android e iOS lo hacen por dentro del SDK oficial; con el cliente escrito a mano hay
        // que emitirlo explicitamente.
        syncMicMuteToServer()
    }

    /** Publica al SFU el estado de mute del micro. Ver [micMuteMutex]. */
    private suspend fun syncMicMuteToServer() = micMuteMutex.withLock { sendMicMuteLocked() }

    /**
     * Requiere [micMuteMutex] tomado.
     *
     * No recibe el valor por parametro a proposito: lo relee de [_mediaState] aqui dentro, que es
     * la unica fuente de verdad. Pasarlo por parametro permitiria que una corrutina enviase una
     * intencion ya caducada por encima de otra mas nueva.
     */
    private suspend fun sendMicMuteLocked() {
        val sid = localAudioTrackSid
        if (sid.isNullOrEmpty()) {
            // No se guarda como pendiente: al publicar el track se vuelve a entrar aqui y se
            // lee el estado de entonces, que es el bueno. Un SID inexistente el SFU lo tira.
            log.d(tag = TAG) { "Mute aplazado: el track de audio aun no esta publicado" }
            return
        }
        val muted = !_mediaState.value.microphoneEnabled
        if (serverKnownMicMuted == muted) return
        try {
            if (signalingClient.sendMuteTrack(sid, muted)) {
                serverKnownMicMuted = muted
                log.d(tag = TAG) { "MuteTrackRequest enviado: sid=$sid muted=$muted" }
            } else {
                // No salio (reconectando). No se apunta: si se apuntara, el guardia de
                // deduplicacion daria este valor por sabido y no se reintentaria nunca.
                log.w(tag = TAG) { "MuteTrackRequest NO enviado (sin socket): sid=$sid muted=$muted" }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // serverKnownMicMuted no se toca: al no cuadrar con el estado local, el proximo
            // cambio o la republicacion del track lo reintentan solos.
            log.w(tag = TAG) { "Error enviando MuteTrackRequest: ${e.message}" }
        }
    }

    actual suspend fun setCameraEnabled(enabled: Boolean) {
        val pub = publisherWebRtc
        if (pub == null) {
            log.w(tag = TAG) { "setCameraEnabled: publisher no inicializado" }
            return
        }

        if (enabled) {
            // Resolver dispositivo de cámara: el persistido, si existe; si no, la primera.
            val availableDevices = try { pub.enumerateVideoDevices() } catch (_: Exception) { emptyList() }
            val targetDevice = selectedCameraId
                ?.let { id -> availableDevices.firstOrNull { it.name == id } }
                ?: availableDevices.firstOrNull()
            if (targetDevice == null && availableDevices.isEmpty()) {
                log.w(tag = TAG) { "No hay cámaras disponibles en el sistema" }
                return
            }
            log.d(tag = TAG) { "Activando cámara: ${targetDevice?.name ?: "(default)"}" }

            // Agregar video track y publicar
            val videoTrack = if (targetDevice != null) pub.addLocalVideoTrack(targetDevice) else pub.addLocalVideoTrack()
            if (videoTrack == null) {
                log.w(tag = TAG) { "No se pudo activar la cámara (addLocalVideoTrack devolvió null)" }
                return
            }
            selectedCameraId = targetDevice?.name ?: selectedCameraId

            // Notificar a LiveKit que vamos a publicar un video track
            // El cid TIENE que ser el id real del track del SDP: ver LocalTrackIds.
            val cid = LocalTrackIds.VIDEO
            signalingClient.sendAddTrack(
                cid = cid,
                name = "camera",
                trackType = LiveKitTrackType.VIDEO.value,
                source = LiveKitTrackSource.CAMERA.value
            )

            // Renegociar SDP para incluir el video track
            renegotiatePublisher(pub)
            log.d(tag = TAG) { "Cámara activada, offer renegociado" }

            // Actualizar video tracks
            val handle = LkVideoTrackHandle(
                participantIdentity = localIdentity,
                trackSid = cid,
                nativeTrack = videoTrack,
                isScreenShare = false
            )
            _videoTracks.update { tracks ->
                tracks.filterNot { it.participantIdentity == localIdentity && !it.isScreenShare } + handle
            }
        } else {
            pub.removeLocalVideoTrack()
            _videoTracks.update { tracks -> tracks.filterNot {
                it.participantIdentity == localIdentity && !it.isScreenShare
            } }

            // Renegociar para remover el video
            try {
                renegotiatePublisher(pub)
            } catch (e: Exception) {
                log.w(tag = TAG) { "Error renegociando sin video: ${e.message}" }
            }
            log.d(tag = TAG) { "Cámara desactivada" }
        }

        _mediaState.value = _mediaState.value.copy(cameraEnabled = enabled)
        rebuildParticipantList()
    }

    actual suspend fun setScreenShareEnabled(enabled: Boolean) {
        val pub = publisherWebRtc
        if (pub == null) {
            log.w(tag = TAG) { "setScreenShareEnabled: publisher no inicializado" }
            return
        }

        if (enabled) {
            // Si no hay fuente persistida, intentar usar la primera disponible.
            val sourceId = selectedScreenShareSourceId ?: run {
                try {
                    val sources = pub.enumerateScreenShareSources()
                    sources.firstOrNull()?.first?.also { selectedScreenShareSourceId = it }
                } catch (e: Exception) {
                    log.w(tag = TAG) { "Error enumerando screen sources: ${e.message}" }
                    null
                }
            }
            log.d(tag = TAG) { "Activando screen share: source=${sourceId ?: "(default)"}" }

            // Cualquier fallo tiene que propagarse: si esto retorna en silencio, el
            // usuario aprieta el botón y no pasa nada ni ve un motivo.
            val screenTrack = try {
                pub.getLocalScreenShareTrack() ?: pub.addLocalScreenShareTrack(sourceId)
            } catch (e: Throwable) {
                _mediaState.value = _mediaState.value.copy(screenShareEnabled = false)
                rebuildParticipantList()
                throw e
            }
            if (screenTrack == null) {
                _mediaState.value = _mediaState.value.copy(screenShareEnabled = false)
                rebuildParticipantList()
                throw ScreenShareUnavailableException(
                    DesktopScreenCaptureSupport.unavailableReason()
                        ?: "No se pudo iniciar la captura de pantalla"
                )
            }

            // El cid TIENE que ser el id real del track del SDP: ver LocalTrackIds.
            val cid = LocalTrackIds.SCREEN
            signalingClient.sendAddTrack(
                cid = cid,
                name = "screen",
                trackType = LiveKitTrackType.VIDEO.value,
                source = LiveKitTrackSource.SCREEN_SHARE.value
            )

            renegotiatePublisher(pub)

            val handle = LkVideoTrackHandle(
                participantIdentity = localIdentity,
                trackSid = cid,
                nativeTrack = screenTrack,
                isScreenShare = true
            )
            _videoTracks.update { tracks -> tracks.filterNot {
                it.participantIdentity == localIdentity && it.isScreenShare
            } + handle }

            log.d(tag = TAG) { "Screen share Desktop activado, offer renegociado" }
        } else {
            pub.removeLocalScreenShareTrack()
            _videoTracks.update { tracks -> tracks.filterNot {
                it.participantIdentity == localIdentity && it.isScreenShare
            } }

            try {
                renegotiatePublisher(pub)
            } catch (e: Exception) {
                log.w(tag = TAG) { "Error renegociando sin screen share: ${e.message}" }
            }
            log.d(tag = TAG) { "Screen share Desktop desactivado" }
        }

        _mediaState.value = _mediaState.value.copy(screenShareEnabled = enabled)
        rebuildParticipantList()
    }

    /**
     * Fuera de la sala el módulo de audio que enumera solo vive mientras enumera: uno guardado
     * desde el vestíbulo seguiría vivo horas, con su contexto de PulseAudio y su sondeo de
     * dispositivos, y el publicador nacería con un grafo de dispositivos viejo.
     */
    actual suspend fun loadDevices(): LkDevices = withContext(Dispatchers.IO) {
        rtcLifecycleMutex.withLock {
            val existing = publisherWebRtc
            val webRtc = existing ?: DesktopWebRtcManager(owner = "conference-devices").also { it.initialize() }
            try {
                enumerateDevices(webRtc)
            } finally {
                if (existing == null) webRtc.dispose()
            }
        }
    }

    private fun enumerateDevices(webRtc: DesktopWebRtcManager): LkDevices {
        val cameras = mutableListOf<LkDevice>()
        val microphones = mutableListOf<LkDevice>()
        val speakers = mutableListOf<LkDevice>()
        val screenShareSources = mutableListOf<LkDevice>()

        try {
            val (inputs, outputs) = webRtc.getAllAudioDevices()

            // Heurística de clasificación: JavaSound expone muchos mixers como
            // duales (target + source lines), lo que hace que el mismo dispositivo
            // físico aparezca en ambas listas. Forzamos por nombre.
            fun nameSuggestsMic(n: String): Boolean {
                val lower = n.lowercase()
                return listOf("micrófono", "microfono", "microphone", "captur",
                    "input", "mic ", "mic(").any { lower.contains(it) }
            }
            fun nameSuggestsSpeaker(n: String): Boolean {
                val lower = n.lowercase()
                return listOf("altavoc", "altavoz", "speaker", "headphone",
                    "audífon", "audifon", "output", "playback").any { lower.contains(it) }
            }

            val seenMics = mutableSetOf<String>()
            val seenSpeakers = mutableSetOf<String>()
            microphones.add(LkDevice("default", "Sistema por defecto"))
            speakers.add(LkDevice("default", "Sistema por defecto"))
            seenMics.add("default")
            seenSpeakers.add("default")

            // 1) Inputs declarados: incluir solo si suenan a mic, excluir si son speakers.
            inputs.forEach { d ->
                val n = d.name
                if (nameSuggestsSpeaker(n) && !nameSuggestsMic(n)) return@forEach
                val label = linuxAudioDeviceLabel(n, isInput = true) ?: return@forEach
                if (seenMics.add(n)) microphones.add(LkDevice(n, label))
            }
            // 2) Outputs declarados: incluir solo si suenan a speaker, excluir si son mics.
            outputs.forEach { d ->
                val n = d.name
                if (nameSuggestsMic(n) && !nameSuggestsSpeaker(n)) return@forEach
                val label = linuxAudioDeviceLabel(n, isInput = false) ?: return@forEach
                if (seenSpeakers.add(n)) speakers.add(LkDevice(n, label))
            }
        } catch (e: Exception) {
            log.w(tag = TAG) { "Error enumerando dispositivos: ${e.message}" }
            microphones.add(LkDevice("default", "Sistema por defecto"))
            speakers.add(LkDevice("default", "Sistema por defecto"))
        }

        // Enumerar cámaras vía webrtc-java. Usamos `webRtc` (que es el publisher si
        // existe, o un manager temporal). Las cámaras se enumeran a nivel de
        // PeerConnectionFactory — no requieren publisher establecido.
        try {
            val videoDevices = webRtc.enumerateVideoDevices()
            val seenCams = mutableSetOf<String>()
            videoDevices.forEach { d ->
                // Dedupe: webrtc-java a veces devuelve la misma cámara dos veces
                // (driver físico + virtual) — colapsamos por nombre.
                if (seenCams.add(d.name)) {
                    cameras.add(LkDevice(d.name, d.name))
                }
            }
        } catch (e: Exception) {
            log.w(tag = TAG) { "Error enumerando cámaras: ${e.message}" }
        }
        if (cameras.isEmpty()) {
            cameras.add(LkDevice("none", "Sin cámara"))
        }

        try {
            webRtc.enumerateScreenShareSources().forEach { (id, name) ->
                screenShareSources.add(LkDevice(id, name))
            }
        } catch (e: Exception) {
            log.w(tag = TAG) { "Error enumerando pantallas: ${e.message}" }
        }

        return LkDevices(
            cameras = cameras,
            microphones = microphones,
            speakers = speakers,
            screenShareSources = screenShareSources,
            selectedCameraId = selectedCameraId
                ?: cameras.firstOrNull { it.id != "none" }?.id
                ?: cameras.firstOrNull()?.id,
            selectedMicrophoneId = selectedMicrophoneId
                ?: webRtc.getPinnedInputDevice()?.name?.takeIf { pinned -> microphones.any { it.id == pinned } }
                ?: microphones.firstOrNull()?.id,
            selectedSpeakerId = selectedSpeakerId ?: speakers.firstOrNull()?.id,
            selectedScreenShareSourceId = selectedScreenShareSourceId ?: screenShareSources.firstOrNull()?.id,
        )
    }

    private fun linuxAudioDeviceLabel(rawName: String, isInput: Boolean): String? {
        val lower = rawName.lowercase()
        if (!isInput && (lower.contains("nvidia") || lower.contains("hdmi"))) return null
        if (lower.contains("alsa_playback") || lower == "default") return null

        val base = rawName
            .replace(Regex("\\s*\\[(plug)?hw:[^]]+]", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^Port\\s+", RegexOption.IGNORE_CASE), "")
            .replace("Microsoft®", "Microsoft")
            .trim()

        return when {
            lower.contains("pch") -> "Audio interno"
            base.equals("device", ignoreCase = true) -> if (isInput) "Micrófono del sistema" else "Salida del sistema"
            base.isBlank() -> null
            else -> base
        }
    }
    actual suspend fun selectCamera(deviceId: String) {
        log.d(tag = TAG) { "selectCamera: $deviceId" }
        selectedCameraId = deviceId
        // Si la cámara está activa, re-aplicar (toggle off+on) para que tome efecto.
        // setCameraEnabled(true) usará el selectedCameraId persistido.
        if (_mediaState.value.cameraEnabled) {
            setCameraEnabled(false)
            delay(400)  // Esperar al SDP del 'off' antes de enviar el 'on'
            setCameraEnabled(true)
        }
    }

    actual suspend fun selectMicrophone(deviceId: String) {
        log.d(tag = TAG) { "selectMicrophone: $deviceId" }
        selectedMicrophoneId = deviceId
        if (deviceId == "default") {
            publisherWebRtc?.useSystemDefaultInput()
            return
        }
        val ok = publisherWebRtc?.selectAudioInputDeviceByName(deviceId) ?: false
        if (!ok) log.w(tag = TAG) { "selectMicrophone falló para: $deviceId" }
    }

    actual suspend fun selectSpeaker(deviceId: String) {
        log.d(tag = TAG) { "selectSpeaker: $deviceId" }
        selectedSpeakerId = deviceId
        if (deviceId == "default") {
            subscriberWebRtc?.useSystemDefaultOutput()
            publisherWebRtc?.useSystemDefaultOutput()
            return
        }
        // Aplicar a ambos PCs por si la salida se enruta por cualquiera de ellos.
        val okSub = subscriberWebRtc?.selectAudioOutputDeviceByName(deviceId) ?: false
        val okPub = publisherWebRtc?.selectAudioOutputDeviceByName(deviceId) ?: false
        if (!okSub && !okPub) log.w(tag = TAG) { "selectSpeaker falló para: $deviceId" }
    }

    private fun applyConferenceSpeaker(manager: DesktopWebRtcManager) {
        when (val speaker = selectedSpeakerId) {
            null -> Unit
            "default" -> manager.useSystemDefaultOutput()
            else -> manager.selectAudioOutputDeviceByName(speaker)
        }
    }

    actual suspend fun selectScreenShareSource(deviceId: String) {
        // Con el portal no hay lista propia: volver a elegir significa descartar el
        // token guardado para que el escritorio muestre de nuevo su selector.
        if (deviceId == PORTAL_SOURCE_ID) {
            PortalScreenCastSession.clearRestoreToken()
        }
        log.d(tag = TAG) { "selectScreenShareSource: $deviceId" }
        selectedScreenShareSourceId = deviceId
        if (_mediaState.value.screenShareEnabled) {
            // Damos tiempo a que la renegociación SDP del 'off' se procese ANTES
            // de iniciar la del 'on'. Sin este delay el SFU recibe dos offers
            // pisándose y nada termina publicado correctamente.
            setScreenShareEnabled(false)
            delay(400)
            setScreenShareEnabled(true)
        }
    }

    actual suspend fun setHandRaised(raised: Boolean) {
        if (_connectionState.value != LkConnectionState.CONNECTED) return
        val now = currentTimeMs()
        localHandRaised = raised
        if (raised) {
            raisedHands[localIdentity] = now
        } else {
            raisedHands.remove(localIdentity)
        }

        val safeName = localName.replace("\"", "\\\"")
        publishDataPacket(
            """{"type":"${if (raised) "hand/raise" else "hand/lower"}","at":$now,"participantIdentity":"$localIdentity","author":"$safeName"}"""
        )
        rebuildParticipantList()
        log.d(tag = TAG) { if (raised) "Mano levantada" else "Mano bajada" }
    }

    actual suspend fun setRemotePlaybackVolume(participantIdentity: String, volumePercent: Int) {
        if (participantIdentity.isBlank() || participantIdentity == localIdentity) return
        val percent = volumePercent.coerceIn(0, MAX_PLAYBACK_VOLUME_PERCENT)
        if (percent == DEFAULT_PLAYBACK_VOLUME_PERCENT) {
            playbackVolumes.remove(participantIdentity)
        } else {
            playbackVolumes[participantIdentity] = percent
        }
        // Abrir la línea de JavaSound puede bloquear; no debe hacerlo el hilo de la UI.
        withContext(Dispatchers.IO) { applyRemotePlaybackVolumes() }
        rebuildParticipantList()
    }

    private fun applyRemotePlaybackVolumes() {
        val sub = subscriberWebRtc ?: return
        synchronized(audioGainLock) {
            if (remoteAudioClosing || subscriberWebRtc !== sub) return
            val tracks = runCatching { sub.remoteAudioTracks() }.getOrNull().orEmpty()
            val present = mutableSetOf<String>()
            tracks.forEach { track ->
                val trackId = runCatching { track.id }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@forEach
                present += trackId
                val identity = remoteAudioSidsByIdentity.entries.firstOrNull { trackId in it.value }?.key
                val percent = identity?.let { playbackVolumes[it] } ?: DEFAULT_PLAYBACK_VOLUME_PERCENT
                val gain = audioGains[trackId]
                if (gain == null && percent == DEFAULT_PLAYBACK_VOLUME_PERCENT) return@forEach
                (gain ?: DesktopRemoteAudioGain(track).also { audioGains[trackId] = it }).setPercent(percent)
            }
            val gone = audioGains.keys.filterNot { it in present }
            gone.forEach { trackId -> audioGains.remove(trackId)?.release() }
        }
    }

    private fun releaseRemoteAudioGains() {
        synchronized(audioGainLock) {
            remoteAudioClosing = true
            audioGains.values.forEach { it.release() }
            audioGains.clear()
        }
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

    // ==================== SIGNALING ====================

    private fun setupSignalingListener() {
        signalingClient.listener = object : LiveKitSignalingListener {

            override fun onJoinResponse(jr: LiveKitJoinResponse) {
                localIdentity = jr.participantIdentity
                if (localName.isEmpty()) localName = jr.participantName
                // El roster debe estar disponible ANTES de que lleguen callbacks nativos.
                synchronized(remoteMediaLock) {
                    jr.otherParticipants.forEach { updateRemoteParticipant(it) }
                }
                joinResponse = jr
                rebuildParticipantList()
                log.d(tag = TAG) { "JoinResponse: room=${jr.room?.name}, identity=${jr.participantIdentity}" }
                scope.launch {
                    try {
                        setupPublisher()
                    } catch (e: Exception) {
                        log.e(tag = TAG) { "Error configurando publisher: ${e.message}" }
                        if (_connectionState.value == LkConnectionState.RECONNECTING && lastConnectUrl != null) {
                            startReconnection("fallo al preparar las conexiones")
                        } else {
                            _connectionState.value = LkConnectionState.ERROR
                        }
                    }
                }
            }

            override fun onAnswer(sdp: LiveKitSessionDescription) {
                scope.launch {
                    publisherSdpMutex.withLock {
                        val publisher = publisherWebRtc ?: return@withLock
                        try {
                            publisher.setRemoteDescription(sdp.sdp, SdpType.ANSWER)
                            publisherIceReady = true
                            flushPendingTrickles(isPublisher = true, target = publisher)
                        } catch (e: Exception) {
                            log.e(tag = TAG) { "Error aplicando answer: ${e.message}" }
                        }
                    }
                }
            }

            override fun onOffer(sdp: LiveKitSessionDescription) {
                // Encolar en el hilo del signaling conserva el orden de llegada,
                // aunque Dispatchers.Default ejecute los jobs en otro orden.
                pendingOffers.add(sdp.sdp)
                scope.launch {
                    try {
                        drainSubscriberOffers()
                    } catch (e: Exception) {
                        log.e(tag = TAG) { "Error configurando subscriber: ${e.message}" }
                    }
                }
            }

            override fun onTrickle(trickle: LiveKitTrickle) {
                scope.launch {
                    val isPublisher = trickle.target == LiveKitSignalTarget.PUBLISHER.value
                    val mutex = if (isPublisher) publisherSdpMutex else subscriberOfferMutex
                    mutex.withLock {
                        if (joinResponse == null) return@withLock
                        val target = if (isPublisher) publisherWebRtc else subscriberWebRtc
                        val ready = if (isPublisher) publisherIceReady else subscriberIceReady
                        if (target == null || !ready) {
                            val queue = if (isPublisher) pendingPublisherTrickles else pendingSubscriberTrickles
                            queue.add(trickle)
                            return@withLock
                        }
                        applyTrickle(target, trickle)
                    }
                }
            }

            override fun onParticipantUpdate(update: LiveKitParticipantUpdate) {
                log.d(tag = TAG) { "ParticipantUpdate: ${update.participants.size} participants" }
                synchronized(remoteMediaLock) {
                    update.participants.forEach { info ->
                        if (info.identity == localIdentity) return@forEach
                        val wasParticipantPresent = remoteParticipants.containsKey(info.identity)
                        updateRemoteParticipant(info)
                        if (info.state != 3 && !wasParticipantPresent) {
                            publishLocalHandState()
                            // Un participante acaba de entrar: cada miembro anuncia
                            // su plataforma varias veces mientras abre su data channel.
                            announcePlatformRepeatedly()
                        } else if (info.state == 3 && wasParticipantPresent) {
                            // Un participante salio: se reanuncia la presencia restante
                            // y se reintenta mientras se propaga el cambio de sala.
                            announcePlatformRepeatedly()
                        }
                    }
                    publishRemoteVideoHandles()
                }
                rebuildParticipantList()
            }

            override fun onTrackPublished(published: LiveKitTrackPublished) {
                log.d(tag = TAG) { "Track publicado: cid=${published.cid} sid=${published.trackSid}" }

                // El SID del audio local es el unico identificador que acepta MuteTrackRequest.
                // El SFU devuelve el cid que mandamos, asi que sirve para casarlos. La comparacion
                // es estricta: por aqui pasan tambien la camara y la pantalla compartida, y
                // aceptar un cid vacio dejaria que cualquiera de ellas se llevase el sid del audio.
                val esAudioLocal = published.trackSid.isNotEmpty() &&
                        localAudioCid != null && published.cid == localAudioCid
                if (esAudioLocal) {
                    scope.launch {
                        micMuteMutex.withLock {
                            if (localAudioTrackSid.isNullOrEmpty()) {
                                localAudioTrackSid = published.trackSid
                                sendMicMuteLocked()
                            }
                        }
                    }
                }
                // Fallback: el callback de cambio de estado del publisher PC no siempre
                // se dispara en webrtc-java/JVM. Cuando el SFU confirma la publicación
                // del primer track significa que el handshake completo (SDP + ICE +
                // signaling) está estable. Lo usamos como señal definitiva de CONNECTED.
                if (_connectionState.value != LkConnectionState.CONNECTED) {
                    _connectionState.value = LkConnectionState.CONNECTED
                    reconnectAttempts = 0
                    log.d(tag = TAG) { "Marcando CONNECTED por TrackPublished (fallback)" }
                    requestHandStateSyncRepeatedly()
                    announcePlatformRepeatedly()
                }
            }

            override fun onRemoteMute(trackSid: String, muted: Boolean) {
                // Un moderador nos silencia. Hay que obedecer y reflejarlo, pero SIN contestar
                // con otro MuteTrackRequest: se actualiza serverKnownMicMuted a lo que el
                // servidor ya sabe, que ademas evita el rebote.
                if (trackSid.isEmpty() || trackSid != localAudioTrackSid) {
                    log.d(tag = TAG) { "Mute del servidor para un track que no es el nuestro: $trackSid" }
                    return
                }
                log.d(tag = TAG) { "El servidor nos silencia: muted=$muted" }
                scope.launch {
                    micMuteMutex.withLock {
                        serverKnownMicMuted = muted
                        publisherWebRtc?.setMuted(muted)
                        _mediaState.value = _mediaState.value.copy(microphoneEnabled = !muted)
                    }
                    rebuildParticipantList()
                }
            }

            override fun onSpeakersChanged(speakers: List<LiveKitSpeakerInfo>) {
                // Es un delta: el SFU manda solo los que cambiaron, con su flag active.
                var cambio = false
                speakers.forEach { s ->
                    if (s.sid.isEmpty()) return@forEach
                    cambio = if (s.active) activeSpeakerSids.add(s.sid)
                             else activeSpeakerSids.remove(s.sid)
                }
                if (cambio) rebuildParticipantList()
            }

            override fun onLeave(canReconnect: Boolean, reason: Int) {
                val mappedReason = reason.toLkDisconnectReason()
                log.w(tag = TAG) { "Leave recibido: canReconnect=$canReconnect, reason=$reason ($mappedReason)" }
                if (canReconnect && _connectionState.value != LkConnectionState.DISCONNECTED) {
                    startReconnection("leave del servidor con canReconnect")
                    return
                }
                _lastDisconnectReason.value = mappedReason
                // Sin esto el cierre del WebSocket que sigue al Leave se toma por una caída y reconecta.
                lastConnectUrl = null
                lastConnectToken = null
                reconnectJob?.cancel()
                scope.launch {
                    cleanup()
                    _connectionState.value = LkConnectionState.DISCONNECTED
                    _participants.value = emptyList()
                }
            }

            override fun onDisconnected() {
                log.w(tag = TAG) { "Signaling onDisconnected — WebSocket cayó" }
                // Si estábamos en sesión activa, el WebSocket murió por su cuenta
                // (no fue un disconnect intencional desde la app, ya que disconnect()
                // pone el estado a DISCONNECTED ANTES de cerrar el socket). Antes del
                // JoinResponse el fallo lo gestiona connect().
                val current = _connectionState.value
                val inSession = current == LkConnectionState.CONNECTED ||
                    current == LkConnectionState.RECONNECTING ||
                    (current == LkConnectionState.CONNECTING && joinResponse != null)
                if (inSession) startReconnection("caída de señalización")
            }

            override fun onError(error: Exception) {
                log.e(tag = TAG) { "Error signaling: ${error.message}" }
                // No cambiar a ERROR automaticamente — dejar que el usuario vea el error
                // pero mantener la conexion activa si es posible
            }
        }
    }

    private suspend fun setupPublisher() = rtcLifecycleMutex.withLock {
        if (publisherWebRtc != null || subscriberWebRtc != null) return@withLock
        // Un JoinResponse que llega mientras se sale de la sala no debe crear módulos que ya nadie libera.
        if (joinResponse == null || lastConnectUrl == null) return@withLock
        log.d(tag = TAG) { "Inicializando publisher + subscriber WebRTC" }

        // CRÍTICO: extraer ICE servers (STUN + TURN con credenciales) del JoinResponse.
        // Sin TURN, los clientes detrás de NAT estricta / CGNAT / VPN nunca consiguen
        // establecer el peer connection — el SFU los expulsa como
        // PEER_CONNECTION_DISCONNECTED tras ~20s sin que ICE complete.
        val iceServersTriples: List<IceServerInfo> =
            joinResponse?.iceServers?.map { srv ->
                IceServerInfo(
                    urls = srv.urls,
                    username = srv.username.ifBlank { null },
                    credential = srv.credential.ifBlank { null },
                )
            } ?: emptyList()
        log.d(tag = TAG) {
            "ICE servers del JoinResponse: ${iceServersTriples.size} entries — " +
            iceServersTriples.joinToString { it.urls.joinToString(",") }
        }

        DesktopAudioLifecycle.snapshot("conference-open")
        // 1. Crear subscriber PRIMERO (el offer puede llegar durante setupPublisher)
        val reusedSubscriber = parkedSubscriber.take()
        val sub = reusedSubscriber ?: DesktopWebRtcManager(owner = "conference-sub", sendsAudio = false)
        if (reusedSubscriber != null) DesktopAudioLog.lifecycle("conference subscriber audio module reused after reconnection")
        subscriberWebRtc = sub
        synchronized(audioGainLock) { remoteAudioClosing = false }
        subscriberIceReady = false
        sub.initialize()
        sub.applySharedAudioSelection()
        applyConferenceSpeaker(sub)
        if (iceServersTriples.isNotEmpty()) sub.setIceServers(iceServersTriples)
        sub.setListener(object : WebRtcEventListener {
            override fun onIceCandidate(candidate: String, sdpMid: String, sdpMLineIndex: Int) {
                scope.launch {
                    val json = """{"candidate":"$candidate","sdpMid":"$sdpMid","sdpMLineIndex":$sdpMLineIndex}"""
                    signalingClient.sendTrickle(json, LiveKitSignalTarget.SUBSCRIBER.value)
                }
            }
            override fun onConnectionStateChange(state: WebRtcConnectionState) {
                log.d(tag = TAG) { "Subscriber state: $state" }
            }
            override fun onRemoteAudioTrack() {
                log.d(tag = TAG) { "Audio remoto recibido via subscriber" }
                if (playbackVolumes.isNotEmpty()) scope.launch { applyRemotePlaybackVolumes() }
            }
            override fun onAudioDeviceChanged(device: AudioDevice?) {}
        })
        // Forzar creacion del PeerConnection del subscriber con un offer dummy
        // para que esté listo cuando llegue el offer real
        // Registrar listener para Data Channel (chat messages del SFU)
        sub.setDataChannelMessageListener { bytes ->
            synchronized(remoteMediaLock) {
                if (subscriberWebRtc === sub) handleDataChannelMessage(bytes)
            }
        }

        // Conservar MSID/MID y retirar receptores: el SID lo asigna el SFU.
        sub.setRemoteVideoTrackListeners(
            added = { videoTrack, streamIds, mid ->
                synchronized(remoteMediaLock) {
                    if (subscriberWebRtc === sub) {
                        remoteVideoRegistry.added(videoTrack, streamIds, mid)
                        publishRemoteVideoHandles()
                    }
                }
            },
            removed = { nativeId ->
                synchronized(remoteMediaLock) {
                    if (subscriberWebRtc === sub) {
                        remoteVideoRegistry.removed(nativeId)
                        publishRemoteVideoHandles()
                    }
                }
            },
        )

        subscriberReady = true
        log.d(tag = TAG) { "Subscriber WebRTC listo (con data channel y video listeners)" }

        // Procesar offers que llegaron antes de que el subscriber estuviera listo
        drainSubscriberOffers()

        // 2. Crear publisher
        val reusedPublisher = parkedPublisher.take()
        val pub = reusedPublisher ?: DesktopWebRtcManager(owner = "conference-pub")
        if (reusedPublisher != null) DesktopAudioLog.lifecycle("conference publisher audio module reused after reconnection")
        pub.initialize()
        publisherWebRtc = pub
        publisherIceReady = false
        pub.applySharedAudioSelection()
        when (val mic = selectedMicrophoneId) {
            null -> Unit
            "default" -> pub.useSystemDefaultInput()
            else -> if (!pub.selectAudioInputDeviceByName(mic)) {
                log.w(tag = TAG) { "Micrófono elegido en la sala no disponible; se usa el del sistema" }
            }
        }
        applyConferenceSpeaker(pub)
        DesktopAudioLog.info(
            "conference publisher ready: micEnabled=${_mediaState.value.microphoneEnabled} pinnedInput=" +
                (pub.getPinnedInputDevice()?.let { DesktopAudioLog.describe(it.name, it.descriptor) } ?: "no (system default)")
        )
        // ICE servers también para publisher — DEBE estar antes de createOffer.
        if (iceServersTriples.isNotEmpty()) pub.setIceServers(iceServersTriples)
        pub.setAudioEnabled(true)
        // No un `true` literal: cleanup() no resetea _mediaState y la reconexion automatica
        // vuelve a pasar por aqui. Con el literal se anunciaba muted=false y acto seguido se
        // deshabilitaba el track, o sea entrar mudo y aparecer con el micro abierto.
        pub.setMuted(!_mediaState.value.microphoneEnabled)

        // Crear data channel ANTES de createOffer para que se incluya en el SDP
        pub.createPublisherDataChannel()

        pub.setListener(object : WebRtcEventListener {
            override fun onIceCandidate(candidate: String, sdpMid: String, sdpMLineIndex: Int) {
                scope.launch {
                    val json = """{"candidate":"$candidate","sdpMid":"$sdpMid","sdpMLineIndex":$sdpMLineIndex}"""
                    signalingClient.sendTrickle(json, LiveKitSignalTarget.PUBLISHER.value)
                }
            }
            override fun onConnectionStateChange(state: WebRtcConnectionState) {
                log.d(tag = TAG) { "Publisher state: $state" }
                when (state) {
                    WebRtcConnectionState.CONNECTED -> {
                        if (_connectionState.value != LkConnectionState.CONNECTED) {
                            _connectionState.value = LkConnectionState.CONNECTED
                            reconnectAttempts = 0
                            log.d(tag = TAG) { "Publisher RTC CONNECTED — sala lista" }
                            requestHandStateSyncRepeatedly()
                            announcePlatformRepeatedly()
                        }
                    }
                    WebRtcConnectionState.FAILED -> {
                        if (lastConnectUrl != null && _connectionState.value != LkConnectionState.DISCONNECTED) {
                            log.e(tag = TAG) { "Publisher RTC FAILED — se rehace la entrada a la sala" }
                            startReconnection("publicador FAILED")
                        } else {
                            log.e(tag = TAG) { "Publisher RTC FAILED — marcando ERROR" }
                            _connectionState.value = LkConnectionState.ERROR
                        }
                    }
                    // NO actuamos en DISCONNECTED/CLOSED: durante renegociaciones (al añadir
                    // cámara o screen share) el publisher pasa por estados transitorios y
                    // marcar RECONNECTING/ERROR aquí expulsa al usuario de la sala sin
                    // motivo. La señal real de pérdida de conexión es signalingClient.disconnect
                    // (manejado en onLeave/onDisconnected) o el estado FAILED.
                    else -> { /* mantener estado actual */ }
                }
            }
            override fun onRemoteAudioTrack() {}
            override fun onAudioDeviceChanged(device: AudioDevice?) {}
        })

        // Solicitar publicar audio
        // Todo el bloque bajo el candado: sendAddTrack suspende, y entre el calculo de
        // initialMuted y la escritura de serverKnownMicMuted cabe un setMicrophoneEnabled.
        micMuteMutex.withLock {
            // El cid TIENE que ser el id real del track del SDP, no uno inventado: LiveKit
            // correlaciona el AddTrackRequest con el track del SDP por ese identificador. Con un
            // cid inventado el SFU se quedaba con un track pendiente sin medios y el sid que nos
            // devolvia no correspondia al RTP real, asi que el mute no lo veia nadie.
            val cid = LocalTrackIds.AUDIO
            localAudioCid = cid
            localAudioTrackSid = null
            val initialMuted = !_mediaState.value.microphoneEnabled
            signalingClient.sendAddTrack(
                cid = cid,
                name = "microphone",
                trackType = LiveKitTrackType.AUDIO.value,
                source = LiveKitTrackSource.MICROPHONE.value,
                muted = initialMuted,
            )
            // Solo si sendAddTrack no lanzo: si no, el guardia de redundancia suprimiria el
            // primer mute de verdad. Se deja en null a proposito cuando no hay confirmacion: el
            // servidor todavia no ha dicho nada del track, asi que cualquier suposicion aqui
            // podria suprimir el primer mute real del usuario.
            serverKnownMicMuted = null
        }

        renegotiatePublisher(pub)
        log.d(tag = TAG) { "Publisher offer enviado" }
    }

    private suspend fun drainSubscriberOffers() = subscriberOfferMutex.withLock {
        while (subscriberReady) {
            val offerSdp = pendingOffers.poll() ?: break
            processSubscriberOffer(offerSdp)
        }
    }

    private suspend fun processSubscriberOffer(offerSdp: String) {
        val sub = subscriberWebRtc ?: run {
            log.e(tag = TAG) { "subscriberWebRtc es null en processSubscriberOffer" }
            return
        }
        log.d(tag = TAG) { "Procesando subscriber offer" }
        // createAnswer() internamente hace setRemoteDescription + createAnswer + setLocalDescription
        // NO llamar setRemoteDescription por separado (causa doble set y falla)
        synchronized(remoteMediaLock) {
            if (subscriberWebRtc !== sub) return
            remoteVideoRegistry.updateOffer(offerSdp)
            publishRemoteVideoHandles()
        }
        subscriberIceReady = false
        val answer = sub.createAnswer(offerSdp)
        if (subscriberWebRtc !== sub) return
        subscriberIceReady = true
        flushPendingTrickles(isPublisher = false, target = sub)
        // Una nueva publicación puede reutilizar el MID sin otro callback nativo.
        val receivers = sub.remoteVideoReceivers()
        synchronized(remoteMediaLock) {
            if (subscriberWebRtc !== sub) return
            receivers.forEach { (track, mid) -> remoteVideoRegistry.added(track, emptyList(), mid) }
            publishRemoteVideoHandles()
        }
        signalingClient.sendAnswer(answer)
        log.d(tag = TAG) { "Subscriber answer enviado" }
    }

    /**
     * Si el participante tiene publicado un track de esa fuente y NO esta silenciado.
     *
     * Es asi como se entera un cliente del mute ajeno: el SFU marca TrackInfo.muted y sigue
     * reenviando el RTP. Antes esto era un `true` fijo y en Desktop nadie aparecia nunca mudo.
     * Sin track publicado devuelve false, igual que hace el SDK oficial de Android.
     */
    private fun List<LiveKitTrackInfo>.hasActive(source: LiveKitTrackSource): Boolean =
        any { it.source == source.value && !it.muted }

    /** Debe ejecutarse con remoteMediaLock tomado. */
    private fun updateRemoteParticipant(info: LiveKitParticipantInfo) {
        if (info.identity.isEmpty() || info.identity == localIdentity) return
        val previous = remoteParticipants[info.identity]
        // Un Leave antiguo no puede borrar una reconexión con el mismo identity.
        if (info.state == 3 && previous?.sid != info.sid) return
        remoteVideoRegistry.updateParticipant(info)
        if (info.state == 3) {
            remoteParticipants.remove(info.identity)
            raisedHands.remove(info.identity)
            platformByIdentity.remove(info.identity)
            remoteAudioSidsByIdentity.remove(info.identity)
            return
        }
        val audioSids = info.tracks.filter { it.type == LiveKitTrackType.AUDIO.value && it.sid.isNotEmpty() }
            .map { it.sid }.toSet()
        if (remoteAudioSidsByIdentity.put(info.identity, audioSids) != audioSids && playbackVolumes.isNotEmpty()) {
            scope.launch { applyRemotePlaybackVolumes() }
        }
        handRaisedFromParticipant(info)?.let { raised ->
            if (raised) raisedHands.putIfAbsent(info.identity, currentTimeMs())
            else raisedHands.remove(info.identity)
        }
        val camera = info.tracks.firstOrNull { it.type == 1 && it.source == LiveKitTrackSource.CAMERA.value && !it.muted }
        val screen = info.tracks.firstOrNull { it.type == 1 && it.source == LiveKitTrackSource.SCREEN_SHARE.value && !it.muted }
        remoteParticipants[info.identity] = LkParticipant(
            identity = info.identity,
            name = info.name.ifEmpty { info.identity },
            sid = info.sid,
            isLocal = false,
            isAudioEnabled = info.tracks.hasActive(LiveKitTrackSource.MICROPHONE),
            isVideoEnabled = camera != null,
            isScreenSharing = screen != null,
            videoTrackSid = camera?.sid,
            screenShareTrackSid = screen?.sid,
            isHandRaised = raisedHands.containsKey(info.identity),
            handRaisedAt = raisedHands[info.identity],
        )
    }

    /** Conserva pistas locales y reemplaza la instantánea remota completa. */
    private fun publishRemoteVideoHandles() {
        val remote = remoteVideoRegistry.handles()
        _videoTracks.update { current -> current.filter { it.participantIdentity == localIdentity } + remote }
    }

    // ==================== PARTICIPANT MANAGEMENT ====================

    private fun rebuildParticipantList() = synchronized(remoteMediaLock) {
        val list = mutableListOf<LkParticipant>()

        // Participante local
        list.add(
            LkParticipant(
                identity = localIdentity,
                name = localName.ifEmpty { localIdentity },
                sid = joinResponse?.participantSid ?: "",
                isLocal = true,
                isSpeaking = (joinResponse?.participantSid ?: "") in activeSpeakerSids,
                isAudioEnabled = _mediaState.value.microphoneEnabled,
                isVideoEnabled = _mediaState.value.cameraEnabled,
                isScreenSharing = _mediaState.value.screenShareEnabled,
                isHandRaised = localHandRaised,
                handRaisedAt = raisedHands[localIdentity],
                platform = currentPlatformMarker(),
            )
        )

        // Participantes remotos
        list.addAll(
            remoteParticipants.values.map { participant ->
                participant.copy(
                    isSpeaking = participant.sid.isNotEmpty() && participant.sid in activeSpeakerSids,
                    isHandRaised = raisedHands.containsKey(participant.identity),
                    handRaisedAt = raisedHands[participant.identity],
                    platform = platformByIdentity[participant.identity],
                    playbackVolumePercent = playbackVolumes[participant.identity] ?: DEFAULT_PLAYBACK_VOLUME_PERCENT,
                    canAdjustPlaybackVolume = true,
                )
            }
        )

        _participants.value = list
    }

    // ==================== CHAT ====================

    actual suspend fun sendChatMessage(text: String) {
        val json = """{"author":"${localName.replace("\"", "\\\"")}", "message":"${text.replace("\"", "\\\"")}"}"""
        // El SFU de LiveKit exige un livekit.DataPacket protobuf en el data channel;
        // enviar JSON crudo hace que el SFU lo descarte y nadie lo reciba.
        val bytes = LiveKitProto.encodeUserDataPacket(json.encodeToByteArray())

        // Enviar via publisher data channel
        val pub = publisherWebRtc
        var sent = pub?.sendDataChannelMessage(bytes) ?: false
        if (!sent) {
            // Fallback: intentar via subscriber data channel
            val sub = subscriberWebRtc
            sent = sub?.sendDataChannelMessage(bytes) ?: false
        }
        if (!sent) {
            // Ninguno de los dos canales estaba disponible: si igual
            // agregábamos el mensaje al historial local abajo, se veía como
            // "enviado" aunque nadie más lo recibiera.
            log.e(tag = TAG) { "No hay data channel disponible para enviar chat" }
            throw IllegalStateException("No hay canal de datos disponible para enviar el mensaje")
        }

        // Agregar localmente
        val msg = LkChatMessage(
            id = "local-${currentTimeMs()}",
            senderIdentity = localIdentity,
            senderName = localName,
            text = text,
            timestamp = currentTimeMs(),
            isLocal = true,
        )
        _chatMessages.value = _chatMessages.value + msg
        log.d(tag = TAG) { "Chat enviado: $text" }
    }

    private fun handleDataChannelMessage(bytes: ByteArray) {
        // Los peers reales (web / Android / iOS con el SDK oficial) envían un
        // livekit.DataPacket protobuf, no JSON crudo. Desenvolvemos el UserPacket para
        // obtener el payload y la identity del remitente (que el SFU añade al sobre).
        val packet = LiveKitProto.decodeUserDataPacket(bytes)
        val senderIdentity: String
        val text: String
        if (packet != null) {
            senderIdentity = packet.senderIdentity
            text = packet.payload.decodeToString()
        } else {
            // Fallback: peer legacy que envía JSON crudo (versión desktop antigua).
            senderIdentity = ""
            text = bytes.decodeToString()
        }

        try {
            log.d(tag = TAG) { "Data channel recibido (sender=$senderIdentity): $text" }

            val jsonObj = jsonParser.parseToJsonElement(text).jsonObject
            val type = jsonObj["type"]?.jsonPrimitive?.content
            if (type == "hand/raise" || type == "hand/lower" || type == "hand/sync/request" || type == "hand/sync/state") {
                handleHandDataMessage(jsonObj, senderIdentity)
                return
            }

            // Orden de parseo: hand -> platform -> chat (igual que la app Android nativa).
            val platformMarker = parsePlatformDataMessage(text)
            if (platformMarker != null) {
                handlePlatformDataMessage(platformMarker, senderIdentity)
                return
            }

            // Chat: {"author":"nombre", "message":"texto"} (mismo formato que web/Android)
            val author = jsonObj["author"]?.jsonPrimitive?.content
                ?: senderIdentity.ifEmpty { "Unknown" }
            val message = jsonObj["message"]?.jsonPrimitive?.content ?: return

            val msg = LkChatMessage(
                id = "remote-${currentTimeMs()}",
                senderIdentity = senderIdentity.ifEmpty { author },
                senderName = author,
                text = message,
                timestamp = currentTimeMs(),
                isLocal = false,
            )
            _chatMessages.value = _chatMessages.value + msg
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error parseando data channel message: ${e.message}" }
        }
    }

    /**
     * Envia un payload JSON de control (mano, plataforma) por el data channel.
     * Igual que el chat: hay que envolver en livekit.DataPacket/UserPacket o el SFU
     * lo descarta.
     */
    private fun publishDataPacket(payload: String): Boolean {
        val bytes = LiveKitProto.encodeUserDataPacket(payload.encodeToByteArray())
        val sent = publisherWebRtc?.sendDataChannelMessage(bytes) ?: false
        if (!sent) {
            val fallbackSent = subscriberWebRtc?.sendDataChannelMessage(bytes) ?: false
            if (!fallbackSent) {
                log.w(tag = TAG) { "No hay data channel disponible para enviar: $payload" }
            }
            return fallbackSent
        }
        return true
    }

    // ==================== PLATAFORMA ====================

    /** Difunde el marcador de plataforma propio a toda la sala. */
    private fun announcePlatform() {
        publishDataPacket(buildPlatformDataMessagePayload())
    }

    /**
     * El data channel puede no estar listo para enviar justo al pasar a CONNECTED,
     * asi que repetimos el anuncio unas pocas veces con intervalo en vez de
     * perderlo (mismo criterio que la app Android nativa).
     */
    private fun announcePlatformRepeatedly() {
        scope.launch {
            repeat(PLATFORM_ANNOUNCE_ATTEMPTS) {
                if (_connectionState.value != LkConnectionState.CONNECTED) return@launch
                announcePlatform()
                delay(PLATFORM_ANNOUNCE_RETRY_INTERVAL_MS)
            }
        }
    }

    /**
     * Guarda la plataforma del emisor y, si es su PRIMER marcador, responde con el
     * nuestro (respond-on-receipt): si su mensaje llego, su canal ya puede recibir
     * el nuestro, asi que el intercambio es fiable aunque hayan entrado en momentos
     * distintos. Solo se responde la primera vez para no entrar en ping-pong.
     */
    private fun handlePlatformDataMessage(marker: String, senderIdentity: String) {
        if (senderIdentity.isEmpty() || senderIdentity == localIdentity) return

        val isFirstMarker = platformByIdentity.put(senderIdentity, marker) == null
        log.d(tag = TAG) { "Plataforma de $senderIdentity: $marker (primera=$isFirstMarker)" }
        if (isFirstMarker) announcePlatform()
        rebuildParticipantList()
    }

    /** Como [announcePlatformRepeatedly]: el data channel suele rechazar los envíos justo al conectar. */
    private fun requestHandStateSyncRepeatedly() {
        scope.launch {
            repeat(PLATFORM_ANNOUNCE_ATTEMPTS) {
                if (_connectionState.value != LkConnectionState.CONNECTED) return@launch
                if (requestHandStateSync()) return@launch
                delay(PLATFORM_ANNOUNCE_RETRY_INTERVAL_MS)
            }
        }
    }

    /** `true` si la petición salió (o no hay identidad a la que responder). */
    private fun requestHandStateSync(): Boolean {
        if (localIdentity.isBlank()) return true
        val sent = publishDataPacket("""{"type":"hand/sync/request","at":${currentTimeMs()},"participantIdentity":"$localIdentity"}""")
        if (sent) publishLocalHandState()
        return sent
    }

    private fun publishLocalHandState() {
        if (localIdentity.isBlank()) return
        val safeName = localName.replace("\"", "\\\"")
        val at = raisedHands[localIdentity] ?: currentTimeMs()
        publishDataPacket("""{"type":"hand/sync/state","raised":$localHandRaised,"at":$at,"participantIdentity":"$localIdentity","author":"$safeName"}""")
    }

    /**
     * Deriva el estado de mano de un participante a partir de sus attributes ("handRaised")
     * o su metadata JSON ({"handRaised":true,..}), igual que hace el cliente web/Android.
     * Devuelve null si el participante no expone ese estado.
     */
    private fun handRaisedFromParticipant(info: LiveKitParticipantInfo): Boolean? {
        info.attributes["handRaised"]?.let { v ->
            return v.equals("true", ignoreCase = true) || v == "1"
        }
        if (info.metadata.isNotBlank()) {
            try {
                val obj = jsonParser.parseToJsonElement(info.metadata).jsonObject
                obj["handRaised"]?.jsonPrimitive?.content?.let { v ->
                    return v.equals("true", ignoreCase = true) || v == "1"
                }
            } catch (_: Exception) {
                // metadata no-JSON — ignorar
            }
        }
        return null
    }

    private fun handleHandDataMessage(jsonObj: JsonObject, envelopeIdentity: String) {
        val type = jsonObj["type"]?.jsonPrimitive?.content ?: return
        val at = jsonObj["at"]?.jsonPrimitive?.content?.toLongOrNull() ?: currentTimeMs()
        val target = jsonObj["target"]?.jsonPrimitive?.content
        // La identity del remitente viene del sobre DataPacket (la añade el SFU y es la
        // fuente autoritativa). Los mensajes de mano del SDK oficial (Android/iOS/web) NO
        // incluyen participantIdentity en el JSON, así que sin el sobre se ignorarían.
        val sender = envelopeIdentity.ifEmpty {
            jsonObj["participantIdentity"]?.jsonPrimitive?.content
                ?: jsonObj["author"]?.jsonPrimitive?.content
                ?: target
        } ?: return

        when (type) {
            "hand/raise" -> {
                if (sender != localIdentity) {
                    raisedHands[sender] = at
                    remoteParticipants[sender]?.let { participant ->
                        remoteParticipants[sender] = participant.copy(isHandRaised = true, handRaisedAt = at)
                    }
                }
            }
            "hand/lower" -> {
                if (target == localIdentity) {
                    localHandRaised = false
                    raisedHands.remove(localIdentity)
                } else {
                    val identity = target ?: sender
                    raisedHands.remove(identity)
                    remoteParticipants[identity]?.let { participant ->
                        remoteParticipants[identity] = participant.copy(isHandRaised = false, handRaisedAt = null)
                    }
                }
            }
            "hand/sync/request" -> publishLocalHandState()
            "hand/sync/state" -> {
                val identity = jsonObj["participantIdentity"]?.jsonPrimitive?.content ?: sender
                val raised = jsonObj["raised"]?.jsonPrimitive?.content?.equals("true", ignoreCase = true) == true
                if (identity == localIdentity) {
                    localHandRaised = raised
                }
                if (raised) {
                    raisedHands[identity] = at
                    remoteParticipants[identity]?.let { participant ->
                        remoteParticipants[identity] = participant.copy(isHandRaised = true, handRaisedAt = at)
                    }
                } else {
                    raisedHands.remove(identity)
                    remoteParticipants[identity]?.let { participant ->
                        remoteParticipants[identity] = participant.copy(isHandRaised = false, handRaisedAt = null)
                    }
                }
            }
        }

        rebuildParticipantList()
    }

    // ==================== CLEANUP ====================

    /**
     * Con [keepAudio] (reconexión) solo se cierran las conexiones: factoría y módulo de audio
     * quedan para el intento siguiente. Sin él se libera todo, también lo guardado de una
     * reconexión. Las liberaciones nativas nunca corren en el hilo de la interfaz ni se cancelan
     * a medias.
     */
    private suspend fun cleanup(keepAudio: Boolean = false) =
        withContext(Dispatchers.IO + NonCancellable) { cleanupLocked(keepAudio) }

    private suspend fun cleanupLocked(keepAudio: Boolean) = rtcLifecycleMutex.withLock {
        publisherSdpMutex.withLock {
            subscriberOfferMutex.withLock {
                localAudioCid = null
                localAudioTrackSid = null
                serverKnownMicMuted = null
                activeSpeakerSids.clear()

                val oldPublisher = publisherWebRtc
                publisherWebRtc = null
                oldPublisher?.closePeerConnection()
                releaseRemoteAudioGains()
                val oldSubscriber = synchronized(remoteMediaLock) {
                    val current = subscriberWebRtc
                    subscriberWebRtc = null
                    current?.setRemoteVideoTrackListeners(null, null)
                    remoteVideoRegistry.clear()
                    _videoTracks.value = emptyList()
                    current
                }
                oldSubscriber?.closePeerConnection()
                try {
                    parkedPublisher.park(oldPublisher, keepAudio)
                } finally {
                    parkedSubscriber.park(oldSubscriber, keepAudio)
                }
                publisherIceReady = false
                subscriberIceReady = false
                subscriberReady = false
                pendingPublisherTrickles.clear()
                pendingSubscriberTrickles.clear()
                pendingOffers.clear()
                joinResponse = null
                remoteParticipants.clear()
                raisedHands.clear()
                platformByIdentity.clear()
                remoteAudioSidsByIdentity.clear()
                localHandRaised = false
                // Se conservan las preferencias de cámara, micrófono, altavoz y pantalla entre reconexiones.
            }
        }
        DesktopAudioLifecycle.snapshot(if (keepAudio) "conference-reconnecting" else "conference-closed")
    }

    private suspend fun renegotiatePublisher(publisher: DesktopWebRtcManager) {
        publisherSdpMutex.withLock {
            publisherIceReady = false
            signalingClient.sendOffer(publisher.createOffer())
        }
    }

    /** Requiere el lock de señalizacion correspondiente. */
    private suspend fun flushPendingTrickles(isPublisher: Boolean, target: DesktopWebRtcManager) {
        val pending = if (isPublisher) pendingPublisherTrickles else pendingSubscriberTrickles
        while (true) {
            val trickle = pending.poll() ?: break
            applyTrickle(target, trickle)
        }
    }

    private suspend fun applyTrickle(target: DesktopWebRtcManager, trickle: LiveKitTrickle) {
        val candidate = extractJsonField(trickle.candidateInit, "candidate")
        if (candidate.isNullOrEmpty()) return
        val sdpMid = extractJsonField(trickle.candidateInit, "sdpMid")
        val sdpMLineIndex = extractJsonField(trickle.candidateInit, "sdpMLineIndex")?.toIntOrNull()
        try {
            target.addIceCandidate(candidate, sdpMid, sdpMLineIndex)
        } catch (e: Exception) {
            log.w(tag = TAG) { "Error aplicando candidato ICE (${trickle.target}): ${e.message}" }
        }
    }
    private fun extractJsonField(json: String, field: String): String? {
        val regex = Regex("\"$field\"\\s*:\\s*\"([^\"]*)\"")
        return regex.find(json)?.groupValues?.get(1)
    }
}

private const val PLATFORM_ANNOUNCE_ATTEMPTS = 4
private const val DEFAULT_PLAYBACK_VOLUME_PERCENT = 100
private const val MAX_PLAYBACK_VOLUME_PERCENT = 150
private const val PLATFORM_ANNOUNCE_RETRY_INTERVAL_MS = 1500L

/** Sin mensaje a propósito: la app enseña entonces su propio texto de «no se pudo entrar». */
private class SignalingClosedException : IllegalStateException()
