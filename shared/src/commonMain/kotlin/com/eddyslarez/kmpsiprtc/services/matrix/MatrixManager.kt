package com.eddyslarez.kmpsiprtc.services.matrix

import com.eddyslarez.kmpsiprtc.services.webrtc.WebRtcManager
import com.eddyslarez.kmpsiprtc.services.webrtc.WebRtcEventListener
import com.eddyslarez.kmpsiprtc.data.models.WebRtcConnectionState
import com.eddyslarez.kmpsiprtc.data.models.SdpType
import com.eddyslarez.kmpsiprtc.data.models.AudioDevice
import com.eddyslarez.kmpsiprtc.data.models.CallData
import com.eddyslarez.kmpsiprtc.data.models.CallDirections
import com.eddyslarez.kmpsiprtc.data.models.CallState
import com.eddyslarez.kmpsiprtc.services.calls.CallStateManager
import com.eddyslarez.kmpsiprtc.services.unified.CallType
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import net.folivo.trixnity.client.*
import net.folivo.trixnity.client.store.AccountStore
import net.folivo.trixnity.client.store.KeyStore
import net.folivo.trixnity.client.store.RoomStore
import net.folivo.trixnity.core.MatrixServerException
import org.koin.core.module.Module
import net.folivo.trixnity.client.room.message.audio
import net.folivo.trixnity.client.room.message.file
import net.folivo.trixnity.client.room.message.image
import net.folivo.trixnity.client.room.message.mentions
import net.folivo.trixnity.client.room.message.react
import net.folivo.trixnity.client.room.message.reply
import net.folivo.trixnity.client.room.message.replace
import net.folivo.trixnity.client.room.message.text
import net.folivo.trixnity.client.room.message.thread
import net.folivo.trixnity.client.room.message.video
import net.folivo.trixnity.client.room.getTimelineEventReactionAggregation
import net.folivo.trixnity.client.room.getState
import net.folivo.trixnity.client.store.roomId
import net.folivo.trixnity.client.store.sender
import net.folivo.trixnity.client.store.eventId
import net.folivo.trixnity.client.store.originTimestamp
import net.folivo.trixnity.client.store.joinedMemberCount
import net.folivo.trixnity.client.store.invitedMemberCount
import net.folivo.trixnity.client.store.TimelineEvent
import net.folivo.trixnity.utils.toByteArrayFlow
import net.folivo.trixnity.core.ClientEventEmitter
import net.folivo.trixnity.core.model.EventId
import net.folivo.trixnity.core.model.UserId
import net.folivo.trixnity.core.model.RoomId
import net.folivo.trixnity.core.model.events.ClientEvent
import net.folivo.trixnity.core.model.events.RedactedEventContent
import net.folivo.trixnity.core.model.events.RoomEventContent
import net.folivo.trixnity.core.model.events.m.room.EncryptedMessageEventContent
import net.folivo.trixnity.client.room.decrypt
import net.folivo.trixnity.core.model.events.m.RelatesTo
import net.folivo.trixnity.core.model.events.m.room.RoomMessageEventContent
import net.folivo.trixnity.core.model.events.m.room.EncryptedFile
import net.folivo.trixnity.clientserverapi.model.media.FileTransferProgress
import net.folivo.trixnity.clientserverapi.model.rooms.GetEvents
import net.folivo.trixnity.clientserverapi.model.server.Search
import net.folivo.trixnity.clientserverapi.model.users.Filters
import kotlinx.serialization.json.JsonObject
import net.folivo.trixnity.core.model.events.m.room.RedactionEventContent
import net.folivo.trixnity.core.model.events.m.room.Membership
import net.folivo.trixnity.core.model.events.m.room.CreateEventContent
import net.folivo.trixnity.core.model.events.m.space.ChildEventContent
import net.folivo.trixnity.core.model.events.m.call.CallEventContent
import com.eddyslarez.kmpsiprtc.platform.log
import com.eddyslarez.kmpsiprtc.platform.matrixHttpClientEngine
import com.eddyslarez.kmpsiprtc.platform.platformHttpClient
import com.eddyslarez.kmpsiprtc.utils.generateId
import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import io.ktor.http.headersOf
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import net.folivo.trixnity.clientserverapi.client.SyncState
import net.folivo.trixnity.clientserverapi.model.authentication.IdentifierType
import net.folivo.trixnity.clientserverapi.model.media.Media
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.SYSTEM
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds


/**
 * El backoffice emite la sesión de Matrix con la admin API de Synapse, y ese access token
 * NO lleva device asociado. Trixnity sube las claves del dispositivo dentro de `loginWith`
 * con `getOrThrow()`, así que Synapse contestaba 400 "To upload keys, you must pass device_id
 * when authenticating" y se caía el login entero: sin sesión no hay sync, y el chat queda vacío.
 *
 * Este chat no usa E2EE —igual que la versión web, que funciona porque matrix-js-sdk no sube
 * claves si no se inicializa el cifrado—, así que la subida se responde en local y nunca sale
 * a la red. Si algún día hiciera falta E2EE, el token tendría que venir de un login normal.
 */
@OptIn(InternalAPI::class)
private val SkipMatrixKeyUpload = createClientPlugin("SkipMatrixKeyUpload") {
    on(Send) { request ->
        val path = request.url.encodedPathSegments
        val isKeyUpload = path.size >= 2 && path[path.size - 2] == "keys" && path.last() == "upload"
        if (!isKeyUpload) return@on proceed(request)

        val body = """{"one_time_key_counts":{"signed_curve25519":50}}"""
        HttpClientCall(
            client,
            request.build(),
            HttpResponseData(
                statusCode = HttpStatusCode.OK,
                requestTime = GMTDate(),
                headers = headersOf(
                    HttpHeaders.ContentType,
                    ContentType.Application.Json.toString()
                ),
                version = HttpProtocolVersion.HTTP_1_1,
                body = ByteReadChannel(body.encodeToByteArray()),
                callContext = request.executionContext,
            )
        )
    }
}

/**
 * BackOffice borra el dispositivo en cada `POST /v1/auth` (`internal/matrix/device.go`, `LoginDevice`): un token
 * revocado es normal aquí y se repone con otro `/auth` de la misma cuenta. Trixnity, ante `M_UNKNOWN_TOKEN` sin
 * `soft_logout`, borra el almacén entero (salas, cronologías) y el login siguiente rehacía el sync inicial de
 * todas las salas, minutos en cuentas grandes con «Подключение…» sin fin. Marcado como cierre suave, Trixnity solo
 * detiene el sync y la caché se conserva; un cambio de cuenta la borra aparte, en [MatrixManager.loginWithToken].
 */
@OptIn(InternalAPI::class)
private val SoftLogoutOnRevokedToken = createClientPlugin("SoftLogoutOnRevokedToken") {
    on(Send) { request ->
        val call = proceed(request)
        if (call.response.status != HttpStatusCode.Unauthorized) return@on call
        val body = softLogoutErrorBody(call.response.bodyAsText()) ?: return@on call
        HttpClientCall(
            client,
            request.build(),
            HttpResponseData(
                statusCode = call.response.status,
                requestTime = call.response.requestTime,
                headers = Headers.build {
                    call.response.headers.forEach { name, values ->
                        val transport = name.equals(HttpHeaders.ContentLength, ignoreCase = true) ||
                            name.equals(HttpHeaders.ContentEncoding, ignoreCase = true) ||
                            name.equals(HttpHeaders.TransferEncoding, ignoreCase = true)
                        if (!transport) appendAll(name, values)
                    }
                },
                version = call.response.version,
                body = ByteReadChannel(body.encodeToByteArray()),
                callContext = request.executionContext,
            ),
        )
    }
}

private fun backofficeTextContent(
    body: String,
    html: String,
    mentionedUserIds: Set<String>,
    mentionsRoom: Boolean,
    replyToEventId: String? = null,
    chainRootId: String? = null,
    reactionRequiredTerm: String? = null,
    reactionRequiredDue: String? = null,
    dutyAgentId: String? = null,
): RoomMessageEventContent.Unknown {
    val users = (mentionedUserIds + listOfNotNull(dutyAgentId))
        .filter { it.startsWith("@") && ':' in it }
        .distinct()
        .sorted()
    val raw = kotlinx.serialization.json.buildJsonObject {
        put("msgtype", "m.text")
        put("body", body)
        put("format", "org.matrix.custom.html")
        put("formatted_body", html)
        if (users.isNotEmpty() || mentionsRoom) {
            put("m.mentions", kotlinx.serialization.json.buildJsonObject {
                if (users.isNotEmpty()) {
                    put("user_ids", kotlinx.serialization.json.buildJsonArray {
                        users.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                    })
                }
                if (mentionsRoom) put("room", true)
            })
        }
        if (!chainRootId.isNullOrBlank()) {
            put("com.backoffice.chain", kotlinx.serialization.json.buildJsonObject {
                put("root", chainRootId)
            })
        }
        if (!reactionRequiredTerm.isNullOrBlank()) {
            put("com.backoffice.reaction_required", kotlinx.serialization.json.buildJsonObject {
                put("term", reactionRequiredTerm)
                if (reactionRequiredDue == null) put("due", kotlinx.serialization.json.JsonNull)
                else put("due", reactionRequiredDue)
            })
        }
        if (!dutyAgentId.isNullOrBlank()) put("com.backoffice.duty", true)
        if (!replyToEventId.isNullOrBlank()) {
            put("m.relates_to", kotlinx.serialization.json.buildJsonObject {
                put("m.in_reply_to", kotlinx.serialization.json.buildJsonObject {
                    put("event_id", replyToEventId)
                })
            })
        }
    }
    return RoomMessageEventContent.Unknown(
        type = "m.text",
        body = body,
        raw = raw,
        format = "org.matrix.custom.html",
        formattedBody = html,
    )
}

private fun MatrixClientConfiguration.installBackofficeMessageSerialization() {
    val factories = createTrixnityDefaultModuleFactories().toMutableList()
    // La fábrica de mappings de eventos es la tercera del conjunto por defecto.
    factories[2] = ::createBackofficeEventContentSerializerMappingsModule
    // Se carga después de los repositorios Room para evitar persistir tokens Matrix.
    factories += ::createBackofficeInMemoryAccountRepositoryModule
    modulesFactories = factories
}

private suspend fun MatrixManager.clearPersistedMatrixCredentials() {
    try {
        MatrixModuleFactory.clearPersistedAccountCredentials(matrixStoragePath())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        log.w("MatrixManager") { "No se pudieron limpiar credenciales Matrix heredadas (${describeMatrixFailure(error)})" }
    }
}

private const val BACKFILL_SETTLE_MS = 1_500L
private const val BACKFILL_LIMIT = 200
private const val AUTO_JOIN_ATTEMPTS = 5
private const val AUTO_JOIN_RETRY_MS = 2_000L
private const val AUTO_JOIN_GRACE_MS = 4_000L
private const val HISTORY_PAGE_TIMEOUT_MS = 15_000L
private const val HISTORY_PAGE_SIZE = 30L
private const val HISTORY_OPEN_EVENTS = 80
private const val HISTORY_OPEN_MESSAGES = 30
private const val HISTORY_START_WAIT_MS = 10_000L
private const val PREVIEW_MAX_EVENTS = 15
private const val SYNC_TOKEN_FILE = "sync_token"
private const val CLIENT_CLOSE_TIMEOUT_MS = 2_500L
private const val ERROR_CAUSE_DEPTH = 8

/** Conjunto de ids seguro entre hilos: lo tocan el sync, las cargas de historia y la app a la vez. */
private class MatrixIdSet {
    private val ids = MutableStateFlow<Set<String>>(emptySet())

    fun add(id: String): Boolean {
        while (true) {
            val current = ids.value
            if (id in current) return false
            if (ids.compareAndSet(current, current + id)) return true
        }
    }

    fun remove(id: String) = ids.update { it - id }

    operator fun contains(id: String): Boolean = id in ids.value

    fun clear() {
        ids.value = emptySet()
    }
}

