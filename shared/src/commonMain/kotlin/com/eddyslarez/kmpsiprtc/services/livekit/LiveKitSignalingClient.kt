package com.eddyslarez.kmpsiprtc.services.livekit

import com.eddyslarez.kmpsiprtc.platform.log
import com.eddyslarez.kmpsiprtc.platform.platformHttpClient
import io.ktor.client.*
import io.ktor.client.plugins.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Cliente WebSocket que habla el protocolo de signaling de LiveKit (protobuf binario).
 *
 * Flujo:
 * 1. connect(url, jwt) → WebSocket a ws://server:7880/rtc?access_token=JWT
 * 2. Recibe JoinResponse automaticamente
 * 3. Envia AddTrackRequest + SDP offer para publicar audio
 * 4. Recibe SDP answer + intercambia ICE candidates
 * 5. disconnect() para cerrar
 */
class LiveKitSignalingClient {

    private val TAG = "LiveKitSignaling"

    private var httpClient: HttpClient? = null
    private var wsSession: DefaultWebSocketSession? = null
    private var receiveJob: Job? = null
    private var pingJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    // Keepalive: el SFU de LiveKit cierra la WS si el cliente no envía Ping
    // periódicamente. Mantenemos el último timestamp enviado para calcular RTT.
    private var lastPingSentAtMs: Long = 0
    private var lastRttMs: Long = 0
    private val pingIntervalMs: Long = 10_000  // 10s — más conservador que el default LiveKit

    private val _connectionState = MutableStateFlow<LiveKitConnectionState>(LiveKitConnectionState.Disconnected)
    val connectionState: StateFlow<LiveKitConnectionState> = _connectionState.asStateFlow()

    // Canal para mensajes entrantes
    private val incomingMessages = Channel<LiveKitSignalMessage>(Channel.BUFFERED)

    var listener: LiveKitSignalingListener? = null