class MatrixManager(
    private val config: MatrixConfig,
    private val webRtcManager: WebRtcManager
) {
    private var matrixClient: MatrixClient? = null
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    // Sub-managers especializados (comparten el MatrixClient vivo del coordinador).
    /** Subida/descarga de media (avatares, adjuntos) vía el MediaService de Trixnity. */
    val fileManager: MatrixFileManager = MatrixFileManager { matrixClient }
    /** Perfil propio (nombre/avatar), presencia y perfiles de otros usuarios. */
    val profileManager: MatrixProfileManager = MatrixProfileManager({ matrixClient }, fileManager)
    /** Typing, read receipts y miembros de sala. */
    val roomManager: MatrixRoomManager = MatrixRoomManager({ matrixClient }, config)

    private val TAG = "MatrixManager"
    private val EVENT_DECRYPT_TIMEOUT = 10.seconds
    private val HTML_FORMAT = "org.matrix.custom.html"
    private val CALL_VERSION = "1"
    private val CALL_LIFETIME = 60000L // 60 segundos para que expire el invite
    private var storedAccessToken: String? = null
    private var storedUserId: String? = null

    // Control de "sync siempre vivo": queremos estar sincronizando mientras haya
    // sesión. El watchdog reinicia el sync si Trixnity lo deja en STOPPED.
    @kotlin.concurrent.Volatile
    private var wantSync: Boolean = false
    private var syncWatchdogJob: Job? = null
    // Refleja el estado REAL del sync loop en _connectionState (ver observeSyncStateForConnection).
    private var syncConnectionJob: Job? = null
    private var syncStartJob: Job? = null
    private var roomsObserverJob: Job? = null
    private var timelineObserverJob: Job? = null
    private var syncTokenJob: Job? = null
    private var syncHealthUnsubscribe: (() -> Unit)? = null
    private val clientMutex = Mutex()
    private val backfillMutex = Mutex()
    private val backfillJobs = mutableMapOf<String, Job>()
    // Tras suspender el equipo muchas salas llegan con hueco a la vez: se rellenan de dos en dos.
    private val backfillPermits = Semaphore(2)
    private var clientUsesBackofficeToken = false
    @kotlin.concurrent.Volatile
    private var recoveryAttempt = 0
    @kotlin.concurrent.Volatile
    private var recreationsSinceProgress = 0

    private val syncHealth = MatrixSyncHealthRecorder(::nowMs)

    /** Estado del cliente y del sync para pintar la conexión y para el diagnóstico copiable. */
    val syncDiagnostics: StateFlow<MatrixSyncDiagnostics> = syncHealth.state

    /** Registra en el diagnóstico cada `/sync` y cada fallo HTTP de Matrix, sin rutas con ids ni tokens. */
    private val httpProbe = createClientPlugin("MatrixHttpProbe") {
        on(Send) { request ->
            val segments = request.url.encodedPathSegments.filter { it.isNotEmpty() }
            val isSync = segments.lastOrNull() == "sync"
            val label = "${request.method.value} /" + segments.takeLast(3).joinToString("/") { segment ->
                if ('%' in segment || segment.first() in "!@#\$") ":id" else segment
            }
            if (isSync) syncHealth.syncRequested()
            try {
                val call = proceed(request)
                val status = call.response.status.value
                when {
                    status < 400 -> if (isSync) syncHealth.syncHeadersReceived()
                    isSync -> {
                        syncHealth.syncFailed("$label -> HTTP $status")
                        if (status == 400 && request.url.parameters.contains("since")) dropRejectedSyncToken()
                    }
                    status != 404 -> syncHealth.httpFailed("$label -> HTTP $status")
                }
                call
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                val description = "$label -> ${describeMatrixFailure(error)}"
                if (isSync) syncHealth.syncFailed(description) else syncHealth.httpFailed(description)
                throw error
            }
        }
    }

    // Referencia a SipCoreManager para notificar cambios de estado
    private var sipCoreManager: com.eddyslarez.kmpsiprtc.core.SipCoreManager? = null

    fun setSipCoreManager(coreManager: com.eddyslarez.kmpsiprtc.core.SipCoreManager) {
        sipCoreManager = coreManager
    }

    // Listener para eventos de llamada (propaga a la app)
    private var callEventListener: MatrixCallEventListener? = null

    // Estados observables
    private val _connectionState = MutableStateFlow<MatrixConnectionState>(
        MatrixConnectionState.Disconnected
    )
    val connectionState: StateFlow<MatrixConnectionState> = _connectionState.asStateFlow()

    private val _rooms = MutableStateFlow<List<MatrixRoom>>(emptyList())
    val rooms: StateFlow<List<MatrixRoom>> = _rooms.asStateFlow()

    // Hijos de cada Space (m.space.child): spaceId -> lista de roomIds hijos.
    // Se combina en la emisión de _rooms para rellenar MatrixRoom.childRoomIds.
    private val _spaceChildren = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    // Jobs por space para colectar getAllState(ChildEventContent); se cancelan
    // cuando el space deja de existir.
    private val spaceChildJobs = mutableMapOf<String, Job>()

    private val _activeCall = MutableStateFlow<MatrixCall?>(null)
    val activeCall: StateFlow<MatrixCall?> = _activeCall.asStateFlow()

    private val _messages = MutableStateFlow<Map<String, List<MatrixMessage>>>(emptyMap())
    val messages: StateFlow<Map<String, List<MatrixMessage>>> = _messages.asStateFlow()

    private val _highlightCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    private var highlightCountsUnsubscribe: (() -> Unit)? = null

    // Mensajes entrantes EN VIVO (de otros usuarios), para notificaciones locales.
    // Solo emite desde el observer de sync (no en la carga histórica).
    private val _incomingMessages = MutableSharedFlow<MatrixMessage>(
        replay = 0,
        extraBufferCapacity = 64,
    )
    val incomingMessages: SharedFlow<MatrixMessage> = _incomingMessages.asSharedFlow()

    /**
     * Listener para notificar eventos de llamada Matrix a la app
     */
    interface MatrixCallEventListener {
        fun onIncomingCall(call: MatrixCall)
        fun onCallAnswered(callId: String)
        fun onCallHangup(callId: String, reason: String?)
        fun onCallStateChanged(callId: String, state: MatrixCallState)
    }

    fun setCallEventListener(listener: MatrixCallEventListener?) {
        callEventListener = listener
    }

    /**
     * Inicializa el cliente Matrix
     */
    suspend fun initialize() {
        try {
            log.d { "Initializing Matrix client..." }
            _connectionState.value = MatrixConnectionState.Initialized
            syncHealth.update { it.copy(storePath = runCatching { matrixStoragePath() }.getOrNull()) }
            MatrixRuntime.attach(this)
            log.d { "Matrix manager initialized" }
        } catch (e: Exception) {
            log.e(TAG, { "Error initializing Matrix: $e" })
            throw e
        }
    }

    @OptIn(kotlin.time.ExperimentalTime::class)
    private fun nowMs(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()

    /**
     * Configuración común de todos los clientes. El long-poll va en milisegundos: con `.seconds` sobre
     * los 30000 de [MatrixConfig.syncTimeout] cada `/sync` esperaba hasta 8 h 20 min, y una conexión
     * muerta tras suspender o cambiar de red dejaba el chat congelado ese tiempo.
     */
    private fun clientConfiguration(skipKeyUpload: Boolean): MatrixClientConfiguration.() -> Unit = {
        syncLoopTimeout = config.syncTimeout.milliseconds
        installBackofficeMessageSerialization()
        val probe = httpProbe
        val softLogout = config.softLogoutOnRevokedToken
        httpClientEngine = matrixHttpClientEngine()
        httpClientConfig = {
            if (skipKeyUpload) {
                install(SkipMatrixKeyUpload)
                if (softLogout) install(SoftLogoutOnRevokedToken)
            }
            install(probe)
        }
    }

    /**
     * Crea el cliente sobre el almacén persistente y, si la base está bloqueada por otro proceso o
     * dañada (cierre sucio, migración rota), lo reintenta sin perder la sesión: base dañada apartada y
     * otra limpia; bloqueada o sin SQLite nativo, almacén en memoria para esta ejecución.
     */
    private suspend fun createClientWithStoreRecovery(
        create: suspend (repositories: Module, media: Module) -> Result<MatrixClient>,
    ): Result<MatrixClient> {
        val path = matrixStoragePath()
        suspend fun attempt(modules: Pair<Module, Module>): Result<MatrixClient> = try {
            create(modules.first, modules.second)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Result.failure(error)
        }

        val first = attempt(MatrixModuleFactory.createPersistentModules(path))
        val error = first.exceptionOrNull() ?: return first
        return when (matrixStoreProblem(error)) {
            MatrixStoreProblem.DAMAGED -> {
                log.w(TAG) { "Almacén Matrix dañado (${describeMatrixFailure(error)}); se aparta y se crea otro" }
                MatrixModuleFactory.quarantinePersistentStore(path)
                deleteSavedSyncToken()
                val retry = attempt(MatrixModuleFactory.createPersistentModules(path))
                val retryError = retry.exceptionOrNull() ?: return retry
                MatrixModuleFactory.markInMemory("damaged store: ${describeMatrixFailure(retryError)}")
                attempt(MatrixModuleFactory.createInMemoryModules())
            }
            MatrixStoreProblem.UNAVAILABLE -> {
                log.w(TAG) { "Almacén Matrix no disponible (${describeMatrixFailure(error)}); se usa memoria" }
                MatrixModuleFactory.markInMemory(describeMatrixFailure(error))
                attempt(MatrixModuleFactory.createInMemoryModules())
            }
            null -> first
        }
    }

    private fun markClientAttached(client: MatrixClient, fresh: Boolean) {
        val now = nowMs()
        syncHealth.update {
            it.copy(
                hasClient = true,
                wantSync = wantSync,
                userId = client.userId.full,
                deviceId = client.deviceId,
                homeserver = client.baseUrl.toString(),
                storePath = runCatching { matrixStoragePath() }.getOrNull(),
                storeMode = MatrixModuleFactory.lastStoreMode,
                clientCreatedAtMs = now,
                lastSyncResponseAtMs = if (fresh) null else it.lastSyncResponseAtMs,
                lastSyncRequestAtMs = if (fresh) null else it.lastSyncRequestAtMs,
                lastLoginFailure = if (fresh) null else it.lastLoginFailure,
            )
        }
    }

    /** No bloquea: `startSync()` espera a que Trixnity registre el filtro, que reintenta sin fin sin red. */
    private fun launchSync(client: MatrixClient) {
        syncStartJob?.cancel()
        syncStartJob = scope.launch { startSyncSafely(client) }
    }

    private suspend fun startSyncSafely(client: MatrixClient) {
        try {
            client.startSync()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.w(TAG) { "startSync falló: ${describeMatrixFailure(error)}" }
            syncHealth.httpFailed("startSync -> ${describeMatrixFailure(error)}")
        }
    }

    private fun attachClientObservers(client: MatrixClient) {
        wantSync = true
        launchSync(client)
        observeSyncStateForConnection()
        observeMatrixChanges()
        setupWebRtcListener()
        startSyncWatchdog()
    }

    /** Cancela lo que observa al cliente actual; el vigilante del gestor sigue vivo. */
    private suspend fun detachClientJobs() {
        syncStartJob?.cancel()
        syncStartJob = null
        syncConnectionJob?.cancel()
        syncConnectionJob = null
        roomsObserverJob?.cancel()
        roomsObserverJob = null
        timelineObserverJob?.cancel()
        timelineObserverJob = null
        syncTokenJob?.cancel()
        syncTokenJob = null
        syncHealthUnsubscribe?.invoke()
        syncHealthUnsubscribe = null
        highlightCountsUnsubscribe?.invoke()
        highlightCountsUnsubscribe = null
        followJob?.cancel()
        followJob = null
        spaceChildJobs.values.forEach { it.cancel() }
        spaceChildJobs.clear()
        backfillMutex.withLock {
            backfillJobs.values.forEach { it.cancel() }
            backfillJobs.clear()
        }
    }

    private fun isSessionRevoked(client: MatrixClient): Boolean = when (client.loginState.value) {
        MatrixClient.LoginState.LOGGED_OUT, MatrixClient.LoginState.LOGGED_OUT_SOFT -> true
        else -> false
    }

    /**
     * Cierra el cliente y espera a que acabe su ámbito, que es cuando Trixnity cierra su base Room: abrir otro
     * cliente (o borrar los archivos) con la anterior aún abierta podía dar «database is locked» y un
     * almacén en memoria.
     */
    private suspend fun closeClient(client: MatrixClient) {
        try {
            withTimeoutOrNull(CLIENT_CLOSE_TIMEOUT_MS) { client.closeSuspending() }
        } catch (error: CancellationException) {
            client.close()
            throw error
        } catch (error: Throwable) {
            log.w(TAG) { "No se pudo cerrar el cliente Matrix: ${error.message}" }
        }
    }

    /** El `since` solo vale sobre la base persistente que lo produjo y con sus salas dentro. */
    private suspend fun storeMatchesSince(client: MatrixClient): Boolean =
        MatrixModuleFactory.lastStoreMode == "persistent" && try {
            client.di.get<RoomStore>().getAll().first().isNotEmpty()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            false
        }

    /**
     * Resuelve el baseUrl real del homeserver. Si [MatrixConfig.enableWellKnownDiscovery]
     * está activo, usa `.well-known/matrix/client` (con fallback al valor dado).
     * Prioridad: homeserverOverride → dominio del userId (@user:dominio) → config.homeserverUrl.
     * Soporta cualquier homeserver Matrix, no solo el configurado por defecto.
     */
    private suspend fun resolveBaseUrl(userId: String, homeserverOverride: String?): Url {
        val explicit = homeserverOverride?.takeIf { it.isNotBlank() }
        if (!config.enableWellKnownDiscovery) {
            return Url(explicit ?: config.homeserverUrl)
        }
        val domain = userId.substringAfter(":", "").takeIf { it.isNotBlank() }
        val seed = explicit ?: domain?.let { "https://$it" } ?: config.homeserverUrl
        return seed.serverDiscovery(httpClientEngine = matrixHttpClientEngine()).getOrElse {
            log.w(TAG) { "serverDiscovery failed for '$seed', using fallback: ${it.message}" }
            Url(explicit ?: config.homeserverUrl)
        }
    }

    // ── Gestión del store local persistente (trixnity.db + media) ─────────────

    private fun lastUserMarkerPath() = "${matrixStoragePath()}/last_user".toPath()

    private fun readLastUser(): String? = runCatching {
        FileSystem.SYSTEM.read(lastUserMarkerPath()) { readUtf8() }.trim().ifBlank { null }
    }.getOrNull()

    private fun writeLastUser(userIdFull: String) {
        runCatching {
            FileSystem.SYSTEM.write(lastUserMarkerPath()) { writeUtf8(userIdFull.lowercase()) }
        }.onFailure { log.w(TAG) { "No se pudo guardar last_user: ${it.message}" } }
    }

    /**
     * Borra TODO el store local de Matrix (BD de Trixnity, media cache y marcador
     * de usuario). Se usa al hacer logout y antes de un login fresco para que la
     * sesión nueva no vea datos de una cuenta anterior.
     */
    private fun clearLocalStore() {
        runCatching {
            val fs = FileSystem.SYSTEM
            val base = matrixStoragePath().toPath()
            fs.listOrNull(base)?.forEach { child ->
                runCatching { fs.deleteRecursively(child) }
                    .onFailure { log.w(TAG) { "No se pudo borrar $child: ${it.message}" } }
            }
            log.d(TAG) { "Store local de Matrix limpiado" }
        }.onFailure { log.w(TAG) { "clearLocalStore fallo: ${it.message}" } }
    }

    /**
     * Cierra el cliente Matrix en memoria antes de crear otro sobre el store.
     * No envía logout al servidor ni borra el almacén; así un re-login de la misma
     * cuenta puede reutilizarlo y un cambio de identidad puede limpiarlo después.
     */
    private suspend fun closeActiveClientForReplacement() {
        wantSync = false
        syncWatchdogJob?.cancel()
        syncWatchdogJob = null
        detachClientJobs()
        followedRoom = null
        stopHighlightCounts()

        matrixClient?.let { closeClient(it) }
        matrixClient = null
        storedAccessToken = null
        storedUserId = null
        clientUsesBackofficeToken = false
        recoveryAttempt = 0
        recreationsSinceProgress = 0
        syncHealth.update { it.copy(hasClient = false, wantSync = false, syncState = null, loginState = null) }

        _connectionState.value = MatrixConnectionState.Disconnected
        _rooms.value = emptyList()
        _activeCall.value = null
        _messages.value = emptyMap()
        _spaceChildren.value = emptyMap()
        historicalLoaded.clear()
        previewLoaded.clear()
        historyCursors.value = emptyMap()
        latestPrevBatch.value = emptyMap()
        rejectedHistoryTokens.clear()
        clearHistoryAccess()
    }

    private fun clearHistoryAccess() {
        _historyDenied.value = emptyMap()
        historyStops.value = emptyMap()
        contextTokenTried.clear()
    }

    /**
     * Login con password. homeserverOverride permite cambiar el servidor sin
     * recrear el MatrixManager (util cuando el usuario escribe su propio homeserver).
     */
    suspend fun login(userId: String, password: String, homeserverOverride: String? = null): Result<Unit> {
        return try {
            log.d { "Intentando login para el usuario: $userId" }

            _connectionState.value = MatrixConnectionState.Connecting
            log.d { "Estado de conexion: Connecting..." }

            // Un login con password SIEMPRE es una sesión nueva (deviceId nuevo).
            // Si quedó un store de una sesión anterior (misma u otra cuenta), hay
            // que limpiarlo: Trixnity no puede abrir un store de otra sesión y,
            // peor, mostraría las salas/mensajes de la cuenta vieja.
            if (readLastUser() != null) {
                log.d { "Store previo detectado (${readLastUser()}); limpiando antes del login fresco" }
                clearLocalStore()
            }

            // La sesión Matrix no persiste tokens; el cache de salas y eventos sí.
            clearPersistedMatrixCredentials()
            // Persistencia real: Room KMP para state + Okio para media.
            val (reposModule, mediaModule) = MatrixModuleFactory.createPersistentModules(
                matrixStoragePath()
            )
            log.d { "Modulos de repositorios y media store creados" }

            val baseUrl = resolveBaseUrl(userId, homeserverOverride)
            log.d { "Resolved Matrix baseUrl: $baseUrl" }

            // Crear cliente Matrix usando la API correcta
            val loginResult = MatrixClient.loginWithPassword(
                baseUrl = baseUrl,
                identifier = IdentifierType.User(userId),
                password = password,
                deviceId = null,
                initialDeviceDisplayName = config.deviceDisplayName,
                repositoriesModule = reposModule,
                mediaStoreModule = mediaModule,
                configuration = clientConfiguration(skipKeyUpload = false),
            )

            loginResult.onSuccess { client ->
                matrixClient = client
                storedUserId = client.userId.full
                clientUsesBackofficeToken = false
                writeLastUser(client.userId.full)
                log.d { "Login exitoso para $userId (resolved: ${storedUserId})" }
                markClientAttached(client, fresh = true)
                // NO marcar Connected aquí: el estado se liga al syncState real (RUNNING).
                attachClientObservers(client)
            }.onFailure { error ->
                log.e(TAG) { "Login fallido: ${describeMatrixFailure(error)}" }
                syncHealth.loginFailed(error)
                _connectionState.value = MatrixConnectionState.Error(error.message ?: "Unknown error")
                return Result.failure(error)
            }

            Result.success(Unit)

        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.e(TAG) { "Login fallido con excepcion: ${describeMatrixFailure(e)}" }
            syncHealth.loginFailed(e)
            _connectionState.value = MatrixConnectionState.Error(e.message ?: "Unknown error")
            Result.failure(e)
        }
    }


    /**
     * Login desde almacenamiento persistente (para reconexion automatica)
     */
    suspend fun loginFromStore(): Result<Unit> {
        return try {
            log.d { "Attempting login from store" }

            // Sin marcador de sesión previa no hay nada que restaurar: evita
            // abrir/crear la BD para nada en el primer arranque.
            if (readLastUser() == null) {
                log.d { "No stored session marker found" }
                _connectionState.value = MatrixConnectionState.Disconnected
                return Result.failure(Exception("No stored session"))
            }

            _connectionState.value = MatrixConnectionState.Connecting
            val (reposModule, mediaModule) = MatrixModuleFactory.createPersistentModules(
                matrixStoragePath()
            )

            // Intentar recuperar sesion desde el almacenamiento
            // La sesión guardada viene del backoffice y su token no tiene device:
            // sin la subida simulada el sync intentaría subir one-time keys y Synapse las rechaza.
            val clientResult = MatrixClient.fromStore(
                repositoriesModule = reposModule,
                mediaStoreModule = mediaModule,
                configuration = clientConfiguration(skipKeyUpload = true),
            )

            clientResult.onSuccess { client ->
                if (client != null) {
                    matrixClient = client
                    storedUserId = client.userId.full
                    clientUsesBackofficeToken = true
                    markClientAttached(client, fresh = true)
                    attachClientObservers(client)
                    log.d { "Login from store successful (${client.userId.full})" }
                } else {
                    log.d { "No stored session found" }
                    _connectionState.value = MatrixConnectionState.Disconnected
                    return Result.failure(Exception("No stored session"))
                }
            }.onFailure { error ->
                log.e(TAG, { "Error loading from store: ${describeMatrixFailure(error)}" })
                syncHealth.loginFailed(error)
                _connectionState.value = MatrixConnectionState.Error(error.message ?: "Unknown error")
                return Result.failure(error)
            }

            Result.success(Unit)

        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.e(TAG, { "Login from store failed: ${describeMatrixFailure(e)}" })
            syncHealth.loginFailed(e)
            _connectionState.value = MatrixConnectionState.Error(e.message ?: "Unknown error")
            Result.failure(e)
        }
    }

    /**
     * Login con un access token ya emitido (sin password). Replica el flujo de la
     * versión web: el backoffice intercambia la sesión de cookies por credenciales
     * de Matrix (POST /api/protected/v1/auth → {accessToken, refreshToken, userId})
     * y aquí solo levantamos el cliente con ese token, sin pedir contraseña.
     *
     * [userId] admite localpart ("eddys") o mxid completo ("@eddys:m.mcn.hu").
     * [homeserverUrl] es el baseUrl del homeserver — normalmente el ORIGEN del
     * backoffice, que hace de proxy de `/_matrix/...` (igual que la web). El
     * deviceId real del token se resuelve con `/_matrix/client/v3/account/whoami`.
     */
    suspend fun loginWithToken(
        userId: String,
        accessToken: String,
        refreshToken: String? = null,
        homeserverUrl: String? = null,
        deviceId: String? = null,
    ): Result<Unit> = clientMutex.withLock {
        // Fuera del hilo que llama (en escritorio, el EDT): el login abre la base y toca disco.
        withContext(Dispatchers.Default) {
            loginWithTokenLocked(userId, accessToken, refreshToken, homeserverUrl, deviceId)
        }
    }

    private fun failTokenLogin(error: Throwable): Result<Unit> {
        log.e(TAG) { "Login con token fallido: ${describeMatrixFailure(error)}" }
        syncHealth.loginFailed(error)
        _connectionState.value = MatrixConnectionState.Error(error.message ?: "Unknown error")
        return Result.failure(error)
    }

    private suspend fun loginWithTokenLocked(
        userId: String,
        accessToken: String,
        refreshToken: String?,
        homeserverUrl: String?,
        deviceId: String?,
    ): Result<Unit> {
        return try {
            if (accessToken.isBlank()) {
                return Result.failure(IllegalArgumentException("accessToken vacío"))
            }
            log.d(TAG) { "Login Matrix con token para: $userId" }
            _connectionState.value = MatrixConnectionState.Connecting

            // La web usa el baseUrl explícito (sin .well-known): el backoffice
            // proxya `/_matrix/`. Respetamos lo mismo para evitar sorpresas.
            val base = (homeserverUrl?.takeIf { it.isNotBlank() } ?: config.homeserverUrl).trimEnd('/')
            val baseUrl = Url(base)

            // whoami: confirma el mxid real y obtiene el deviceId asociado al token.
            val who = whoAmIWithToken(base, accessToken)
                ?: return failTokenLogin(
                    IllegalStateException("Matrix whoami falló (token inválido o sin acceso al homeserver)")
                )
            val resolvedUserId = who.first
            val resolvedDeviceId = who.second?.takeIf { it.isNotBlank() }
                ?: deviceId?.takeIf { it.isNotBlank() }
                ?: return failTokenLogin(IllegalStateException("Matrix token has no verifiable deviceId"))

            // El userId de /auth y la identidad del token deben describir la misma
            // cuenta. No tocar el cliente ni el store local si no coinciden.
            if (':' in userId && userId != resolvedUserId) {
                val error = IllegalStateException(
                    "Matrix auth userId no coincide con whoami (auth=$userId, whoami=$resolvedUserId)"
                )
                log.e(TAG) { error.message ?: "Matrix userId mismatch" }
                syncHealth.loginFailed(error)
                return Result.failure(error)
            }

            // Cerrar primero cualquier cliente en memoria para no borrar o abrir
            // simultáneamente la base Trixnity. Una misma cuenta conserva su store;
            // una identidad distinta recibe un almacén limpio.
            val prev = readLastUser()
            val accountChanged = prev != null && prev != resolvedUserId.lowercase()
            if (matrixClient != null) closeActiveClientForReplacement()
            if (accountChanged) {
                log.d(TAG) { "Store previo de otra cuenta ($prev); limpiando antes del login con token" }
                clearLocalStore()
            }

            // Eliminar una vez la cuenta persistida por versiones anteriores y
            // conservar únicamente la cache de salas/eventos para esta cuenta.
            clearPersistedMatrixCredentials()

            val loginInfo = MatrixClient.LoginInfo(
                userId = UserId(resolvedUserId),
                deviceId = resolvedDeviceId,
                accessToken = accessToken,
                refreshToken = refreshToken?.takeIf { it.isNotBlank() },
            )
            val loginResult = createClientWithStoreRecovery { repositories, media ->
                MatrixClient.loginWith(
                    baseUrl = baseUrl,
                    repositoriesModuleFactory = { repositories },
                    mediaStoreModuleFactory = { media },
                    getLoginInfo = { _ -> Result.success(loginInfo) },
                    configuration = clientConfiguration(skipKeyUpload = true),
                )
            }

            loginResult.onSuccess { client ->
                matrixClient = client
                storedAccessToken = accessToken
                storedUserId = client.userId.full
                clientUsesBackofficeToken = true
                writeLastUser(client.userId.full)
                log.d(TAG) { "Login con token OK (${storedUserId}, device=$resolvedDeviceId)" }
                markClientAttached(client, fresh = true)
                seedSavedSyncToken(client)
                attachClientObservers(client)
            }.onFailure { error ->
                return failTokenLogin(error)
            }

            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failTokenLogin(e)
        }
    }

    /**
     * `GET /_matrix/client/v3/account/whoami` con Bearer token. Devuelve
     * `(userId, deviceId?)` o null si falla. Valida el token y obtiene el
     * deviceId real antes de crear el MatrixClient (no hay sesión todavía, así
     * que no se puede usar [authedHttpClient]).
     */
    private suspend fun whoAmIWithToken(baseUrl: String, accessToken: String): Pair<String, String?>? {
        val client = platformHttpClient()
        return try {
            val response = client.get("${baseUrl.trimEnd('/')}/_matrix/client/v3/account/whoami") {
                header("Authorization", "Bearer $accessToken")
            }
            if (response.status.value != 200) {
                log.w(TAG) { "whoami HTTP ${response.status}" }
                syncHealth.httpFailed("GET /account/whoami -> HTTP ${response.status.value}")
                return null
            }
            val obj = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val uid = obj["user_id"]?.jsonPrimitive?.contentOrNull ?: return null
            val dev = obj["device_id"]?.jsonPrimitive?.contentOrNull
            uid to dev
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(TAG) { "whoami fallo: ${e.message}" }
            syncHealth.httpFailed("GET /account/whoami -> ${describeMatrixFailure(e)}")
            null
        } finally {
            runCatching { client.close() }
        }
    }

    /**
     * Verifica si esta logueado en Matrix
     */
    fun isLoggedIn(): Boolean = matrixClient != null &&
            _connectionState.value == MatrixConnectionState.Connected

    /**
     * Obtiene el user ID del usuario logueado (ej: "@user:localhost")
     */
    fun getUserId(): String? = storedUserId ?: matrixClient?.userId?.full

    /**
     * Obtiene el access token de la sesion activa (para autenticacion con servicios externos)
     */
    fun getAccessToken(): String? = storedAccessToken

    /**
     * Establece el access token manualmente (ej: obtenido durante login)
     */
    fun setAccessToken(token: String) {
        storedAccessToken = token
    }

    // ─────────────────────────────────────────────────────────────────────────
    // TURN servers del homeserver (GET /_matrix/client/v3/voip/turnServer).
    // Trixnity 4.22.7 no tipa este endpoint, asi que se llama por HTTP directo
    // (mismo patron que el media download URL). Cache segun el ttl del server.
    // ─────────────────────────────────────────────────────────────────────────

    @kotlinx.serialization.Serializable
    private data class TurnServerResponse(
        val username: String? = null,
        val password: String? = null,
        val uris: List<String> = emptyList(),
        val ttl: Long? = null,
    )

    private var cachedTurnServers: List<com.eddyslarez.kmpsiprtc.data.models.IceServerInfo> = emptyList()
    @kotlin.concurrent.Volatile
    private var turnCacheExpiresAtMs: Long = 0L

    /**
     * HttpClient ktor de Trixnity, YA autenticado (el auth provider añade el
     * Bearer del access token a cada request). Es la vía correcta para los
     * endpoints que Trixnity 4.22 no tipa (voip/turnServer, etc.) — antes se
     * usaba un HttpClient propio con `storedAccessToken`, que nunca se asignaba
     * tras el login, dejando estos endpoints muertos.
     */
    private fun authedHttpClient(): io.ktor.client.HttpClient? =
        matrixClient?.api?.baseClient?.baseClient

    private fun apiBaseUrl(): String =
        matrixClient?.baseUrl?.toString()?.trimEnd('/') ?: config.homeserverUrl.trimEnd('/')

    @OptIn(kotlin.time.ExperimentalTime::class)
    suspend fun getTurnServers(): List<com.eddyslarez.kmpsiprtc.data.models.IceServerInfo> {
        val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
        if (now < turnCacheExpiresAtMs && cachedTurnServers.isNotEmpty()) {
            return cachedTurnServers
        }
        val client = authedHttpClient()
        if (client == null) {
            log.w(TAG) { "getTurnServers: sin sesion Matrix, usando solo STUN por defecto" }
            return emptyList()
        }
        return try {
            val response = client.get("${apiBaseUrl()}/_matrix/client/v3/voip/turnServer")
            if (response.status != io.ktor.http.HttpStatusCode.OK) {
                log.w(TAG) { "getTurnServers: HTTP ${response.status}" }
                return emptyList()
            }
            val body = response.bodyAsText()
            val parsed = json.decodeFromString<TurnServerResponse>(body)
            val servers = if (parsed.uris.isEmpty()) emptyList() else listOf(
                com.eddyslarez.kmpsiprtc.data.models.IceServerInfo(
                    urls = parsed.uris,
                    username = parsed.username,
                    credential = parsed.password,
                )
            )
            cachedTurnServers = servers
            // Renovar algo antes del vencimiento real (10% de margen, min 60s)
            val ttlMs = ((parsed.ttl ?: 3600L) * 1000L * 0.9).toLong().coerceAtLeast(60_000L)
            turnCacheExpiresAtMs = now + ttlMs
            log.d(TAG) { "TURN servers obtenidos: ${parsed.uris.size} uris, ttl=${parsed.ttl}s" }
            servers
        } catch (e: Exception) {
            log.w(TAG) { "getTurnServers fallo (${e.message}), usando solo STUN por defecto" }
            emptyList()
        }
    }

    /**
     * Obtiene los TURN del homeserver y los aplica al WebRtcManager antes de
     * crear el peer connection. Si no hay TURN disponibles, deja los STUN
     * por defecto (lista vacia = no tocar).
     */
    private suspend fun applyTurnServersToWebRtc() {
        try {
            val servers = getTurnServers()
            if (servers.isNotEmpty()) {
                webRtcManager.setIceServers(servers)
            }
        } catch (e: Exception) {
            log.w(TAG) { "applyTurnServersToWebRtc fallo: ${e.message}" }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Silenciar salas (push rules de tipo room, como Element).
    // PUT/DELETE /_matrix/client/v3/pushrules/global/room/{roomId}.
    // Trixnity 4.22.7 no tipa pushrules, asi que va por HTTP directo.
    // ─────────────────────────────────────────────────────────────────────────

    private val _mutedRooms = MutableStateFlow<Set<String>>(emptySet())
    /** Salas silenciadas (sincronizadas con las push rules del servidor). */
    val mutedRooms: StateFlow<Set<String>> = _mutedRooms.asStateFlow()

    /** Carga desde el servidor qué salas están silenciadas (rules room sin acciones). */
    suspend fun refreshMutedRooms() {
        val client = matrixClient ?: return
        try {
            val rules = client.api.push.getPushRules().getOrThrow()
            val muted = rules.global.room.orEmpty().mapNotNull { rule ->
                if (rule.enabled && rule.actions.isEmpty()) rule.roomId.full else null
            }.toSet()
            _mutedRooms.value = muted
            log.d(TAG) { "Muted rooms sincronizadas: ${muted.size}" }
        } catch (e: Exception) {
            log.w(TAG) { "refreshMutedRooms fallo: ${e.message}" }
        }
    }

    /** Silencia/des-silencia una sala (push rule room con actions=[], como Element). */
    suspend fun setRoomMuted(roomId: String, muted: Boolean): Result<Unit> {
        val client = matrixClient
            ?: return Result.failure(IllegalStateException("Not logged in"))
        return try {
            if (muted) {
                client.api.push.setPushRule(
                    "global",
                    net.folivo.trixnity.core.model.push.PushRuleKind.ROOM,
                    roomId,
                    net.folivo.trixnity.clientserverapi.model.push.SetPushRule.Request(
                        actions = setOf(),
                    ),
                ).getOrThrow()
            } else {
                // 404 al borrar una regla inexistente = ya estaba sin mute
                client.api.push.deletePushRule(
                    "global",
                    net.folivo.trixnity.core.model.push.PushRuleKind.ROOM,
                    roomId,
                ).onFailure { log.d(TAG) { "deletePushRule (ya sin mute): ${it.message}" } }
            }
            _mutedRooms.value = if (muted) _mutedRooms.value + roomId else _mutedRooms.value - roomId
            Result.success(Unit)
        } catch (e: Exception) {
            log.w(TAG) { "setRoomMuted fallo: ${e.message}" }
            Result.failure(e)
        }
    }

    fun isRoomMuted(roomId: String): Boolean = roomId in _mutedRooms.value

    // ─────────────────────────────────────────────────────────────────────────
    // Favoritos (m.tag "m.favourite" por sala, como Element). API tipada.
    // ─────────────────────────────────────────────────────────────────────────

    private val _favoriteRooms = MutableStateFlow<Set<String>>(emptySet())
    /** Salas marcadas como favoritas (tag m.favourite, sincronizado con el servidor). */
    val favoriteRooms: StateFlow<Set<String>> = _favoriteRooms.asStateFlow()

    /** Sincroniza desde el servidor qué salas tienen el tag m.favourite. */
    suspend fun refreshFavoriteRooms() {
        val client = matrixClient ?: return
        try {
            val ids = _rooms.value.map { it.id }
            if (ids.isEmpty()) return
            val favs = mutableSetOf<String>()
            for (id in ids) {
                val tags = client.api.room.getTags(client.userId, RoomId(id)).getOrNull() ?: continue
                val isFav = tags.tags.keys.any {
                    it is net.folivo.trixnity.core.model.events.m.TagEventContent.TagName.Favourite
                }
                if (isFav) favs += id
            }
            _favoriteRooms.value = favs
            log.d(TAG) { "Favoritos sincronizados: ${favs.size}" }
        } catch (e: Exception) {
            log.w(TAG) { "refreshFavoriteRooms fallo: ${e.message}" }
        }
    }

    /** Marca/desmarca una sala como favorita (tag m.favourite del servidor). */
    suspend fun setRoomFavorite(roomId: String, favorite: Boolean): Result<Unit> {
        val client = matrixClient
            ?: return Result.failure(IllegalStateException("Not logged in"))
        return try {
            if (favorite) {
                client.api.room.setTag(
                    client.userId,
                    RoomId(roomId),
                    "m.favourite",
                    net.folivo.trixnity.core.model.events.m.TagEventContent.Tag(0.5),
                ).getOrThrow()
            } else {
                client.api.room.deleteTag(
                    client.userId,
                    RoomId(roomId),
                    "m.favourite",
                ).onFailure { log.d(TAG) { "deleteTag (ya sin favorito): ${it.message}" } }
            }
            _favoriteRooms.value =
                if (favorite) _favoriteRooms.value + roomId else _favoriteRooms.value - roomId
            Result.success(Unit)
        } catch (e: Exception) {
            log.w(TAG) { "setRoomFavorite fallo: ${e.message}" }
            Result.failure(e)
        }
    }

    /**
     * Pausa el long-polling de sync. Útil para llamar desde un lifecycle hook
     * cuando la app pasa a background: ahorra batería + bandwidth y evita
     * mantener conexiones abiertas innecesariamente.
     *
     * Idempotente: si no hay cliente o ya está pausado, no hace nada.
     */
    suspend fun pauseSync() {
        // Política "siempre vivo": NO detenemos el sync al ir a background para
        // que sigan llegando los mensajes. (El proceso lo mantiene vivo el
        // foreground service de SIP en Android; en Desktop el proceso vive.)
        log.d(TAG) { "pauseSync ignorado (keep-alive): el sync de Matrix se mantiene activo" }
    }

    /**
     * Asegura que el sync esté corriendo (foreground, red recuperada, etc.).
     * Idempotente: solo reinicia si lleva tiempo sin respuesta o está detenido.
     */
    suspend fun resumeSync() {
        refreshSync("resume")
    }

    /**
     * Pone al día el sync sin cerrar la sesión. Con [force] reinicia también una petición que parece sana
     * (botón «Обновить», red recuperada: la conexión de la petición en curso puede estar muerta); sin él,
     * solo si no hay respuesta reciente o el bucle está detenido. Después repasa la sala abierta.
     */
    fun refreshSync(reason: String, force: Boolean = false) {
        scope.launch {
            val client = matrixClient ?: return@launch
            if (!wantSync || isSessionRevoked(client)) return@launch
            val last = syncHealth.state.value.lastSyncResponseAtMs
            val stale = last == null || nowMs() - last > MatrixSyncPolicy.FRESH_MS
            if (force || stale || client.syncState.value == SyncState.STOPPED) restartSync(client, reason)
            followedRoom?.let { scheduleTimelineBackfill(listOf(it), reason) }
        }
    }

    /** Repasa contra el servidor los últimos eventos de [roomId] y rellena el hueco hasta lo ya cargado. */
    fun catchUpRoom(roomId: String) {
        if (roomId.isBlank() || matrixClient == null) return
        followRoom(roomId)
        scheduleTimelineBackfill(listOf(roomId), "catch-up")
    }

    /**
     * Refleja el estado REAL del sync en [_connectionState] con [MatrixSyncPolicy.connectionState]:
     * «conectado» exige una respuesta de `/sync` reciente, y una sesión cerrada por el servidor se publica
     * como error con `M_UNKNOWN_TOKEN` para que la app pida credenciales nuevas a BackOffice.
     */
    private fun observeSyncStateForConnection() {
        val client = matrixClient ?: return
        syncConnectionJob?.cancel()
        syncConnectionJob = scope.launch {
            var wasLoggedIn = false
            combine(
                client.syncState,
                client.loginState,
                syncHealth.state.map { it.lastSyncResponseAtMs }.distinctUntilChanged(),
            ) { state, login, _ -> state to login }
                .collect { (state, login) ->
                    log.d(TAG) { "Matrix syncState = $state login=$login (wantSync=$wantSync)" }
                    // Un cierre duro vacía el almacén: el since guardado ya no corresponde a nada.
                    if (wasLoggedIn && login == MatrixClient.LoginState.LOGGED_OUT) deleteSavedSyncToken()
                    if (login == MatrixClient.LoginState.LOGGED_IN) wasLoggedIn = true
                    publishConnectionState(client)
                }
        }
    }

    private fun publishConnectionState(client: MatrixClient) {
        if (matrixClient !== client) return
        val revoked = isSessionRevoked(client)
        _connectionState.value = MatrixSyncPolicy.connectionState(
            syncState = client.syncState.value,
            loggedOut = revoked,
            wantSync = wantSync,
            lastSyncResponseAtMs = syncHealth.state.value.lastSyncResponseAtMs,
            nowMs = nowMs(),
        )
        syncHealth.update {
            it.copy(
                hasClient = true,
                wantSync = wantSync,
                syncState = client.syncState.value.name,
                loginState = client.loginState.value?.name,
                initialSyncDone = client.initialSyncDone.value,
                joinedRooms = _rooms.value.size,
                invitedRooms = pendingInviteJoins.value.size,
            )
        }
    }

    /**
     * Vigilante del gestor (uno para todos los clientes que se sucedan): cada [MatrixSyncPolicy.TICK_MS]
     * recalcula el estado, reinicia el sync al despertar el equipo y, si `/sync` deja de responder,
     * lo reinicia con espera creciente y sin rendirse; cada pocos intentos rehace el cliente.
     */
    private fun startSyncWatchdog() {
        if (syncWatchdogJob?.isActive == true) return
        recoveryAttempt = 0
        syncWatchdogJob = scope.launch {
            var previousTick = nowMs()
            while (isActive) {
                delay(MatrixSyncPolicy.TICK_MS)
                val now = nowMs()
                val woke = MatrixSyncPolicy.isWake(previousTick, now)
                val gap = now - previousTick
                previousTick = now
                if (!wantSync) continue
                val client = matrixClient ?: continue
                publishConnectionState(client)
                if (isSessionRevoked(client)) continue
                if (woke && config.recoverStalledSync) {
                    log.w(TAG) { "Equipo reanudado tras ${gap / 1000} s sin tick: se reinicia el sync" }
                    restartSync(client, "wake after ${gap / 1000}s")
                    continue
                }
                val health = syncHealth.state.value
                val lastProgress = maxOf(
                    health.lastSyncResponseAtMs ?: 0L,
                    health.clientCreatedAtMs ?: 0L,
                    health.lastRecoveryAtMs ?: 0L,
                )
                val state = client.syncState.value
                if (!config.recoverStalledSync && state != SyncState.STOPPED) continue
                if (!MatrixSyncPolicy.isStalled(state, lastProgress, now)) continue
                val attempt = recoveryAttempt + 1
                if (now - (health.lastRecoveryAtMs ?: 0L) < MatrixSyncPolicy.backoffMs(attempt)) continue
                recoveryAttempt = attempt
                val reason = "no /sync response, state=$state, attempt $attempt"
                when (MatrixSyncPolicy.recoveryFor(attempt, canRecreate = config.recoverStalledSync)) {
                    MatrixSyncRecovery.RESTART_SYNC -> restartSync(client, reason)
                    MatrixSyncRecovery.RECREATE_CLIENT -> if (!recreateClient(reason)) restartSync(client, reason)
                }
            }
        }
    }

    /** Corta la petición en curso (puede ir por una conexión muerta) y vuelve a lanzar el bucle. */
    private fun restartSync(client: MatrixClient, reason: String) {
        log.w(TAG) { "Reinicio del sync Matrix: $reason" }
        syncHealth.recovered(reason, recreated = false)
        syncStartJob?.cancel()
        syncStartJob = scope.launch {
            try {
                client.cancelSync()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                log.w(TAG) { "cancelSync falló: ${describeMatrixFailure(error)}" }
            }
            startSyncSafely(client)
        }
    }

    /**
     * Rehace el cliente con el mismo token y el mismo almacén, sin cerrar la sesión en el servidor. La
     * primera vez conserva el `since` (la base local corresponde a él); si tampoco así vuelve a
     * sincronizar, la siguiente arranca un sync inicial. Si el cliente nuevo no se puede crear (sin red),
     * el viejo sigue funcionando.
     */
    private suspend fun recreateClient(reason: String): Boolean = clientMutex.withLock {
        val old = matrixClient ?: return@withLock false
        if (!wantSync) return@withLock false
        val account = try {
            old.di.get<AccountStore>().getAccount()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            null
        }
        val accessToken = account?.accessToken
        if (account == null || accessToken == null) {
            log.w(TAG) { "No se puede rehacer el cliente Matrix sin token vigente ($reason)" }
            return@withLock false
        }
        log.w(TAG) { "Se rehace el cliente Matrix: $reason" }
        syncHealth.recovered(reason, recreated = true)
        val carriedBatchToken = account.syncBatchToken.takeIf { recreationsSinceProgress == 0 && config.persistSyncToken }
        recreationsSinceProgress++
        syncStartJob?.cancel()
        runCatching { old.cancelSync() }
        val loginInfo = MatrixClient.LoginInfo(
            userId = account.userId,
            deviceId = account.deviceId,
            accessToken = accessToken,
            refreshToken = account.refreshToken,
        )
        val created = createClientWithStoreRecovery { repositories, media ->
            MatrixClient.loginWith(
                baseUrl = old.baseUrl,
                repositoriesModuleFactory = { repositories },
                mediaStoreModuleFactory = { media },
                getLoginInfo = { _ -> Result.success(loginInfo) },
                configuration = clientConfiguration(skipKeyUpload = clientUsesBackofficeToken),
            )
        }
        val client = created.getOrElse { error ->
            log.e(TAG) { "No se pudo rehacer el cliente Matrix: ${describeMatrixFailure(error)}" }
            syncHealth.loginFailed(error)
            launchSync(old)
            return@withLock false
        }
        // Sin cancelación a medias: un cliente creado y no asignado quedaría abierto para siempre.
        val attached = withContext(NonCancellable) {
            if (!scope.isActive) {
                closeClient(client)
                return@withContext false
            }
            detachClientJobs()
            closeClient(old)
            val resumable = carriedBatchToken?.takeIf { storeMatchesSince(client) }
            if (resumable != null) {
                runCatching {
                    client.di.get<AccountStore>().updateAccount { it?.copy(syncBatchToken = resumable) }
                }.onFailure { log.w(TAG) { "No se pudo conservar el since: ${it.message}" } }
            } else {
                deleteSavedSyncToken()
            }
            matrixClient = client
            storedUserId = client.userId.full
            true
        }
        if (!attached) return@withLock false
        markClientAttached(client, fresh = false)
        attachClientObservers(client)
        followedRoom?.let { room ->
            followedRoom = null
            followRoom(room)
        }
        true
    }

    /**
     * Logout
     */
    suspend fun logout() = clientMutex.withLock {
        try {
            log.d { "Logging out from Matrix" }

            wantSync = false
            syncWatchdogJob?.cancel()
            syncWatchdogJob = null
            detachClientJobs()
            stopHighlightCounts()
            // Si el server rechaza el logout (token caducado, sin red), la
            // limpieza local debe ocurrir igualmente.
            runCatching { kotlinx.coroutines.withTimeoutOrNull(3_000) { matrixClient?.logout() } }
                .onFailure { log.w(TAG) { "Server logout fallo (continuando limpieza local): ${it.message}" } }
            matrixClient?.let { closeClient(it) }
            matrixClient = null
            storedUserId = null
            clientUsesBackofficeToken = false
            recoveryAttempt = 0
            recreationsSinceProgress = 0
            pendingInviteJoins.value = emptySet()
            rejectedHistoryTokens.clear()
            syncHealth.update {
                it.copy(hasClient = false, wantSync = false, syncState = null, loginState = null, userId = null, deviceId = null)
            }

            _connectionState.value = MatrixConnectionState.Disconnected
            _rooms.value = emptyList()
            _activeCall.value = null
            _messages.value = emptyMap()
            spaceChildJobs.values.forEach { it.cancel() }
            spaceChildJobs.clear()
            _spaceChildren.value = emptyMap()
            historicalLoaded.clear()
            previewLoaded.clear()
            historyCursors.value = emptyMap()
            latestPrevBatch.value = emptyMap()
            clearHistoryAccess()
            followJob?.cancel()
            followJob = null
            followedRoom = null

            // Borrar el store local: claves olm, BD de salas/mensajes y media.
            // Si algún archivo queda lockeado (Windows), el próximo login()
            // detecta el marcador last_user y vuelve a intentar la limpieza.
            clearLocalStore()

        } catch (e: Exception) {
            log.e(TAG, { "Logout error: $e" })
        }
    }

    /**
     * Registra el listener de WebRTC de Matrix en el CompositeWebRtcEventListener.
     * Esto permite que tanto SIP como Matrix reciban eventos WebRTC simultaneamente.
     */
    internal fun registerWebRtcListener(composite: com.eddyslarez.kmpsiprtc.services.webrtc.CompositeWebRtcEventListener) {
        composite.addListener(object : WebRtcEventListener {
            override fun onIceCandidate(candidate: String, sdpMid: String, sdpMLineIndex: Int) {
                // Enviar ICE candidate via Matrix cuando se descubre
                val call = _activeCall.value ?: return
                scope.launch {
                    sendIceCandidates(call.roomId, call.callId, listOf(
                        IceCandidate(candidate, sdpMid, sdpMLineIndex)
                    ))
                }
            }

            override fun onConnectionStateChange(state: WebRtcConnectionState) {
                log.d(TAG) { "WebRTC connection state changed (Matrix): $state" }
                val call = _activeCall.value ?: return

                when (state) {
                    WebRtcConnectionState.CONNECTED -> {
                        _activeCall.value = call.copy(state = MatrixCallState.CONNECTED)
                        callEventListener?.onCallStateChanged(call.callId, MatrixCallState.CONNECTED)
                    }
                    WebRtcConnectionState.DISCONNECTED, WebRtcConnectionState.FAILED -> {
                        _activeCall.value = call.copy(state = MatrixCallState.ENDED)
                        callEventListener?.onCallStateChanged(call.callId, MatrixCallState.ENDED)
                    }
                    else -> {}
                }
            }

            override fun onRemoteAudioTrack() {
                log.d(TAG) { "Remote audio track received" }
            }

            override fun onAudioDeviceChanged(device: AudioDevice?) {
                log.d(TAG) { "Audio device changed: $device" }
            }
        })
    }

    /**
     * Legacy: configura listener de WebRTC directamente (para cuando no hay composite)
     */
    private fun setupWebRtcListener() {
        // No-op: ahora se usa registerWebRtcListener() via wireMatrixManager()
        log.d(TAG) { "setupWebRtcListener() is now a no-op, using composite listener instead" }
    }

    /**
     * Texto de preview para la lista de salas, derivado del último evento del
     * timeline (como Element). Devuelve null para eventos no-mensaje (llamadas, etc.).
     */
    private fun previewTextOf(ev: TimelineEvent): String? {
        val content = ev.content?.getOrNull() as? RoomMessageEventContent ?: return null
        val name = (content as? RoomMessageEventContent.FileBased)?.fileName ?: content.body
        return when (content.type) {
            "m.image" -> "📷 $name"
            "m.video" -> "🎬 $name"
            "m.audio" -> "🎤 $name"
            "m.file" -> "📎 $name"
            else -> content.body
        }
    }

    /**
     * Observa cambios en Matrix (rooms, mensajes, eventos de llamada)
     */
    private fun highlightCountsPath() = "${matrixStoragePath()}/highlight_counts.json".toPath()

    private fun startHighlightCounts(client: MatrixClient) {
        highlightCountsUnsubscribe?.invoke()
        _highlightCounts.value = runCatching {
            MatrixHighlightCounts.decode(FileSystem.SYSTEM.read(highlightCountsPath()) { readUtf8() })
        }.getOrDefault(emptyMap())
        highlightCountsUnsubscribe = client.api.sync.subscribe(ClientEventEmitter.Priority.AFTER_DEFAULT) { syncEvents ->
            val syncRooms = syncEvents.syncResponse.room ?: return@subscribe
            val current = _highlightCounts.value
            val next = MatrixHighlightCounts.merge(
                current = current,
                joined = syncRooms.join.orEmpty().entries.associate { (roomId, joinedRoom) ->
                    roomId.full to joinedRoom.unreadNotifications?.highlightCount
                },
                left = syncRooms.leave.orEmpty().keys.map { it.full },
            )
            if (next !== current) {
                _highlightCounts.value = next
                runCatching {
                    FileSystem.SYSTEM.write(highlightCountsPath()) { writeUtf8(MatrixHighlightCounts.encode(next)) }
                }.onFailure { log.w(TAG) { "No se pudo guardar highlight_counts: ${it.message}" } }
            }
        }
    }

    private fun stopHighlightCounts() {
        highlightCountsUnsubscribe?.invoke()
        highlightCountsUnsubscribe = null
        _highlightCounts.value = emptyMap()
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeMatrixChanges() {
        val client = matrixClient ?: return

        startHighlightCounts(client)
        startSyncHealth(client)

        // Sincronizar salas silenciadas (push rules) al iniciar sesión
        scope.launch { refreshMutedRooms() }

        // Sincronizar favoritos (m.tag) cuando la lista de salas esté poblada
        scope.launch {
            runCatching {
                _rooms.first { it.isNotEmpty() }
                refreshFavoriteRooms()
            }
        }

        // Observar rooms - collectLatest + combine para reaccionar reactivamente a cada room flow
        roomsObserverJob?.cancel()
        roomsObserverJob = scope.launch {
            try {
                client.room.getAll().collectLatest { roomsMap ->
                    if (roomsMap.isEmpty()) {
                        _rooms.value = emptyList()
                        return@collectLatest
                    }
                    val myUserId = client.userId.full
                    val roomFlows: List<Flow<MatrixRoom?>> = roomsMap.entries.map { (roomId, roomFlow) ->
                        // Preview de la lista: combinamos cada sala con el cache compartido
                        // `_messages` (un único StateFlow, ligero) y con `_spaceChildren`
                        // (jerarquía de grupos). Así el preview y los hijos de un grupo se
                        // actualizan reactivamente SIN crear un flow pesado por sala.
                        combine(
                            roomFlow,
                            _messages,
                            _spaceChildren,
                            _highlightCounts,
                        ) { room, messagesMap, spaceChildren, highlightCounts ->
                            room?.let {
                                // ¿Es un Space (grupo) en lugar de una sala de chat?
                                val isSpace = it.createEventContent?.type is CreateEventContent.RoomType.Space

                                // Auto-join de invitaciones (UX tipo Element para DMs).
                                if (it.membership == Membership.INVITE) {
                                    autoJoinInvitedRoom(roomId.full)
                                }
                                // Al estar joineado: los grupos cargan sus hijos; las salas
                                // de chat cargan su historial (idempotente).
                                if (it.membership == Membership.JOIN) {
                                    if (isSpace) {
                                        observeSpaceChildren(roomId.full)
                                    } else {
                                        loadRoomPreview(roomId.full, it.unreadMessageCount.toInt())
                                    }
                                }

                                val heroes: List<String> = try {
                                    it.name?.heroes?.map { h -> h.full } ?: emptyList()
                                } catch (_: Throwable) { emptyList() }

                                val resolvedName = resolveRoomName(
                                    roomId = roomId.full,
                                    explicitName = it.name?.explicitName,
                                    isDirect = it.isDirect,
                                    myUserId = myUserId,
                                    heroes = heroes,
                                )

                                val cachedLast = messagesMap[roomId.full]?.lastOrNull()
                                val avatarMxc = it.avatarUrl
                                    ?.takeIf { mxc -> mxc.startsWith("mxc://") }

                                MatrixRoom(
                                    id = roomId.full,
                                    name = resolvedName,
                                    avatarUrl = avatarMxc,
                                    isDirect = it.isDirect,
                                    // Estado real de cifrado de la sala (m.room.encryption)
                                    isEncrypted = it.encrypted,
                                    // Contador real de no leídos que mantiene Trixnity
                                    unreadCount = it.unreadMessageCount.toInt(),
                                    lastMessage = cachedLast?.content,
                                    lastMessageTime = cachedLast?.timestamp,
                                    isSpace = isSpace,
                                    childRoomIds = if (isSpace) spaceChildren[roomId.full].orEmpty() else emptyList(),
                                    highlightCount = highlightCounts[roomId.full] ?: 0,
                                    memberCount = ((it.joinedMemberCount ?: 0L) + (it.invitedMemberCount ?: 0L)).toInt(),
                                    membership = it.membership.value,
                                )
                            }
                        }
                    }
                    combine(roomFlows) { rooms ->
                        rooms.filterNotNull()
                    }.collect { roomsList ->
                        // Orden tipo Element: actividad mas reciente primero.
                        // Al llegar un mensaje, el combine con _messages re-emite la
                        // sala con lastMessageTime nuevo y sube al principio.
                        _rooms.value = roomsList.sortedByDescending { it.lastMessageTime ?: 0L }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.e(TAG) { "Error observing rooms: ${e.message}" }
            }
        }

        // Observar mensajes y eventos de llamada via timeline
        timelineObserverJob?.cancel()
        timelineObserverJob = scope.launch {
            try {
                client.room.getTimelineEventsFromNowOn(
                    decryptionTimeout = 30.seconds
                ).collect { timelineEvent ->
                    try {
                        val eventRoomId = timelineEvent.roomId.full
                        val event = timelineEvent.event
                        val content = timelineEvent.content?.getOrNull()
                        val senderId = event.sender.full
                        val myUserId = matrixClient?.userId?.full ?: return@collect
                        log.d(TAG) { "TIMELINE-EVT room=$eventRoomId sender=$senderId type=${content?.let { it::class.simpleName } ?: "null"}" }

                        when (content) {
                            // Eventos de llamada Matrix (dedup por eventId en processCallEvent).
                            is CallEventContent -> processCallEvent(timelineEvent)
                            // Procesar mensajes de chat (texto + media). Antes se filtraba
                            // por sender != yo, lo que perdía mensajes propios al re-loguear.
                            // Ahora dedupe por event.id o por timestamp+sender+content si
                            // todavía está el optimista local.
                            is RoomMessageEventContent -> {
                                processRoomMessageContent(
                                    roomId = eventRoomId,
                                    eventId = event.id.full,
                                    senderId = senderId,
                                    timestamp = event.originTimestamp,
                                    content = content,
                                )
                                // Emitir entrante EN VIVO (de otros) para notificaciones.
                                if (senderId != myUserId) {
                                    val preview = (content as? RoomMessageEventContent.TextBased)?.body
                                        ?: when (content.type) {
                                            "m.image" -> "📷 Imagen"
                                            "m.video" -> "🎬 Vídeo"
                                            "m.audio" -> "🎤 Audio"
                                            "m.file" -> "📎 Archivo"
                                            else -> "Mensaje"
                                        }
                                    _incomingMessages.tryEmit(
                                        MatrixMessage(
                                            id = event.id.full,
                                            roomId = eventRoomId,
                                            senderId = senderId,
                                            senderDisplayName = extractDisplayName(senderId),
                                            content = preview,
                                            timestamp = event.originTimestamp,
                                            type = MessageType.TEXT,
                                            formattedBody = (content as? RoomMessageEventContent.TextBased)?.formattedBody,
                                            format = (content as? RoomMessageEventContent.TextBased)?.format,
                                            mentionedUserIds = (content as? RoomMessageEventContent.TextBased)?.mentions?.users.orEmpty().map { it.full }.toSet(),
                                            mentionsRoom = (content as? RoomMessageEventContent.TextBased)?.mentions?.room == true,
                                        )
                                    )
                                }
                            }
                            // Borrado (m.room.redaction): elimina el mensaje del cache.
                            // También aplica a reacciones redactadas (no-op si no estaba).
                            is RedactionEventContent -> {
                                removeMessage(eventRoomId, content.redacts.full)
                            }
                            else -> {
                                // content == null suele ser un evento CIFRADO que no se pudo
                                // descifrar (sin claves de sala / megolm) o que llegó sin
                                // descifrar. Antes se descartaba en silencio y la sala parecía
                                // vacía (MX2). Lo logueamos para que el problema sea visible.
                                if (content == null) {
                                    val decryptError = timelineEvent.content?.exceptionOrNull()
                                    log.w(TAG) {
                                        "Evento sin contenido utilizable en room=$eventRoomId " +
                                            "sender=$senderId (¿cifrado/indescifrable?): " +
                                            (decryptError?.message ?: "content=null")
                                    }
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.w(TAG) { "Error processing timeline event: ${e.message}" }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.e(TAG) { "Error observing messages: ${e.message}" }
            }
        }
    }

    /**
     * Cada respuesta de `/sync` marca el sync como vivo y guarda el `prev_batch` de cada sala para paginar con
     * tokens del servidor actual. El `next_batch` se guarda cuando Trixnity lo da por procesado (el siguiente
     * arranque sincroniza desde ahí en vez de rehacer el sync inicial de todas las salas): guardado al llegar
     * la respuesta, un cierre en mitad del proceso saltaba esa respuesta. Una sala con `timeline.limited` trae solo los
     * últimos eventos y deja un hueco que el flujo en vivo no entrega (pasa tras suspender el equipo o un
     * corte largo): para las salas ya cargadas en pantalla se rellena con [backfillLatest].
     */
    private fun startSyncHealth(client: MatrixClient) {
        syncHealthUnsubscribe?.invoke()
        syncHealthUnsubscribe = client.api.sync.subscribe(ClientEventEmitter.Priority.AFTER_DEFAULT) { syncEvents ->
            if (matrixClient !== client) return@subscribe
            syncHealth.syncResponded()
            recoveryAttempt = 0
            recreationsSinceProgress = 0
            val joined = syncEvents.syncResponse.room?.join.orEmpty()
            val prevBatches = joined.entries.mapNotNull { (roomId, room) ->
                room.timeline?.previousBatch?.let { roomId.full to it }
            }
            if (prevBatches.isNotEmpty()) latestPrevBatch.update { it + prevBatches }
            dropOwnOutdatedKeys(client)
            val limitedRooms = joined.filterValues { it.timeline?.limited == true }.keys.map { it.full }
            if (limitedRooms.isNotEmpty()) scheduleTimelineBackfill(limitedRooms, "limited sync")
        }
        scope.launch { dropOwnOutdatedKeys(client) }
        syncTokenJob?.cancel()
        syncTokenJob = scope.launch {
            client.di.get<AccountStore>().getAccountAsFlow()
                .mapNotNull { it?.syncBatchToken }
                .distinctUntilChanged()
                .collect { token -> if (matrixClient === client) saveSyncToken(client.userId.full, token) }
        }
    }

    /**
     * La subida de claves de este dispositivo se simula ([SkipMatrixKeyUpload]), así que el servidor nunca
     * lo lista en `/keys/query` y Trixnity reintentaba cada 10 s para siempre «updated outdated keys did not
     * contain our own device», con una transacción de escritura en cada intento. Sin E2EE en estas salas no
     * hace falta seguir las claves propias.
     */
    private suspend fun dropOwnOutdatedKeys(client: MatrixClient) {
        try {
            val keyStore = client.di.get<KeyStore>()
            if (client.userId in keyStore.getOutdatedKeys()) keyStore.updateOutdatedKeys { it - client.userId }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.w(TAG) { "No se pudieron soltar las claves propias pendientes: ${error.message}" }
        }
    }

    private fun syncTokenPath() = "${matrixStoragePath()}/$SYNC_TOKEN_FILE".toPath()

    /** El `since` solo vale junto a la base que lo produjo: no se guarda con almacén en memoria. */
    private fun saveSyncToken(userId: String, token: String) {
        if (!config.persistSyncToken || MatrixModuleFactory.lastStoreMode != "persistent") return
        runCatching { FileSystem.SYSTEM.write(syncTokenPath()) { writeUtf8("${userId.lowercase()}\n$token") } }
            .onFailure { log.w(TAG) { "No se pudo guardar el since: ${it.message}" } }
    }

    private fun readSavedSyncToken(userId: String): String? = runCatching {
        val lines = FileSystem.SYSTEM.read(syncTokenPath()) { readUtf8() }.trim().split('\n', limit = 2)
        lines.getOrNull(1)?.trim()?.takeIf { lines[0] == userId.lowercase() && it.isNotBlank() }
    }.getOrNull()

    private fun deleteSavedSyncToken() {
        runCatching { FileSystem.SYSTEM.delete(syncTokenPath()) }
    }

    /** Arranque incremental desde el `since` guardado con esta misma base. */
    private suspend fun seedSavedSyncToken(client: MatrixClient) {
        if (!config.persistSyncToken || MatrixModuleFactory.lastStoreMode != "persistent") {
            deleteSavedSyncToken()
            return
        }
        val token = readSavedSyncToken(client.userId.full) ?: return
        try {
            // Un since sobre una base sin salas (vaciada por un cierre de sesión o por Trixnity tras un login
            // fallido) traería solo las salas con novedades y el resto no aparecería nunca.
            if (client.di.get<RoomStore>().getAll().first().isEmpty()) {
                deleteSavedSyncToken()
                log.w(TAG) { "Base sin salas: se descarta el since guardado y se hace el sync inicial" }
                return
            }
            client.di.get<AccountStore>().updateAccount { it?.copy(syncBatchToken = token) }
            log.d(TAG) { "Sync incremental desde el since guardado" }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.w(TAG) { "No se pudo reutilizar el since guardado: ${error.message}" }
        }
    }

    /** Un `since` que el servidor rechaza se olvida: el siguiente intento hace el sync inicial. */
    private fun dropRejectedSyncToken() {
        deleteSavedSyncToken()
        val client = matrixClient ?: return
        scope.launch {
            runCatching { client.di.get<AccountStore>().updateAccount { it?.copy(syncBatchToken = null) } }
            log.w(TAG) { "El servidor rechazó el since; se rehace el sync inicial" }
        }
    }

    private fun scheduleTimelineBackfill(roomIds: Collection<String>, reason: String) {
        val client = matrixClient ?: return
        scope.launch {
            backfillMutex.withLock {
                roomIds.forEach { roomId ->
                    if (roomId !in historicalLoaded && roomId != followedRoom) return@forEach
                    if (backfillJobs[roomId]?.isActive == true) return@forEach
                    backfillJobs[roomId] = scope.launch {
                        delay(BACKFILL_SETTLE_MS)
                        try {
                            backfillPermits.withPermit { backfillLatest(client, roomId) }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            log.w(TAG) { "Relleno de $roomId ($reason) falló: ${error.message}" }
                        }
                    }
                }
            }
        }
    }

    /** Desde el último evento hacia atrás hasta enlazar con lo ya cargado (con tope), almacén y servidor. */
    private suspend fun backfillLatest(client: MatrixClient, roomId: String) {
        if (matrixClient !== client || roomId in _historyDenied.value) return
        historyLock(roomId).withLock {
            val known = _messages.value[roomId].orEmpty().mapTo(HashSet()) { it.id }
            val last = latestStoredEvent(client, roomId) ?: return@withLock
            applyTimelineEvent(last)
            if (last.eventId.full in known) return@withLock
            val (_, added) = pageHistory(
                client = client,
                roomId = roomId,
                start = HistoryCursor.Local(last),
                wantedMessages = Int.MAX_VALUE,
                maxEvents = BACKFILL_LIMIT,
                stopAt = known,
                recordStop = false,
            )
            syncHealth.update { it.copy(backfilledRooms = it.backfilledRooms + 1) }
            log.d(TAG) { "Relleno de $roomId: +$added mensajes" }
        }
    }

    /** Aplica un evento del almacén a la caché; true si era un mensaje nuevo (no una edición ni un borrado). */
    private fun applyTimelineEvent(event: TimelineEvent): Boolean = when (val content = event.content?.getOrNull()) {
        is RoomMessageEventContent -> {
            processRoomMessageContent(
                roomId = event.event.roomId.full,
                eventId = event.event.id.full,
                senderId = event.event.sender.full,
                timestamp = event.event.originTimestamp,
                content = content,
            )
            content.relatesTo !is RelatesTo.Replace
        }
        is RedactionEventContent -> {
            removeMessage(event.event.roomId.full, content.redacts.full)
            false
        }
        else -> false
    }

    // EventIds de eventos de llamada ya procesados, para no manejarlos dos veces
    // (los entrega tanto el observador global como el seguidor de sala).
    private val processedCallEvents = mutableSetOf<String>()

    /**
     * Procesa un evento m.call.* (invite/answer/candidates/hangup) recibido por
     * CUALQUIER observador (global o seguidor de sala), con dedup por eventId.
     * Esto arregla el caso en que el observador global no entrega los eventos de
     * llamada de ciertas salas, dejando la llamada colgada en "conectando".
     */
    @OptIn(kotlin.time.ExperimentalTime::class)
    private suspend fun processCallEvent(timelineEvent: TimelineEvent) {
        val content = timelineEvent.content?.getOrNull()
        if (content !is CallEventContent) return
        val eventId = timelineEvent.event.id.full
        if (!processedCallEvents.add(eventId)) return
        val roomId = timelineEvent.roomId.full
        val senderId = timelineEvent.event.sender.full
        val myUserId = matrixClient?.userId?.full ?: return
        if (senderId == myUserId) {
            // Eventos de NUESTRA propia cuenta (esta u otra sesion/dispositivo):
            // - Invite propio: somos el llamante en algun dispositivo -> no sonar aqui.
            // - Answer/Hangup propio: la llamada se atendio/colgo en OTRO dispositivo
            //   -> dejar de sonar localmente (comportamiento Element multi-device).
            when (content) {
                is CallEventContent.Answer -> stopLocalRingingIfHandledElsewhere(content.callId, "answered")
                is CallEventContent.Hangup -> stopLocalRingingIfHandledElsewhere(content.callId, "hungup")
                else -> log.d(TAG) {
                    "CALL-EVT propio ignorado (${content::class.simpleName}) room=$roomId"
                }
            }
            return
        }
        val ts = timelineEvent.event.originTimestamp
        log.d(TAG) { "CALL-EVT ${content::class.simpleName} room=$roomId from=$senderId" }
        when (content) {
            is CallEventContent.Invite -> {
                handleCallInvite(roomId, senderId, content)
                addCallEventMessage(roomId, eventId, senderId, ts, MessageType.CALL_INVITE)
            }
            is CallEventContent.Answer -> {
                handleCallAnswer(roomId, senderId, content)
                addCallEventMessage(roomId, eventId, senderId, ts, MessageType.CALL_ANSWER)
            }
            is CallEventContent.Hangup -> {
                handleCallHangup(roomId, senderId, content)
                addCallEventMessage(roomId, eventId, senderId, ts, MessageType.CALL_HANGUP)
            }
            is CallEventContent.Candidates -> handleCallCandidates(roomId, senderId, content)
            else -> { /* otros m.call.* (select_answer, negotiate…) no soportados */ }
        }
    }

    /**
     * La llamada que esta sonando AQUI fue atendida/colgada en otro dispositivo
     * de la misma cuenta: parar el ring local y limpiar estado.
     */
    private fun stopLocalRingingIfHandledElsewhere(callId: String, how: String) {
        try {
            val call = _activeCall.value ?: return
            if (call.callId != callId) return
            if (call.state != MatrixCallState.RINGING) return
            log.d(TAG) { "Call $callId $how on another device - stopping local ring" }
            CallStateManager.callEnded(callId, sipReason = "handled_elsewhere")
            sipCoreManager?.notifyCallStateChanged(CallState.ENDED)
            _activeCall.value = null
        } catch (e: Exception) {
            log.e(TAG) { "Error stopping local ring: ${e.message}" }
        }
    }

    /**
     * Maneja m.call.invite recibido
     */
    @OptIn(kotlin.time.ExperimentalTime::class)
    private suspend fun handleCallInvite(
        roomId: String,
        senderId: String,
        content: CallEventContent.Invite
    ) {
        try {
            log.d(TAG) { "Received m.call.invite from $senderId in $roomId" }
            // Seguir la sala para recibir candidates/hangup del otro extremo aunque
            // el observador global no entregue eventos de esta sala.
            followRoom(roomId)

            val callId = content.callId
            val sdp = content.offer.sdp

            // Glare (ambos lados llaman a la vez, regla Element/MSC2746): gana el
            // callId lexicograficamente menor. Si perdemos, colgamos nuestra
            // saliente y atendemos el invite entrante; si ganamos, lo ignoramos
            // (el otro lado cedera al recibir nuestro invite).
            val existing = _activeCall.value
            if (existing != null && existing.roomId == roomId && existing.callId != callId &&
                existing.state == MatrixCallState.INVITING
            ) {
                if (callId < existing.callId) {
                    log.w(TAG) { "Glare: cediendo nuestra saliente ${existing.callId} ante $callId" }
                    try { hangupCall(existing.callId) } catch (_: Exception) {}
                } else {
                    log.w(TAG) { "Glare: ignorando invite $callId, nuestra ${existing.callId} gana" }
                    return
                }
            }

            val call = MatrixCall(
                callId = callId,
                roomId = roomId,
                isVideo = false,
                state = MatrixCallState.RINGING,
                remoteSdp = sdp,
                participants = listOf(senderId)
            )

            _activeCall.value = call

            // NO inicializar WebRTC aqui (se hara en acceptCall via CallManager)

            // Alimentar CallStateManager con CallData de tipo Matrix
            val callerName = extractDisplayName(senderId).ifBlank { resolveCallDisplayName(roomId) }
            val callData = CallData(
                callId = callId,
                from = senderId,
                to = matrixClient?.userId?.full ?: "",
                direction = CallDirections.INCOMING,
                startTime = kotlin.time.Clock.System.now().toEpochMilliseconds(),
                callType = CallType.MATRIX_INTERNAL,
                roomId = roomId,
                remoteSdp = sdp,
                remoteDisplayName = callerName,
                sipName = callerName,
            )
            CallStateManager.incomingCallReceived(callId, senderId, callData)

            // Notificar a SipCoreManager para que dispare la UI de llamada entrante
            sipCoreManager?.notifyCallStateChanged(CallState.INCOMING_RECEIVED)

            // Notificar listeners legacy de Matrix
            callEventListener?.onIncomingCall(call)
            callEventListener?.onCallStateChanged(callId, MatrixCallState.RINGING)

        } catch (e: Exception) {
            log.e(TAG) { "Error handling call invite: ${e.message}" }
        }
    }

    /**
     * Maneja m.call.answer recibido (la otra parte acepto nuestra llamada saliente)
     */
    private suspend fun handleCallAnswer(
        roomId: String,
        senderId: String,
        content: CallEventContent.Answer
    ) {
        try {
            log.d(TAG) { "Received m.call.answer from $senderId in $roomId" }

            val sdp = content.answer.sdp
            val call = _activeCall.value ?: return

            // Setear remote SDP
            webRtcManager.setRemoteDescription(sdp, SdpType.ANSWER)

            // Habilitar audio
            webRtcManager.setAudioEnabled(true)

            // Actualizar estado local de Matrix
            _activeCall.value = call.copy(
                state = MatrixCallState.CONNECTED,
                remoteSdp = sdp
            )

            // Alimentar CallStateManager
            CallStateManager.callConnected(call.callId, 200)
            CallStateManager.streamsRunning(call.callId)
            sipCoreManager?.notifyCallStateChanged(CallState.STREAMS_RUNNING)

            // Notificar listeners legacy de Matrix
            callEventListener?.onCallAnswered(call.callId)
            callEventListener?.onCallStateChanged(call.callId, MatrixCallState.CONNECTED)

        } catch (e: Exception) {
            log.e(TAG) { "Error handling call answer: ${e.message}" }
        }
    }

    /**
     * Maneja m.call.hangup recibido (la otra parte colgo)
     */
    private fun handleCallHangup(
        roomId: String,
        senderId: String,
        content: CallEventContent.Hangup
    ) {
        try {
            log.d(TAG) { "Received m.call.hangup from $senderId in $roomId" }

            val reason = content.reason?.name
            val call = _activeCall.value ?: return

            // Limpiar WebRTC
            webRtcManager.closePeerConnection()

            // Alimentar CallStateManager
            CallStateManager.callEnded(call.callId, sipReason = reason)
            sipCoreManager?.notifyCallStateChanged(CallState.ENDED)

            // Actualizar estado local de Matrix
            _activeCall.value = call.copy(state = MatrixCallState.ENDED)
            _activeCall.value = null

            // Notificar listeners legacy de Matrix
            callEventListener?.onCallHangup(call.callId, reason)
            callEventListener?.onCallStateChanged(call.callId, MatrixCallState.ENDED)

        } catch (e: Exception) {
            log.e(TAG) { "Error handling call hangup: ${e.message}" }
        }
    }

    /**
     * Maneja m.call.candidates recibido
     */
    private suspend fun handleCallCandidates(
        roomId: String,
        senderId: String,
        content: CallEventContent.Candidates
    ) {
        try {
            log.d(TAG) { "Received m.call.candidates from $senderId in $roomId" }

            // Agregar ICE candidates al WebRTC
            content.candidates.forEach { candidate ->
                webRtcManager.addIceCandidate(
                    candidate.candidate,
                    candidate.sdpMid,
                    candidate.sdpMLineIndex?.toInt() ?: 0
                )
            }

        } catch (e: Exception) {
            log.e(TAG) { "Error handling call candidates: ${e.message}" }
        }
    }

    /**
     * Extrae el nombre de usuario legible de un ID Matrix completo.
     * "@usuario:servidor.com" → "usuario"
     */
    private fun extractDisplayName(userId: String): String {
        return userId.substringAfter("@").substringBefore(":").takeIf { it.isNotBlank() } ?: userId
    }

    /**
     * Procesa un mensaje (texto o media). Decide el tipo a partir del
     * `msgtype` Matrix (`content.type` String estándar) en lugar de pattern
     * matching sobre subtipos sealed — `content.type` es campo público de
     * la interfaz `RoomMessageEventContent` y siempre compila.
     *
     * Por ahora la `mxcUrl` se deja en null para mensajes media. La UI
     * los mostrará como texto con su nombre. Cuando se haga el wire-up de
     * Coil/AsyncImage en las burbujas, se reactivará el extracción de
     * url usando un cast seguro a RoomMessageEventContent.FileBased.
     */
    private fun processRoomMessageContent(
        roomId: String,
        eventId: String,
        senderId: String,
        timestamp: Long,
        content: RoomMessageEventContent,
    ) {
        // 1) Edición (m.replace): no es un mensaje nuevo, actualiza el original.
        val relatesTo = content.relatesTo
        if (relatesTo is RelatesTo.Replace) {
            val newContent = relatesTo.newContent as? RoomMessageEventContent
            val newBody = newContent?.body ?: content.body.removePrefix("* ")
            val newHtml = (newContent as? RoomMessageEventContent.TextBased)?.formattedBody
                ?: (content as? RoomMessageEventContent.TextBased)?.formattedBody
            applyEdit(roomId, relatesTo.eventId.full, newBody, newHtml)
            return
        }

        // 2) Relaciones reply / thread y marcas de BackOffice para el modelo.
        val fields = roomMessageFields(content)
        val media = fields.media

        if (media == null) {
            upsertTextMessage(
                roomId = roomId,
                eventId = eventId,
                senderId = senderId,
                body = fields.body,
                timestamp = timestamp,
                type = fields.type,
                replyToEventId = fields.replyToEventId,
                threadRootId = fields.threadRootId,
                formattedBody = fields.formattedBody,
                format = fields.format,
                mentionedUserIds = fields.mentionedUserIds,
                mentionsRoom = fields.mentionsRoom,
                backofficeChainRoot = fields.chainRoot,
                reactionRequiredTerm = fields.reactionRequiredTerm,
                reactionRequiredDue = fields.reactionRequiredDue,
                isDutyMessage = fields.isDutyMessage,
                backofficeContent = fields.backofficeContent,
            )
        } else {
            // En salas CIFRADAS la media viaja como `file` (EncryptedFile) y `url`
            // es null — exponemos el mxc del file para que la UI sepa que hay
            // media; la descarga descifrada va por getMediaBytesForEvent().
            upsertMediaMessage(
                roomId = roomId,
                eventId = eventId,
                senderId = senderId,
                timestamp = timestamp,
                type = fields.type,
                mxcUrl = media.mxcUrl,
                fileName = media.fileName,
                replyToEventId = fields.replyToEventId,
                threadRootId = fields.threadRootId,
                fields = fields,
            )
        }
    }

    /** Mensaje para un evento leído del servidor; no toca la caché del timeline. */
    private fun messageFromFields(
        roomId: String,
        eventId: String,
        senderId: String,
        timestamp: Long,
        fields: RoomMessageFields,
    ): MatrixMessage {
        val media = fields.media
        return MatrixMessage(
            id = eventId,
            roomId = roomId,
            senderId = senderId,
            senderDisplayName = extractDisplayName(senderId),
            content = media?.fileName ?: fields.body,
            timestamp = timestamp,
            type = fields.type,
            mediaUrl = media?.mxcUrl?.let { resolveMxcToHttpUrl(it) },
            mxcUrl = media?.mxcUrl,
            fileName = media?.fileName,
            replyToEventId = fields.replyToEventId,
            threadRootId = fields.threadRootId,
            formattedBody = if (media == null) fields.formattedBody else null,
            format = if (media == null) fields.format else null,
            mentionedUserIds = fields.mentionedUserIds,
            mentionsRoom = fields.mentionsRoom,
            backofficeChainRoot = fields.chainRoot,
            reactionRequiredTerm = fields.reactionRequiredTerm,
            reactionRequiredDue = fields.reactionRequiredDue,
            isDutyMessage = fields.isDutyMessage,
            backofficeContent = fields.backofficeContent,
            mimeType = media?.mimeType,
            fileSize = media?.size,
            mediaWidth = media?.width,
            mediaHeight = media?.height,
            caption = media?.caption,
            captionFormattedBody = media?.captionFormattedBody,
            isMediaEncrypted = media?.encrypted == true,
        )
    }

    /**
     * Aplica una edición (m.replace) al mensaje original: actualiza su contenido
     * y lo marca como editado. Si el original aún no está en el cache, no hace nada.
     */
    private fun applyEdit(roomId: String, targetEventId: String, newBody: String, newFormattedBody: String? = null) {
        val current = _messages.value[roomId] ?: return
        val idx = current.indexOfFirst { it.id == targetEventId }
        if (idx < 0) return
        val updated = current.toMutableList().apply {
            set(idx, this[idx].copy(
                content = newBody,
                isEdited = true,
                formattedBody = newFormattedBody ?: this[idx].formattedBody,
            ))
        }
        _messages.value = _messages.value + (roomId to updated)
    }

    /**
     * Inserta una media (imagen/vídeo/audio/archivo) en el cache con dedupe.
     * Resuelve `mxc://server/id` a una URL HTTPS lista para Coil/AsyncImage.
     */
    private fun upsertMediaMessage(
        roomId: String,
        eventId: String,
        senderId: String,
        timestamp: Long,
        type: MessageType,
        mxcUrl: String?,
        fileName: String,
        replyToEventId: String? = null,
        threadRootId: String? = null,
        fields: RoomMessageFields? = null,
    ) {
        val current = _messages.value[roomId] ?: emptyList()
        if (current.any { it.id == eventId }) return

        val httpUrl = mxcUrl?.let { resolveMxcToHttpUrl(it) }

        val msg = MatrixMessage(
            id = eventId,
            roomId = roomId,
            senderId = senderId,
            senderDisplayName = extractDisplayName(senderId),
            content = fileName,
            timestamp = timestamp,
            type = type,
            mediaUrl = httpUrl,
            mxcUrl = mxcUrl,
            fileName = fileName,
            replyToEventId = replyToEventId,
            threadRootId = threadRootId,
            mentionedUserIds = fields?.mentionedUserIds.orEmpty(),
            mentionsRoom = fields?.mentionsRoom == true,
            backofficeChainRoot = fields?.chainRoot,
            reactionRequiredTerm = fields?.reactionRequiredTerm,
            reactionRequiredDue = fields?.reactionRequiredDue,
            isDutyMessage = fields?.isDutyMessage == true,
            backofficeContent = fields?.backofficeContent,
            mimeType = fields?.media?.mimeType,
            fileSize = fields?.media?.size,
            mediaWidth = fields?.media?.width,
            mediaHeight = fields?.media?.height,
            caption = fields?.media?.caption,
            captionFormattedBody = fields?.media?.captionFormattedBody,
            isMediaEncrypted = fields?.media?.encrypted == true,
        )

        // Reemplazar optimista local. NO exigimos igualdad de fileName: el nombre
        // del eco del servidor suele diferir del optimista (p. ej. "voice-1947.wav"),
        // lo que dejaba la nota de voz propia con spinner infinito (sin mxc). Basta
        // con sender + tipo + cercanía temporal.
        val replaceIdx = current.indexOfFirst { existing ->
            existing.id.startsWith("local_") &&
                existing.senderId == senderId &&
                existing.type == type &&
                kotlin.math.abs(existing.timestamp - timestamp) < 60_000L
        }
        val updated = if (replaceIdx >= 0) {
            current.toMutableList().apply { set(replaceIdx, msg) }
        } else {
            (current + msg).sortedBy { it.timestamp }
        }
        _messages.value = _messages.value + (roomId to updated)
    }

    /**
     * Convierte `mxc://server.com/mediaId` → URL HTTPS de descarga via el
     * homeserver actual del cliente Matrix.
     *
     * Endpoint: `${baseUrl}/_matrix/media/v3/download/{server}/{mediaId}`.
     * Adjuntamos `?access_token=…` para que los clientes puedan abrir la URL
     * sin headers (Coil network-ktor incluirá cualquier query param tal cual).
     *
     * Devuelve null si la URI no es válida o no tenemos token de acceso.
     */
    /**
     * Descarga los bytes de la media de un EVENTO concreto, manejando también
     * salas cifradas: si el content trae `file` (EncryptedFile), descarga y
     * DESCIFRA vía el MediaService de Trixnity; si trae `url`, descarga normal.
     * Es el camino correcto para notas de voz/adjuntos que la descarga directa
     * por mxc no cubre cuando hay E2EE.
     */
    suspend fun getMediaBytesForEvent(roomId: String, eventId: String, maxSize: Long? = null): ByteArray? {
        val client = matrixClient ?: return null
        return try {
            // Sin fetchTimeout, un evento que no está en el almacén lanzaba el relleno de huecos sin fin de
            // Trixnity; los que llegaron por `/messages` se piden directamente al servidor.
            val stored = withTimeoutOrNull(10_000L) {
                client.room.getTimelineEvent(RoomId(roomId), EventId(eventId)) { fetchTimeout = Duration.ZERO }
                    .first { it == null || it.content != null }
            }
            val eventContent = if (stored != null) {
                stored.content?.getOrNull()
            } else {
                val event = withTimeoutOrNull(HISTORY_PAGE_TIMEOUT_MS) {
                    client.api.room.getEvent(RoomId(roomId), EventId(eventId)).getOrNull()
                }
                event?.let { readableContent(client, it) }
            } ?: run {
                log.w(TAG) { "getMediaBytesForEvent: evento $eventId no disponible" }
                return null
            }
            if (eventContent is RoomMessageEventContent.Unknown) {
                val rawFile = eventContent.raw.objectField("file")?.let {
                    runCatching { json.decodeFromJsonElement(EncryptedFile.serializer(), it) }.getOrNull()
                }
                return if (rawFile != null) {
                    client.media.getEncryptedMedia(rawFile).getOrThrow().toByteArray(maxSize = maxSize)
                } else {
                    eventContent.raw.stringField("url")?.let { fileManager.getMediaBytes(it, maxSize) }
                }
            }
            val content = eventContent as? RoomMessageEventContent.FileBased ?: return null
            val encrypted = content.file
            if (encrypted != null) {
                client.media.getEncryptedMedia(encrypted).getOrThrow().toByteArray(maxSize = maxSize)
            } else {
                content.url?.let { fileManager.getMediaBytes(it, maxSize) }
            }
        } catch (e: Exception) {
            log.w(TAG) { "getMediaBytesForEvent fallo ($eventId): ${e.message}" }
            null
        }
    }

    private fun resolveMxcToHttpUrl(mxc: String): String? {
        if (!mxc.startsWith("mxc://")) return null
        val rest = mxc.removePrefix("mxc://")
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        val serverName = rest.substring(0, slash)
        val mediaId = rest.substring(slash + 1)
        if (mediaId.isEmpty()) return null
        val baseUrl = config.homeserverUrl.trimEnd('/')
        val token = storedAccessToken
        val tokenQuery = if (!token.isNullOrBlank()) "?access_token=$token" else ""
        return "$baseUrl/_matrix/media/v3/download/$serverName/$mediaId$tokenQuery"
    }

    /**
     * Inserta o actualiza un mensaje de texto en el cache `_messages` con
     * deduplicación inteligente:
     *
     *   1. Si ya existe un mensaje con `event.id` igual → ignora (eco doble).
     *   2. Si existe un mensaje optimista local (id="local_…") del MISMO sender
     *      con el MISMO contenido y timestamp ±10 segundos → lo reemplaza por
     *      el real (preservando posición + id de servidor para futuras dedupes).
     *   3. Si no, lo añade respetando orden cronológico por timestamp.
     */
    private fun upsertTextMessage(
        roomId: String,
        eventId: String,
        senderId: String,
        body: String,
        timestamp: Long,
        type: MessageType = MessageType.TEXT,
        replyToEventId: String? = null,
        threadRootId: String? = null,
        formattedBody: String? = null,
        format: String? = null,
        mentionedUserIds: Set<String> = emptySet(),
        mentionsRoom: Boolean = false,
        backofficeChainRoot: String? = null,
        reactionRequiredTerm: String? = null,
        reactionRequiredDue: String? = null,
        isDutyMessage: Boolean = false,
        backofficeContent: String? = null,
    ) {
        val current = _messages.value[roomId] ?: emptyList()

        // 1) Dedupe exacta por eventId
        if (current.any { it.id == eventId }) return

        val newMessage = MatrixMessage(
            id = eventId,
            roomId = roomId,
            senderId = senderId,
            senderDisplayName = extractDisplayName(senderId),
            content = body,
            timestamp = timestamp,
            type = type,
            replyToEventId = replyToEventId,
            threadRootId = threadRootId,
            formattedBody = formattedBody,
            format = format,
            mentionedUserIds = mentionedUserIds,
            mentionsRoom = mentionsRoom,
            backofficeChainRoot = backofficeChainRoot,
            reactionRequiredTerm = reactionRequiredTerm,
            reactionRequiredDue = reactionRequiredDue,
            isDutyMessage = isDutyMessage,
            backofficeContent = backofficeContent,
        )

        // 2) Buscar optimista local del mismo sender+content+timestamp cercano
        val replaceIdx = current.indexOfFirst { existing ->
            existing.id.startsWith("local_") &&
                existing.senderId == senderId &&
                existing.content == body &&
                kotlin.math.abs(existing.timestamp - timestamp) < 10_000L
        }

        val updated = if (replaceIdx >= 0) {
            log.d(TAG) { "UPSERT replace-optimistic room=$roomId event=$eventId" }
            current.toMutableList().apply { set(replaceIdx, newMessage) }
        } else {
            log.d(TAG) { "UPSERT insert-new room=$roomId event=$eventId sender=$senderId" }
            // 3) Insertar manteniendo orden cronológico (mayor timestamp al final)
            val combined = (current + newMessage).sortedBy { it.timestamp }
            combined
        }
        _messages.value = _messages.value + (roomId to updated)
    }

    // Cache de rooms cuyo timeline histórico ya cargamos en esta sesión, para
    // no relanzar la carga cada vez que el observer re-emite.
    /**
     * Colecta los hijos (m.space.child) de un Space y los publica en
     * [_spaceChildren]. Idempotente por space. Un hijo se considera presente si
     * su evento `m.space.child` tiene `via` no vacío (vacío = removido del grupo).
     * Los hijos se ordenan por el campo `order` del evento (como Element).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeSpaceChildren(spaceId: String) {
        val client = matrixClient ?: return
        if (spaceChildJobs[spaceId]?.isActive == true) return
        spaceChildJobs[spaceId] = scope.launch {
            try {
                client.room.getAllState(RoomId(spaceId), ChildEventContent::class)
                    .flatMapLatest { byChild ->
                        if (byChild.isEmpty()) {
                            flowOf(emptyList<Pair<String, String?>>())
                        } else {
                            val flows = byChild.entries.map { (childRoomId, evFlow) ->
                                evFlow.map { ev ->
                                    val content = ev?.content
                                    if (content is ChildEventContent && content.via.isNotEmpty()) {
                                        childRoomId to content.order
                                    } else null
                                }
                            }
                            combine(flows) { arr -> arr.filterNotNull() }
                        }
                    }
                    .collect { children ->
                        val ordered = children
                            .sortedWith(compareBy({ it.second ?: "￿" }, { it.first }))
                            .map { it.first }
                        _spaceChildren.value = _spaceChildren.value + (spaceId to ordered)
                    }
            } catch (e: Exception) {
                log.w(TAG) { "observeSpaceChildren($spaceId) failed: ${e.message}" }
                spaceChildJobs.remove(spaceId)
            }
        }
    }

    // Salas con la historia cargada al abrirlas y salas con solo la vista previa del árbol.
    private val historicalLoaded = MatrixIdSet()
    private val previewLoaded = MatrixIdSet()
    private val previewPermits = Semaphore(2)

    /** Dónde sigue la historia de una sala hacia atrás: en el almacén local, en el servidor o en su inicio. */
    private sealed interface HistoryCursor {
        data class Local(val event: TimelineEvent) : HistoryCursor
        data class Remote(val token: String) : HistoryCursor
        data object Start : HistoryCursor
    }

    private sealed interface HistoryPage {
        data class Loaded(val events: List<ClientEvent.RoomEvent<*>>, val end: String?) : HistoryPage
        data object InvalidToken : HistoryPage
        data class Unavailable(val status: Int) : HistoryPage
        data object Failed : HistoryPage
    }

    private val historyCursors = MutableStateFlow<Map<String, HistoryCursor>>(emptyMap())

    private val _historyDenied = MutableStateFlow<Map<String, Int>>(emptyMap())

    /**
     * Salas cuya historia niega el servidor (`/messages` o `/context` con 403) y su código: no se es miembro, aunque
     * el almacén local diga lo contrario. Mientras dure no se vuelve a pedir su historia; se limpia al unirse.
     */
    val historyDenied: StateFlow<Map<String, Int>> = _historyDenied.asStateFlow()

    /** Cómo acabó la última lectura de historia de cada sala, para el diagnóstico de la apertura. */
    private val historyStops = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Eventos para los que ya se pidió `/context` en busca de un token de historia que el almacén no tenía. */
    private val contextTokenTried = MatrixIdSet()

    /** `prev_batch` del último sync de cada sala: un token recién emitido por el servidor actual. */
    private val latestPrevBatch = MutableStateFlow<Map<String, String>>(emptyMap())

    /**
     * Tokens de historia que el servidor rechazó en esta sesión. No se borran del almacén: sin hueco, la
     * sala que no tuvo sync en la sesión siguiente se daba por empezada en ese evento y lo anterior no se veía.
     */
    private val rejectedHistoryTokens = MatrixIdSet()
    private val historyLocksGuard = Mutex()
    private val historyLocks = mutableMapOf<String, Mutex>()

    private suspend fun historyLock(roomId: String): Mutex =
        historyLocksGuard.withLock { historyLocks.getOrPut(roomId) { Mutex() } }

    /**
     * Espera a que un TimelineEvent quede resuelto (contenido no nulo) antes de
     * usarlo. Trixnity emite primero el evento crudo (content=null si está
     * cifrado) y, tras descifrar en segundo plano, una segunda emisión con el
     * contenido ya resuelto (éxito o fallo de descifrado) — un simple
     * `.firstOrNull()` cancela el flow apenas llega la primera emisión, ANTES
     * de que el descifrado interno de Trixnity siquiera empiece a correr. Eso
     * dejaba el mensaje "invisible" para siempre en `_messages` aunque el
     * servidor sí lo tuviera: la sala mostraba el contador de no-leídos real
     * pero el historial aparecía vacío. Con este helper esperamos la segunda
     * emisión (con límite de tiempo) en vez de cortar en la primera.
     */
    private suspend fun awaitDecryptedTimelineEvent(
        flow: Flow<TimelineEvent?>,
        timeout: Duration = 8.seconds,
    ): TimelineEvent? {
        var latest: TimelineEvent? = null
        withTimeoutOrNull(timeout) {
            flow.firstOrNull { tev ->
                latest = tev
                tev == null || tev.content != null
            }
        }
        return latest
    }

    /**
     * Último evento de la sala en el almacén, sin ir al servidor. Con `fetchTimeout` por defecto (infinito)
     * Trixnity rellena huecos con `fillTimelineGaps`, que reintenta sin fin en su propio ámbito: con un
     * token que el servidor rechaza («Invalid `from` token») cada llamada dejaba un bucle vivo para siempre,
     * y cientos de ellos agotaban el pool de lectura de SQLite.
     */
    private suspend fun latestStoredEvent(client: MatrixClient, roomId: String): TimelineEvent? {
        val flow = withTimeoutOrNull(5_000L) {
            client.room.getLastTimelineEvent(RoomId(roomId)) { fetchTimeout = Duration.ZERO }.first()
        } ?: return null
        return awaitDecryptedTimelineEvent(flow)
    }

    private suspend fun storedPrevious(client: MatrixClient, event: TimelineEvent): TimelineEvent? {
        val flow = client.room.getPreviousTimelineEvent(event) { fetchTimeout = Duration.ZERO } ?: return null
        return awaitDecryptedTimelineEvent(flow)
    }

    private fun remoteCursorBefore(roomId: String, event: TimelineEvent): HistoryCursor {
        event.gap?.batchBefore?.takeIf { it !in rejectedHistoryTokens }?.let { return HistoryCursor.Remote(it) }
        if (event.event.content is CreateEventContent) return HistoryCursor.Start
        return latestPrevBatch.value[roomId]?.takeIf { it !in rejectedHistoryTokens }?.let { HistoryCursor.Remote(it) }
            ?: HistoryCursor.Start
    }

    /**
     * Trixnity solo marca hueco antes de un tramo del sync con `limited`: sin él, y sin `prev_batch` en esta sesión,
     * la historia parecía empezar en el evento más viejo del almacén. `/context` da el token de antes de ese evento.
     */
    private suspend fun contextCursorBefore(client: MatrixClient, roomId: String, event: TimelineEvent): HistoryCursor? {
        if (event.event.content is CreateEventContent || !contextTokenTried.add(event.eventId.full)) return null
        val result = withTimeoutOrNull(HISTORY_PAGE_TIMEOUT_MS) {
            client.api.room.getEventContext(roomId = RoomId(roomId), eventId = event.eventId, limit = 0L)
        } ?: return null
        val response = result.getOrElse { error ->
            if (error is CancellationException) throw error
            if ((error as? MatrixServerException)?.statusCode?.value == 403) markHistoryDenied(roomId, 403)
            return null
        }
        return response.start?.takeIf { it.isNotBlank() && it !in rejectedHistoryTokens }?.let { HistoryCursor.Remote(it) }
    }

    private fun markHistoryDenied(roomId: String, status: Int) {
        if (_historyDenied.value[roomId] == status) return
        _historyDenied.update { it + (roomId to status) }
        log.w(TAG) { "El servidor no deja leer la historia de $roomId (HTTP $status): la cuenta no está dentro de la sala" }
    }

    private fun clearHistoryDenied(roomId: String) {
        if (roomId in _historyDenied.value) _historyDenied.update { it - roomId }
    }

    /** Lectura de historia de [roomId] para el diagnóstico: membresía local y cómo acabó la última página. */
    fun historyDiagnostics(roomId: String): String {
        val membership = _rooms.value.firstOrNull { it.id == roomId }?.membership ?: "absent"
        val denied = _historyDenied.value[roomId]?.let { " denied=$it" }.orEmpty()
        val stop = historyStops.value[roomId] ?: "-"
        val cached = _messages.value[roomId]?.size ?: 0
        return "store=$membership history=$stop$denied cached=$cached"
    }

    /** Si la última lectura de historia de [roomId] llegó al principio de la sala (no a un fallo ni a un 403). */
    fun historyReachedStart(roomId: String): Boolean = historyStops.value[roomId]?.startsWith("start+") == true

    /**
     * Recibo de lectura en el último evento de la sala, sea del tipo que sea, como la web: una sala con no leídos y
     * sin un solo mensaje que enseñar (borrados, solo altas de miembros) no los perdía nunca. Null sin evento local.
     */
    suspend fun markLatestEventRead(roomId: String): Result<Unit>? {
        val client = matrixClient ?: return null
        val lastEventId = client.room.getById(RoomId(roomId)).firstOrNull()?.lastEventId ?: return null
        return try {
            client.api.room.setReceipt(RoomId(roomId), lastEventId, net.folivo.trixnity.core.model.events.m.ReceiptType.Read)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Una página de `/messages` hacia atrás, un solo intento: los reintentos los decide quien la pide. */
    private suspend fun fetchHistoryPage(client: MatrixClient, roomId: String, token: String): HistoryPage {
        val result = withTimeoutOrNull(HISTORY_PAGE_TIMEOUT_MS) {
            client.api.room.getEvents(
                roomId = RoomId(roomId),
                from = token,
                dir = GetEvents.Direction.BACKWARDS,
                limit = HISTORY_PAGE_SIZE,
            )
        } ?: return HistoryPage.Failed
        val response = result.getOrElse { error ->
            if (error is CancellationException) throw error
            val status = (error as? MatrixServerException)?.statusCode?.value ?: 0
            return when (status) {
                400 -> HistoryPage.InvalidToken
                403, 404 -> HistoryPage.Unavailable(status)
                else -> HistoryPage.Failed
            }
        }
        val chunk = response.chunk.orEmpty()
        return HistoryPage.Loaded(chunk, response.end?.takeIf { chunk.isNotEmpty() && it != token })
    }

    /**
     * Recorre la historia hacia atrás desde [start]: primero el almacén local y, en un hueco, `/messages` con
     * su token. Un token rechazado se aparta ([rejectedHistoryTokens]) y se prueba una vez el `prev_batch` del
     * último sync; un fallo de red deja el cursor donde estaba para reintentarlo después. Para al juntar
     * [wantedMessages] mensajes, al recorrer [maxEvents] eventos o al llegar a un evento de [stopAt].
     */
    private suspend fun pageHistory(
        client: MatrixClient,
        roomId: String,
        start: HistoryCursor,
        wantedMessages: Int,
        maxEvents: Int,
        stopAt: Set<String> = emptySet(),
        recordStop: Boolean = true,
    ): Pair<HistoryCursor, Int> {
        // Desde Start no hay nada que leer: registrar «start+0» borraría el motivo real del corte («no-token»,
        // «rejected-token», «not-found-404») y daría la sala por leída hasta el principio.
        if (roomId in _historyDenied.value || start == HistoryCursor.Start) return start to 0
        var cursor = start
        var triedFreshToken = false
        var added = 0
        var seen = 0
        var stop = "start"
        val pendingEdits = mutableMapOf<String, Pair<String, String?>>()
        loop@ while (added < wantedMessages && seen < maxEvents && matrixClient === client) {
            when (val current = cursor) {
                HistoryCursor.Start -> break@loop
                is HistoryCursor.Local -> {
                    val previous = storedPrevious(client, current.event)
                    if (previous == null) {
                        cursor = remoteCursorBefore(roomId, current.event)
                        if (cursor == HistoryCursor.Start && current.event.event.content !is CreateEventContent) {
                            cursor = contextCursorBefore(client, roomId, current.event) ?: HistoryCursor.Start
                            stop = if (cursor == HistoryCursor.Start) "no-token" else "start"
                        }
                        continue@loop
                    }
                    seen++
                    if (applyTimelineEvent(previous)) added++
                    cursor = HistoryCursor.Local(previous)
                    if (previous.eventId.full in stopAt) break@loop
                }
                is HistoryCursor.Remote -> when (val page = fetchHistoryPage(client, roomId, current.token)) {
                    is HistoryPage.Loaded -> {
                        clearHistoryDenied(roomId)
                        seen += page.events.size
                        added += applyRemoteEvents(client, roomId, page.events, pendingEdits)
                        cursor = page.end?.let { HistoryCursor.Remote(it) } ?: HistoryCursor.Start
                        stop = "start"
                        if (page.events.any { it.id.full in stopAt }) break@loop
                    }
                    HistoryPage.InvalidToken -> {
                        log.w(TAG) { "El servidor rechazó un token de historia de $roomId; se sigue sin él" }
                        rejectedHistoryTokens.add(current.token)
                        val fresh = latestPrevBatch.value[roomId]?.takeIf { it !in rejectedHistoryTokens }
                        cursor = if (!triedFreshToken && fresh != null) {
                            triedFreshToken = true
                            HistoryCursor.Remote(fresh)
                        } else {
                            HistoryCursor.Start
                        }
                        stop = "rejected-token"
                    }
                    is HistoryPage.Unavailable -> {
                        // Solo el 403 dice «no estás dentro»; un 404 (token o evento que el servidor ya no tiene) no
                        // basta para esconder una sala que se lee del almacén.
                        if (page.status == 403) markHistoryDenied(roomId, page.status)
                        cursor = HistoryCursor.Start
                        stop = if (page.status == 403) "denied-403" else "not-found-${page.status}"
                    }
                    HistoryPage.Failed -> {
                        stop = "failed"
                        break@loop
                    }
                }
            }
        }
        val cached = _messages.value[roomId].orEmpty().mapTo(HashSet()) { it.id }
        pendingEdits.forEach { (target, edit) ->
            if (target in cached) applyEdit(roomId, target, edit.first, edit.second)
        }
        if (recordStop) {
            val ended = if (cursor == HistoryCursor.Start || stop == "failed") stop else "more"
            historyStops.update { it + (roomId to "$ended+$added") }
        }
        return cursor to added
    }

    /**
     * Eventos de `/messages` (del más nuevo al más viejo) a la caché. Una edición que llega antes que su
     * original se guarda en [pendingEdits] y gana la más nueva; se aplica al final de la paginación.
     */
    private suspend fun applyRemoteEvents(
        client: MatrixClient,
        roomId: String,
        events: List<ClientEvent.RoomEvent<*>>,
        pendingEdits: MutableMap<String, Pair<String, String?>>,
    ): Int {
        val contents = readableContents(client, events)
        var messages = 0
        events.forEachIndexed { index, event ->
            when (val content = contents[index]) {
                is RoomMessageEventContent -> {
                    val relation = content.relatesTo
                    if (relation is RelatesTo.Replace) {
                        val newContent = relation.newContent as? RoomMessageEventContent
                        val body = newContent?.body ?: content.body.removePrefix("* ")
                        val html = (newContent as? RoomMessageEventContent.TextBased)?.formattedBody
                            ?: (content as? RoomMessageEventContent.TextBased)?.formattedBody
                        if (relation.eventId.full !in pendingEdits) pendingEdits[relation.eventId.full] = body to html
                    } else {
                        processRoomMessageContent(
                            roomId = roomId,
                            eventId = event.id.full,
                            senderId = event.sender.full,
                            timestamp = event.originTimestamp,
                            content = content,
                        )
                        messages++
                    }
                }
                is RedactionEventContent -> removeMessage(roomId, content.redacts.full)
                else -> Unit
            }
        }
        return messages
    }

    @OptIn(kotlin.time.ExperimentalTime::class)
    private fun loadHistoricalTimeline(roomId: String, limit: Int = HISTORY_OPEN_EVENTS) {
        // Cada lectura del almacén de una sala que el servidor no deja ver puede arrancar el relleno de huecos de
        // Trixnity, que reintenta en su propio ámbito: se espera al join, que limpia la marca.
        if (roomId in _historyDenied.value) return
        if (!historicalLoaded.add(roomId)) return
        val client = matrixClient ?: run {
            historicalLoaded.remove(roomId)
            return
        }
        scope.launch {
            try {
                historyLock(roomId).withLock {
                    val last = latestStoredEvent(client, roomId)
                    val start = when {
                        last != null -> {
                            applyTimelineEvent(last)
                            HistoryCursor.Local(last)
                        }
                        else -> latestPrevBatch.value[roomId]?.let { HistoryCursor.Remote(it) }
                    }
                    if (start == null) {
                        // El timeline aún no está disponible (sync en curso). Liberar el
                        // gate para reintentar la próxima vez que se abra la sala.
                        historicalLoaded.remove(roomId)
                        return@withLock
                    }
                    val (cursor, added) = pageHistory(client, roomId, start, HISTORY_OPEN_MESSAGES, limit)
                    historyCursors.update { it + (roomId to cursor) }
                    log.d(TAG) { "Historical timeline loaded for $roomId: +$added mensajes" }
                }
            } catch (e: CancellationException) {
                historicalLoaded.remove(roomId)
                throw e
            } catch (e: Exception) {
                log.w(TAG) { "loadHistoricalTimeline($roomId) failed: ${e.message}" }
                // Permitir reintentar más tarde
                historicalLoaded.remove(roomId)
            }
        }
    }

    /**
     * Última réplica de la sala para el árbol, solo desde el almacén y de dos en dos: con cientos de salas,
     * cargar la historia completa de todas al arrancar competía con el primer sync por las conexiones de
     * SQLite. La historia completa se carga al abrir la sala.
     */
    private fun loadRoomPreview(roomId: String, unread: Int) {
        if (roomId in historicalLoaded || roomId in _historyDenied.value || !previewLoaded.add(roomId)) return
        val client = matrixClient ?: run {
            previewLoaded.remove(roomId)
            return
        }
        scope.launch {
            try {
                previewPermits.withPermit {
                    val last = latestStoredEvent(client, roomId)
                    if (last == null) {
                        previewLoaded.remove(roomId)
                        return@withPermit
                    }
                    val wanted = unread.coerceIn(1, PREVIEW_MAX_EVENTS)
                    var current: TimelineEvent = last
                    var found = if (applyTimelineEvent(last)) 1 else 0
                    var hops = 0
                    while (found < wanted && hops < PREVIEW_MAX_EVENTS) {
                        hops++
                        current = storedPrevious(client, current) ?: break
                        if (applyTimelineEvent(current)) found++
                    }
                }
            } catch (e: CancellationException) {
                previewLoaded.remove(roomId)
                throw e
            } catch (e: Exception) {
                log.w(TAG) { "Vista previa de $roomId falló: ${e.message}" }
                previewLoaded.remove(roomId)
            }
        }
    }

    /**
     * Solicita explícitamente la carga del historial de una sala (al abrirla).
     * Idempotente: si ya se cargó en esta sesión no hace nada. Útil cuando se
     * navega directo a una sala antes de que el observer de rooms dispare la
     * carga, o como reintento si la primera carga falló.
     */
    fun requestRoomHistory(roomId: String) {
        if (roomId in _historyDenied.value) return
        loadHistoricalTimeline(roomId)
        followRoom(roomId)
        // La ventana inicial del sync (~10 eventos por sala) puede contener
        // solo eventos de estado (altas/bajas de los N miembros) y ni un solo
        // mensaje de texto — la sala se veía "vacía" pese al contador de no
        // leídos. Al abrirla, si el cache sigue sin mensajes reales, paginamos
        // hacia atrás automáticamente buscando mensajes de verdad, sin esperar
        // a que el usuario pulse "cargar anteriores".
        scope.launch {
            delay(1_500) // margen para que la carga inicial termine primero
            if (_messages.value[roomId].isNullOrEmpty()) {
                val added = loadOlderMessages(roomId, count = 20)
                log.d(TAG) { "requestRoomHistory($roomId): auto-seek mensajes antiguos → +$added" }
            }
        }
    }

    // Seguimiento EN VIVO de la sala abierta. El observador global
    // (getTimelineEventsFromNowOn) a veces no entrega eventos de ciertas salas;
    // este flujo por-sala (uno solo, barato) garantiza que el eco de tus propios
    // mensajes y las respuestas entrantes lleguen siempre a la sala que estás viendo.
    private var followJob: Job? = null
    private var followedRoom: String? = null

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun followRoom(roomId: String) {
        val client = matrixClient ?: return
        if (followedRoom == roomId && followJob?.isActive == true) return
        followedRoom = roomId
        followJob?.cancel()
        followJob = scope.launch {
            try {
                client.room.getLastTimelineEvent(RoomId(roomId)) { fetchTimeout = Duration.ZERO }
                    .flatMapLatest { inner -> inner ?: flowOf(null) }
                    .collect { tev ->
                        val ev = tev ?: return@collect
                        val content = ev.content?.getOrNull() ?: return@collect
                        when (content) {
                            is RoomMessageEventContent -> processRoomMessageContent(
                                roomId = ev.event.roomId.full,
                                eventId = ev.event.id.full,
                                senderId = ev.event.sender.full,
                                timestamp = ev.event.originTimestamp,
                                content = content,
                            )
                            is RedactionEventContent -> removeMessage(ev.event.roomId.full, content.redacts.full)
                            // Eventos de llamada de la sala seguida (dedup por eventId).
                            is CallEventContent -> processCallEvent(ev)
                            else -> { }
                        }
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.w(TAG) { "followRoom($roomId) failed: ${e.message}" }
            }
        }
    }

    /**
     * Pagina hacia atrás: carga [count] mensajes MÁS ANTIGUOS que el más viejo ya cargado en la sala,
     * siguiendo el almacén y, en sus huecos, `/messages`. Devuelve cuántos mensajes se añadieron
     * (0 = inicio de la sala o servidor no disponible ahora).
     */
    suspend fun loadOlderMessages(roomId: String, count: Int = 30): Int {
        val client = matrixClient ?: return 0
        if (roomId in _historyDenied.value) return 0
        if (roomId !in historyCursors.value) {
            loadHistoricalTimeline(roomId)
            withTimeoutOrNull(HISTORY_START_WAIT_MS) { historyCursors.first { roomId in it } }
        }
        return try {
            historyLock(roomId).withLock {
                val start = historyCursors.value[roomId] ?: return@withLock 0
                val (cursor, added) = pageHistory(client, roomId, start, count, count * 4)
                historyCursors.update { it + (roomId to cursor) }
                log.d(TAG) { "loadOlderMessages($roomId): +$added (count target=$count)" }
                added
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(TAG) { "loadOlderMessages($roomId) failed: ${e.message}" }
            0
        }
    }

    /**
     * Resuelve el nombre de una sala de forma correcta.
     * - Salas con nombre explícito → usa ese nombre
     * - Salas DM (isDirect=true) sin nombre → usa el displayName del otro miembro
     * - Salas de grupo sin nombre → usa localpart del room ID
     */
    private fun resolveRoomName(
        roomId: String,
        explicitName: String?,
        isDirect: Boolean,
        myUserId: String,
        heroes: List<String> = emptyList(),
    ): String {
        // 1. Intentar nombre explícito (para salas con nombre configurado)
        if (!explicitName.isNullOrBlank()) return explicitName

        // 2. Heroes: en Matrix los "heroes" son los otros miembros del room que
        // el server seleccionó para componer el display name. Esto cubre tanto
        // DMs (un solo hero) como grupos pequeños sin nombre (varios heroes).
        if (heroes.isNotEmpty()) {
            val others = heroes.filter { it != myUserId }
            if (others.isNotEmpty()) {
                val names = others.map { extractDisplayName(it) }
                return when {
                    names.size == 1 -> names[0]
                    names.size == 2 -> "${names[0]} & ${names[1]}"
                    else -> "${names[0]}, ${names[1]} +${names.size - 2}"
                }
            }
        }

        // 3. Para salas DM: buscar el otro miembro en mensajes recientes
        if (isDirect) {
            val roomMessages = _messages.value[roomId]
            val otherSender = roomMessages
                ?.map { it.senderId }
                ?.firstOrNull { it != myUserId }
            if (otherSender != null) {
                return extractDisplayName(otherSender)
            }
        }

        // 4. Fallback: usar el localpart del room ID (!localpart:server)
        val localPart = roomId.substringAfter("!").substringBefore(":")
        return localPart.takeIf { it.isNotBlank() } ?: "Sala"
    }

    // Cache para evitar auto-join repetido del mismo room (la observación de
    // rooms re-emite múltiples veces y no queremos lanzar joinRoom cada vez).
    private val autoJoinAttempted = mutableSetOf<String>()
    private val pendingInviteJoins = MutableStateFlow<Set<String>>(emptySet())

    /**
     * Auto-acepta una invitación a sala, como la consola web con cada sala nueva de BackOffice (todas
     * son solo por invitación). Se llama desde el observer cuando detectamos un room con
     * membership=INVITE; un fallo se reintenta con espera creciente y, agotados los intentos, la próxima
     * emisión de la sala lo vuelve a probar. Desde el 12-11 el servidor sienta a la persona con un join
     * de admin: como la web (`accept-invite.ts`, `418fc9c`), se esperan [AUTO_JOIN_GRACE_MS] y solo se
     * acepta si la sala sigue siendo una invitación, para no hacer cola detrás de ese join.
     */
    private fun autoJoinInvitedRoom(roomId: String) {
        if (!autoJoinAttempted.add(roomId)) return
        val client = matrixClient ?: return
        pendingInviteJoins.update { it + roomId }
        scope.launch {
            var attempt = 0
            delay(AUTO_JOIN_GRACE_MS)
            while (isActive && matrixClient === client) {
                attempt++
                try {
                    val membership = client.room.getById(RoomId(roomId)).firstOrNull()?.membership
                    if (membership != Membership.INVITE) {
                        log.d(TAG) { "Invitación ya resuelta ($membership): $roomId" }
                        pendingInviteJoins.update { it - roomId }
                        return@launch
                    }
                    log.d(TAG) { "Auto-joining invited room: $roomId (#$attempt)" }
                    client.api.room.joinRoom(RoomId(roomId)).getOrThrow()
                    log.d(TAG) { "Auto-join success: $roomId" }
                    if (roomId in _historyDenied.value) reloadHistoryAfterJoin(roomId)
                    pendingInviteJoins.update { it - roomId }
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.w(TAG) { "Auto-join failed for $roomId (#$attempt): ${e.message}" }
                    if (attempt >= AUTO_JOIN_ATTEMPTS) break
                    delay(AUTO_JOIN_RETRY_MS * attempt)
                }
            }
            pendingInviteJoins.update { it - roomId }
            autoJoinAttempted.remove(roomId)
        }
    }

    /**
     * Une explícitamente al usuario a una sala (catálogo BackOffice CATALOG_ONLY,
     * invitaciones, o salas públicas). Idempotente: si ya está joined, el server
     * responde OK. Tras unirse, carga el historial para que la sala deje de verse
     * vacía. Devuelve el resultado del join.
     */
    suspend fun joinRoom(roomId: String): Result<Unit> {
        val client = matrixClient ?: return Result.failure(IllegalStateException("Not logged in"))
        return try {
            client.api.room.joinRoom(RoomId(roomId)).getOrThrow()
            log.d(TAG) { "joinRoom OK: $roomId" }
            reloadHistoryAfterJoin(roomId)
            Result.success(Unit)
        } catch (e: Exception) {
            log.w(TAG) { "joinRoom failed for $roomId: ${e.message}" }
            Result.failure(e)
        }
    }

    /**
     * Ya dentro: se quita la marca de historia negada y la historia se vuelve a leer. [contextTokenTried] va por
     * eventos, no por salas: el `/context` que respondió 403 antes del join tiene que poder repetirse.
     */
    private fun reloadHistoryAfterJoin(roomId: String) {
        clearHistoryDenied(roomId)
        historyCursors.update { it - roomId }
        historyStops.update { it - roomId }
        contextTokenTried.clear()
        historicalLoaded.remove(roomId)
        loadHistoricalTimeline(roomId)
    }

    /**
     * Enviar mensaje de texto.
     * Añade actualización optimista inmediata para que el mensaje aparezca en la UI sin esperar el eco del servidor.
     */
    @OptIn(kotlin.time.ExperimentalTime::class)
    suspend fun sendTextMessage(roomId: String, message: String): Result<Unit> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            val myUserId = client.userId.full

            // Actualización optimista: mostrar el mensaje enviado de inmediato
            val tempId = "local_${kotlin.time.Clock.System.now().toEpochMilliseconds()}"
            val optimisticMessage = MatrixMessage(
                id = tempId,
                roomId = roomId,
                senderId = myUserId,
                senderDisplayName = extractDisplayName(myUserId),
                content = message,
                timestamp = kotlin.time.Clock.System.now().toEpochMilliseconds(),
                type = MessageType.TEXT
            )
            val currentMessages = _messages.value[roomId] ?: emptyList()
            _messages.value = _messages.value + (roomId to (currentMessages + optimisticMessage))

            // Defensa: si el room aún está en estado INVITE (auto-join no se ha
            // completado, o falló), intentamos joinear de forma síncrona antes
            // de enviar para evitar el error "missing permissions in this room".
            try {
                val roomFlow = client.room.getById(RoomId(roomId))
                val currentRoom = roomFlow.firstOrNull()
                if (currentRoom?.membership == Membership.INVITE) {
                    log.d(TAG) { "Room still in INVITE state, joining before send: $roomId" }
                    client.api.room.joinRoom(RoomId(roomId)).getOrThrow()
                }
            } catch (joinErr: Throwable) {
                // Si el chequeo/join falla seguimos intentando enviar — el server
                // dará error real y lo capturamos abajo.
                log.w(TAG) { "Pre-send join check failed for $roomId: ${joinErr.message}" }
            }

            client.room.sendMessage(RoomId(roomId)) {
                text(message)
            }

            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG, { "Error sending message: $e" })
            Result.failure(e)
        }
    }

    /**
     * Enviar un mensaje con cuerpo formateado HTML (`org.matrix.custom.html`).
     * [body] es el fallback en texto plano; [html] el cuerpo formateado (negrita,
     * itálica, links, `<pre><code>` para bloques de código, etc.). Element y otros
     * clientes lo renderizan. Inserta optimista con el formato para feedback inmediato.
     */
    @OptIn(kotlin.time.ExperimentalTime::class)
    suspend fun sendFormattedMessage(
        roomId: String,
        body: String,
        html: String,
        mentionedUserIds: Set<String> = emptySet(),
        mentionsRoom: Boolean = false,
        reactionRequiredTerm: String? = null,
        reactionRequiredDue: String? = null,
        dutyAgentId: String? = null,
    ): Result<String?> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            val myUserId = client.userId.full
            val now = kotlin.time.Clock.System.now().toEpochMilliseconds()

            val optimistic = MatrixMessage(
                id = "local_$now",
                roomId = roomId,
                senderId = myUserId,
                senderDisplayName = extractDisplayName(myUserId),
                content = body,
                timestamp = now,
                type = MessageType.TEXT,
                formattedBody = html,
                format = HTML_FORMAT,
                mentionedUserIds = mentionedUserIds,
                mentionsRoom = mentionsRoom,
                reactionRequiredTerm = reactionRequiredTerm,
                reactionRequiredDue = reactionRequiredDue,
                isDutyMessage = !dutyAgentId.isNullOrBlank(),
            )
            val current = _messages.value[roomId] ?: emptyList()
            _messages.value = _messages.value + (roomId to (current + optimistic))

            ensureJoinedBeforeSend(roomId)

            val transactionId = client.room.sendMessage(RoomId(roomId)) {
                content(backofficeTextContent(
                    body,
                    html,
                    mentionedUserIds,
                    mentionsRoom,
                    reactionRequiredTerm = reactionRequiredTerm,
                    reactionRequiredDue = reactionRequiredDue,
                    dutyAgentId = dutyAgentId,
                ))
            }
            val sent = withTimeoutOrNull(60_000) {
                client.room.getOutbox(RoomId(roomId), transactionId).first { it?.eventId != null }
            }
            Result.success(sent?.eventId?.full)
        } catch (e: Exception) {
            log.e(TAG) { "sendFormattedMessage failed: ${e::class.simpleName}" }
            Result.failure(e)
        }
    }

    /**
     * Responder con cuerpo formateado HTML.
     */
    suspend fun sendFormattedReply(
        roomId: String,
        replyToEventId: String,
        body: String,
        html: String,
        mentionedUserIds: Set<String> = emptySet(),
        mentionsRoom: Boolean = false,
        chainRootId: String? = null,
        reactionRequiredTerm: String? = null,
        reactionRequiredDue: String? = null,
    ): Result<String?> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            val transactionId = client.room.sendMessage(RoomId(roomId)) {
                content(backofficeTextContent(
                    body,
                    html,
                    mentionedUserIds,
                    mentionsRoom,
                    replyToEventId,
                    chainRootId,
                    reactionRequiredTerm,
                    reactionRequiredDue,
                ))
            }
            val sent = withTimeoutOrNull(60_000) {
                client.room.getOutbox(RoomId(roomId), transactionId).first { it?.eventId != null }
            }
            Result.success(sent?.eventId?.full)
        } catch (e: Exception) {
            log.e(TAG) { "sendFormattedReply failed: ${e::class.simpleName}" }
            Result.failure(e)
        }
    }

    /**
     * Editar un mensaje con cuerpo formateado HTML (m.replace).
     */
    suspend fun editFormattedMessage(roomId: String, targetEventId: String, body: String, html: String): Result<Unit> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            client.room.sendMessage(RoomId(roomId)) {
                replace(EventId(targetEventId))
                text(body = body, format = HTML_FORMAT, formattedBody = html)
            }
            applyEdit(roomId, targetEventId, body, html)
            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG) { "editFormattedMessage failed: ${e.message}" }
            Result.failure(e)
        }
    }

    /**
     * Defensa: si el room está en estado INVITE, joinear antes de enviar para
     * evitar "missing permissions". No-op si ya estamos joineados.
     */
    private suspend fun ensureJoinedBeforeSend(roomId: String) {
        val client = matrixClient ?: return
        try {
            val currentRoom = client.room.getById(RoomId(roomId)).firstOrNull()
            if (currentRoom?.membership == Membership.INVITE) {
                client.api.room.joinRoom(RoomId(roomId)).getOrThrow()
            }
        } catch (e: Throwable) {
            log.w(TAG) { "ensureJoinedBeforeSend failed for $roomId: ${e.message}" }
        }
    }

    /**
     * Responder a un mensaje (m.in_reply_to). Mantiene soporte de thread si el
     * mensaje respondido pertenece a uno (la DSL lo resuelve internamente).
     */
    suspend fun sendReply(roomId: String, replyToEventId: String, message: String): Result<Unit> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            client.room.sendMessage(RoomId(roomId)) {
                reply(EventId(replyToEventId), null)
                text(message)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG) { "sendReply failed: ${e.message}" }
            Result.failure(e)
        }
    }

    /**
     * Enviar un mensaje dentro de un thread (rel_type m.thread). [threadRootId]
     * es el evento raíz del hilo.
     */
    suspend fun sendThreadMessage(roomId: String, threadRootId: String, message: String): Result<Unit> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            client.room.sendMessage(RoomId(roomId)) {
                thread(EventId(threadRootId), null, false)
                text(message)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG) { "sendThreadMessage failed: ${e.message}" }
            Result.failure(e)
        }
    }

    /**
     * Editar un mensaje propio (m.replace). [targetEventId] es el mensaje original.
     */
    suspend fun editMessage(roomId: String, targetEventId: String, newMessage: String): Result<Unit> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            client.room.sendMessage(RoomId(roomId)) {
                replace(EventId(targetEventId))
                text(newMessage)
            }
            // Optimista: reflejar la edición de inmediato.
            applyEdit(roomId, targetEventId, newMessage)
            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG) { "editMessage failed: ${e.message}" }
            Result.failure(e)
        }
    }

    /**
     * Borrar (redactar) un mensaje. Funciona sobre mensajes propios o ajenos si
     * el usuario tiene permisos en la sala.
     */
    suspend fun deleteMessage(roomId: String, eventId: String, reason: String? = null): Result<Unit> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            client.api.room.redactEvent(RoomId(roomId), EventId(eventId), reason).getOrThrow()
            removeMessage(roomId, eventId)
            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG) { "deleteMessage failed: ${e.message}" }
            Result.failure(e)
        }
    }

    /**
     * Reenviar un mensaje a otra sala. No hay evento nativo de forward en Matrix:
     * se re-envía el contenido. Para media se re-referencia el `mxc://` original.
     */
    suspend fun forwardMessage(targetRoomId: String, message: MatrixMessage): Result<Unit> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            when (message.type) {
                MessageType.TEXT, MessageType.NOTICE,
                MessageType.CALL_INVITE, MessageType.CALL_ANSWER, MessageType.CALL_HANGUP -> {
                    client.room.sendMessage(RoomId(targetRoomId)) { text(message.content) }
                }
                else -> {
                    // Media: descargar bytes del mxc original y re-subir al reenviar.
                    val mxc = message.mxcUrl
                    if (mxc == null) {
                        client.room.sendMessage(RoomId(targetRoomId)) { text(message.content) }
                    } else {
                        val bytes = fileManager.getMediaBytes(mxc)
                            ?: throw Exception("No se pudo descargar la media a reenviar")
                        val mime = when (message.type) {
                            MessageType.IMAGE -> "image/*"
                            MessageType.VIDEO -> "video/*"
                            MessageType.AUDIO -> "audio/*"
                            else -> "application/octet-stream"
                        }
                        sendFile(targetRoomId, bytes, mime, message.fileName ?: message.content)
                            .getOrThrow()
                    }
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG) { "forwardMessage failed: ${e.message}" }
            Result.failure(e)
        }
    }

    /**
     * Reaccionar a un mensaje con un emoji (m.reaction / annotation).
     */
    suspend fun react(roomId: String, eventId: String, emoji: String): Result<Unit> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            client.room.sendMessage(RoomId(roomId)) {
                react(EventId(eventId), emoji)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG) { "react failed: ${e.message}" }
            Result.failure(e)
        }
    }

    /**
     * Quitar una reacción propia: redacta el evento m.reaction. [reactionEventId]
     * se obtiene de [ReactionInfo.reactionEventIds] (vía [observeReactions]).
     */
    suspend fun removeReaction(roomId: String, reactionEventId: String): Result<Unit> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            client.api.room.redactEvent(RoomId(roomId), EventId(reactionEventId)).getOrThrow()
            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG) { "removeReaction failed: ${e.message}" }
            Result.failure(e)
        }
    }

    /**
     * Observa las reacciones agregadas de un mensaje: emoji -> [ReactionInfo].
     * Pensado para llamarse por mensaje visible (Trixnity agrega bajo demanda).
     */
    fun observeReactions(roomId: String, eventId: String): Flow<Map<String, ReactionInfo>>? {
        val client = matrixClient ?: return null
        val myUserId = client.userId.full
        return client.room
            .getTimelineEventReactionAggregation(RoomId(roomId), EventId(eventId))
            .map { aggregation ->
                aggregation.reactions.mapValues { (_, events) ->
                    ReactionInfo(
                        count = events.size,
                        reactedByMe = events.any { it.sender.full == myUserId },
                        reactionEventIds = events.map { it.eventId.full },
                        senders = events.map { it.sender.full },
                    )
                }
            }
    }

    /** Lee un evento del servidor (`GET /rooms/{roomId}/event/{eventId}`) sin tocar la caché del timeline. */
    suspend fun fetchRoomEvent(roomId: String, eventId: String): Result<MatrixEventLookup> {
        val client = matrixClient ?: return Result.failure(IllegalStateException("Not logged in"))
        _messages.value[roomId]?.firstOrNull { it.id == eventId }?.let { return Result.success(MatrixEventLookup.Found(it)) }
        return try {
            storedEventLookup(client, roomId, eventId)?.let { return Result.success(it) }
            val event = client.api.room.getEvent(RoomId(roomId), EventId(eventId)).getOrThrow()
            val lookup = when (val content = readableContent(client, event)) {
                null -> throw IllegalStateException("Event could not be decrypted")
                is RedactedEventContent -> MatrixEventLookup.Redacted
                is RoomMessageEventContent ->
                    if (content.relatesTo is RelatesTo.Replace) MatrixEventLookup.NotAMessage
                    else MatrixEventLookup.Found(messageFromRoomEvent(event, content))
                else -> MatrixEventLookup.NotAMessage
            }
            Result.success(lookup)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(TAG) { "fetchRoomEvent fallo: ${e::class.simpleName}" }
            Result.failure(e)
        }
    }

    /** El evento si ya está en el almacén local de Trixnity (descifrado si hace falta); null si no está o no se lee. */
    private suspend fun storedEventLookup(client: MatrixClient, roomId: String, eventId: String): MatrixEventLookup? {
        val timelineEvent = withTimeoutOrNull(EVENT_DECRYPT_TIMEOUT) {
            client.room.getTimelineEvent(RoomId(roomId), EventId(eventId)) {
                fetchTimeout = Duration.ZERO
                decryptionTimeout = EVENT_DECRYPT_TIMEOUT
            }.first { it == null || it.content != null }
        } ?: return null
        return when (val content = timelineEvent.content?.getOrNull()) {
            is RedactedEventContent -> MatrixEventLookup.Redacted
            is RoomMessageEventContent ->
                if (content.relatesTo is RelatesTo.Replace) null
                else MatrixEventLookup.Found(messageFromRoomEvent(timelineEvent.event, content))
            else -> null
        }
    }

    /** Tramo alrededor de [eventId] (`/context`), paginable en ambos sentidos con [fetchRoomMessages]. */
    suspend fun fetchEventContext(roomId: String, eventId: String, limit: Int = 30): Result<MatrixTimelineWindow> {
        val client = matrixClient ?: return Result.failure(IllegalStateException("Not logged in"))
        return try {
            val response = client.api.room.getEventContext(
                roomId = RoomId(roomId),
                eventId = EventId(eventId),
                limit = limit.toLong(),
            ).getOrThrow()
            // events_before llega en orden cronológico inverso.
            val events = response.eventsBefore.orEmpty().reversed() + response.event + response.eventsAfter.orEmpty()
            Result.success(MatrixTimelineWindow(windowMessages(client, events), response.start, response.end))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(TAG) { "fetchEventContext fallo: ${e::class.simpleName}" }
            Result.failure(e)
        }
    }

    /**
     * Página de `/messages` desde [from]. Hacia atrás solo rellena [MatrixTimelineWindow.backwardToken];
     * hacia delante, [MatrixTimelineWindow.forwardToken] (null al alcanzar el final de la sala).
     */
    suspend fun fetchRoomMessages(
        roomId: String,
        from: String,
        backwards: Boolean,
        limit: Int = 30,
    ): Result<MatrixTimelineWindow> {
        val client = matrixClient ?: return Result.failure(IllegalStateException("Not logged in"))
        return try {
            val response = client.api.room.getEvents(
                roomId = RoomId(roomId),
                from = from,
                dir = if (backwards) GetEvents.Direction.BACKWARDS else GetEvents.Direction.FORWARDS,
                limit = limit.toLong(),
            ).getOrThrow()
            val chunk = response.chunk.orEmpty()
            val next = response.end?.takeIf { chunk.isNotEmpty() }
            val window = if (backwards) {
                MatrixTimelineWindow(windowMessages(client, chunk.reversed()), backwardToken = next, forwardToken = null)
            } else {
                MatrixTimelineWindow(windowMessages(client, chunk), backwardToken = null, forwardToken = next)
            }
            Result.success(window)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(TAG) { "fetchRoomMessages fallo: ${e::class.simpleName}" }
            Result.failure(e)
        }
    }

    /**
     * Búsqueda de servidor (`POST /search`, categoría `room_events`) en [roomIds] (vacío = sin filtro de
     * salas). [nextBatch] continúa una búsqueda anterior con los mismos parámetros.
     */
    suspend fun searchMessages(
        query: String,
        roomIds: List<String>,
        orderByRecent: Boolean,
        nextBatch: String? = null,
        senderIds: List<String> = emptyList(),
        containsUrl: Boolean? = null,
    ): Result<MatrixSearchPage> {
        val client = matrixClient ?: return Result.failure(IllegalStateException("Not logged in"))
        return try {
            val criteria = Search.Request.Categories.RoomEventsCriteria(
                filter = Filters.RoomFilter.RoomEventFilter(
                    rooms = roomIds.toSet().takeIf { it.isNotEmpty() },
                    types = setOf("m.room.message"),
                    senders = senderIds.toSet().takeIf { it.isNotEmpty() },
                    containsUrl = containsUrl,
                ),
                orderBy = if (orderByRecent) {
                    Search.Request.Categories.RoomEventsCriteria.Ordering.RECENT
                } else {
                    Search.Request.Categories.RoomEventsCriteria.Ordering.RANK
                },
                searchTerm = query.trim(),
            )
            val response = client.api.server.search(
                request = Search.Request(Search.Request.Categories(roomEvents = criteria)),
                nextBatch = nextBatch,
            ).getOrThrow()
            val result = response.searchCategories.roomEvents
            val items = result?.results.orEmpty().filter { it.result != null }
            val contents = readableContents(client, items.mapNotNull { it.result })
            val hits = items.zip(contents).mapNotNull { (item, readable) ->
                val event = item.result ?: return@mapNotNull null
                val content = readable as? RoomMessageEventContent ?: return@mapNotNull null
                MatrixSearchHit(messageFromRoomEvent(event, content).copy(content = content.body), item.rank)
            }
            Result.success(
                MatrixSearchPage(
                    hits = hits,
                    count = result?.count,
                    highlights = result?.highlights.orEmpty(),
                    nextBatch = result?.nextBatch,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(TAG) { "searchMessages fallo: ${e::class.simpleName}" }
            Result.failure(e)
        }
    }

    /** Límite de subida del servidor (`m.upload.size`), o null si aún no se conoce. */
    fun mediaUploadLimit(): Long? = matrixClient?.serverData?.value?.mediaConfig?.maxUploadSize

    /**
     * Sube [bytes] y devuelve su `mxc://`. Cancelar la corrutina cancela la subida. [onProgress] recibe
     * bytes enviados y total (si se conoce).
     */
    suspend fun uploadMedia(
        bytes: ByteArray,
        mimeType: String,
        onProgress: ((transferred: Long, total: Long?) -> Unit)? = null,
    ): Result<String> {
        val client = matrixClient ?: return Result.failure(IllegalStateException("Not logged in"))
        return try {
            val contentType = try {
                ContentType.parse(mimeType)
            } catch (_: Throwable) {
                ContentType.Application.OctetStream
            }
            val cacheUri = client.media.prepareUploadMedia(bytes.toByteArrayFlow(), contentType)
            val progress = MutableStateFlow<FileTransferProgress?>(null)
            coroutineScope {
                val watcher = onProgress?.let { report ->
                    launch { progress.collect { value -> if (value != null) report(value.transferred, value.total) } }
                }
                try {
                    Result.success(client.media.uploadMedia(cacheUri, progress).getOrThrow())
                } finally {
                    watcher?.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(TAG) { "uploadMedia fallo: ${e::class.simpleName}" }
            Result.failure(e)
        }
    }

    /**
     * Envía un `m.room.message` con el contenido JSON tal cual ([contentJson] debe traer `msgtype` y
     * `body`). Devuelve el eventId cuando el servidor lo confirma.
     */
    suspend fun sendRawMessage(roomId: String, contentJson: String): Result<String?> {
        val client = matrixClient ?: return Result.failure(IllegalStateException("Not logged in"))
        return try {
            val raw = json.parseToJsonElement(contentJson) as? JsonObject
                ?: throw IllegalArgumentException("content must be a JSON object")
            val type = raw.stringField("msgtype") ?: throw IllegalArgumentException("msgtype is required")
            val body = raw.stringField("body") ?: throw IllegalArgumentException("body is required")
            ensureJoinedBeforeSend(roomId)
            val rid = RoomId(roomId)
            val transactionId = client.room.sendMessage(rid) {
                content(
                    RoomMessageEventContent.Unknown(
                        type = type,
                        body = body,
                        raw = raw,
                        format = raw.stringField("format"),
                        formattedBody = raw.stringField("formatted_body"),
                    ),
                )
            }
            val outcome = withTimeoutOrNull(60_000) {
                client.room.getOutbox(rid, transactionId)
                    .first { it == null || it.eventId != null || it.sendError != null }
            }
            when {
                outcome?.eventId != null -> Result.success(outcome.eventId?.full)
                outcome?.sendError != null || outcome == null && !isOutboxGone(client, rid, transactionId) -> {
                    runCatching { client.room.cancelSendMessage(rid, transactionId) }
                    Result.failure(IllegalStateException("Matrix send failed"))
                }
                else -> Result.success(null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(TAG) { "sendRawMessage fallo: ${e::class.simpleName}" }
            Result.failure(e)
        }
    }

    private suspend fun isOutboxGone(client: MatrixClient, roomId: RoomId, transactionId: String): Boolean =
        client.room.getOutbox(roomId, transactionId).first() == null

    private fun messageFromRoomEvent(event: ClientEvent.RoomEvent<*>, content: RoomMessageEventContent): MatrixMessage =
        messageFromFields(
            roomId = event.roomId.full,
            eventId = event.id.full,
            senderId = event.sender.full,
            timestamp = event.originTimestamp,
            fields = roomMessageFields(content),
        )

    /**
     * Contenido de un evento leído directamente de la API. Los cifrados pasan por los servicios de
     * Trixnity con tope de tiempo, porque Megolm puede esperar sin fin una clave que no llega; null si
     * no se pudo descifrar.
     */
    private suspend fun readableContent(client: MatrixClient, event: ClientEvent.RoomEvent<*>): RoomEventContent? {
        val content = event.content
        if (content !is EncryptedMessageEventContent) return content
        val messageEvent = event as? ClientEvent.RoomEvent.MessageEvent<*> ?: return null
        val decrypted = withTimeoutOrNull(EVENT_DECRYPT_TIMEOUT) {
            client.roomEventEncryptionServices.decrypt(messageEvent)
        }?.getOrNull() ?: return null
        val cleartextRelation = content.relatesTo
        return if (decrypted.relatesTo == null && cleartextRelation != null) decrypted.copyWith(cleartextRelation) else decrypted
    }

    private suspend fun readableContents(
        client: MatrixClient,
        events: List<ClientEvent.RoomEvent<*>>,
    ): List<RoomEventContent?> = coroutineScope {
        events.map { event -> async { readableContent(client, event) } }.awaitAll()
    }

    /** Mensajes de un tramo cronológico: aplica las ediciones del propio tramo y omite lo borrado. */
    private suspend fun windowMessages(client: MatrixClient, events: List<ClientEvent.RoomEvent<*>>): List<MatrixMessage> {
        val byId = LinkedHashMap<String, MatrixMessage>()
        val contents = readableContents(client, events)
        events.forEachIndexed { index, event ->
            val content = contents[index] as? RoomMessageEventContent ?: return@forEachIndexed
            val relation = content.relatesTo
            if (relation is RelatesTo.Replace) {
                val target = byId[relation.eventId.full] ?: return@forEachIndexed
                val newContent = relation.newContent as? RoomMessageEventContent
                byId[target.id] = target.copy(
                    content = newContent?.body ?: content.body.removePrefix("* "),
                    isEdited = true,
                    formattedBody = newContent?.formattedBody ?: content.formattedBody ?: target.formattedBody,
                )
                return@forEachIndexed
            }
            byId[event.id.full] = messageFromRoomEvent(event, content)
        }
        return byId.values.toList()
    }

    /**
     * Elimina un mensaje del cache local (por borrado/redacción).
     */
    private fun removeMessage(roomId: String, eventId: String) {
        val current = _messages.value[roomId] ?: return
        if (current.none { it.id == eventId }) return
        _messages.value = _messages.value + (roomId to current.filterNot { it.id == eventId })
    }

    /**
     * Crear sala nueva
     */
    suspend fun createRoom(
        name: String,
        isDirect: Boolean = false,
        inviteUserIds: List<String> = emptyList()
    ): Result<String> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")

            val createRoomResult = client.api.room.createRoom(
                name = name,
                isDirect = isDirect,
                invite = inviteUserIds.map { UserId(it) }.toSet()
            )

            createRoomResult.fold(
                onSuccess = { roomId ->
                    Result.success(roomId.full)
                },
                onFailure = { error ->
                    log.e(TAG, { "Error creating room: $error" })
                    Result.failure(error)
                }
            )
        } catch (e: Exception) {
            log.e(TAG, { "Error creating room: $e" })
            Result.failure(e)
        }
    }

    /**
     * Invita a un usuario a una sala existente (m.room.invite).
     */
    suspend fun inviteUser(roomId: String, userId: String): Result<Unit> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            client.api.room.inviteUser(RoomId(roomId), UserId(userId)).getOrThrow()
            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG) { "inviteUser failed: ${e.message}" }
            Result.failure(e)
        }
    }

    /**
     * Abandonar una sala (m.room.leave). Tras esto el room desaparece del sync.
     */
    suspend fun leaveRoom(roomId: String): Result<Unit> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            client.api.room.leaveRoom(RoomId(roomId)).getOrThrow()
            // Limpiar cache local de mensajes de esa sala.
            _messages.value = _messages.value - roomId
            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG) { "leaveRoom failed: ${e.message}" }
            Result.failure(e)
        }
    }

    /**
     * Observa los eventos fijados de una sala (m.room.pinned_events). Devuelve
     * la lista de eventIds fijados (el más reciente al final).
     */
    fun observePinnedEvents(roomId: String): Flow<List<String>>? {
        val client = matrixClient ?: return null
        return client.room
            .getState<net.folivo.trixnity.core.model.events.m.room.PinnedEventsEventContent>(RoomId(roomId))
            .map { stateEvent ->
                stateEvent?.content?.pinned?.map { it.full } ?: emptyList()
            }
    }

    /**
     * Fija un mensaje: añade su eventId a m.room.pinned_events (state event).
     */
    suspend fun pinMessage(roomId: String, eventId: String): Result<Unit> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            val current = client.room
                .getState<net.folivo.trixnity.core.model.events.m.room.PinnedEventsEventContent>(RoomId(roomId))
                .firstOrNull()?.content?.pinned ?: emptyList()
            val target = EventId(eventId)
            if (current.contains(target)) return Result.success(Unit)
            client.api.room.sendStateEvent(
                roomId = RoomId(roomId),
                eventContent = net.folivo.trixnity.core.model.events.m.room.PinnedEventsEventContent(
                    pinned = current + target
                ),
            ).getOrThrow()
            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG) { "pinMessage failed: ${e.message}" }
            Result.failure(e)
        }
    }

    /** Quita un mensaje de los fijados. */
    suspend fun unpinMessage(roomId: String, eventId: String): Result<Unit> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            val current = client.room
                .getState<net.folivo.trixnity.core.model.events.m.room.PinnedEventsEventContent>(RoomId(roomId))
                .firstOrNull()?.content?.pinned ?: emptyList()
            val target = EventId(eventId)
            if (!current.contains(target)) return Result.success(Unit)
            client.api.room.sendStateEvent(
                roomId = RoomId(roomId),
                eventContent = net.folivo.trixnity.core.model.events.m.room.PinnedEventsEventContent(
                    pinned = current - target
                ),
            ).getOrThrow()
            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG) { "unpinMessage failed: ${e.message}" }
            Result.failure(e)
        }
    }

    /**
     * Si la cuenta puede cambiar `m.room.pinned_events` de la sala: su nivel de poder llega al que pide ese evento o,
     * si la sala no lo fija, al `state_default`. Null sin sesión.
     */
    fun observeCanPinEvents(roomId: String): Flow<Boolean>? {
        val client = matrixClient ?: return null
        return client.user.canSendEvent(
            RoomId(roomId),
            net.folivo.trixnity.core.model.events.m.room.PinnedEventsEventContent::class,
        )
    }

    /** El servidor rechazó la orden por permisos: 403 o `M_FORBIDDEN`. */
    fun isForbiddenError(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(ERROR_CAUSE_DEPTH).any { cause ->
            cause is MatrixServerException && (
                cause.statusCode == HttpStatusCode.Forbidden ||
                    cause.errorResponse is net.folivo.trixnity.core.ErrorResponse.Forbidden
                )
        }

    /** La orden no llegó al servidor: no hay sesión Matrix o falló la red (conexión, DNS, tiempo agotado). */
    fun isConnectivityError(error: Throwable): Boolean =
        matrixClient == null ||
            generateSequence(error) { it.cause }.take(ERROR_CAUSE_DEPTH).any { it is kotlinx.io.IOException }

    /**
     * Iniciar llamada de voz nativa Matrix - envia m.call.invite.
     * Gateada por [MatrixConfig.enableVoip] (true por defecto). Convive con
     * LiveKit: el [com.eddyslarez.kmpsiprtc.services.unified.UnifiedCallRouter]
     * decide la ruta por destino.
     */
    @OptIn(kotlin.time.ExperimentalTime::class)
    suspend fun startVoiceCall(roomId: String): Result<MatrixCall> {
        if (!config.enableVoip) {
            log.w(TAG) { "startVoiceCall: bloqueado, MatrixConfig.enableVoip=false (chat-only)" }
            return Result.failure(IllegalStateException("Matrix VoIP disabled by config"))
        }
        return try {
            log.d { "Starting Matrix voice call in room: $roomId" }
            // Seguir la sala para recibir el m.call.answer y candidates del callee
            // aunque el observador global no entregue eventos de esta sala.
            followRoom(roomId)

            val client = matrixClient ?: throw Exception("Not logged in to Matrix")
            val myUserId = client.userId.full

            // Inicializar WebRTC y crear oferta. ICE primero: sin los TURN del
            // homeserver, la llamada falla entre NATs simetricos (4G<->WiFi).
            webRtcManager.initialize()
            applyTurnServersToWebRtc()
            webRtcManager.prepareAudioForCall()
            val offerSdp = webRtcManager.createOffer()
            val callId = generateCallId()

            val call = MatrixCall(
                callId = callId,
                roomId = roomId,
                isVideo = false,
                state = MatrixCallState.INVITING,
                localSdp = offerSdp
            )
            _activeCall.value = call

            // Alimentar CallStateManager con CallData de tipo Matrix
            val displayName = resolveCallDisplayName(roomId)
            val callData = CallData(
                callId = callId,
                from = myUserId,
                to = roomId,
                direction = CallDirections.OUTGOING,
                startTime = kotlin.time.Clock.System.now().toEpochMilliseconds(),
                callType = CallType.MATRIX_INTERNAL,
                roomId = roomId,
                localSdp = offerSdp,
                remoteDisplayName = displayName,
                sipName = displayName,
            )
            CallStateManager.startOutgoingCall(callId, roomId, callData)
            sipCoreManager?.notifyCallStateChanged(CallState.OUTGOING_INIT)

            // Enviar m.call.invite usando tipos nativos de Trixnity
            client.api.room.sendMessageEvent(
                roomId = RoomId(roomId),
                eventContent = CallEventContent.Invite(
                    callId = callId,
                    version = CALL_VERSION,
                    lifetime = CALL_LIFETIME,
                    offer = CallEventContent.Invite.Offer(
                        sdp = offerSdp,
                        type = CallEventContent.Invite.OfferType.OFFER
                    ),
                    sdpStreamMetadata = null
                )
            )

            // Notificar que esta sonando
            CallStateManager.outgoingCallRinging(callId)
            sipCoreManager?.notifyCallStateChanged(CallState.OUTGOING_RINGING)

            log.d(TAG) { "m.call.invite sent for call $callId" }
            Result.success(call)

        } catch (e: Exception) {
            log.e(TAG, { "Error starting voice call: $e" })
            _activeCall.value = _activeCall.value?.copy(state = MatrixCallState.ERROR)
            Result.failure(e)
        }
    }

    /**
     * Iniciar videollamada nativa Matrix - envia m.call.invite con video.
     * Gateada por [MatrixConfig.enableVideo] (true por defecto).
     */
    @OptIn(kotlin.time.ExperimentalTime::class)
    suspend fun startVideoCall(roomId: String): Result<MatrixCall> {
        if (!config.enableVideo) {
            log.w(TAG) { "startVideoCall: bloqueado, MatrixConfig.enableVideo=false (chat-only)" }
            return Result.failure(IllegalStateException("Matrix video disabled by config"))
        }
        return try {
            log.d { "Starting Matrix video call in room: $roomId" }
            followRoom(roomId)

            val client = matrixClient ?: throw Exception("Not logged in to Matrix")
            val myUserId = client.userId.full

            webRtcManager.initialize()
            webRtcManager.prepareAudioForCall()
            val offerSdp = webRtcManager.createOffer()
            val callId = generateCallId()

            val call = MatrixCall(
                callId = callId,
                roomId = roomId,
                isVideo = true,
                state = MatrixCallState.INVITING,
                localSdp = offerSdp
            )
            _activeCall.value = call

            // Alimentar CallStateManager (igual que en voz) para no corromper la
            // máquina de estados (sin esto: "Invalid state transition: ENDED -> CONNECTED").
            val displayName = resolveCallDisplayName(roomId)
            val callData = CallData(
                callId = callId,
                from = myUserId,
                to = roomId,
                direction = CallDirections.OUTGOING,
                startTime = kotlin.time.Clock.System.now().toEpochMilliseconds(),
                callType = CallType.MATRIX_INTERNAL,
                roomId = roomId,
                localSdp = offerSdp,
                remoteDisplayName = displayName,
                sipName = displayName,
            )
            CallStateManager.startOutgoingCall(callId, roomId, callData)
            sipCoreManager?.notifyCallStateChanged(CallState.OUTGOING_INIT)

            client.api.room.sendMessageEvent(
                roomId = RoomId(roomId),
                eventContent = CallEventContent.Invite(
                    callId = callId,
                    version = CALL_VERSION,
                    lifetime = CALL_LIFETIME,
                    offer = CallEventContent.Invite.Offer(
                        sdp = offerSdp,
                        type = CallEventContent.Invite.OfferType.OFFER
                    ),
                    sdpStreamMetadata = null
                )
            )

            CallStateManager.outgoingCallRinging(callId)
            sipCoreManager?.notifyCallStateChanged(CallState.OUTGOING_RINGING)

            log.d(TAG) { "m.call.invite (video) sent for call $callId" }
            Result.success(call)

        } catch (e: Exception) {
            log.e(TAG, { "Error starting video call: $e" })
            _activeCall.value = _activeCall.value?.copy(state = MatrixCallState.ERROR)
            Result.failure(e)
        }
    }

    /** Nombre legible del contacto/sala para la pantalla de llamada (evita mostrar el roomId). */
    private fun resolveCallDisplayName(roomId: String): String =
        _rooms.value.firstOrNull { it.id == roomId }?.name?.takeIf { it.isNotBlank() } ?: roomId

    /**
     * Responder llamada nativa Matrix - envia m.call.answer.
     */
    suspend fun answerCall(callId: String): Result<Unit> {
        if (!config.enableVoip && !config.enableVideo) {
            log.w(TAG) { "answerCall: bloqueado, Matrix VoIP/Video deshabilitados por config" }
            return Result.failure(IllegalStateException("Matrix calls disabled by config"))
        }
        return try {
            val call = _activeCall.value ?: throw Exception("No active call")
            val client = matrixClient ?: throw Exception("Not logged in")

            log.d(TAG) { "Answering call $callId in room ${call.roomId}" }

            // Crear answer SDP basado en la oferta remota
            val remoteSdp = call.remoteSdp ?: throw Exception("No remote SDP for answer")
            // Inicializar WebRTC antes de crear la respuesta (necesario para peer connection).
            // ICE primero: sin los TURN del homeserver falla entre NATs simetricos.
            webRtcManager.initialize()
            applyTurnServersToWebRtc()
            webRtcManager.prepareAudioForIncomingCall()
            val answerSdp = webRtcManager.createAnswer(remoteSdp)

            // Actualizar estado local
            _activeCall.value = call.copy(
                state = MatrixCallState.CONNECTING,
                localSdp = answerSdp
            )

            // Enviar m.call.answer
            client.api.room.sendMessageEvent(
                roomId = RoomId(call.roomId),
                eventContent = CallEventContent.Answer(
                    callId = callId,
                    version = CALL_VERSION,
                    answer = CallEventContent.Answer.Answer(
                        sdp = answerSdp,
                        type = CallEventContent.Answer.AnswerType.ANSWER
                    )
                )
            )

            log.d(TAG) { "m.call.answer sent for call $callId" }
            callEventListener?.onCallStateChanged(callId, MatrixCallState.CONNECTING)

            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG, { "Error answering call: $e" })
            Result.failure(e)
        }
    }

    /**
     * Colgar llamada nativa Matrix - envia m.call.hangup.
     */
    suspend fun hangupCall(callId: String): Result<Unit> {
        return try {
            val call = _activeCall.value ?: throw Exception("No active call")
            val client = matrixClient ?: throw Exception("Not logged in")

            log.d(TAG) { "Hanging up call $callId in room ${call.roomId}" }

            // Enviar m.call.hangup
            client.api.room.sendMessageEvent(
                roomId = RoomId(call.roomId),
                eventContent = CallEventContent.Hangup(
                    callId = callId,
                    version = CALL_VERSION,
                    reason = CallEventContent.Hangup.Reason.USER_HANGUP
                )
            )

            // Limpiar WebRTC y estado local
            webRtcManager.closePeerConnection()
            _activeCall.value = null

            log.d(TAG) { "m.call.hangup sent for call $callId" }
            callEventListener?.onCallHangup(callId, "user_hangup")
            callEventListener?.onCallStateChanged(callId, MatrixCallState.ENDED)

            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG, { "Error hanging up: $e" })
            Result.failure(e)
        }
    }

    /**
     * Agrega un evento de llamada como mensaje visible en el chat
     */
    private fun addCallEventMessage(
        roomId: String,
        eventId: String,
        senderId: String,
        timestamp: Long,
        type: MessageType
    ) {
        val currentMessages = _messages.value[roomId] ?: emptyList()
        if (currentMessages.any { it.id == eventId }) return
        val label = when (type) {
            MessageType.CALL_INVITE -> "Llamada entrante"
            MessageType.CALL_ANSWER -> "Llamada respondida"
            MessageType.CALL_HANGUP -> "Llamada finalizada"
            else -> "Evento de llamada"
        }
        val callMsg = MatrixMessage(
            id = eventId,
            roomId = roomId,
            senderId = senderId,
            senderDisplayName = extractDisplayName(senderId),
            content = label,
            timestamp = timestamp,
            type = type
        )
        _messages.value = _messages.value + (roomId to (currentMessages + callMsg))
    }

    /**
     * Enviar ICE candidates via m.call.candidates
     */
    private suspend fun sendIceCandidates(roomId: String, callId: String, candidates: List<IceCandidate>) {
        try {
            val client = matrixClient ?: throw Exception("Not logged in")

            client.api.room.sendMessageEvent(
                roomId = RoomId(roomId),
                eventContent = CallEventContent.Candidates(
                    callId = callId,
                    version = CALL_VERSION,
                    candidates = candidates.map { candidate ->
                        CallEventContent.Candidates.Candidate(
                            candidate = candidate.candidate,
                            sdpMid = candidate.sdpMid,
                            sdpMLineIndex = candidate.sdpMLineIndex.toLong()
                        )
                    }
                )
            )

            log.d(TAG) { "Sent ${candidates.size} ICE candidates for call $callId" }

        } catch (e: Exception) {
            log.e(TAG) { "Error sending ICE candidates: ${e.message}" }
        }
    }

    /**
     * Sube un archivo binario y envía el `m.room.message` correspondiente para
     * que el receptor lo vea. Antes esta función subía el archivo pero NO
     * publicaba el evento, así que el upload era invisible para el otro lado.
     *
     * El msgtype se elige por el `mimeType`:
     *   - image/...  → `m.image`
     *   - video/...  → `m.video`
     *   - audio/...  → `m.audio`
     *   - resto      → `m.file`
     *
     * (Nota: la barra-asterisco juntos abren un sub-comentario en Kotlin
     * porque permite block-comments anidados; por eso usamos `/...`)
     *
     * También inserta un mensaje optimista en el cache para feedback inmediato
     * en la UI (con un placeholder textual descriptivo). Cuando llegue el eco
     * del server vía sync, se deduplica por timestamp+sender.
     */
    @OptIn(kotlin.time.ExperimentalTime::class)
    suspend fun sendFile(
        roomId: String,
        fileData: ByteArray,
        mimeType: String,
        fileName: String,
    ): Result<Unit> {
        return try {
            val client = matrixClient ?: throw Exception("Not logged in")
            val myUserId = client.userId.full
            val now = kotlin.time.Clock.System.now().toEpochMilliseconds()

            // Placeholder local mientras se sube y publica
            val displayLabel = when {
                mimeType.startsWith("image/") -> "🖼️ $fileName"
                mimeType.startsWith("video/") -> "🎬 $fileName"
                mimeType.startsWith("audio/") -> "🎵 $fileName"
                else -> "📎 $fileName"
            }
            val tempId = "local_${now}"
            val msgType = when {
                mimeType.startsWith("image/") -> MessageType.IMAGE
                mimeType.startsWith("video/") -> MessageType.VIDEO
                mimeType.startsWith("audio/") -> MessageType.AUDIO
                else -> MessageType.FILE
            }
            val optimistic = MatrixMessage(
                id = tempId,
                roomId = roomId,
                senderId = myUserId,
                senderDisplayName = extractDisplayName(myUserId),
                content = displayLabel,
                timestamp = now,
                type = msgType,
                fileName = fileName,
            )
            val current = _messages.value[roomId] ?: emptyList()
            _messages.value = _messages.value + (roomId to (current + optimistic))

            // Usar la DSL canónica de Trixnity: sendMessage + builder.
            // Trixnity hace internamente el upload de media a `mxc://` + envío
            // del evento m.room.message con msgtype correcto. Esto evita tocar
            // RoomMessageEventContent.FileBased.* y media.upload a pelo (que
            // tienen firmas frágiles entre versiones de la librería).
            val bytesFlow = fileData.toByteArrayFlow()
            val ktorType = try {
                io.ktor.http.ContentType.parse(mimeType)
            } catch (_: Throwable) {
                io.ktor.http.ContentType.Application.OctetStream
            }
            val sizeLong = fileData.size.toLong()

            client.room.sendMessage(roomId = RoomId(roomId)) {
                when (msgType) {
                    MessageType.IMAGE -> image(
                        body = fileName,
                        image = bytesFlow,
                        type = ktorType,
                        size = sizeLong,
                    )
                    MessageType.VIDEO -> video(
                        body = fileName,
                        video = bytesFlow,
                        type = ktorType,
                        size = sizeLong,
                    )
                    MessageType.AUDIO -> audio(
                        body = fileName,
                        audio = bytesFlow,
                        type = ktorType,
                        size = sizeLong,
                    )
                    else -> file(
                        body = fileName,
                        file = bytesFlow,
                        type = ktorType,
                        size = sizeLong,
                    )
                }
            }

            Result.success(Unit)
        } catch (e: Exception) {
            log.e(TAG) { "Error sending file: ${e.message}" }
            Result.failure(e)
        }
    }

    private fun generateCallId(): String {
        return "mcall_${generateId()}"
    }

    suspend fun dispose() {
        MatrixRuntime.detach(this)
        wantSync = false
        scope.cancel()
        try { matrixClient?.let { closeClient(it) } }
        finally {
            webRtcManager.closePeerConnection()
            matrixClient = null
            _connectionState.value = MatrixConnectionState.Disconnected
        }
    }
}

/**
 * Modelo interno para ICE candidates
 */
data class IceCandidate(
    val candidate: String,
    val sdpMid: String?,
    val sdpMLineIndex: Int
)