    /**
     * Conecta al servidor LiveKit via WebSocket
     * @param livekitUrl URL del servidor LiveKit (ej: "ws://localhost:7880")
     * @param jwt Token JWT generado por el conference server
     */
    suspend fun connect(livekitUrl: String, jwt: String) {
        if (_connectionState.value is LiveKitConnectionState.Connected) {
            log.w(tag = TAG) { "Ya conectado a LiveKit" }
            return
        }

        _connectionState.value = LiveKitConnectionState.Connecting
        log.d(tag = TAG) { "Conectando a LiveKit: $livekitUrl" }

        try {
            // Convertir http:// a ws:// si es necesario
            val wsUrl = livekitUrl
                .replace("http://", "ws://")
                .replace("https://", "wss://")

            httpClient = platformHttpClient {
                install(WebSockets)
            }

            // Extraer host, puerto y path base de la URL
            val isSecure = wsUrl.startsWith("wss://")
            val hasExplicitWsScheme = wsUrl.startsWith("ws://") || wsUrl.startsWith("wss://")
            val withoutScheme = wsUrl.removePrefix("ws://").removePrefix("wss://")
            val hostPortPath = withoutScheme.split("/", limit = 2)
            val hostPort = hostPortPath[0]
            val basePath = if (hostPortPath.size > 1) "/${hostPortPath[1].trimEnd('/')}" else ""
            val hostParts = hostPort.split(":")
            val host = hostParts[0]
            val port = if (hostParts.size > 1) {
                hostParts[1].toIntOrNull() ?: defaultPort(isSecure, hasExplicitWsScheme)
            } else {
                defaultPort(isSecure, hasExplicitWsScheme)
            }

            val connectBlock: suspend DefaultClientWebSocketSession.() -> Unit = {
                wsSession = this
                _connectionState.value = LiveKitConnectionState.Connected
                log.d(tag = TAG) { "WebSocket conectado a LiveKit" }

                // Arrancar keepalive: el SFU de LiveKit cierra el WS si no
                // recibe Ping del cliente cada ~30s. Enviamos cada 10s.
                startPingLoop()

                // Loop de recepcion de mensajes
                try {
                    for (frame in incoming) {
                        when (frame) {
                            is Frame.Binary -> {
                                val bytes = frame.readBytes()
                                try {
                                    val message = LiveKitProto.decodeSignalResponse(bytes)
                                    handleMessage(message)
                                } catch (e: Exception) {
                                    log.e(tag = TAG) { "Error decodificando mensaje protobuf: ${e.message}" }
                                }
                            }
                            is Frame.Text -> {
                                log.d(tag = TAG) { "Mensaje texto recibido (ignorado): ${frame.readText().take(100)}" }
                            }
                            is Frame.Close -> {
                                log.d(tag = TAG) { "WebSocket cerrado por servidor" }
                                break
                            }
                            else -> {}
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.e(tag = TAG) { "Error en loop de recepcion: ${e.message}" }
                    _connectionState.value = LiveKitConnectionState.Error(e.message ?: "Error desconocido")
                    listener?.onError(e)
                } finally {
                    // Si la WS se cae mientras estábamos conectados, detener el ping.
                    pingJob?.cancel()
                    pingJob = null
                    wsSession = null
                    _connectionState.value = LiveKitConnectionState.Disconnected
                    listener?.onDisconnected()
                }
            }

            // Lanzar la conexion WebSocket en un coroutine separado
            receiveJob = scope.launch {
                try {
                    val path = "${basePath}/rtc?access_token=${jwt}&auto_subscribe=1&protocol=9"
                    log.d(tag = TAG) {
                        "LiveKit WebSocket target: ${if (isSecure) "wss" else "ws"}://$host:$port$path"
                    }
                    if (isSecure) {
                        httpClient!!.wss(
                            host = host,
                            port = port,
                            path = path,
                            block = connectBlock
                        )
                    } else {
                        httpClient!!.ws(
                            host = host,
                            port = port,
                            path = path,
                            block = connectBlock
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.e(tag = TAG) { "Error conectando WebSocket: ${e.message}" }
                    _connectionState.value = LiveKitConnectionState.Error(e.message ?: "Connection failed")
                    listener?.onError(e)
                }
            }

        } catch (e: Exception) {
            log.e(tag = TAG) { "Error iniciando conexion: ${e.message}" }
            _connectionState.value = LiveKitConnectionState.Error(e.message ?: "Init failed")
            throw e
        }
    }

    /**
     * Envia SDP offer para publicar tracks (publisher PeerConnection)
     */
    suspend fun sendOffer(sdp: String) {
        sendBinary(LiveKitProto.encodeOffer(sdp))
    }

    /**
     * Envia SDP answer para suscribirse a tracks (subscriber PeerConnection)
     */
    suspend fun sendAnswer(sdp: String) {
        sendBinary(LiveKitProto.encodeAnswer(sdp))
    }

    /**
     * Envia ICE candidate
     * @param candidateInit JSON del ICE candidate
     * @param target 0 = PUBLISHER, 1 = SUBSCRIBER
     */
    suspend fun sendTrickle(candidateInit: String, target: Int) {
        sendBinary(LiveKitProto.encodeTrickle(candidateInit, target))
    }

    /**
     * Solicita publicar un track de audio
     * @param cid Client ID local del track
     * @param name Nombre del track
     */
    /**
     * Publica al SFU el estado de mute de un track propio. Sin esto nadie ve tu silencio.
     *
     * @return true solo si el mensaje llego a salir por el socket.
     */
    suspend fun sendMuteTrack(trackSid: String, muted: Boolean): Boolean {
        if (trackSid.isBlank()) {
            log.w(tag = TAG) { "sendMuteTrack ignorado: trackSid vacio (track aun sin publicar)" }
            return false
        }
        return sendBinary(LiveKitProto.encodeMuteTrack(trackSid, muted))
    }

    suspend fun sendAddTrack(
        cid: String,
        name: String = "microphone",
        trackType: Int = LiveKitTrackType.AUDIO.value,
        source: Int = LiveKitTrackSource.MICROPHONE.value,
        muted: Boolean = false,
    ) {
        sendBinary(LiveKitProto.encodeAddTrack(cid, name, trackType, source, muted))
    }

    /**
     * Envia LeaveRequest y cierra la conexion
     */
    suspend fun sendLeave() {
        try {
            sendBinary(LiveKitProto.encodeLeave())
            delay(100) // Dar tiempo a que se envie
        } catch (e: Exception) {
            log.w(tag = TAG) { "Error enviando leave: ${e.message}" }
        }
    }

    /**
     * Desconecta del servidor LiveKit
     */
    suspend fun disconnect() {
        log.d(tag = TAG) { "Desconectando de LiveKit" }
        pingJob?.cancel()
        pingJob = null
        lastPingSentAtMs = 0
        lastRttMs = 0
        try {
            sendLeave()
        } catch (_: Exception) {}
        receiveJob?.cancel()
        receiveJob = null
        try {
            wsSession?.close(CloseReason(CloseReason.Codes.NORMAL, "Client disconnect"))
        } catch (_: Exception) {}
        wsSession = null
        httpClient?.close()
        httpClient = null
        _connectionState.value = LiveKitConnectionState.Disconnected
    }

    fun isConnected(): Boolean = _connectionState.value is LiveKitConnectionState.Connected

    // --- Internal ---

    private fun defaultPort(isSecure: Boolean, hasExplicitWsScheme: Boolean): Int {
        return when {
            isSecure -> 443
            hasExplicitWsScheme -> 80
            else -> 7880
        }
    }

    /**
     * Inicia el loop de keepalive — envía Ping cada 10s. Si el envío falla
     * 3 veces consecutivas, asumimos WS muerta y cerramos para que el caller
     * pueda reconectar.
     */
    private fun startPingLoop() {
        pingJob?.cancel()
        pingJob = scope.launch {
            var failures = 0
            while (isActive && wsSession != null) {
                try {
                    delay(pingIntervalMs)
                    if (wsSession == null) break
                    val ts = currentTimeMs()
                    lastPingSentAtMs = ts
                    // Enviamos ambos: Ping (field 14, protocol antiguo) y PingReq
                    // (field 16, protocol >= 8). El SFU acepta lo que reconozca.
                    sendBinary(LiveKitProto.encodePing(ts, lastRttMs))
                    sendBinary(LiveKitProto.encodePingReq(ts, lastRttMs))
                    log.d(tag = TAG) { "Ping enviado (lastRtt=${lastRttMs}ms)" }
                    failures = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures++
                    log.w(tag = TAG) { "Ping falló ($failures/3): ${e.message}" }
                    if (failures >= 3) {
                        log.e(tag = TAG) { "Demasiados fallos de Ping — cerrando WS" }
                        try { wsSession?.close() } catch (_: Exception) {}
                        break
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalTime::class)
    private fun currentTimeMs(): Long = Clock.System.now().toEpochMilliseconds()

    /**
     * @return false si no habia sesion y el mensaje se descarto.
     *
     * Devolver un booleano en vez de tragarselo en silencio importa para el mute: quien lo envia
     * apunta lo que el servidor "ya sabe" para no repetir mensajes, y si daba por enviado algo que
     * se perdio en una reconexion, el guardia de deduplicacion bloqueaba ese valor para siempre.
     */
    private suspend fun sendBinary(data: ByteArray): Boolean {
        val session = wsSession
        if (session == null) {
            log.w(tag = TAG) { "No hay sesion WebSocket activa para enviar" }
            return false
        }
        try {
            session.send(Frame.Binary(true, data))
            return true
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error enviando frame binario: ${e.message}" }
            throw e
        }
    }

    private fun handleMessage(message: LiveKitSignalMessage) {
        when (message) {
            is LiveKitSignalMessage.Join -> {
                log.d(tag = TAG) { "JoinResponse recibido: room=${message.joinResponse.room?.name}, " +
                        "participant=${message.joinResponse.participantIdentity}, " +
                        "iceServers=${message.joinResponse.iceServers.size}, " +
                        "subscriberPrimary=${message.joinResponse.subscriberPrimary}" }
                listener?.onJoinResponse(message.joinResponse)
            }
            is LiveKitSignalMessage.Answer -> {
                log.d(tag = TAG) { "SDP Answer recibido (${message.sdp.type})" }
                listener?.onAnswer(message.sdp)
            }
            is LiveKitSignalMessage.Offer -> {
                log.d(tag = TAG) { "SDP Offer recibido (subscriber)" }
                listener?.onOffer(message.sdp)
            }
            is LiveKitSignalMessage.Trickle -> {
                log.d(tag = TAG) { "ICE candidate recibido (target=${message.trickle.target})" }
                listener?.onTrickle(message.trickle)
            }
            is LiveKitSignalMessage.ParticipantUpdated -> {
                val names = message.update.participants.map { "${it.name}(${it.identity}, state=${it.state})" }
                log.d(tag = TAG) { "ParticipantUpdate: $names" }
                listener?.onParticipantUpdate(message.update)
            }
            is LiveKitSignalMessage.TrackPublished -> {
                log.d(tag = TAG) { "Track publicado: cid=${message.published.cid}, sid=${message.published.trackSid}" }
                listener?.onTrackPublished(message.published)
            }
            is LiveKitSignalMessage.Leave -> {
                log.d(tag = TAG) { "Leave recibido: canReconnect=${message.canReconnect}" }
                listener?.onLeave(message.canReconnect, message.reason)
            }
            is LiveKitSignalMessage.RemoteMute -> {
                log.d(tag = TAG) { "Mute del servidor: sid=${message.trackSid} muted=${message.muted}" }
                listener?.onRemoteMute(message.trackSid, message.muted)
            }
            is LiveKitSignalMessage.SpeakersChanged -> {
                listener?.onSpeakersChanged(message.speakers)
            }
            is LiveKitSignalMessage.Pong -> {
                // Calculamos RTT para futuros pings — útil para QoS pero también
                // confirma que el server respondió a nuestro keepalive.
                if (lastPingSentAtMs > 0) {
                    lastRttMs = currentTimeMs() - lastPingSentAtMs
                    log.d(tag = TAG) { "Pong recibido (RTT=${lastRttMs}ms)" }
                }
            }
            is LiveKitSignalMessage.Unknown -> {
                log.d(tag = TAG) { "Mensaje desconocido: field=${message.fieldNumber}" }
            }
        }
    }
}

/**
 * Listener para eventos del protocolo de signaling de LiveKit
 */
interface LiveKitSignalingListener {
    fun onJoinResponse(joinResponse: LiveKitJoinResponse)
    fun onAnswer(sdp: LiveKitSessionDescription)
    fun onOffer(sdp: LiveKitSessionDescription)
    fun onTrickle(trickle: LiveKitTrickle)
    fun onParticipantUpdate(update: LiveKitParticipantUpdate)
    fun onTrackPublished(published: LiveKitTrackPublished)
    fun onLeave(canReconnect: Boolean, reason: Int)
    fun onDisconnected()
    fun onError(error: Exception)

    /**
     * El servidor ha silenciado (o reactivado) un track nuestro. Hay implementacion por defecto
     * para no romper a quien ya implementa esta interfaz y no le interesa.
     */
    fun onRemoteMute(trackSid: String, muted: Boolean) {}

    /** Delta de quien esta hablando. Solo llegan los participantes que cambiaron. */
    fun onSpeakersChanged(speakers: List<LiveKitSpeakerInfo>) {}
}
