package com.eddyslarez.kmpsiprtc

import androidx.compose.runtime.mutableStateOf
import com.eddyslarez.kmpsiprtc.core.*
import com.eddyslarez.kmpsiprtc.data.database.*
import com.eddyslarez.kmpsiprtc.data.database.converters.toCallLogs
import com.eddyslarez.kmpsiprtc.data.database.entities.*
import com.eddyslarez.kmpsiprtc.data.models.*
import com.eddyslarez.kmpsiprtc.platform.KmpSipRtcThreading
import com.eddyslarez.kmpsiprtc.platform.LogRedactor
import com.eddyslarez.kmpsiprtc.platform.log
import com.eddyslarez.kmpsiprtc.repository.*
import com.eddyslarez.kmpsiprtc.services.calls.*
import com.eddyslarez.kmpsiprtc.services.pushMode.PushModeManager
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.Volatile
import com.eddyslarez.kmpsiprtc.core.SipCoreManager
import com.eddyslarez.kmpsiprtc.data.database.DatabaseManager
import com.eddyslarez.kmpsiprtc.services.calls.CallStateManager
import com.eddyslarez.kmpsiprtc.services.calls.MultiCallManager
import com.eddyslarez.kmpsiprtc.services.matrix.MatrixCall
import com.eddyslarez.kmpsiprtc.services.matrix.MatrixConfig
import com.eddyslarez.kmpsiprtc.services.matrix.MatrixConnectionState
import com.eddyslarez.kmpsiprtc.services.matrix.MatrixEventLookup
import com.eddyslarez.kmpsiprtc.services.matrix.MatrixManager
import com.eddyslarez.kmpsiprtc.services.matrix.MatrixSearchPage
import com.eddyslarez.kmpsiprtc.services.matrix.MatrixTimelineWindow
import com.eddyslarez.kmpsiprtc.services.matrix.MatrixMessage
import com.eddyslarez.kmpsiprtc.services.matrix.MatrixRoom
import com.eddyslarez.kmpsiprtc.services.matrix.MatrixMember
import com.eddyslarez.kmpsiprtc.services.matrix.MatrixPresence
import com.eddyslarez.kmpsiprtc.services.matrix.MatrixUserPresence
import com.eddyslarez.kmpsiprtc.services.matrix.MatrixUserProfile
import com.eddyslarez.kmpsiprtc.services.matrix.ReactionInfo
import com.eddyslarez.kmpsiprtc.services.unified.UnifiedCallInfo
import com.eddyslarez.kmpsiprtc.services.unified.UnifiedCallRouter
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.ExperimentalTime
import com.eddyslarez.kmpsiprtc.utils.Lock
import com.eddyslarez.kmpsiprtc.utils.synchronized
import com.eddyslarez.kmpsiprtc.data.models.SipError
import com.eddyslarez.kmpsiprtc.data.models.HealthReport
import com.eddyslarez.kmpsiprtc.data.models.ComponentHealth
import com.eddyslarez.kmpsiprtc.data.models.HealthStatus
import com.eddyslarez.kmpsiprtc.services.audio.AudioStreamListener
/**
 * KmpSipRtc - Biblioteca principal para gestión de llamadas SIP/WebRTC
 *
 * Características principales:
 * - Gestión de registros SIP
 * - Llamadas entrantes y salientes
 * - Audio WebRTC
 * - Persistencia de historial de llamadas
 * - Reconexión automática
 * - Soporte para múltiples cuentas
 *
 * @version 1.0.0
 */
class KmpSipRtc private constructor() {

    // === DEPENDENCIAS INTERNAS ===
    private var sipCoreManager: SipCoreManager? = null
    private var databaseManager: DatabaseManager? = null

    // === ESTADO INTERNO ===
    private var isInitialized = false
    private lateinit var config: SipConfig
    private var pushModeManager: PushModeManager? = null
    private var healthMonitor: com.eddyslarez.kmpsiprtc.services.health.HealthMonitor? = null
    private var initTimestamp: Long? = null

    // === LISTENERS Y OBSERVABLES ===
    private val listeners = mutableSetOf<SipEventListener>()
    private var registrationListener: RegistrationListener? = null
    private var callListener: CallListener? = null
    private var incomingCallListener: IncomingCallListener? = null

    // === UNIFIED EVENT FLOW (Phase 2 API) ===
    // DROP_OLDEST garantiza que un consumidor lento nunca bloquee al thread SIP que emite.
    // Buffer de 128 cubre ráfagas razonables (ringing + reINVITE + holds en una llamada).
    private val _eventFlow = MutableSharedFlow<SipEvent>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    // === GESTIÓN DE ESTADOS DE NOTIFICACIÓN ===
    private val lastNotifiedRegistrationStates = mutableMapOf<String, RegistrationState>()
    private val lastNotifiedCallState = mutableStateOf<CallStateInfo?>(null)
    private var matrixManager: MatrixManager? = null
    private var unifiedCallRouter: UnifiedCallRouter? = null
    private var livekitCallManager: com.eddyslarez.kmpsiprtc.services.livekit.LiveKitCallManager? = null

    // === GESTIÓN DE CONCURRENCIA ===
    private val initMutex = Mutex()
    private val internalScope = CoroutineScope(SupervisorJob() + KmpSipRtcThreading.dispatcher)

    init {
        SipEngineErrors.listener = { error -> emitEvent(SipEvent.EngineInitFailed(error)) }
        SipStoredCredentialErrors.listener = { error ->
            emitEvent(SipEvent.StoredCredentialUnreadable(error.username, error.domain))
        }
    }

    companion object {
        @Volatile
        private var INSTANCE: KmpSipRtc? = null
        private val LOCK = Lock()
        private const val TAG = "KmpSipRtc"

        /**
         * Obtiene la instancia singleton de KmpSipRtc
         */
        fun getInstance(): KmpSipRtc {
            return INSTANCE ?: synchronized(LOCK) {
                INSTANCE ?: KmpSipRtc().also { INSTANCE = it }
            }
        }
    }

    // === CONFIGURACIÓN ===

//    /**
//     * Configuración principal de la biblioteca SIP
//     */
//    data class SipConfiguration(
//        val defaultDomain: String = "",
//        val webSocketUrl: String = "",
//        val userAgent: String = "KmpSipRtc/1.0",
//        val enableLogs: Boolean = true,
//        val enableAutoReconnect: Boolean = true,
//        val pingIntervalMs: Long = 30000L,
//        val incomingRingtoneUri: String? = null,
//        val outgoingRingtoneUri: String? = null
//    )

    // === INTERFACES DE LISTENERS ===

    /**
     * Listener general para eventos SIP
     */
    @Deprecated(
        message = "Usar observeEvents() en su lugar — un único Flow<SipEvent> reemplaza este listener fragmentado. Será removido en 2.0.",
        replaceWith = ReplaceWith("observeEvents()"),
        level = DeprecationLevel.WARNING
    )
    interface SipEventListener {
        fun onRegistrationStateChanged(
            state: RegistrationState,
            username: String,
            domain: String
        ) {
        }

        fun onCallStateChanged(stateInfo: CallStateInfo) {}
        fun onIncomingCall(callInfo: IncomingCallInfo) {}
        fun onCallConnected(callInfo: CallInfo) {}
        fun onCallEnded(callInfo: CallInfo, reason: CallEndReason) {}
        fun onCallFailed(error: String, callInfo: CallInfo?) {}
        fun onDtmfReceived(digit: Char, callInfo: CallInfo) {}
        fun onAudioDeviceChanged(device: AudioDevice) {}
        fun onNetworkStateChanged(isConnected: Boolean) {}
    }

    /**
     * Listener específico para eventos de registro
     */
    interface RegistrationListener {
        fun onRegistrationSuccessful(username: String, domain: String)
        fun onRegistrationFailed(username: String, domain: String, error: String)
        fun onUnregistered(username: String, domain: String)
        fun onRegistrationExpiring(username: String, domain: String, expiresIn: Long)
    }

    /**
     * Listener específico para eventos de llamada
     */
    @Deprecated(
        message = "Usar observeEvents() y filtrar por SipEvent.Call.* — el flow unificado evita combinar IncomingCallInfo + CallInfo manualmente para TelecomManager. Será removido en 2.0.",
        replaceWith = ReplaceWith("observeEvents()"),
        level = DeprecationLevel.WARNING
    )
    interface CallListener {
        fun onCallInitiated(callInfo: CallInfo)
        fun onCallRinging(callInfo: CallInfo)
        fun onCallConnected(callInfo: CallInfo)
        fun onCallHeld(callInfo: CallInfo)
        fun onCallResumed(callInfo: CallInfo)
        fun onCallEnded(callInfo: CallInfo, reason: CallEndReason)
        fun onCallTransferred(callInfo: CallInfo, transferTo: String)
        fun onMuteStateChanged(isMuted: Boolean, callInfo: CallInfo)
        fun onCallStateChanged(stateInfo: CallStateInfo)
    }

    /**
     * Listener específico para llamadas entrantes
     */
    @Deprecated(
        message = "Usar observeEvents() y filtrar por SipEvent.Call.Incoming/IncomingCancelled/IncomingTimeout. Será removido en 2.0.",
        replaceWith = ReplaceWith("observeEvents()"),
        level = DeprecationLevel.WARNING
    )
    interface IncomingCallListener {
        fun onIncomingCall(callInfo: IncomingCallInfo)
        fun onIncomingCallCancelled(callInfo: IncomingCallInfo)
        fun onIncomingCallTimeout(callInfo: IncomingCallInfo)
    }

    // === DATA CLASSES PARA INFORMACIÓN DE LLAMADAS ===

    /**
     * Información completa de una llamada
     */
    data class CallInfo(
        val callId: String,
        val phoneNumber: String,
        val displayName: String?,
        val direction: CallDirection,
        val startTime: Long,
        val duration: Long = 0,
        val isOnHold: Boolean = false,
        val isMuted: Boolean = false,
        val localAccount: String,
        val codec: String? = null,
        val state: CallState? = null,
        val isCurrentCall: Boolean = false
    )

    /**
     * Información de llamada entrante
     */
    data class IncomingCallInfo(
        val callId: String,
        val callerNumber: String,
        val callerName: String?,
        val targetAccount: String,
        val timestamp: Long,
        val headers: Map<String, String> = emptyMap()
    )

    /**
     * Dirección de la llamada
     */
    enum class CallDirection {
        INCOMING,
        OUTGOING
    }

    /**
     * Razones de finalización de llamada
     */
    enum class CallEndReason {
        NORMAL_HANGUP,
        BUSY,
        NO_ANSWER,
        REJECTED,
        NETWORK_ERROR,
        CANCELLED,
        TIMEOUT,
        ERROR
    }

    // === INICIALIZACIÓN ===

    /**
     * Inicializa la biblioteca SIP
     *
     * [OK] MEJORA: Preserva el historial de llamadas entre inicializaciones
     * [OK] MEJORA: Carga datos existentes de la base de datos
     *
     * @param config Configuración de la biblioteca
     * @param onComplete Callback con resultado de la inicialización
     */
    /**
     * Inicializa la biblioteca SIP
     *
     * [OK] MEJORA: Preserva el historial de llamadas entre inicializaciones
     * [OK] MEJORA: Carga datos existentes de la base de datos
     *
     * @param config Configuración de la biblioteca
     * @param onComplete Callback con resultado de la inicialización
     */

    /**
     * Inicializa la biblioteca SIP con soporte opcional para Matrix
     */
    fun initialize(
        config: SipConfig = SipConfig(),
        matrixConfig: MatrixConfig? = null,
        livekitConfig: com.eddyslarez.kmpsiprtc.services.livekit.LiveKitConfig? = null,
        onComplete: ((Result<Unit>) -> Unit)? = null
    ) {
        if (isInitialized) {
            log.w(tag = TAG) { "Library already initialized" }
            onComplete?.invoke(Result.success(Unit))
            return
        }

        internalScope.launch {
            initMutex.withLock {
                if (isInitialized) {
                    onComplete?.invoke(Result.success(Unit))
                    return@launch
                }

                try {
                    log.d(tag = TAG) { "[INIT] Initializing KmpSipRtc v1.0.0${if (matrixConfig != null) " with Matrix support" else ""}" }

                    // Validar configuracion temprano
                    val configErrors = config.validate()
                    if (configErrors.isNotEmpty()) {
                        val errorMsg = configErrors.joinToString("; ") { it.message }
                        log.e(tag = TAG) { "[ERROR] Invalid SipConfig: $errorMsg" }
                        onComplete?.invoke(Result.failure(SipLibraryException("Invalid configuration: $errorMsg")))
                        return@launch
                    }

                    this@KmpSipRtc.config = config

                    // 🔹 Crear instancia SIP Core
                    sipCoreManager = SipCoreManager.createInstance(
                        SipConfig(
                            defaultDomain = config.defaultDomain,
                            webSocketUrl = config.webSocketUrl,
                            userAgent = config.userAgent,
                            enableLogs = config.enableLogs,
                            enableAutoReconnect = config.enableAutoReconnect,
                            pingIntervalMs = config.pingIntervalMs,
                            incomingRingtoneUri = config.incomingRingtoneUri,
                            outgoingRingtoneUri = config.outgoingRingtoneUri,
                            pushProduction = config.pushProduction,
                            apnsPushParam = config.apnsPushParam,
                            callWaitingEnabled = config.callWaitingEnabled,
                            registerPacingEnabled = config.registerPacingEnabled,
                            onlyRequestedAccounts = config.onlyRequestedAccounts,
                            callMediaOnDemand = config.callMediaOnDemand,
                        )
                    )

                    sipCoreManager?.initialize()

                    val manager = sipCoreManager
                        ?: throw SipLibraryException("Failed to create SipCoreManager")

                    // 🔹 Esperar inicialización de managers SIP
                    var retries = 0
                    val maxRetries = 50
                    while (retries < maxRetries) {
                        if (manager.isSipCoreManagerHealthy()) {
                            log.d(tag = TAG) { "[OK] SIP managers initialized successfully" }
                            break
                        }
                        delay(100)
                        retries++
                    }

                    if (retries >= maxRetries) {
                        log.w(tag = TAG) { "[WARN] SIP initialization timeout - some managers may not be ready" }
                    }

                    // 🔹 Inicialización opcional de Matrix
                    if (matrixConfig != null) {
                        val webRtcManager = manager.webRtcManager
                            ?: throw SipLibraryException("WebRTC manager not available for Matrix")

                        val callManager = manager.callManager
                            ?: throw SipLibraryException("Call manager not available for Matrix")

                        matrixManager = MatrixManager(matrixConfig, webRtcManager)
                        matrixManager?.initialize()

                        // Conectar MatrixManager con el sistema SIP (composite listener, refs cruzadas)
                        manager.wireMatrixManager(matrixManager!!)

                        // 🔹 Inicialización opcional de LiveKit SFU (grabacion en servidor)
                        if (livekitConfig != null) {
                            livekitCallManager = com.eddyslarez.kmpsiprtc.services.livekit.LiveKitCallManager(livekitConfig)
                            manager.wireLiveKitManager(livekitCallManager!!)
                            log.d(tag = TAG) { "[OK] LiveKit SFU support initialized (calls routed through server for recording)" }
                        }

                        unifiedCallRouter = UnifiedCallRouter(
                            sipCallManager = callManager,
                            matrixManager = matrixManager!!,
                            livekitCallManager = livekitCallManager
                        )

                        log.d(tag = TAG) { "[OK] Matrix support initialized successfully${if (livekitConfig != null) " with LiveKit SFU" else ""}" }
                    }

                    // 🔹 Setup general
                    setupInternalListeners()

                    databaseManager = manager.databaseManager
                    pushModeManager = PushModeManager(config.pushModeConfig)
                    setupPushModeManager()

                    loadExistingCallHistory()

                    isInitialized = true
                    @OptIn(ExperimentalTime::class)
                    run { initTimestamp = kotlin.time.Clock.System.now().toEpochMilliseconds() }
                    log.d(tag = TAG) {
                        "[OK] KmpSipRtc initialized successfully${if (matrixConfig != null) " with Matrix support" else ""}"
                    }

                    onComplete?.invoke(Result.success(Unit))

                } catch (e: Exception) {
                    log.e(tag = TAG) { "[ERROR] Error initializing library: ${e.message}" }
                    onComplete?.invoke(
                        Result.failure(
                            SipLibraryException("Failed to initialize library", e)
                        )
                    )
                }
            }
        }
    }


    // En KmpSipRtc.kt - AÑADIR este método
    fun verifyCallLogPersistence(onResult: (String) -> Unit) {
        checkInitialized()
        internalScope.launch {
            try {
                val report = buildString {
                    appendLine("=== CALL LOG PERSISTENCE CHECK ===")

                    // Obtener call logs de memoria
                    val memoryLogs = sipCoreManager?.callHistoryManager?.callLogs ?: emptyList()
                    appendLine("Call logs in memory: ${memoryLogs.size}")

                    // Obtener call logs de BD
                    val dbLogs = databaseManager?.getRecentCallLogs(100)?.first() ?: emptyList()
                    appendLine("Call logs in database: ${dbLogs.size}")

                    if (memoryLogs.isEmpty() && dbLogs.isEmpty()) {
                        appendLine("\nℹ  No call logs found (make a test call first)")
                    } else if (memoryLogs.size > dbLogs.size) {
                        appendLine("\n[WARN]  WARNING: More logs in memory than database")
                        appendLine("   This means logs are NOT being saved!")
                    } else if (dbLogs.size >= memoryLogs.size) {
                        appendLine("\n[OK] Logs are being persisted correctly")
                    }

                    if (dbLogs.isNotEmpty()) {
                        appendLine("\nLast 3 saved calls:")
                        dbLogs.take(3).forEach { log ->
                            appendLine("  • ${log.callLog.phoneNumber}")
                            appendLine("    ${log.callLog.callType} - ${formatTimestamp(log.callLog.startTime)}")
                        }
                    }
                }
                onResult(report)
            } catch (e: Exception) {
                onResult("[ERROR] Error checking persistence: ${e.message}")
            }
        }
    }

    suspend fun syncCallHistoryToMemory() {
        sipCoreManager?.syncCallHistoryToMemory()
    }

    // [OK] AÑADIR este nuevo método
    private suspend fun loadExistingCallHistory() {
        try {
            log.d(tag = TAG) { "[SYNC] Loading existing call history from database..." }

            // Cargar historial desde la base de datos
            sipCoreManager?.callHistoryManager?.initializeFromDatabase()

            val callLogs = sipCoreManager?.callLogs() ?: emptyList()
            log.d(tag = TAG) { "[OK] Loaded ${callLogs.size} existing call logs" }

            // [OK] NUEVO: Verificar que los logs se cargaron correctamente
            if (callLogs.isNotEmpty()) {
                log.d(tag = TAG) { "[STATS] Call history preserved successfully" }
                callLogs.take(3).forEach { log ->
                    { "   • ${log.id}: ${log.direction} - ${log.callType} - ${log.duration}s" }
                }
            } else {
                log.d(tag = TAG) { "ℹ  No existing call history found" }
            }

        } catch (e: Exception) {
            log.e(tag = TAG) { "[ERROR] Error loading existing call history: ${e.message}" }
        }
    }

    /**
     * [WARN] SOLO USAR CUANDO SEA NECESARIO: Limpia estados iniciales
     * (Mantener comentado para preservar historial)
     */
    private fun clearInitialStates() {
        try {
            log.d(tag = TAG) { "[WARN] Clearing initial states (call this only when needed)..." }
            // Solo limpiar estados de notificación, NO el historial
            lastNotifiedRegistrationStates.clear()
            lastNotifiedCallState.value = null
            // [ERROR] NO limpiar CallStateManager.clearHistory() aquí
            log.d(tag = TAG) { "Notification states cleared (history preserved)" }
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error clearing initial states: ${e.message}" }
        }
    }

    private fun setupPushModeManager() {
        pushModeManager?.setCallbacks(
            onModeChange = { pushModeState ->
                log.d(tag = TAG) { "Push mode changed: ${pushModeState.currentMode} (${pushModeState.reason})" }

                // Notificar a listeners si es necesario
                listeners.forEach { listener ->
                    try {
                        // Podrías añadir un método onPushModeChanged al SipEventListener si lo necesitas
                    } catch (e: Exception) {
                        log.e(tag = TAG) { "Error in push mode change notification: ${e.message}" }
                    }
                }
            },
            onRegistrationRequired = { accounts, mode ->
                log.d(tag = TAG) { "Registration required for ${accounts.size} accounts in $mode mode" }

                // Reregistrar cuentas según el modo
                accounts.forEach { accountKey ->
                    val parts = accountKey.split("@")
                    if (parts.size == 2) {
                        val username = parts[0]
                        val domain = parts[1]
                        log.d(tag = TAG) { "username $username domain: $domain" }

                        when (mode) {
                            PushMode.PUSH -> {
                                internalScope.launch(Dispatchers.IO) {
                                    log.d(tag = TAG) { "Switching $accountKey to push mode" }
                                    sipCoreManager?.switchToPushMode(username, domain)
                                }
                            }

                            PushMode.FOREGROUND -> {
                                internalScope.launch(Dispatchers.IO) {
                                    log.d(tag = TAG) { "Switching $accountKey to foreground mode" }
                                    sipCoreManager?.switchToForegroundMode(username, domain)
                                }
                            }

                            else -> {}
                        }
                    }
                }
            }
        )

        // Observar cambios de lifecycle de la aplicación
        setupAppLifecycleObserver()
    }

    private fun setupAppLifecycleObserver() {
        // Conectar con el PlatformRegistration para observar cambios de lifecycle
        // y notificar al PushModeManager
        internalScope.launch {
            // Observar estados de lifecycle desde SipCoreManager
            sipCoreManager?.let { manager ->
                // Configurar observer para cambios de lifecycle
                manager.observeLifecycleChanges { event ->
                    val registeredAccounts = manager.getAllRegisteredAccountKeys()

                    when (event) {
                        "APP_BACKGROUNDED" -> {
                            log.d(tag = TAG) { "App backgrounded - notifying PushModeManager" }
                            pushModeManager?.onAppBackgrounded(registeredAccounts)
                        }

                        "APP_FOREGROUNDED" -> {
                            log.d(tag = TAG) { "App foregrounded - notifying PushModeManager" }
                            pushModeManager?.onAppForegrounded(registeredAccounts)
                        }
                    }
                }
            }
        }
    }

    // === CONFIGURACIÓN DE LISTENERS INTERNOS ===

    /**
     * Configura los listeners internos para eventos del core SIP
     */
    @OptIn(ExperimentalTime::class)
    private fun setupInternalListeners() {
        sipCoreManager?.let { manager ->
            manager.setCallbacks(object : SipCallbacks {
                override fun onCallTerminated() {
                    log.d(tag = TAG) { "Internal callback: onCallTerminated" }
                    val callInfo = getCurrentCallInfo()
                    notifyCallEnded(callInfo, CallEndReason.NORMAL_HANGUP)
                }

                override fun onAccountRegistrationStateChanged(
                    username: String,
                    domain: String,
                    state: RegistrationState
                ) {
                    log.d(tag = TAG) { "Internal callback: onAccountRegistrationStateChanged - $username@$domain -> $state" }
                    notifyRegistrationStateChanged(state, username, domain)
                }

                override fun onIncomingCall(callerNumber: String, callerName: String?) {
                    log.d(tag = TAG) { "Internal callback: onIncomingCall from $callerNumber" }
                    val callInfo = createIncomingCallInfoFromCurrentCall(callerNumber, callerName)
                    notifyIncomingCall(callInfo)
                }

                override fun onIncomingCallCancelled(
                    callId: String,
                    callerNumber: String,
                    callerName: String?,
                    targetAccount: String
                ) {
                    log.d(tag = TAG) { "Internal callback: onIncomingCallCancelled $callId" }
                    notifyIncomingCallCancelled(
                        IncomingCallInfo(
                            callId = callId,
                            callerNumber = callerNumber,
                            callerName = callerName,
                            targetAccount = targetAccount,
                            timestamp = kotlin.time.Clock.System.now().toEpochMilliseconds()
                        )
                    )
                }

                override fun onIncomingCallTimeout(
                    callId: String,
                    callerNumber: String,
                    callerName: String?,
                    targetAccount: String
                ) {
                    log.d(tag = TAG) { "Internal callback: onIncomingCallTimeout $callId" }
                    notifyIncomingCallTimeout(
                        IncomingCallInfo(
                            callId = callId,
                            callerNumber = callerNumber,
                            callerName = callerName,
                            targetAccount = targetAccount,
                            timestamp = kotlin.time.Clock.System.now().toEpochMilliseconds()
                        )
                    )
                }

                override fun onCallConnected() {
                    log.d(tag = TAG) { "Internal callback: onCallConnected" }
                    getCurrentCallInfo()?.let { notifyCallConnected(it) }
                }

                override fun onCallFailed(error: String) {
                    log.d(tag = TAG) { "Internal callback: onCallFailed - $error" }
                    val callInfo = getCurrentCallInfo()
                    notifyCallFailed(error, callInfo)
                }

                override fun onCallEndedForAccount(accountKey: String) {
                    log.d(tag = TAG) { "Internal callback: onCallEndedForAccount - $accountKey" }
                    pushModeManager?.onCallEndedForAccount(
                        accountKey = accountKey,
                        allRegisteredAccounts = setOf(accountKey),
                        isAppInBackground = manager.isAppInBackground,
                    )

                }
            })

            // Configurar observer del flujo de estados de llamada
            internalScope.launch {
                var isFirstState = true

                CallStateManager.callStateFlow.collect { stateInfo ->
                    if (isFirstState) {
                        isFirstState = false
                        if (stateInfo.timestamp > kotlin.time.Clock.System.now().toEpochMilliseconds() + 1000) {
                            log.w(tag = TAG) { "Skipping invalid initial state with future timestamp" }
                            return@collect
                        }
                        if (MultiCallManager.getAllCalls()
                                .isEmpty() && stateInfo.state != CallState.IDLE
                        ) {
                            log.w(tag = TAG) { "Skipping invalid initial state with no active calls" }
                            return@collect
                        }
                    }

                    val callInfo = getCallInfoForState(stateInfo)
                    notifyCallStateChanged(stateInfo)

                    callInfo?.let { info ->
                        when (stateInfo.state) {
                            CallState.CONNECTED -> notifyCallConnected(info)
                            CallState.OUTGOING_RINGING -> notifyCallRinging(info)
                            CallState.OUTGOING_INIT -> notifyCallInitiated(info)
                            CallState.INCOMING_RECEIVED -> handleIncomingCall()
                            CallState.ENDED -> {
                                incomingCallSystemAudio.set(info.callId, managed = false)
                                val reason = mapErrorReasonToCallEndReason(stateInfo.errorReason)
                                notifyCallEnded(info, reason)
                                // Limpiar flag de llamada push pendiente
                                sipCoreManager?.isIncomingPushCallPending = false
                                val isBackground = sipCoreManager?.isAppInBackground ?: true
                                val accountKey = determineAccountKeyFromCallInfo(info)
                                if (accountKey != null) {
                                    log.d(tag = TAG) { "Notifying PushModeManager: call ended for $accountKey (isBackground=$isBackground)" }
                                    pushModeManager?.onCallEndedForAccount(
                                        accountKey,
                                        setOf(accountKey),
                                        isBackground
                                    )
                                } else {
                                    val registeredAccounts =
                                        sipCoreManager?.getAllRegisteredAccountKeys() ?: emptySet()
                                    pushModeManager?.onCallEnded(registeredAccounts, isBackground)
                                }
                            }

                            CallState.PAUSED -> notifyCallHeld(info)
                            CallState.STREAMS_RUNNING -> notifyCallResumed(info)
                            CallState.ERROR -> {
                                incomingCallSystemAudio.set(info.callId, managed = false)
                                val reason = mapErrorReasonToCallEndReason(stateInfo.errorReason)
                                notifyCallEnded(info, reason)
                            }

                            else -> {}
                        }
                    }
                }
            }
        }
    }


    /**
     * NUEVO: Determina el accountKey desde CallInfo
     */
    private fun determineAccountKeyFromCallInfo(callInfo: CallInfo): String? {
        val manager = sipCoreManager ?: return null

        // Primero intentar obtener desde la cuenta actual
        val currentAccount = manager.currentAccountInfo
        if (currentAccount != null) {
            val accountKey = "${currentAccount.username}@${currentAccount.domain}"
            log.d(tag = TAG) { "Determined account key from current account: $accountKey" }
            return accountKey
        }

        // Si no hay cuenta actual, intentar determinar desde localAccount en CallInfo
        if (callInfo.localAccount.isNotEmpty()) {
            val registeredAccounts = manager.getAllRegisteredAccountKeys()
            val matchingAccount =
                registeredAccounts.find { it.startsWith("${callInfo.localAccount}@") }
            if (matchingAccount != null) {
                log.d(tag = TAG) { "Determined account key from CallInfo localAccount: $matchingAccount" }
                return matchingAccount
            }
        }

        log.w(tag = TAG) { "Could not determine specific account key for call ${callInfo.callId}" }
        return null
    }
    // === SISTEMA DE NOTIFICACIONES ===

    /**
     * Notifica cambios en el estado de registro
     */
    private fun notifyRegistrationStateChanged(
        state: RegistrationState,
        username: String,
        domain: String
    ) {
        val accountKey = "$username@$domain"
        val lastState = lastNotifiedRegistrationStates[accountKey]

        if (lastState == state) {
            log.d(tag = TAG) { "Skipping duplicate registration state notification for $accountKey: $state" }
            return
        }

        lastNotifiedRegistrationStates[accountKey] = state
        log.d(tag = TAG) { "Notifying registration state change: $lastState -> $state for $accountKey" }

        internalScope.launch {
            try {
                listeners.forEach { listener ->
                    try {
                        listener.onRegistrationStateChanged(state, username, domain)
                    } catch (e: Exception) {
                        log.e(tag = TAG) { "Error in listener onRegistrationStateChanged: ${e.message}" }
                    }
                }

                registrationListener?.let { listener ->
                    when (state) {
                        RegistrationState.OK -> {
                            listener.onRegistrationSuccessful(username, domain)
                        }

                        RegistrationState.FAILED -> {
                            listener.onRegistrationFailed(username, domain, "Registration failed")
                        }

                        RegistrationState.NONE, RegistrationState.CLEARED -> {
                            listener.onUnregistered(username, domain)
                        }

                        else -> {}
                    }
                }

                emitEvent(SipEvent.Registration.StateChanged(state = state, username = username, domain = domain))
                if (state == RegistrationState.FAILED) {
                    emitEvent(SipEvent.Registration.Failed(username = username, domain = domain, error = "Registration failed"))
                }
            } catch (e: Exception) {
                log.e(tag = TAG) { "Critical error in registration state notification: ${e.message}" }
            }
        }
    }


    /**
     * Cambia manualmente a modo foreground para cuentas específicas
     */
    fun switchToForegroundMode(accounts: Set<String>? = null) {
        checkInitialized()

        val accountsToSwitch =
            accounts ?: sipCoreManager?.getAllRegisteredAccountKeys() ?: emptySet()
        pushModeManager?.switchToForegroundMode(accountsToSwitch)

        log.d(tag = TAG) { "Manual switch to foreground mode for ${accountsToSwitch.size} accounts" }
    }

    /**
     * Obtiene el modo push actual
     */
    fun getCurrentPushMode(): PushMode {
        checkInitialized()
        return pushModeManager?.getCurrentMode() ?: PushMode.FOREGROUND
    }

    /**
     * Verifica si está en modo push
     */
    fun isInPushMode(): Boolean {
        checkInitialized()
        return pushModeManager?.isInPushMode() ?: false
    }

    /**
     * Obtiene el estado completo del modo push
     */
    @OptIn(ExperimentalTime::class)
    fun getPushModeState(): PushModeState {
        checkInitialized()
        return pushModeManager?.getCurrentState() ?: PushModeState(
            currentMode = PushMode.FOREGROUND,
            previousMode = null,
            timestamp = kotlin.time.Clock.System.now().toEpochMilliseconds(),
            reason = "Not initialized"
        )
    }

    /**
     * Flow para observar cambios de modo push
     */
    fun getPushModeStateFlow(): Flow<PushModeState> {
        checkInitialized()
        return pushModeManager?.pushModeStateFlow ?: flowOf(getPushModeState())
    }

    /**
     * Notifica que se recibió una notificación push (para uso interno o externo)
     */
    fun onPushNotificationReceived(data: Map<String, Any>? = null) {
        log.d(tag = TAG) { "onPushNotificationReceived: inicio, claves=${data?.keys}" }

        checkInitialized()

        if (data != null && data.containsKey("sipName")) {
            // Notificación push específica para una cuenta
            val sipName = data["sipName"] as? String
            val phoneNumber = data["phoneNumber"] as? String
            val callId = data["callId"] as? String

            log.d(tag = TAG) {
                "Push notification for specific account: sipName#${sipName?.let { LogRedactor.shortHash(it) }}, " +
                    "callId#${callId?.let { LogRedactor.shortHash(it) }}"
            }

            if (sipName != null) {
                // Buscar la cuenta completa (sipName@domain)
                val registeredAccounts =
                    sipCoreManager?.getAllRegisteredAccountKeys() ?: emptySet()
                val specificAccount = registeredAccounts.find { it.startsWith("$sipName@") }

                if (specificAccount != null) {
                    log.d(tag = TAG) { "Found specific account for push: $specificAccount" }
                    pushModeManager?.onPushNotificationReceived(
                        specificAccount = specificAccount,
                        allRegisteredAccounts = registeredAccounts
                    )

//                    // Preparar para la llamada entrante específica
//                    prepareForIncomingCall(specificAccount, phoneNumber, callId)
                } else {
                    log.w(tag = TAG) { "Account not found for sipName: $sipName" }
                    // Fallback: cambiar todas las cuentas
                    val allAccounts =
                        sipCoreManager?.getAllRegisteredAccountKeys() ?: emptySet()
                    pushModeManager?.onPushNotificationReceived(allRegisteredAccounts = allAccounts)
                }
            }
        } else {
            // Notificación push genérica (comportamiento anterior)
            val registeredAccounts = sipCoreManager?.getAllRegisteredAccountKeys() ?: emptySet()
            pushModeManager?.onPushNotificationReceived(allRegisteredAccounts = registeredAccounts)
        }

        log.d(tag = TAG) { "Push notification processed, managing mode transition" }
    }

    fun diagnosePushMode(): String {
        return buildString {
            appendLine("=== PUSH MODE DIAGNOSTIC ===")
            appendLine("Push Mode Manager: ${pushModeManager != null}")
            appendLine("SipCore Manager: ${sipCoreManager != null}")

            pushModeManager?.let { pm ->
                appendLine("\n--- Push Mode State ---")
                appendLine(pm.getDiagnosticInfo())
            }

            sipCoreManager?.let { sm ->
                appendLine("\n--- Registered Accounts ---")
                val accounts = sm.getAllRegisteredAccountKeys()
                appendLine("Count: ${accounts.size}")
                accounts.forEach { account ->
                    appendLine("- $account")
                }

                appendLine("\n--- App State ---")
                appendLine("Is in background: ${sm.isAppInBackground}")
            }
        }
    }

    /**
     * Notifica cambios en el estado de llamada
     */
    private fun notifyCallStateChanged(stateInfo: CallStateInfo) {
        val lastState = lastNotifiedCallState.value
        val stateChanged = lastState == null ||
                lastState.state != stateInfo.state ||
                lastState.callId != stateInfo.callId ||
                lastState.errorReason != stateInfo.errorReason

        if (!stateChanged) {
            log.d(tag = TAG) { "Skipping duplicate call state notification: ${stateInfo.state}" }
            return
        }

        lastNotifiedCallState.value = stateInfo
        log.d(tag = TAG) { "Notifying call state change: ${lastState?.state} -> ${stateInfo.state}" }

        listeners.forEach { listener ->
            try {
                listener.onCallStateChanged(stateInfo)
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error in listener onCallStateChanged: ${e.message}" }
            }
        }

        callListener?.let { listener ->
            try {
                listener.onCallStateChanged(stateInfo)
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error in CallListener onCallStateChanged: ${e.message}" }
            }
        }

        emitEvent(SipEvent.Call.StateChanged(callId = stateInfo.callId, stateInfo = stateInfo))
    }

    /**
     * Notifica inicio de llamada
     */
    private fun notifyCallInitiated(callInfo: CallInfo) {
        log.d(tag = TAG) { "Notifying call initiated" }
        try {
            callListener?.onCallInitiated(callInfo)
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error in CallListener onCallInitiated: ${e.message}" }
        }
        emitEvent(SipEvent.Call.Initiated(
            callId = callInfo.callId,
            phoneNumber = callInfo.phoneNumber,
            displayName = callInfo.displayName,
            localAccount = callInfo.localAccount
        ))
    }

    /**
     * Notifica llamada conectada
     */
    private fun notifyCallConnected(callInfo: CallInfo) {
        log.d(tag = TAG) { "Notifying call connected" }
        listeners.forEach { listener ->
            try {
                listener.onCallConnected(callInfo)
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error in listener onCallConnected: ${e.message}" }
            }
        }
        try {
            callListener?.onCallConnected(callInfo)
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error in CallListener onCallConnected: ${e.message}" }
        }
        emitEvent(SipEvent.Call.Connected(
            callId = callInfo.callId,
            phoneNumber = callInfo.phoneNumber,
            direction = if (callInfo.direction == CallDirection.INCOMING) CallDirections.INCOMING else CallDirections.OUTGOING
        ))
    }

    /**
     * Notifica llamada sonando
     */
    private fun notifyCallRinging(callInfo: CallInfo) {
        log.d(tag = TAG) { "Notifying call ringing" }
        try {
            callListener?.onCallRinging(callInfo)
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error in CallListener onCallRinging: ${e.message}" }
        }
        emitEvent(SipEvent.Call.Ringing(callId = callInfo.callId, phoneNumber = callInfo.phoneNumber))
    }

    /**
     * Notifica llamada en espera
     */
    private fun notifyCallHeld(callInfo: CallInfo) {
        log.d(tag = TAG) { "Notifying call held" }
        try {
            callListener?.onCallHeld(callInfo)
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error in CallListener onCallHeld: ${e.message}" }
        }
        emitEvent(SipEvent.Call.HoldChanged(callId = callInfo.callId, isOnHold = true))
    }

    /**
     * Notifica llamada reanudada
     */
    private fun notifyCallResumed(callInfo: CallInfo) {
        log.d(tag = TAG) { "Notifying call resumed" }
        try {
            callListener?.onCallResumed(callInfo)
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error in CallListener onCallResumed: ${e.message}" }
        }
        emitEvent(SipEvent.Call.Resumed(callId = callInfo.callId))
        // HoldChanged(false) también es útil para listeners que solo escuchan ese tipo
        emitEvent(SipEvent.Call.HoldChanged(callId = callInfo.callId, isOnHold = false))
    }

    /**
     * Notifica finalización de llamada
     */
    private fun notifyCallEnded(callInfo: CallInfo?, reason: CallEndReason) {
        callInfo?.let { info ->
            log.d(tag = TAG) { "Notifying call ended" }
            listeners.forEach { listener ->
                try {
                    listener.onCallEnded(info, reason)
                } catch (e: Exception) {
                    log.e(tag = TAG) { "Error in listener onCallEnded: ${e.message}" }
                }
            }
            try {
                callListener?.onCallEnded(info, reason)
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error in CallListener onCallEnded: ${e.message}" }
            }
            emitEvent(SipEvent.Call.Ended(
                callId = info.callId,
                phoneNumber = info.phoneNumber,
                direction = if (info.direction == CallDirection.INCOMING) CallDirections.INCOMING else CallDirections.OUTGOING,
                // KmpSipRtc.CallEndReason (nested) y data.models.CallEndReason (top-level) tienen los mismos valores.
                // Convertimos por nombre. TODO 2.0: consolidar en un solo tipo.
                reason = com.eddyslarez.kmpsiprtc.data.models.CallEndReason.valueOf(reason.name),
                durationMs = info.duration
            ))
        }
    }

    /**
     * Notifica que una llamada entrante fue cancelada por el llamante antes de responderse.
     *
     * Hasta ahora `IncomingCallListener.onIncomingCallCancelled` y
     * `SipEvent.Call.IncomingCancelled` estaban declarados pero no se emitian nunca, asi que
     * la app no tenia forma de saber que el INVITE habia muerto y dejaba la llamada colgada
     * como "sonando" indefinidamente.
     */
    private fun notifyIncomingCallCancelled(callInfo: IncomingCallInfo) {
        log.d(tag = TAG) { "Notifying incoming call cancelled: ${callInfo.callId}" }
        // Sin fan-out a `listeners`: SipEventListener ya recibe onCallEnded por la transicion
        // a ENDED, y notificarlo aqui tambien lo entregaria dos veces.
        try {
            incomingCallListener?.onIncomingCallCancelled(callInfo)
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error in IncomingCallListener onIncomingCallCancelled: ${e.message}" }
        }
        emitEvent(
            SipEvent.Call.IncomingCancelled(
                callId = callInfo.callId,
                callerNumber = callInfo.callerNumber
            )
        )
    }

    /**
     * Notifica que una llamada entrante expiro sin respuesta.
     *
     * Igual que con la cancelacion, `IncomingCallListener.onIncomingCallTimeout` y
     * `SipEvent.Call.IncomingTimeout` estaban declarados pero nunca se emitian.
     */
    private fun notifyIncomingCallTimeout(callInfo: IncomingCallInfo) {
        log.d(tag = TAG) { "Notifying incoming call timeout: ${callInfo.callId}" }
        // Sin fan-out a `listeners`: reciben onCallEnded por la transicion a ENDED.
        try {
            incomingCallListener?.onIncomingCallTimeout(callInfo)
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error in IncomingCallListener onIncomingCallTimeout: ${e.message}" }
        }
        emitEvent(
            SipEvent.Call.IncomingTimeout(
                callId = callInfo.callId,
                callerNumber = callInfo.callerNumber
            )
        )
    }

    /**
     * Notifica llamada entrante
     */
    private fun notifyIncomingCall(callInfo: IncomingCallInfo) {
        log.d(tag = TAG) { "Notifying incoming call" }
        listeners.forEach { listener ->
            try {
                listener.onIncomingCall(callInfo)
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error in listener onIncomingCall: ${e.message}" }
            }
        }
        try {
            incomingCallListener?.onIncomingCall(callInfo)
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error in IncomingCallListener: ${e.message}" }
        }
        emitEvent(SipEvent.Call.Incoming(
            callId = callInfo.callId,
            callerNumber = callInfo.callerNumber,
            callerName = callInfo.callerName,
            targetAccount = callInfo.targetAccount,
            headers = callInfo.headers
        ))
    }

    /**
     * Notifica fallo en llamada
     */
    private fun notifyCallFailed(error: String, callInfo: CallInfo?) {
        log.d(tag = TAG) { "Notifying call failed" }
        listeners.forEach { listener ->
            try {
                listener.onCallFailed(error, callInfo)
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error in listener onCallFailed: ${e.message}" }
            }
        }
        emitEvent(SipEvent.Call.Failed(callId = callInfo?.callId ?: "", error = error))
    }

    /**
     * Maneja llamada entrante (SIP o Matrix)
     */
    private fun handleIncomingCall() {

        // Las llamadas MATRIX no dependen de SipCoreManager: el guard duro
        // `?: return` perdia el evento Incoming cuando el core SIP no estaba
        // disponible. Ahora manager es opcional y el fallback de MultiCallManager
        // cubre el caso Matrix-only.
        val manager = sipCoreManager
        val account = manager?.currentAccountInfo

        // Buscar callData en AccountInfo o en MultiCallManager (para llamadas Matrix)
        val callData = account?.currentCallData?.value
            ?: MultiCallManager.getAllCalls().firstOrNull { it.direction == CallDirections.INCOMING }
            ?: return

        val currentAccount = manager?.currentAccountInfo
        if (currentAccount != null) {
            val accountKey = "${currentAccount.username}@${currentAccount.domain}"
            log.d(tag = TAG) { "Determined account key from current account: $accountKey" }

            // Marcar llamada activa en PushModeManager para bloquear transicion a FOREGROUND
            // si el usuario acepta la llamada desde CallKit (UIApplicationDidBecomeActiveNotification
            // dispara antes que el SIP INVITE llegue, causando race condition)
            pushModeManager?.setCallActive(true)

            internalScope.launch {
                sipCoreManager!!.callLifecycleManager.onIncomingCallReceived(accountKey)
            }
        }
        val callInfo = IncomingCallInfo(
            callId = callData.callId,
            callerNumber = callData.from,
            callerName = callData.remoteDisplayName.takeIf { it.isNotEmpty() },
            targetAccount = account?.username ?: "",
            timestamp = callData.startTime
        )

        notifyIncomingCall(callInfo)
    }

    fun isIncomingCallFromPushPending(): Boolean =
        sipCoreManager?.isIncomingPushCallPending == true

    /**
     * Marca que hay una llamada entrante de push pendiente.
     * Llamar desde la app cuando llega un push VoIP, ANTES de que el SIP INVITE llegue.
     * Esto previene que onAppForegrounded() cambie el modo a FOREGROUND durante la llamada.
     * Llamar con false cuando terminen todas las llamadas.
     */
    fun setIncomingCallFromPush(isPending: Boolean) {
        log.d(tag = TAG) { "setIncomingCallFromPush: $isPending" }
        sipCoreManager?.isIncomingPushCallPending = isPending
        // Mantener ambos estados sincronizados tambien al limpiar una llamada fallida.
        pushModeManager?.setCallActive(isPending)
    }

    /** Registra audio nativo por llamada, incluso antes de inicializar el motor SIP. */
    fun setIncomingCallSystemAudio(
        callId: String,
        managed: Boolean,
        callerNumber: String? = null,
        account: String? = null,
    ) {
        incomingCallSystemAudio.set(callId, managed, callerNumber, account)
        if (!managed || callerNumber == null) return

        // El INVITE puede adelantarse al push. Recuperar solo entrantes que siguen
        // sonando, con cuenta propia, sin fallback al ultimo usuario registrado.
        val incoming = MultiCallManager.getIncomingCalls().filter {
            MultiCallManager.getCallState(it.callId)?.state == CallState.INCOMING_RECEIVED
        }.map {
            IncomingCallSystemAudioRegistry.IncomingCall(
                it.callId, it.from, it.sipName.ifBlank { it.to },
            )
        }
        val resolvedId = incomingCallSystemAudio.bindPendingToExisting(callId, incoming) ?: return
        if (incoming.size == 1 &&
            MultiCallManager.getCallState(resolvedId)?.state == CallState.INCOMING_RECEIVED
        ) {
            // Solo hay un aviso entrante posible: CallKit toma ese mismo sonido.
            // No se toca WebRTC, el audio de conversacion ni el tono saliente.
            stopIncomingRingtone()
        }
    }

    fun isIncomingCallSystemAudioManaged(callId: String): Boolean =
        incomingCallSystemAudio.isManaged(callId)

    fun getIncomingCallSystemAudioOwner(callId: String): String? =
        incomingCallSystemAudio.getOwner(callId)

    /**
     * Crea información de llamada entrante desde la llamada actual
     */
    @OptIn(ExperimentalTime::class)
    private fun createIncomingCallInfoFromCurrentCall(
        callerNumber: String,
        callerName: String?
    ): IncomingCallInfo {
        val manager = sipCoreManager
        val account = manager?.currentAccountInfo
        val callData = account?.currentCallData?.value

        return IncomingCallInfo(
            callId = callData?.callId ?: generateCallId(),
            callerNumber = callerNumber,
            callerName = callerName,
            targetAccount = account?.username ?: "",
            timestamp = callData?.startTime ?: kotlin.time.Clock.System.now().toEpochMilliseconds()
        )
    }

    // === MÉTODOS AUXILIARES ===

    /**
     * Obtiene información de llamada para un estado específico
     */
    @OptIn(ExperimentalTime::class)
    private fun getCallInfoForState(stateInfo: CallStateInfo): CallInfo? {
        val manager = sipCoreManager ?: return null
        val calls = MultiCallManager.getAllCalls()
        val callData = calls.find { it.callId == stateInfo.callId }
            ?: manager.currentAccountInfo?.currentCallData?.value
            ?: return null

        val account = manager.currentAccountInfo ?: return null
        val currentCall = calls.size == 1 &&
                stateInfo.state != CallState.ENDED &&
                stateInfo.state != CallState.ERROR &&
                stateInfo.state != CallState.ENDING &&
                stateInfo.state != CallState.IDLE

        return try {
            CallInfo(
                callId = callData.callId,
                phoneNumber = if (callData.direction == CallDirections.INCOMING) callData.from else callData.to,
                displayName = callData.remoteDisplayName.takeIf { it.isNotEmpty() },
                direction = if (callData.direction == CallDirections.INCOMING) CallDirection.INCOMING else CallDirection.OUTGOING,
                startTime = callData.startTime,
                duration = if (callData.startTime > 0) kotlin.time.Clock.System.now()
                    .toEpochMilliseconds() - callData.startTime else 0,
                isOnHold = callData.isOnHold ?: false,
                isMuted = manager.webRtcManager.isMuted(),
                localAccount = account.username,
                codec = null,
                state = stateInfo.state,
                isCurrentCall = currentCall
            )
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error creating CallInfo: ${e.message}" }
            null
        }
    }

    /**
     * Obtiene información de la llamada actual
     */
    @OptIn(ExperimentalTime::class)
    private fun getCurrentCallInfo(): CallInfo? {
        val manager = sipCoreManager ?: return null
        val account = manager.currentAccountInfo ?: return null
        val calls = MultiCallManager.getAllCalls()
        val callData = calls.firstOrNull() ?: account.currentCallData.value ?: return null

        val currentCall = calls.size == 1 &&
                CallStateManager.getCurrentState().let { state ->
                    state.state != CallState.ENDED &&
                            state.state != CallState.ERROR &&
                            state.state != CallState.ENDING &&
                            state.state != CallState.IDLE
                }

        return try {
            val currentState = CallStateManager.getCurrentState()

            CallInfo(
                callId = callData.callId,
                phoneNumber = if (callData.direction == CallDirections.INCOMING) callData.from else callData.to,
                displayName = callData.remoteDisplayName.takeIf { it.isNotEmpty() },
                direction = if (callData.direction == CallDirections.INCOMING) CallDirection.INCOMING else CallDirection.OUTGOING,
                startTime = manager.callStartTimeMillis,
                duration = if (manager.callStartTimeMillis > 0) kotlin.time.Clock.System.now()
                    .toEpochMilliseconds() - manager.callStartTimeMillis else 0,
                isOnHold = callData.isOnHold ?: false,
                isMuted = manager.webRtcManager.isMuted(),
                localAccount = account.username,
                codec = null,
                state = currentState.state,
                isCurrentCall = currentCall
            )
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error creating CallInfo: ${e.message}" }
            null
        }
    }

    /**
     * Mapea razón de error a razón de finalización de llamada
     */
    private fun mapErrorReasonToCallEndReason(errorReason: CallErrorReason): CallEndReason {
        return when (errorReason) {
            CallErrorReason.BUSY -> CallEndReason.BUSY
            CallErrorReason.NO_ANSWER -> CallEndReason.NO_ANSWER
            CallErrorReason.REJECTED -> CallEndReason.REJECTED
            CallErrorReason.NETWORK_ERROR -> CallEndReason.NETWORK_ERROR
            else -> CallEndReason.ERROR
        }
    }

    /**
     * Genera ID único para llamada
     */
    @OptIn(ExperimentalTime::class)
    private fun generateCallId(): String {
        return "call_${kotlin.time.Clock.System.now().toEpochMilliseconds()}_${(1000..9999).random()}"
    }

    // === API PÚBLICA - GESTIÓN DE LISTENERS ===

    /**
     * Agrega listener para eventos SIP generales
     */
    fun addSipEventListener(listener: SipEventListener) {
        listeners.add(listener)
        log.d(tag = TAG) { "SipEventListener added. Total listeners: ${listeners.size}" }
    }

    /**
     * Remueve listener de eventos SIP
     */
    fun removeSipEventListener(listener: SipEventListener) {
        listeners.remove(listener)
        log.d(tag = TAG) { "SipEventListener removed. Total listeners: ${listeners.size}" }
    }

    /**
     * Configura listener específico para registro
     */
    fun setRegistrationListener(listener: RegistrationListener?) {
        this.registrationListener = listener
        log.d(tag = TAG) { "RegistrationListener configured" }
    }

    /**
     * Configura listener específico para llamadas
     */
    fun setCallListener(listener: CallListener?) {
        this.callListener = listener
        log.d(tag = TAG) { "CallListener configured" }
    }

    /**
     * Configura listener específico para llamadas entrantes
     */
    fun setIncomingCallListener(listener: IncomingCallListener?) {
        this.incomingCallListener = listener
        log.d(tag = TAG) { "IncomingCallListener configured" }
    }

    // === API PÚBLICA - GESTIÓN DE REGISTROS ===

    /**
     * Registra una cuenta SIP
     */
    fun registerAccount(
        username: String,
        password: String,
        domain: String,
        pushToken: String? = null,
        pushProvider: String? = null,
        incomingRingtoneUri: String? = null,
        outgoingRingtoneUri: String? = null,
        forcePushMode: Boolean = false,
        onComplete: ((Result<Unit>) -> Unit)? = null
    ) {
        checkInitialized()
        log.d(tag = TAG) { "Registering account: $username@$domain" }

        internalScope.launch {
            try {
                sipCoreManager?.register(
                    username = username,
                    password = password,
                    domain = domain,
                    provider = pushProvider ?: "",
                    token = pushToken ?: "",
                    incomingRingtoneUri = incomingRingtoneUri,
                    outgoingRingtoneUri = outgoingRingtoneUri,
                    forcePushMode = forcePushMode
                )
                onComplete?.invoke(Result.success(Unit))
            } catch (e: Exception) {
                log.e(tag = TAG) { "Registration failed: ${e.message}" }
                onComplete?.invoke(Result.failure(e))
            }
        }
    }

    /**
     * Desregistra una cuenta SIP específica
     */
    fun unregisterAccount(
        username: String,
        domain: String,
        onComplete: ((Result<Unit>) -> Unit)? = null
    ) {
        checkInitialized()
        val accountKey = "$username@$domain"
        log.d(tag = TAG) { "Unregistering account: $accountKey" }
        lastNotifiedRegistrationStates.remove(accountKey)

        internalScope.launch {
            try {
                sipCoreManager?.unregister(username, domain)
                onComplete?.invoke(Result.success(Unit))
            } catch (e: Exception) {
                log.e(tag = TAG) { "Unregister failed: ${e.message}" }
                onComplete?.invoke(Result.failure(e))
            }
        }
    }

    /**
     * Desregistra todas las cuentas SIP
     */
    fun unregisterAllAccounts(onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        log.d(tag = TAG) { "Unregistering all accounts" }
        lastNotifiedRegistrationStates.clear()
        lastNotifiedCallState.value = null

        internalScope.launch {
            try {
                sipCoreManager?.unregisterAllAccounts()
                onComplete?.invoke(Result.success(Unit))
            } catch (e: Exception) {
                log.e(tag = TAG) { "Unregister all failed: ${e.message}" }
                onComplete?.invoke(Result.failure(e))
            }
        }
    }

    /**
     * Obtiene estado de registro de una cuenta específica
     */
    fun getRegistrationState(username: String, domain: String): RegistrationState {
        checkInitialized()
        val accountKey = "$username@$domain"
        return sipCoreManager?.getRegistrationState(accountKey) ?: RegistrationState.NONE
    }

    /**
     * Obtiene todos los estados de registro
     */
    fun getAllRegistrationStates(): Map<String, RegistrationState> {
        checkInitialized()
        return sipCoreManager?.getAllRegistrationStates() ?: emptyMap()
    }

    /**
     * Obtiene flujo de estados de registro
     */
    fun getRegistrationStatesFlow(): Flow<Map<String, RegistrationState>> {
        checkInitialized()
        return sipCoreManager?.registrationStatesFlow ?: flowOf(emptyMap())
    }

    // === API PÚBLICA - GESTIÓN DE LLAMADAS ===

    /**
     * Activa o desactiva la función "call waiting" (llamada en espera).
     *
     * Si está desactivado, una segunda llamada entrante mientras hay otra llamada activa
     * se rechaza con 486 Busy Here (el llamante escucha tono de ocupado y no suena el
     * ringtone que interferiría con la conversación en curso).
     *
     * Es modificable en caliente, sin reinicializar la biblioteca.
     */
    fun setCallWaitingEnabled(enabled: Boolean) {
        checkInitialized()
        sipCoreManager?.callWaitingEnabled = enabled
        log.d(tag = TAG) { "Call waiting enabled set to: $enabled" }
    }

    /**
     * Indica si la función "call waiting" está activada (por defecto true).
     */
    fun isCallWaitingEnabled(): Boolean {
        checkInitialized()
        return sipCoreManager?.callWaitingEnabled ?: true
    }

    /**
     * Realiza una llamada saliente
     */
    fun makeCall(
        phoneNumber: String,
        recordCall: Boolean = false,
        username: String? = null,
        domain: String? = null,
        onCallCreated: ((String) -> Unit)? = null,
    ) {
        checkInitialized()

        val finalUsername = username ?: sipCoreManager?.getCurrentUsername() ?: run {
            log.e(tag = TAG) { "No username provided and no current account available" }
            throw SipLibraryException("No username available for making call")
        }

        val finalDomain = domain ?: sipCoreManager?.getDefaultDomain() ?: run {
            log.e(tag = TAG) { "No domain provided and no current account available" }
            throw SipLibraryException("No domain available for making call")
        }

        log.d(tag = TAG) { "Making call to $phoneNumber from $finalUsername@$finalDomain (record=$recordCall)" }
        sipCoreManager?.makeCall(phoneNumber, finalUsername, finalDomain, recordCall, onCallCreated)
    }

    /**
     * Acepta una llamada entrante.
     * @deprecated Usa [acceptCallById] para llamadas especificas o [acceptCurrentCall] para la llamada activa.
     */
    @Deprecated(
        "Usa acceptCallById(callId) o acceptCurrentCall()",
        ReplaceWith("acceptCallById(callId)")
    )
    fun acceptCall(callId: String? = null) {
        checkInitialized()
        val calls = MultiCallManager.getAllCalls()
        val targetCallId = if (callId == null && calls.size == 1) {
            log.d(tag = TAG) { "Accepting single call" }
            sipCoreManager?.acceptCall()
            return
        } else {
            callId ?: calls.firstOrNull()?.callId
        }

        if (targetCallId != null) {
            log.d(tag = TAG) { "Accepting call: $targetCallId" }
            sipCoreManager?.acceptCall(targetCallId)
        } else {
            log.w(tag = TAG) { "No call to accept" }
        }
    }

    /**
     * Rechaza una llamada entrante.
     * @deprecated Usa [declineCallById] para llamadas especificas o [declineCurrentCall] para la llamada activa.
     */
    @Deprecated(
        "Usa declineCallById(callId) o declineCurrentCall()",
        ReplaceWith("declineCallById(callId)")
    )
    fun declineCall(callId: String? = null) {
        checkInitialized()
        val calls = MultiCallManager.getAllCalls()
        val targetCallId = if (callId == null && calls.size == 1) {
            log.d(tag = TAG) { "Declining single call" }
            sipCoreManager?.declineCall()
            return
        } else {
            callId ?: calls.firstOrNull()?.callId
        }

        if (targetCallId != null) {
            log.d(tag = TAG) { "Declining call: $targetCallId" }
            sipCoreManager?.declineCall(targetCallId)
        } else {
            log.w(tag = TAG) { "No call to decline" }
        }
    }

    /**
     * Finaliza una llamada activa.
     * @deprecated Usa [endCallById] para llamadas especificas o [endCurrentCall] para la llamada activa.
     */
    @Deprecated(
        "Usa endCallById(callId) o endCurrentCall()",
        ReplaceWith("endCallById(callId)")
    )
    fun endCall(callId: String? = null) {
        checkInitialized()
        val calls = MultiCallManager.getAllCalls()
        val targetCallId = if (callId == null && calls.size == 1) {
            log.d(tag = TAG) { "Ending single call" }
            sipCoreManager?.endCall()
            return
        } else {
            callId ?: calls.firstOrNull()?.callId
        }

        if (targetCallId != null) {
            log.d(tag = TAG) { "Ending call: $targetCallId" }
            sipCoreManager?.endCall(targetCallId)
        } else {
            log.w(tag = TAG) { "No call to end" }
        }
    }

    /**
     * Pone una llamada en espera.
     * @deprecated Usa [holdCallById] para llamadas especificas o [holdCurrentCall] para la llamada activa.
     */
    @Deprecated(
        "Usa holdCallById(callId) o holdCurrentCall()",
        ReplaceWith("holdCallById(callId)")
    )
    fun holdCall(callId: String? = null) {
        checkInitialized()
        val calls = MultiCallManager.getAllCalls()
        val targetCallId = if (callId == null && calls.size == 1) {
            log.d(tag = TAG) { "Holding single call" }
            sipCoreManager?.holdCall()
            return
        } else {
            callId ?: calls.firstOrNull()?.callId
        }

        if (targetCallId != null) {
            log.d(tag = TAG) { "Holding call: $targetCallId" }
            sipCoreManager?.holdCall(targetCallId)
        } else {
            log.w(tag = TAG) { "No call to hold" }
        }
    }

    /**
     * Reanuda una llamada en espera.
     * @deprecated Usa [resumeCallById] para llamadas especificas o [resumeCurrentCall] para la llamada activa.
     */
    @Deprecated(
        "Usa resumeCallById(callId) o resumeCurrentCall()",
        ReplaceWith("resumeCallById(callId)")
    )
    fun resumeCall(callId: String? = null) {
        checkInitialized()
        val calls = MultiCallManager.getAllCalls()
        val targetCallId = if (callId == null && calls.size == 1) {
            log.d(tag = TAG) { "Resuming single call" }
            sipCoreManager?.resumeCall()
            return
        } else {
            callId ?: calls.firstOrNull()?.callId
        }

        if (targetCallId != null) {
            log.d(tag = TAG) { "Resuming call: $targetCallId" }
            sipCoreManager?.resumeCall(targetCallId)
        } else {
            log.w(tag = TAG) { "No call to resume" }
        }
    }

    /**
     * Quita una llamada de espera (alias de resumeCall)
     */
    fun unholdCall(callId: String? = null) = resumeCall(callId)

    /**
     * Obtiene todas las llamadas activas
     */
    @OptIn(ExperimentalTime::class)
    fun getAllCalls(): List<CallInfo> {
        checkInitialized()
        return MultiCallManager.getAllCalls().mapNotNull { callData ->
            try {
                val account = sipCoreManager?.currentAccountInfo ?: return@mapNotNull null
                val allActiveCalls = MultiCallManager.getActiveCalls()
                val callState = CallStateManager.getStateForCall(callData.callId)?.state
                // Con una sola llamada activa, es la "actual" si no está terminada.
                // Con varias llamadas, la "actual" es la que está STREAMS_RUNNING/CONNECTED
                // (la otra estará PAUSED). Esto permite que GetCurrentSipCallUseCase encuentre
                // la llamada correcta después de un intercambio.
                val isCurrentCall = when {
                    allActiveCalls.size <= 1 ->
                        allActiveCalls.firstOrNull()?.callId == callData.callId &&
                        callState != CallState.ENDED && callState != CallState.ERROR &&
                        callState != CallState.ENDING && callState != CallState.IDLE
                    else ->
                        callState == CallState.STREAMS_RUNNING || callState == CallState.CONNECTED
                }

                CallInfo(
                    callId = callData.callId,
                    phoneNumber = if (callData.direction == CallDirections.INCOMING) callData.from else callData.to,
                    displayName = callData.remoteDisplayName.takeIf { it.isNotEmpty() },
                    direction = if (callData.direction == CallDirections.INCOMING) CallDirection.INCOMING else CallDirection.OUTGOING,
                    startTime = callData.startTime,
                    duration = if (callData.startTime > 0) kotlin.time.Clock.System.now()
                        .toEpochMilliseconds() - callData.startTime else 0,
                    isOnHold = callData.isOnHold ?: false,
                    isMuted = sipCoreManager?.webRtcManager?.isMuted() ?: false,
                    localAccount = account.username,
                    codec = null,
                    state = callState,
                    isCurrentCall = isCurrentCall
                )
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error creating CallInfo for ${callData.callId}: ${e.message}" }
                null
            }
        }
    }

    /**
     * Limpia llamadas terminadas
     */
    fun cleanupTerminatedCalls() {
        checkInitialized()
        sipCoreManager?.cleanupTerminatedCalls()
    }

    /**
     * Verifica si hay llamadas activas
     */
    fun hasActiveCall(): Boolean {
        checkInitialized()
        return MultiCallManager.hasActiveCalls()
    }

    // === API PÚBLICA - ESTADOS DE LLAMADA ===

    /**
     * Obtiene flujo de estados de llamada
     */
    fun getCallStateFlow(): Flow<CallStateInfo> {
        checkInitialized()
        return CallStateManager.callStateFlow
    }

    /**
     * Obtiene estado actual de llamada
     */
    fun getCurrentCallState(): CallStateInfo {
        checkInitialized()
        return CallStateManager.getCurrentState()
    }

    /**
     * Obtiene historial de estados de llamada
     */
    fun getCallStateHistory(): List<CallStateInfo> {
        checkInitialized()
        return CallStateManager.getStateHistory()
    }

    /**
     * [WARN] Limpia historial de estados de llamada (solo usar cuando sea necesario)
     */
    fun clearCallStateHistory() {
        checkInitialized()
        log.w(tag = TAG) { "User requested call state history clearance" }
        CallStateManager.clearHistory()
    }

    // === API PÚBLICA - GESTIÓN DE AUDIO ===

    /**
     * Activa/desactiva silencio
     */
    fun toggleMute() {
        checkInitialized()
        log.d(tag = TAG) { "Toggling mute" }
        sipCoreManager?.mute()

        getCurrentCallInfo()?.let { callInfo ->
            val isMuted = sipCoreManager?.webRtcManager?.isMuted() ?: false
            val mutedCallInfo = callInfo.copy(isMuted = isMuted)
            try {
                callListener?.onMuteStateChanged(isMuted, mutedCallInfo)
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error in CallListener onMuteStateChanged: ${e.message}" }
            }
            emitEvent(SipEvent.Call.MuteChanged(callId = callInfo.callId, isMuted = isMuted))
        }
    }

    /**
     * Establece el estado de mute de forma absoluta (no toggle).
     *
     * Va DIRECTO al track WebRTC (`webRtcManager.setMuted`) en vez de leer
     * `isMuted()` y togglear: en Android `isMuted()` puede leer
     * `AudioManager.isMicrophoneMute`, y Telecom ya pudo haber escrito ese
     * flag antes de invocarnos. Si confiáramos en él, nunca silenciaríamos
     * el track cuando el cambio viene desde la UI nativa de Telecom.
     *
     * `peerConnectionController.setMuted(muted)` es idempotente a nivel de
     * track: `localAudioTrack.setEnabled(!muted)` puesto al mismo valor no
     * produce eventos. Y `audioController.setMicrophoneMute` respeta el flag
     * `telecomManaged` (skip), así que no hay feedback loop con AudioManager.
     */
    fun setMute(muted: Boolean) {
        checkInitialized()
        log.d(tag = TAG) { "Setting mute = $muted" }
        sipCoreManager?.webRtcManager?.setMuted(muted)

        getCurrentCallInfo()?.let { callInfo ->
            val mutedCallInfo = callInfo.copy(isMuted = muted)
            try {
                callListener?.onMuteStateChanged(muted, mutedCallInfo)
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error in CallListener onMuteStateChanged: ${e.message}" }
            }
            emitEvent(SipEvent.Call.MuteChanged(callId = callInfo.callId, isMuted = muted))
        }
    }

    /**
     * Verifica si está silenciado
     */
    fun isMuted(): Boolean {
        checkInitialized()
        return sipCoreManager?.webRtcManager?.isMuted() ?: false
    }

    /**
     * Cambia dispositivo de audio
     */
    fun changeAudioDevice(device: AudioDevice) {
        checkInitialized()
        sipCoreManager?.changeAudioDevice(device)
    }

    /**
     * Actualiza lista de dispositivos de audio
     */
    fun refreshAudioDevices() {
        checkInitialized()
        sipCoreManager?.refreshAudioDevices()
    }

    /**
     * Obtiene dispositivos de audio actuales
     */
    fun getCurrentAudioDevices(): Pair<AudioDevice?, AudioDevice?> {
        checkInitialized()
        return sipCoreManager?.getCurrentDevices() ?: Pair(null, null)
    }

    /**
     * Obtiene dispositivos de audio disponibles
     */
    fun getAvailableAudioDevices(): Pair<List<AudioDevice>, List<AudioDevice>> {
        checkInitialized()
        return sipCoreManager?.getAudioDevices() ?: Pair(emptyList(), emptyList())
    }

    /**
     * Prepara audio para llamada
     */
    fun prepareAudioForCall() {
        sipCoreManager?.prepareAudioForCall()
    }

    /**
     * Android-only: notifica al stack que la llamada actual está gestionada por
     * el framework Android TelecomManager (ConnectionService + Connection). En
     * ese modo, el sistema maneja AudioManager.mode, audio focus, speakerphone
     * y Bluetooth SCO — por lo que la librería NO debe tocarlos, o se pelea con
     * Telecom y WebRTC pierde el micrófono (síntoma clásico en llamadas que
     * entran desde push/segundo plano: sin audio, el remoto no escucha, etc.).
     *
     * Llamar con `managed = true` al crear/recibir la Connection y con
     * `managed = false` al terminar todas las Connections activas.
     *
     * En iOS y Desktop es un no-op.
     *
     * @param managed true mientras haya una llamada Telecom activa
     * @param routeHandler opcional: se invoca cuando la UI pide un cambio de ruta
     *        (ej. "altavoz"); la app debe traducirlo a `Connection.setAudioRoute()`.
     *        Si es null, los cambios de ruta se ignoran mientras Telecom está activo.
     */
    fun setAndroidTelecomManaged(
        managed: Boolean,
        routeHandler: ((com.eddyslarez.kmpsiprtc.data.models.AudioUnitTypes) -> Boolean)? = null,
    ) {
        try {
            sipCoreManager?.webRtcManager?.setAndroidTelecomManaged(managed, routeHandler)
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error setAndroidTelecomManaged: ${e.message}" }
        }
    }

    /**
     * Maneja cambio de conexión Bluetooth
     */
    fun onBluetoothConnectionChanged(isConnected: Boolean) {
        sipCoreManager?.onBluetoothConnectionChanged(isConnected)
    }

    /**
     * Actualiza dispositivos de audio con prioridad Bluetooth
     */
    fun refreshAudioDevicesWithBluetoothPriority() {
        sipCoreManager?.refreshAudioDevicesWithBluetoothPriority()
    }

    /**
     * Aplica cambio de ruta de audio
     */
    fun applyAudioRouteChange(audioUnitType: AudioUnitTypes): Boolean {
        return sipCoreManager?.applyAudioRouteChange(audioUnitType) == true
    }

    /**
     * Obtiene unidades de audio disponibles
     */
    fun getAvailableAudioUnits(): Set<AudioUnit>? {
        return sipCoreManager?.getAvailableAudioUnits()
    }

    /**
     * Obtiene unidad de audio activa actual
     */
    fun getCurrentActiveAudioUnit(): AudioUnit? {
        return sipCoreManager?.getCurrentActiveAudioUnit()
    }

    /**
     * Seleccionar dispositivo de entrada de audio por nombre (solo Desktop)
     */
    fun selectAudioInputDeviceByName(deviceName: String): Boolean {
        return sipCoreManager?.selectAudioInputDeviceByName(deviceName) ?: false
    }

    /**
     * Seleccionar dispositivo de salida de audio por nombre (solo Desktop)
     */
    fun selectAudioOutputDeviceByName(deviceName: String): Boolean {
        return sipCoreManager?.selectAudioOutputDeviceByName(deviceName) ?: false
    }

    /** Selecciona la entrada por id estable del dispositivo; acepta también un nombre guardado antes. */
    fun selectAudioInputDeviceById(deviceId: String): Boolean {
        return sipCoreManager?.selectAudioInputDeviceById(deviceId) ?: false
    }

    /** Selecciona la salida por id estable del dispositivo; acepta también un nombre guardado antes. */
    fun selectAudioOutputDeviceById(deviceId: String): Boolean {
        return sipCoreManager?.selectAudioOutputDeviceById(deviceId) ?: false
    }

    /** Último fallo de arranque del motor de medios (p. ej. nativos de WebRTC ausentes), o `null`. */
    fun getEngineInitError(): SipEngineInitError? = SipEngineErrors.lastError.value

    fun observeEngineInitError(): StateFlow<SipEngineInitError?> = SipEngineErrors.lastError

    /**
     * Cuentas cuya contraseña guardada no se pudo descifrar. Se vacían al guardar una contraseña nueva
     * para la cuenta (registro con credenciales). También llegan como [SipEvent.StoredCredentialUnreadable].
     */
    fun getStoredCredentialErrors(): Set<SipStoredCredentialError> = SipStoredCredentialErrors.errors.value

    fun observeStoredCredentialErrors(): StateFlow<Set<SipStoredCredentialError>> = SipStoredCredentialErrors.errors

    // === API PÚBLICA - TONOS DE LLAMADA ===

    /**
     * Guarda URI del tono de llamada entrante
     */
    fun saveIncomingRingtoneUri(uri: String) {
        checkInitialized()
        try {
            sipCoreManager?.saveIncomingRingtoneUri(uri)
            log.d(tag = TAG) { "Incoming ringtone URI updated: $uri" }
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error setting incoming ringtone: ${e.message}" }
        }
    }

    /**
     * Guarda URI del tono de llamada saliente
     */
    fun saveOutgoingRingtoneUri(uri: String) {
        checkInitialized()
        try {
            sipCoreManager?.saveOutgoingRingtoneUri(uri)
            log.d(tag = TAG) { "Outgoing ringtone URI updated: $uri" }
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error setting outgoing ringtone: ${e.message}" }
        }
    }

    fun applyCallRingtoneUris(incomingUri: String?, outgoingUri: String?) {
        sipCoreManager?.audioManager?.applyIncomingRingtoneTransient(incomingUri)
        sipCoreManager?.audioManager?.applyOutgoingRingtoneTransient(outgoingUri)
    }

    /**
     * Detiene el ringtone de llamada entrante
     */
    fun stopIncomingRingtone() {
        try {
            sipCoreManager?.audioManager?.stopRingtone()
            log.d(tag = TAG) { "Incoming ringtone stopped" }
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error stopping incoming ringtone: ${e.message}" }
        }
    }

    /**
     * Reproduce el ringtone de llamada entrante
     */
    fun playIncomingRingtone(syncVibration: Boolean = true) {
        try {
            sipCoreManager?.audioManager?.playIncomingRingtone(syncVibration)
            log.d(tag = TAG) { "Incoming ringtone started" }
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error playing incoming ringtone: ${e.message}" }
        }
    }

    /**
     * Guarda ambas URIs de tonos
     */
    fun saveRingtoneUris(
        incomingUri: String?,
        outgoingUri: String?,
        onComplete: ((Result<Unit>) -> Unit)? = null
    ) {
        checkInitialized()
        internalScope.launch {
            try {
                sipCoreManager?.saveRingtoneUris(incomingUri, outgoingUri)
                log.d(tag = TAG) { "Both ringtone URIs updated" }
                onComplete?.invoke(Result.success(Unit))
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error setting ringtone URIs: ${e.message}" }
                onComplete?.invoke(Result.failure(e))
            }
        }
    }

    fun saveAccountRingtoneUris(
        username: String,
        domain: String,
        incomingUri: String?,
        outgoingUri: String?,
        onComplete: ((Result<Unit>) -> Unit)? = null
    ) {
        checkInitialized()
        internalScope.launch {
            try {
                sipCoreManager?.saveAccountRingtoneUris(
                    username = username,
                    domain = domain,
                    incomingUri = incomingUri,
                    outgoingUri = outgoingUri
                )
                onComplete?.invoke(Result.success(Unit))
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error saving account ringtone URIs: ${e.message}" }
                onComplete?.invoke(Result.failure(e))
            }
        }
    }

    fun applyAccountRingtoneUris(
        username: String,
        domain: String,
        preferGlobal: Boolean = true,
        onComplete: ((Result<Unit>) -> Unit)? = null
    ) {
        checkInitialized()
        internalScope.launch {
            try {
                sipCoreManager?.applyAccountRingtoneUris(
                    username = username,
                    domain = domain,
                    preferGlobal = preferGlobal
                )
                onComplete?.invoke(Result.success(Unit))
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error applying account ringtone URIs: ${e.message}" }
                onComplete?.invoke(Result.failure(e))
            }
        }
    }

    // === API PÚBLICA - DTMF ===

    /**
     * Envía tono DTMF
     */
    /** Envía un tono solamente a la llamada indicada y sin una cola que sobreviva a un cambio. */
    fun clearDtmfSenderForCall(callId: String) {
        // La limpieza es segura durante el cierre, sin exigir core inicializado.
        sipCoreManager?.clearDtmfSenderForCall(callId)
    }

    fun sendDtmfForCall(callId: String, digit: Char, duration: Int = 160): Boolean {
        checkInitialized()
        return sipCoreManager?.sendDtmfForCall(callId, digit, duration) ?: false
    }

    fun sendDtmf(digit: Char, duration: Int = 160): Boolean {
        checkInitialized()
        return sipCoreManager?.sendDtmf(digit, duration) ?: false
    }

    /**
     * Envía secuencia de tonos DTMF
     */
    fun sendDtmfSequence(digits: String, duration: Int = 160): Boolean {
        checkInitialized()
        return sipCoreManager?.sendDtmfSequence(digits, duration) ?: false
    }

    // === API PÚBLICA - HISTORIAL DE LLAMADAS ===

    /**
     * [OK] SOLUCIÓN: Obtiene historial de llamadas preservado entre inicializaciones
     */
    /** Conserva los intentos entrantes que llegaron por push pero nunca recibieron INVITE. */
    fun recordUnconnectedIncomingCall(
        callId: String, caller: String, account: String, startedAt: Long, answered: Boolean
    ) {
        checkInitialized()
        sipCoreManager?.callHistoryManager?.addCallLog(
            CallData(callId = callId, from = caller, to = account, sipName = account,
                direction = CallDirections.INCOMING, startTime = startedAt),
            if (answered) CallTypes.ABORTED else CallTypes.MISSED
        )
    }

    fun getCallLogs(limit: Int = 50): List<CallLog> {
        checkInitialized()
        return sipCoreManager?.callLogs() ?: emptyList()
    }

    /**
     * Obtiene llamadas perdidas
     */
    fun getMissedCalls(): List<CallLog> {
        checkInitialized()
        return sipCoreManager?.getMissedCalls() ?: emptyList()
    }

    /**
     * Obtiene historial de llamadas para un número específico
     */
    fun getCallLogsForNumber(phoneNumber: String): List<CallLog> {
        checkInitialized()
        return sipCoreManager?.getCallLogsForNumber(phoneNumber) ?: emptyList()
    }

    /**
     * [WARN] Limpia TODO el historial de llamadas (solo usar cuando sea necesario)
     */
    fun clearCallLogs() {
        checkInitialized()
        log.w(tag = TAG) { "User requested call logs clearance" }
        sipCoreManager?.clearCallLogs()
    }

    /**
     * Elimina UNA entrada del historial por su id (memoria + BD).
     * No-op si el id no existe.
     *
     * @param callLogId id de la entrada (típicamente el callId del CallLog).
     */
    fun deleteCallLog(callLogId: String) {
        checkInitialized()
        log.d(tag = TAG) { "Deleting call log: $callLogId" }
        sipCoreManager?.deleteCallLog(callLogId)
    }

    /**
     * Elimina varias entradas del historial por sus ids en una sola operación.
     * Útil para selección múltiple en UI. Ids inexistentes se ignoran silenciosamente.
     */
    fun deleteCallLogs(callLogIds: List<String>) {
        checkInitialized()
        log.d(tag = TAG) { "Deleting ${callLogIds.size} call logs" }
        sipCoreManager?.deleteCallLogs(callLogIds)
    }

    /**
     * Diagnóstico del subsistema de lifecycle (re-registros, debounce, push mode).
     * Devuelve un snapshot textual con contadores y porcentaje de REGISTER ahorrados.
     * Útil para paneles de debug y reportes de testeo.
     */
    fun getLifecycleDiagnostics(): String {
        if (!isInitialized) return "SIP library not initialized"
        return sipCoreManager?.getLifecycleDiagnostics() ?: "SIP core not available"
    }

    /**
     * Busca en el historial de llamadas
     */
    fun searchCallLogs(
        query: String,
        onResult: (List<CallLog>) -> Unit
    ) {
        checkInitialized()
        internalScope.launch {
            try {
                val results = sipCoreManager?.searchCallLogsInDatabase(query) ?: emptyList()
                onResult(results)
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error searching call logs: ${e.message}" }
                onResult(emptyList())
            }
        }
    }

    /**
     * Obtiene flujo de historial de llamadas
     */
    fun getCallLogsFlow(limit: Int = 50): Flow<List<CallLog>>? {
        checkInitialized()
        return try {
            databaseManager?.getRecentCallLogs(limit)?.map { it.toCallLogs() }
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error getting call logs flow: ${e.message}" }
            null
        }
    }

    /**
     * Obtiene flujo de llamadas perdidas
     */
    fun getMissedCallsFlow(): Flow<List<CallLog>>? {
        checkInitialized()
        return try {
            databaseManager?.getMissedCallLogs()?.map { it.toCallLogs() }
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error getting missed calls flow: ${e.message}" }
            null
        }
    }

    // === API PÚBLICA - DIAGNÓSTICO Y SALUD ===

    /**
     * Realiza verificación de salud del registro
     */
    fun performRegistrationHealthCheck(): String {
        internalScope.launch { performRegistrationHealthCheckSuspend() }
        return "Estados de registro: ${getAllRegistrationStates()}"
    }

    /**
     * Fuerza re-registro de todas las cuentas
     */
    fun forceReregisterAll(onComplete: ((String) -> Unit)? = null) {
        checkInitialized()
        internalScope.launch {
            try {
                log.d(tag = TAG) { "Force re-registration initiated" }
                val result = sipCoreManager?.forceReregisterAllAccounts()
                    ?: "[ERROR] SipCoreManager not available"
                onComplete?.invoke(result)
            } catch (e: Exception) {
                log.e(tag = TAG) { "Error in force re-registration: ${e.message}" }
                onComplete?.invoke("[ERROR] Force re-registration error: ${e.message}")
            }
        }
    }

    /**
     * Fuerza recuperación del guardian
     */
    fun forceGuardianRecovery(onComplete: ((String) -> Unit)? = null) {
        checkInitialized()
        internalScope.launch {
            try {
                val result = sipCoreManager?.forceGuardianRecovery()
                    ?: "[ERROR] SipCoreManager not available"
                onComplete?.invoke(result)
            } catch (e: Exception) {
                onComplete?.invoke("[ERROR] Guardian recovery error: ${e.message}")
            }
        }
    }

    /**
     * Obtiene diagnóstico del guardian
     */
    fun getGuardianDiagnostic(onResult: (String) -> Unit) {
        checkInitialized()
        internalScope.launch {
            try {
                val result = sipCoreManager?.getGuardianDiagnostic()
                    ?: "[ERROR] SipCoreManager not available"
                onResult(result)
            } catch (e: Exception) {
                onResult("[ERROR] Error getting guardian diagnostic: ${e.message}")
            }
        }
    }

    /**
     * Verifica y repara conectividad
     */
    fun verifyAndFixConnectivity() {
        checkInitialized()
        internalScope.launch {
            val accounts = sipCoreManager?.activeAccounts?.values?.toList() ?: emptyList()
            if (accounts.isEmpty()) {
                val recoveredAccounts = sipCoreManager?.recoverAccountsFromDatabase() ?: emptyList()
                withContext(Dispatchers.IO) {
                    sipCoreManager?.let { manager ->
                        manager.networkManager.isNetworkAvailable()
                    }
                }
            } else {
                withContext(Dispatchers.IO) {
                    sipCoreManager?.verifyAndFixConnectivity()
                }
            }
        }
    }

    /**
     * Verifica disponibilidad de red
     */
    fun isNetworkAvailable(): Boolean {
        checkInitialized()
        return sipCoreManager?.isNetworkAvailable() ?: false
    }

    /**
     * Verifica salud del sistema
     */
    fun isSystemHealthy(): Boolean {
        checkInitialized()
        return sipCoreManager?.isSipCoreManagerHealthy() ?: false
    }

    // === API PÚBLICA - DIAGNÓSTICO DE BASE DE DATOS ===

    /**
     * Ejecuta diagnóstico completo de base de datos
     */
    fun runDatabaseDiagnostic(onResult: (String) -> Unit) {
        checkInitialized()
        internalScope.launch {
            try {
                val diagnostic = DatabaseInspector(
                    databaseManager = databaseManager ?: DatabaseManager.getInstance(),
                    sipCoreManager = sipCoreManager,
                    callHistoryManager = sipCoreManager!!.callHistoryManager
                )
                val result = diagnostic.runFullDiagnostic()
                onResult(result)
            } catch (e: Exception) {
                onResult("[ERROR] Error running diagnostic: ${e.message}")
            }
        }
    }

    /**
     * Prueba lectura/escritura de base de datos
     */
    fun testDatabaseReadWrite(onResult: (String) -> Unit) {
        checkInitialized()
        internalScope.launch {
            try {
                val diagnostic = DatabaseInspector(
                    databaseManager = databaseManager ?: DatabaseManager.getInstance(),
                    sipCoreManager = sipCoreManager,
                    callHistoryManager = sipCoreManager!!.callHistoryManager
                )
                val result = diagnostic.testDatabaseReadWrite()
                onResult(result)
            } catch (e: Exception) {
                onResult("[ERROR] Error in read/write test: ${e.message}")
            }
        }
    }


    /**
     * [OK] SOLUCIÓN: Obtiene información del historial de llamadas
     */
    fun getCallHistoryInfo(): String {
        checkInitialized()

        return try {
            val memoryLogs = sipCoreManager?.callHistoryManager?.callLogs ?: emptyList()
            val stateHistory = CallStateManager.getStateHistory()

            buildString {
                appendLine("=== CALL HISTORY INFO ===")
                appendLine("Call logs in memory: ${memoryLogs.size}")
                appendLine("State history entries: ${stateHistory.size}")
                appendLine("Database manager: ${if (databaseManager != null) "[OK]" else "[ERROR]"}")
                appendLine("Library initialized: $isInitialized")

                if (memoryLogs.isNotEmpty()) {
                    appendLine("\n--- Recent Calls ---")
                    memoryLogs.take(5).forEach { log ->
                        appendLine("  ${log.id}: ${log.direction} - ${log.callType} - ${log.duration}s")
                    }
                }

                if (stateHistory.isNotEmpty()) {
                    appendLine("\n--- Recent States ---")
                    stateHistory.takeLast(5).forEach { state ->
                        appendLine("  ${state.timestamp}: ${state.state} (${state.callId})")
                    }
                }
            }
        } catch (e: Exception) {
            "Error getting history info: ${e.message}"
        }
    }

    /**
     * [OK] SOLUCIÓN: Limpia TODO el historial (solo usar cuando sea absolutamente necesario)
     */
    fun clearAllCallHistory(onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()

        internalScope.launch {
            try {
                log.w(tag = TAG) { "[ALERT] USER REQUESTED: Clearing ALL call history" }

                // Limpiar en CallStateManager
                CallStateManager.clearHistory()

                // Limpiar en CallHistoryManager
                sipCoreManager?.callHistoryManager?.clearCallLogs()

                // Limpiar en base de datos
                databaseManager?.clearAllCallLogs()

                log.w(tag = TAG) { "[OK] All call history cleared per user request" }
                onComplete?.invoke(Result.success(Unit))

            } catch (e: Exception) {
                log.e(tag = TAG) { "[ERROR] Error clearing call history: ${e.message}" }
                onComplete?.invoke(Result.failure(e))
            }
        }
    }

    // ==========================================================================
    // === API MEJORADA v2 - Metodos explicitos, suspend, y tipados ===
    // ==========================================================================

    // --- Suspend wrappers (reemplazan callbacks) ---

    /**
     * Inicializa la libreria de forma suspendida (coroutine-friendly).
     *
     * ```kotlin
     * lifecycleScope.launch {
     *     val result = KmpSipRtc.getInstance().initializeSuspend(config)
     *     result.onSuccess { /* ready */ }
     *     result.onFailure { error -> /* handle */ }
     * }
     * ```
     */
    suspend fun initializeSuspend(
        config: SipConfig = SipConfig(),
        matrixConfig: MatrixConfig? = null
    ): Result<Unit> = suspendCancellableCoroutine { cont ->
        initialize(config, matrixConfig) { result ->
            cont.resume(result) {}
        }
    }

    /**
     * Registra una cuenta SIP de forma suspendida.
     *
     * ```kotlin
     * val result = sip.registerAccountSuspend("user", "pass", "domain.com")
     * result.onFailure { error -> showError(error) }
     * ```
     */
    suspend fun registerAccountSuspend(
        username: String,
        password: String,
        domain: String,
        pushToken: String? = null,
        pushProvider: String? = null,
        incomingRingtoneUri: String? = null,
        outgoingRingtoneUri: String? = null,
        forcePushMode: Boolean = false
    ): Result<Unit> = suspendCancellableCoroutine { cont ->
        registerAccount(
            username = username,
            password = password,
            domain = domain,
            pushToken = pushToken,
            pushProvider = pushProvider,
            incomingRingtoneUri = incomingRingtoneUri,
            outgoingRingtoneUri = outgoingRingtoneUri,
            forcePushMode = forcePushMode
        ) { result ->
            cont.resume(result) {}
        }
    }

    /**
     * Desregistra una cuenta SIP de forma suspendida.
     */
    suspend fun unregisterAccountSuspend(
        username: String,
        domain: String
    ): Result<Unit> = suspendCancellableCoroutine { cont ->
        unregisterAccount(username, domain) { result ->
            cont.resume(result) {}
        }
    }

    /**
     * Desregistra todas las cuentas de forma suspendida.
     */
    suspend fun unregisterAllAccountsSuspend(): Result<Unit> = suspendCancellableCoroutine { cont ->
        unregisterAllAccounts { result ->
            cont.resume(result) {}
        }
    }

    /**
     * Login a Matrix de forma suspendida.
     */
    suspend fun loginMatrixSuspend(userId: String, password: String): Result<Unit> =
        suspendCancellableCoroutine { cont ->
            loginMatrix(userId, password) { result ->
                cont.resume(result) {}
            }
        }

    /**
     * Logout de Matrix de forma suspendida.
     */
    suspend fun logoutMatrixSuspend(): Result<Unit> = suspendCancellableCoroutine { cont ->
        logoutMatrix { result ->
            cont.resume(result) {}
        }
    }

    /**
     * Llamada unificada (SIP/Matrix) de forma suspendida.
     */
    suspend fun makeUnifiedCallSuspend(
        destination: String,
        isVideo: Boolean = false
    ): Result<UnifiedCallInfo> = suspendCancellableCoroutine { cont ->
        makeUnifiedCall(destination, isVideo) { result ->
            cont.resume(result) {}
        }
    }

    /**
     * Busca en historial de llamadas de forma suspendida.
     */
    suspend fun searchCallLogsSuspend(query: String): List<CallLog> =
        suspendCancellableCoroutine { cont ->
            searchCallLogs(query) { results ->
                cont.resume(results) {}
            }
        }

    // --- Metodos con Call ID explicito (reemplazan los opcionales) ---

    /**
     * Acepta la llamada con el callId especificado.
     * @throws SipLibraryException si la libreria no esta inicializada
     * @throws IllegalArgumentException si no se encuentra la llamada
     */
    fun acceptCallById(callId: String, recordCall: Boolean = false) {
        checkInitialized()
        val call = MultiCallManager.getCall(callId)
        if (call == null) {
            log.w(tag = TAG) { "Call not found: $callId" }
            throw IllegalArgumentException("Call not found: $callId")
        }
        log.d(tag = TAG) { "Accepting call by ID: $callId (record=$recordCall)" }
        sipCoreManager?.acceptCall(callId, recordCall)
    }

    /** Acepta la unica llamada activa. Lanza si hay 0 o mas de 1 llamada. */
    fun acceptCurrentCall() {
        checkInitialized()
        val calls = MultiCallManager.getAllCalls()
        when {
            calls.isEmpty() -> throw IllegalStateException("No active calls to accept")
            calls.size > 1 -> throw IllegalStateException("Multiple calls active (${calls.size}). Use acceptCallById(callId) instead.")
            else -> {
                log.d(tag = TAG) { "Accepting current call: ${calls.first().callId}" }
                sipCoreManager?.acceptCall()
            }
        }
    }

    /**
     * Rechaza la llamada con el callId especificado.
     */
    fun declineCallById(callId: String) {
        checkInitialized()
        val call = MultiCallManager.getCall(callId)
        if (call == null) {
            log.w(tag = TAG) { "Call not found: $callId" }
            throw IllegalArgumentException("Call not found: $callId")
        }
        log.d(tag = TAG) { "Declining call by ID: $callId" }
        sipCoreManager?.declineCall(callId)
    }

    /** Rechaza la unica llamada activa. */
    fun declineCurrentCall() {
        checkInitialized()
        val calls = MultiCallManager.getAllCalls()
        when {
            calls.isEmpty() -> throw IllegalStateException("No active calls to decline")
            calls.size > 1 -> throw IllegalStateException("Multiple calls active (${calls.size}). Use declineCallById(callId) instead.")
            else -> sipCoreManager?.declineCall()
        }
    }

    /**
     * Finaliza la llamada con el callId especificado.
     */
    fun endCallById(callId: String) {
        checkInitialized()
        val call = MultiCallManager.getCall(callId)
        if (call == null) {
            log.w(tag = TAG) { "Call not found: $callId" }
            throw IllegalArgumentException("Call not found: $callId")
        }
        log.d(tag = TAG) { "Ending call by ID: $callId" }
        sipCoreManager?.endCall(callId)
    }

    /** Finaliza la unica llamada activa. */
    fun endCurrentCall() {
        checkInitialized()
        val calls = MultiCallManager.getAllCalls()
        when {
            calls.isEmpty() -> log.w(tag = TAG) { "No active calls to end" }
            calls.size > 1 -> throw IllegalStateException("Multiple calls active (${calls.size}). Use endCallById(callId) instead.")
            else -> sipCoreManager?.endCall()
        }
    }

    /**
     * Pone en espera la llamada con el callId especificado.
     */
    fun holdCallById(callId: String) {
        checkInitialized()
        val call = MultiCallManager.getCall(callId)
        if (call == null) {
            log.w(tag = TAG) { "Call not found: $callId" }
            throw IllegalArgumentException("Call not found: $callId")
        }
        log.d(tag = TAG) { "Holding call by ID: $callId" }
        sipCoreManager?.holdCall(callId)
    }

    /** Pone en espera la unica llamada activa. */
    fun holdCurrentCall() {
        checkInitialized()
        val calls = MultiCallManager.getAllCalls()
        when {
            calls.isEmpty() -> throw IllegalStateException("No active calls to hold")
            calls.size > 1 -> throw IllegalStateException("Multiple calls active (${calls.size}). Use holdCallById(callId) instead.")
            else -> sipCoreManager?.holdCall()
        }
    }

    /**
     * Reanuda la llamada con el callId especificado.
     */
    fun resumeCallById(callId: String) {
        checkInitialized()
        val call = MultiCallManager.getCall(callId)
        if (call == null) {
            log.w(tag = TAG) { "Call not found: $callId" }
            throw IllegalArgumentException("Call not found: $callId")
        }
        log.d(tag = TAG) { "Resuming call by ID: $callId" }
        sipCoreManager?.resumeCall(callId)
    }

    /** Reanuda la unica llamada activa. */
    fun resumeCurrentCall() {
        checkInitialized()
        val calls = MultiCallManager.getAllCalls()
        when {
            calls.isEmpty() -> throw IllegalStateException("No active calls to resume")
            calls.size > 1 -> throw IllegalStateException("Multiple calls active (${calls.size}). Use resumeCallById(callId) instead.")
            else -> sipCoreManager?.resumeCall()
        }
    }

    // --- HealthReport tipado ---

    /**
     * Genera un reporte de salud estructurado del sistema.
     *
     * Reemplaza los multiples metodos diagnosticos que retornan String.
     *
     * ```kotlin
     * val report = sip.getHealthReport()
     * if (!report.isHealthy) {
     *     report.unhealthyComponents.forEach { (name, health) ->
     *         log("$name: ${health.status} - ${health.details}")
     *     }
     * }
     * ```
     */
    fun getHealthReport(): HealthReport {
        val manager = sipCoreManager

        // SIP Registration
        val sipHealth = if (manager != null) {
            val states = manager.getAllRegistrationStates()
            val registered = states.filter { it.value == RegistrationState.OK }
            val failed = states.filter { it.value == RegistrationState.FAILED }

            when {
                states.isEmpty() -> ComponentHealth.unknown("No accounts configured")
                failed.isNotEmpty() && registered.isEmpty() -> ComponentHealth.unhealthy(
                    "${failed.size} account(s) failed"
                )
                failed.isNotEmpty() -> ComponentHealth.degraded(
                    "${registered.size} OK, ${failed.size} failed"
                ).copy(registeredAccounts = registered.keys.toList())
                else -> ComponentHealth.healthy(
                    "${registered.size} account(s) registered"
                ).copy(registeredAccounts = registered.keys.toList())
            }
        } else {
            ComponentHealth.unhealthy("SipCoreManager not initialized")
        }

        // WebSocket
        val wsHealth = if (manager?.sharedWebSocketManager != null) {
            val isHealthy = manager.sharedWebSocketManager.isWebSocketHealthy()
            if (isHealthy) ComponentHealth.healthy("Connected")
            else ComponentHealth.unhealthy("Disconnected or unhealthy")
        } else {
            ComponentHealth.unknown("WebSocket manager not available")
        }

        // Network
        val networkHealth = if (manager != null) {
            val available = manager.isNetworkAvailable()
            if (available) ComponentHealth.healthy("Network available")
            else ComponentHealth.unhealthy("No network connectivity")
        } else {
            ComponentHealth.unknown("Cannot check network")
        }

        // Database
        val dbHealth = if (databaseManager != null) {
            ComponentHealth.healthy("Database available")
        } else {
            ComponentHealth.unhealthy("Database not initialized")
        }

        return HealthReport(
            sipRegistration = sipHealth,
            webSocket = wsHealth,
            network = networkHealth,
            database = dbHealth
        )
    }

    /**
     * Snapshot completo del estado del sistema para debugging avanzado.
     * Incluye health report, llamadas activas, historial y métricas.
     */
    @OptIn(ExperimentalTime::class)
    fun getDiagnosticSnapshot(): DiagnosticSnapshot {
        val health = getHealthReport()
        val activeCalls = MultiCallManager.getActiveCalls().size
        val registeredAccounts = health.sipRegistration.registeredAccounts
        val wsState = sipCoreManager?.sharedWebSocketManager
            ?.let { it.getConnectionState().name } ?: "UNKNOWN"
        val history = CallStateManager.callHistoryFlow.value
        val reconnects = sipCoreManager?.sharedWebSocketManager?.getReconnectAttempts() ?: 0
        val uptime = if (isInitialized) {
            kotlin.time.Clock.System.now().toEpochMilliseconds() - (initTimestamp ?: 0L)
        } else 0L

        return DiagnosticSnapshot(
            health = health,
            activeCalls = activeCalls,
            registeredAccounts = registeredAccounts,
            webSocketState = wsState,
            callStateHistory = history,
            reconnectAttempts = reconnects,
            uptimeMs = uptime
        )
    }

    /**
     * Inicia monitoreo continuo de salud (cada 60s por defecto).
     * Los reportes se emiten via getHealthMonitorFlow().
     */
    fun startHealthMonitor(intervalMs: Long = 60_000L) {
        if (healthMonitor == null) {
            healthMonitor = com.eddyslarez.kmpsiprtc.services.health.HealthMonitor(
                healthCheckProvider = { getHealthReport() },
                intervalMs = intervalMs
            )
        }
        healthMonitor?.start()
    }

    /**
     * Detiene el monitoreo continuo de salud
     */
    fun stopHealthMonitor() {
        healthMonitor?.stop()
    }

    /**
     * Flow de reportes de salud del monitor continuo
     */
    fun getHealthMonitorFlow(): StateFlow<HealthReport?> {
        if (healthMonitor == null) {
            healthMonitor = com.eddyslarez.kmpsiprtc.services.health.HealthMonitor(
                healthCheckProvider = { getHealthReport() }
            )
        }
        return healthMonitor!!.healthFlow
    }

    // --- Validacion de estados de transicion (expuesta) ---

    /**
     * Consulta si una transicion de estado es valida.
     * Util para UIs que necesitan saber que acciones estan disponibles.
     */
    fun isValidStateTransition(from: CallState, to: CallState, direction: CallDirections): Boolean {
        return CallStateTransitionValidator.isValidTransition(from, to, direction)
    }

    /**
     * Obtiene los proximos estados validos desde el estado actual.
     */
    fun getValidNextStates(currentState: CallState, direction: CallDirections): Set<CallState> {
        return CallStateTransitionValidator.getValidNextStates(currentState, direction)
    }

    // --- Flow no-nullable para historial ---

    /**
     * Obtiene flujo de historial de llamadas (nunca null, emite lista vacia si no hay datos).
     * Preferir sobre [getCallLogsFlow] que retorna nullable.
     */
    fun observeCallLogs(limit: Int = 50): Flow<List<CallLog>> {
        if (!isInitialized) return flowOf(emptyList())
        return try {
            databaseManager?.getRecentCallLogs(limit)?.map { it.toCallLogs() }
                ?: flowOf(emptyList())
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error getting call logs flow: ${e.message}" }
            flowOf(emptyList())
        }
    }

    /**
     * Obtiene flujo de llamadas perdidas (nunca null).
     * Preferir sobre [getMissedCallsFlow] que retorna nullable.
     */
    fun observeMissedCalls(): Flow<List<CallLog>> {
        if (!isInitialized) return flowOf(emptyList())
        return try {
            databaseManager?.getMissedCallLogs()?.map { it.toCallLogs() }
                ?: flowOf(emptyList())
        } catch (e: Exception) {
            log.e(tag = TAG) { "Error getting missed calls flow: ${e.message}" }
            flowOf(emptyList())
        }
    }

    /**
     * Obtiene flujo de estados de registro (nunca null).
     * Preferir sobre [getRegistrationStatesFlow].
     */
    fun observeRegistrationStates(): Flow<Map<String, RegistrationState>> {
        if (!isInitialized) return flowOf(emptyMap())
        return sipCoreManager?.registrationStatesFlow ?: flowOf(emptyMap())
    }

    /**
     * Obtiene flujo de estados de llamada (nunca null).
     * Alias de [getCallStateFlow] para consistencia con observe*.
     */
    fun observeCallState(): Flow<CallStateInfo> {
        if (!isInitialized) return flowOf(CallStateInfo(CallState.IDLE))
        return CallStateManager.callStateFlow
    }

    // === MÉTODOS DE UTILIDAD ===

    /**
     * Verifica que la biblioteca esté inicializada
     */
    private fun checkInitialized() {
        if (!isInitialized || sipCoreManager == null) {
            throw SipLibraryException("Library not initialized. Call initialize() first.")
        }
    }

    /**
     * Formatea timestamp para display
     */
    @OptIn(ExperimentalTime::class)
    private fun formatTimestamp(timestamp: Long): String {
        val instant = Instant.fromEpochMilliseconds(timestamp)
        val localDateTime = instant.toLocalDateTime(TimeZone.currentSystemDefault())
        return "${localDateTime.dayOfMonth.toString().padStart(2, '0')}/" +
                "${localDateTime.monthNumber.toString().padStart(2, '0')}/" +
                "${localDateTime.year} " +
                "${localDateTime.hour.toString().padStart(2, '0')}:" +
                "${localDateTime.minute.toString().padStart(2, '0')}"
    }

    // === LIMPIEZA Y DESTRUCCIÓN ===

    /**
     * Libera recursos de la biblioteca
     */
    /** Cierra recursos y permite inicializar otra sesión en el mismo singleton. */
    suspend fun disposeSuspend(): Unit = withContext(KmpSipRtcThreading.dispatcher + NonCancellable) {
        incomingCallSystemAudio.clear()
        internalScope.coroutineContext.cancelChildren()
        initMutex.withLock {
            var firstError: Throwable? = null
            val steps: List<suspend () -> Unit> = listOf(
                { healthMonitor?.dispose(); Unit },
                { pushModeManager?.dispose(); Unit },
                { livekitCallManager?.leaveCall(); Unit },
                { matrixManager?.dispose(); Unit },
                { sipCoreManager?.dispose(); Unit },
                { databaseManager?.closeDatabaseSuspend(); Unit },
            )
            try {
                for (step in steps) {
                    try {
                        if (withTimeoutOrNull(3_000) { step(); true } != true && firstError == null) {
                            firstError = IllegalStateException("Tiempo agotado liberando un recurso SIP")
                        }
                    } catch (error: Exception) {
                        if (firstError == null) firstError = error
                    }
                }
            } finally {
                healthMonitor = null
                pushModeManager = null
                livekitCallManager = null
                matrixManager = null
                unifiedCallRouter = null
                databaseManager = null
                sipCoreManager = null
                listeners.clear()
                registrationListener = null
                callListener = null
                incomingCallListener = null
                lastNotifiedRegistrationStates.clear()
                lastNotifiedCallState.value = null
                isInitialized = false
                initTimestamp = null
            }
            // El supervisor sigue reutilizable para iniciar sesión de nuevo.
            firstError?.let { throw it }
        }
    }

    fun dispose(onComplete: (() -> Unit)? = null) {
        val cleanupScope = CoroutineScope(SupervisorJob() + KmpSipRtcThreading.dispatcher)
        cleanupScope.launch {
            try { disposeSuspend() }
            catch (error: Exception) { log.e(tag = "KmpSipRtc") { "Error al cerrar: ${error.message}" } }
            finally {
                try { onComplete?.invoke() }
                finally { cleanupScope.cancel() }
            }
        }
    }

    suspend fun clearCallLogsSuspend() {
        if (!isInitialized) return
        sipCoreManager?.clearCallLogsSuspend()
    }

    suspend fun getCallLogsSuspend(limit: Int = 50): List<CallLog> {
        checkInitialized()
        return sipCoreManager?.getCallLogsFromDatabase(limit) ?: emptyList()
    }

    suspend fun performRegistrationHealthCheckSuspend(): String {
        checkInitialized()
        return sipCoreManager?.performRegistrationHealthCheck() ?: "SIP no inicializado"
    }

    ////////MATRIX//////

    /**
     * Login a servidor Matrix
     */
    fun loginMatrix(userId: String, password: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run {
            onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized")))
            return
        }

        internalScope.launch {
            val result = matrix.login(userId, password)
            // Si el login fue exitoso y hay LiveKit configurado, pasar el access token
            if (result.isSuccess) {
                val accessToken = matrix.getAccessToken()
                if (accessToken != null) {
                    livekitCallManager?.setMatrixAccessToken(accessToken)
                }
            }
            onComplete?.invoke(result)
        }
    }

    /**
     * Restaura la sesión Matrix persistida (sin password). Devuelve failure si
     * no hay sesión almacenada o si el store no se puede abrir — en ese caso la
     * app debe mostrar el formulario de login normal.
     */
    fun loginMatrixFromStore(onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run {
            onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized")))
            return
        }

        internalScope.launch {
            val result = matrix.loginFromStore()
            if (result.isSuccess) {
                val accessToken = matrix.getAccessToken()
                if (accessToken != null) {
                    livekitCallManager?.setMatrixAccessToken(accessToken)
                }
            }
            onComplete?.invoke(result)
        }
    }

    /**
     * Variante suspendida de [loginMatrixFromStore].
     */
    suspend fun loginMatrixFromStoreSuspend(): Result<Unit> =
        suspendCancellableCoroutine { cont ->
            loginMatrixFromStore { result ->
                cont.resume(result) {}
            }
        }

    /**
     * Logout de Matrix
     */
    fun logoutMatrix(onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run {
            onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized")))
            return
        }

        internalScope.launch {
            try {
                matrix.logout()
                onComplete?.invoke(Result.success(Unit))
            } catch (e: Exception) {
                onComplete?.invoke(Result.failure(e))
            }
        }
    }

    /**
     * Verificar si esta logueado en Matrix
     */
    fun isMatrixLoggedIn(): Boolean {
        return matrixManager?.isLoggedIn() ?: false
    }

    /**
     * Pausa el sync de Matrix (long-polling). Llamar cuando la app pasa a
     * background para ahorrar batería y bandwidth. Idempotente.
     */
    fun pauseMatrixSync() {
        val matrix = matrixManager ?: return
        internalScope.launch {
            matrix.pauseSync()
        }
    }

    /**
     * Reanuda el sync de Matrix. Llamar cuando la app vuelve a foreground.
     * Idempotente — Trixnity ignora startSync si ya está corriendo.
     */
     fun resumeMatrixSync() {
        val matrix = matrixManager ?: return
        internalScope.launch {
            matrix.resumeSync()
        }
    }

    /**
     * Responder llamada Matrix entrante
     */
    fun answerMatrixCall(callId: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run {
            onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized")))
            return
        }

        internalScope.launch {
            val result = matrix.answerCall(callId)
            onComplete?.invoke(result)
        }
    }

    /**
     * Colgar llamada Matrix
     */
    fun hangupMatrixCall(callId: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run {
            onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized")))
            return
        }

        internalScope.launch {
            val result = matrix.hangupCall(callId)
            onComplete?.invoke(result)
        }
    }

    /**
     * Obtener estado de la llamada Matrix activa
     */
    fun getActiveMatrixCallFlow(): Flow<MatrixCall?>? {
        checkInitialized()
        return matrixManager?.activeCall
    }
    /**
     * Crear sala Matrix
     */
    fun createMatrixRoom(
        name: String,
        isDirect: Boolean = false,
        inviteUserIds: List<String> = emptyList(),
        onComplete: ((Result<String>) -> Unit)? = null
    ) {
        checkInitialized()
        val matrix = matrixManager ?: run {
            onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized")))
            return
        }

        internalScope.launch {
            val result = matrix.createRoom(name, isDirect, inviteUserIds)
            onComplete?.invoke(result)
        }
    }

    /**
     * Enviar mensaje Matrix
     */
    fun sendMatrixMessage(
        roomId: String,
        message: String,
        onComplete: ((Result<Unit>) -> Unit)? = null
    ) {
        checkInitialized()
        val matrix = matrixManager ?: run {
            onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized")))
            return
        }

        internalScope.launch {
            val result = matrix.sendTextMessage(roomId, message)
            onComplete?.invoke(result)
        }
    }

    /**
     * Enviar archivo Matrix (imagen / vídeo / audio / archivo genérico).
     * `mimeType` decide el `msgtype` enviado (`m.image`, `m.video`, `m.audio`, `m.file`).
     * El callback recibe `Result.failure` si el upload o el envío del evento fallan.
     */
    fun sendMatrixFile(
        roomId: String,
        fileData: ByteArray,
        mimeType: String,
        fileName: String,
        onComplete: ((Result<Unit>) -> Unit)? = null,
    ) {
        checkInitialized()
        val matrix = matrixManager ?: run {
            onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized")))
            return
        }
        internalScope.launch {
            val result = matrix.sendFile(roomId, fileData, mimeType, fileName)
            onComplete?.invoke(result)
        }
    }

    // ==================== MENSAJERÍA RICA MATRIX (tipo Element) ====================

    /** Enviar un mensaje con cuerpo HTML formateado (markdown/código/links). */
    fun sendMatrixFormattedMessage(
        roomId: String,
        body: String,
        html: String,
        onComplete: ((Result<String?>) -> Unit)? = null,
        mentionedUserIds: Set<String> = emptySet(),
        mentionsRoom: Boolean = false,
        reactionRequiredTerm: String? = null,
        reactionRequiredDue: String? = null,
        dutyAgentId: String? = null,
    ) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch {
            onComplete?.invoke(
                matrix.sendFormattedMessage(
                    roomId, body, html, mentionedUserIds, mentionsRoom,
                    reactionRequiredTerm, reactionRequiredDue, dutyAgentId,
                )
            )
        }
    }

    /** Responder con cuerpo HTML formateado. */
    fun replyMatrixFormatted(
        roomId: String,
        replyToEventId: String,
        body: String,
        html: String,
        onComplete: ((Result<String?>) -> Unit)? = null,
        mentionedUserIds: Set<String> = emptySet(),
        mentionsRoom: Boolean = false,
        chainRootId: String? = null,
        reactionRequiredTerm: String? = null,
        reactionRequiredDue: String? = null,
    ) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch {
            onComplete?.invoke(
                matrix.sendFormattedReply(
                    roomId, replyToEventId, body, html, mentionedUserIds, mentionsRoom, chainRootId,
                    reactionRequiredTerm, reactionRequiredDue,
                )
            )
        }
    }

    /** Editar con cuerpo HTML formateado. */
    fun editMatrixFormatted(roomId: String, targetEventId: String, body: String, html: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.editFormattedMessage(roomId, targetEventId, body, html)) }
    }

    /** Responder a un mensaje (m.in_reply_to). */
    fun replyMatrixMessage(roomId: String, replyToEventId: String, message: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.sendReply(roomId, replyToEventId, message)) }
    }

    /** Enviar un mensaje dentro de un thread (m.thread). */
    fun sendMatrixThreadMessage(roomId: String, threadRootId: String, message: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.sendThreadMessage(roomId, threadRootId, message)) }
    }

    /** Editar un mensaje propio (m.replace). */
    fun editMatrixMessage(roomId: String, targetEventId: String, newMessage: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.editMessage(roomId, targetEventId, newMessage)) }
    }

    /** Borrar (redactar) un mensaje. */
    fun deleteMatrixMessage(roomId: String, eventId: String, reason: String? = null, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.deleteMessage(roomId, eventId, reason)) }
    }

    /** Reenviar un mensaje a otra sala. */
    fun forwardMatrixMessage(targetRoomId: String, message: MatrixMessage, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.forwardMessage(targetRoomId, message)) }
    }

    /** Reaccionar a un mensaje con un emoji. */
    fun reactToMatrixMessage(roomId: String, eventId: String, emoji: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.react(roomId, eventId, emoji)) }
    }

    /** Quitar una reacción propia (redacta el evento m.reaction). */
    fun removeMatrixReaction(roomId: String, reactionEventId: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.removeReaction(roomId, reactionEventId)) }
    }

    /** Observa las reacciones agregadas de un mensaje (emoji -> info). */
    fun getMatrixReactionsFlow(roomId: String, eventId: String): Flow<Map<String, ReactionInfo>>? {
        checkInitialized()
        return matrixManager?.observeReactions(roomId, eventId)
    }

    // ==================== PERFIL / PRESENCIA MATRIX ====================

    /** Cambiar el display name propio. */
    fun setMatrixDisplayName(name: String?, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.profileManager.setDisplayName(name)) }
    }

    /** Cambiar el avatar propio (sube los bytes y actualiza el perfil). */
    fun setMatrixAvatar(bytes: ByteArray, mimeType: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.profileManager.setAvatar(bytes, mimeType)) }
    }

    /** Obtener el perfil global de un usuario. */
    fun getMatrixProfile(userId: String, onComplete: ((Result<MatrixUserProfile>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.profileManager.getProfile(userId)) }
    }

    /** Display name propio observable. */
    fun getMatrixOwnDisplayNameFlow(): StateFlow<String?>? {
        checkInitialized()
        return matrixManager?.profileManager?.myDisplayName
    }

    /** Avatar (mxc) propio observable. */
    fun getMatrixOwnAvatarFlow(): StateFlow<String?>? {
        checkInitialized()
        return matrixManager?.profileManager?.myAvatarUrl
    }

    /** Publicar presencia propia (online/offline/unavailable). */
    fun setMatrixPresence(presence: MatrixPresence, statusMessage: String? = null, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.profileManager.setPresence(presence, statusMessage)) }
    }

    /** Observar la presencia de un usuario. */
    fun getMatrixPresenceFlow(userId: String): Flow<MatrixUserPresence?>? {
        checkInitialized()
        return matrixManager?.profileManager?.observePresence(userId)
    }

    // ==================== TYPING / READ RECEIPTS / MIEMBROS ====================

    /** Notificar que el usuario está (o dejó de estar) escribiendo en una sala. */
    fun setMatrixTyping(roomId: String, typing: Boolean, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.roomManager.setTyping(roomId, typing)) }
    }

    /** Observar qué usuarios están escribiendo en una sala. */
    fun getMatrixTypingFlow(roomId: String): Flow<Set<String>>? {
        checkInitialized()
        return matrixManager?.roomManager?.observeTyping(roomId)
    }

    /** Marcar como leído hasta un evento. */
    fun markMatrixRead(roomId: String, eventId: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.roomManager.markRead(roomId, eventId)) }
    }

    /** Observar read receipts de una sala (eventId -> userIds que leyeron). */
    fun getMatrixReadReceiptsFlow(roomId: String): Flow<Map<String, Set<String>>>? {
        checkInitialized()
        return matrixManager?.roomManager?.observeReadReceipts(roomId)
    }

    /** Cargar y observar los miembros de una sala. */
    fun getMatrixMembersFlow(roomId: String, onReady: ((Flow<List<MatrixMember>>?) -> Unit)) {
        checkInitialized()
        val matrix = matrixManager ?: run { onReady(null); return }
        internalScope.launch { onReady(matrix.roomManager.loadMembers(roomId)) }
    }

    /** Descargar los bytes de una media `mxc://` (con cache). */
    fun getMatrixMediaBytes(mxcUri: String, onComplete: ((ByteArray?) -> Unit)) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete(null); return }
        internalScope.launch { onComplete(matrix.fileManager.getMediaBytes(mxcUri)) }
    }

    /** Fuerza la carga del historial de una sala (al abrirla). Idempotente. */
    fun requestMatrixRoomHistory(roomId: String) {
        checkInitialized()
        matrixManager?.requestRoomHistory(roomId)
    }

    /**
     * Pagina hacia atrás: carga [count] mensajes más antiguos en la sala.
     * Devuelve por callback cuántos se añadieron (0 = inicio de la sala).
     */
    fun loadOlderMatrixMessages(roomId: String, count: Int = 30, onComplete: ((Int) -> Unit)) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete(0); return }
        internalScope.launch { onComplete(matrix.loadOlderMessages(roomId, count)) }
    }

    /** Invitar a un usuario a una sala Matrix existente. */
    fun inviteMatrixUser(roomId: String, userId: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.inviteUser(roomId, userId)) }
    }

    /** Abandonar una sala Matrix. */
    fun leaveMatrixRoom(roomId: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.leaveRoom(roomId)) }
    }

    /**
     * Une al usuario a una sala Matrix (catálogo BackOffice / invitación / pública).
     * Idempotente; tras unirse la lib carga el historial.
     */
    fun joinMatrixRoom(roomId: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.joinRoom(roomId)) }
    }

    /** Fijar un mensaje (m.room.pinned_events). */
    fun pinMatrixMessage(roomId: String, eventId: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.pinMessage(roomId, eventId)) }
    }

    /** Quitar un mensaje de los fijados. */
    fun unpinMatrixMessage(roomId: String, eventId: String, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.unpinMessage(roomId, eventId)) }
    }

    /** Observa los eventIds fijados de una sala. */
    fun getMatrixPinnedEventsFlow(roomId: String): Flow<List<String>>? {
        checkInitialized()
        return matrixManager?.observePinnedEvents(roomId)
    }

    /** Silencia/des-silencia una sala Matrix (push rule, como Element). */
    fun setMatrixRoomMuted(roomId: String, muted: Boolean, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.setRoomMuted(roomId, muted)) }
    }

    /** Salas Matrix silenciadas (sincronizadas con las push rules del servidor). */
    fun getMatrixMutedRoomsFlow(): kotlinx.coroutines.flow.StateFlow<Set<String>>? {
        checkInitialized()
        return matrixManager?.mutedRooms
    }

    /** Marca/desmarca una sala Matrix como favorita (tag m.favourite del servidor). */
    fun setMatrixRoomFavorite(roomId: String, favorite: Boolean, onComplete: ((Result<Unit>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized"))); return }
        internalScope.launch { onComplete?.invoke(matrix.setRoomFavorite(roomId, favorite)) }
    }

    /** Salas Matrix favoritas (tag m.favourite, sincronizado con el servidor). */
    fun getMatrixFavoriteRoomsFlow(): kotlinx.coroutines.flow.StateFlow<Set<String>>? {
        checkInitialized()
        return matrixManager?.favoriteRooms
    }

    /**
     * Descarga los bytes de la media de un EVENTO (maneja también salas
     * cifradas, donde la media viaja como EncryptedFile y la descarga por
     * mxc directa no sirve).
     */
    fun getMatrixMediaBytesForEvent(roomId: String, eventId: String, onComplete: ((ByteArray?) -> Unit)) {
        checkInitialized()
        val matrix = matrixManager ?: run { onComplete(null); return }
        internalScope.launch { onComplete(matrix.getMediaBytesForEvent(roomId, eventId)) }
    }

    /** Lee un evento del servidor fuera del timeline cargado (citas de respuesta). */
    suspend fun getMatrixEvent(roomId: String, eventId: String): Result<MatrixEventLookup> =
        withMatrix { it.fetchRoomEvent(roomId, eventId) }

    /** Tramo de timeline alrededor de un evento (`/context`). */
    suspend fun getMatrixEventContext(roomId: String, eventId: String, limit: Int = 30): Result<MatrixTimelineWindow> =
        withMatrix { it.fetchEventContext(roomId, eventId, limit) }

    /** Continúa un tramo de [getMatrixEventContext] hacia atrás o hacia delante (`/messages`). */
    suspend fun getMatrixRoomMessagesPage(
        roomId: String,
        from: String,
        backwards: Boolean,
        limit: Int = 30,
    ): Result<MatrixTimelineWindow> = withMatrix { it.fetchRoomMessages(roomId, from, backwards, limit) }

    /** Búsqueda de mensajes en el servidor (`POST /search`, `room_events`). */
    suspend fun searchMatrixMessages(
        query: String,
        roomIds: List<String>,
        orderByRecent: Boolean,
        nextBatch: String? = null,
        senderIds: List<String> = emptyList(),
        containsUrl: Boolean? = null,
    ): Result<MatrixSearchPage> =
        withMatrix { it.searchMessages(query, roomIds, orderByRecent, nextBatch, senderIds, containsUrl) }

    /** Sube media y devuelve su `mxc://`; cancelar la corrutina cancela la subida. */
    suspend fun uploadMatrixMedia(
        bytes: ByteArray,
        mimeType: String,
        onProgress: ((transferred: Long, total: Long?) -> Unit)? = null,
    ): Result<String> = withMatrix { it.uploadMedia(bytes, mimeType, onProgress) }

    /** Envía un `m.room.message` con el contenido JSON tal cual; devuelve el eventId confirmado. */
    suspend fun sendMatrixRawMessage(roomId: String, contentJson: String): Result<String?> =
        withMatrix { it.sendRawMessage(roomId, contentJson) }

    /** `m.upload.size` del servidor Matrix, o null si aún no se conoce. */
    fun getMatrixMediaUploadLimit(): Long? {
        checkInitialized()
        return matrixManager?.mediaUploadLimit()
    }

    private suspend fun <T> withMatrix(action: suspend (MatrixManager) -> Result<T>): Result<T> {
        checkInitialized()
        val matrix = matrixManager ?: return Result.failure(SipLibraryException("Matrix not initialized"))
        return withContext(KmpSipRtcThreading.dispatcher) { action(matrix) }
    }

    /**
     * Llamada unificada (auto-detecta SIP o Matrix)
     */
    fun makeUnifiedCall(
        destination: String,
        isVideo: Boolean = false,
        forceNativeMatrix: Boolean = false,
        onComplete: ((Result<UnifiedCallInfo>) -> Unit)? = null
    ) {
        checkInitialized()
        val router = unifiedCallRouter ?: run {
            onComplete?.invoke(Result.failure(SipLibraryException("Unified router not initialized")))
            return
        }

        internalScope.launch {
            val accountInfo = sipCoreManager?.currentAccountInfo
            val result = router.makeCall(destination, isVideo, accountInfo, forceNativeMatrix)
            onComplete?.invoke(result)
        }
    }

    /**
     * Obtener rooms Matrix
     */
    fun getMatrixRoomsFlow(): Flow<List<MatrixRoom>>? {
        checkInitialized()
        return matrixManager?.rooms
    }

    /**
     * Obtener mensajes Matrix
     */
    fun getMatrixMessagesFlow(): Flow<Map<String, List<MatrixMessage>>>? {
        checkInitialized()
        return matrixManager?.messages
    }

    /** Mensajes entrantes en vivo (de otros usuarios) para notificaciones locales. */
    fun getMatrixIncomingMessagesFlow(): Flow<MatrixMessage>? {
        checkInitialized()
        return matrixManager?.incomingMessages
    }

    /**
     * Obtener estado de conexión Matrix como Flow observable
     */
    fun getMatrixConnectionStateFlow(): StateFlow<MatrixConnectionState>? {
        checkInitialized()
        return matrixManager?.connectionState
    }

    /**
     * Obtener userId del usuario Matrix logueado
     */
    fun getMatrixUserId(): String? {
        return matrixManager?.getUserId()
    }

    /**
     * Iniciar llamada de voz Matrix en un room
     */
    fun startMatrixVoiceCall(roomId: String, onComplete: ((Result<MatrixCall>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run {
            onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized")))
            return
        }

        internalScope.launch {
            val result = matrix.startVoiceCall(roomId)
            onComplete?.invoke(result)
        }
    }

    /**
     * Iniciar llamada de video Matrix en un room
     */
    fun startMatrixVideoCall(roomId: String, onComplete: ((Result<MatrixCall>) -> Unit)? = null) {
        checkInitialized()
        val matrix = matrixManager ?: run {
            onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized")))
            return
        }

        internalScope.launch {
            val result = matrix.startVideoCall(roomId)
            onComplete?.invoke(result)
        }
    }

    /**
     * Login Matrix con homeserver personalizado
     */
    fun loginMatrixWithServer(
        userId: String,
        password: String,
        homeserverUrl: String,
        onComplete: ((Result<Unit>) -> Unit)? = null
    ) {
        checkInitialized()
        val matrix = matrixManager ?: run {
            onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized")))
            return
        }

        internalScope.launch {
            val result = matrix.login(userId, password, homeserverOverride = homeserverUrl)
            if (result.isSuccess) {
                val accessToken = matrix.getAccessToken()
                if (accessToken != null) {
                    livekitCallManager?.setMatrixAccessToken(accessToken)
                }
            }
            onComplete?.invoke(result)
        }
    }

    /**
     * Login a Matrix con un access token ya emitido (sin password). Pensado para
     * el flujo SSO/backoffice: la app intercambia su sesión de cookies por
     * credenciales de Matrix (POST /api/protected/v1/auth → accessToken/refreshToken/userId)
     * y aquí solo se levanta el cliente con ese token. [homeserverUrl] suele ser
     * el origen del backoffice, que proxya `/_matrix/...`.
     */
    fun loginMatrixWithToken(
        userId: String,
        accessToken: String,
        refreshToken: String? = null,
        homeserverUrl: String? = null,
        deviceId: String? = null,
        onComplete: ((Result<Unit>) -> Unit)? = null
    ) {
        checkInitialized()
        val matrix = matrixManager ?: run {
            onComplete?.invoke(Result.failure(SipLibraryException("Matrix not initialized")))
            return
        }

        internalScope.launch {
            val result = matrix.loginWithToken(userId, accessToken, refreshToken, homeserverUrl, deviceId)
            if (result.isSuccess) {
                val token = matrix.getAccessToken()
                if (token != null) {
                    livekitCallManager?.setMatrixAccessToken(token)
                }
            }
            onComplete?.invoke(result)
        }
    }

    /**
     * Variante suspendida de [loginMatrixWithToken].
     */
    suspend fun loginMatrixWithTokenSuspend(
        userId: String,
        accessToken: String,
        refreshToken: String? = null,
        homeserverUrl: String? = null,
        deviceId: String? = null,
    ): Result<Unit> = suspendCancellableCoroutine { cont ->
        loginMatrixWithToken(userId, accessToken, refreshToken, homeserverUrl, deviceId) { result ->
            cont.resume(result) {}
        }
    }

    ////////WEBSOCKET STATE//////

    /**
     * Obtener estado de conexion WebSocket como Flow observable
     */
    fun getWebSocketConnectionStateFlow(): StateFlow<com.eddyslarez.kmpsiprtc.core.WebSocketConnectionState>? {
        checkInitialized()
        return sipCoreManager?.sharedWebSocketManager?.connectionState
    }

    /**
     * Configurar listener de eventos de conexion WebSocket
     */
    fun setConnectionEventListener(listener: com.eddyslarez.kmpsiprtc.core.SharedWebSocketManager.ConnectionEventListener?) {
        checkInitialized()
        sipCoreManager?.sharedWebSocketManager?.setConnectionEventListener(listener)
    }

    /**
     * Obtener estado de salud del WebSocket
     */
    fun isWebSocketHealthy(): Boolean {
        return sipCoreManager?.sharedWebSocketManager?.isWebSocketHealthy() ?: false
    }

    /**
     * Forzar reconexion del WebSocket
     */
    fun forceWebSocketReconnect() {
        checkInitialized()
        sipCoreManager?.sharedWebSocketManager?.forceReconnect()
    }

    // === CLASES DE EXCEPCIÓN ===

    /**
     * Excepción específica de la biblioteca SIP
     */
    class SipLibraryException(message: String, cause: Throwable? = null) :
        Exception(message, cause)

    // ==================== PHASE 2: UNIFIED API ====================

    /**
     * Observa TODOS los eventos SIP como un único Flow tipado.
     * Reemplaza la necesidad de registrar múltiples listeners separados.
     *
     * ```kotlin
     * sdk.observeEvents().collect { event ->
     *     when (event) {
     *         is SipEvent.Call.Incoming -> showIncomingUI(event.callerNumber)
     *         is SipEvent.Call.Ended -> dismissCallUI()
     *         is SipEvent.Registration.StateChanged -> updateRegUI(event.state)
     *         else -> {}
     *     }
     * }
     * ```
     */
    fun observeEvents(): Flow<SipEvent> = _eventFlow.asSharedFlow()

    /**
     * Emite un evento al flow unificado (uso interno)
     */
    internal fun emitEvent(event: SipEvent) {
        _eventFlow.tryEmit(event)
    }

    /**
     * Realiza una llamada a un destino tipado.
     * Retorna Result con éxito/fallo tipado.
     *
     * ```kotlin
     * val result = sdk.call(CallTarget.Phone("123456789"))
     * result.onSuccess { log("Call initiated") }
     * result.onFailure { error -> showError(error.message) }
     * ```
     */
    fun call(target: CallTarget): Result<Unit> {
        if (!isInitialized) {
            return Result.failure(SipLibraryException("Library not initialized"))
        }

        return try {
            when (target) {
                is CallTarget.Phone -> {
                    makeCall(target.number)
                    Result.success(Unit)
                }
                is CallTarget.SipAddress -> {
                    makeCall(target.uri)
                    Result.success(Unit)
                }
                is CallTarget.MatrixRoom -> {
                    internalScope.launch { matrixManager?.startVoiceCall(target.roomId) }
                    Result.success(Unit)
                }
            }
        } catch (e: Exception) {
            Result.failure(SipLibraryException("Call failed: ${e.message}", e))
        }
    }

    /**
     * Acepta una llamada por handle tipado
     */
    fun acceptCall(handle: CallHandle) {
        acceptCallById(handle.callId)
    }

    /**
     * Finaliza una llamada por handle tipado
     */
    fun endCall(handle: CallHandle) {
        endCallById(handle.callId)
    }

    /**
     * Pone en espera una llamada por handle tipado
     */
    fun holdCall(handle: CallHandle) {
        holdCallById(handle.callId)
    }

    /**
     * Resume una llamada por handle tipado
     */
    fun resumeCall(handle: CallHandle) {
        resumeCallById(handle.callId)
    }

    /**
     * Declina una llamada por handle tipado
     */
    fun declineCall(handle: CallHandle) {
        declineCallById(handle.callId)
    }

    // ==================== STREAMING DE AUDIO EN TIEMPO REAL ====================

    /**
     * Configura un listener para recibir audio PCM crudo en tiempo real.
     * Permite enviar audio de la llamada a un servidor externo (ej: traducción IA).
     * @param listener Listener que recibirá los datos, o null para desregistrar
     */
    fun setAudioStreamListener(listener: AudioStreamListener?) {
        sipCoreManager?.setAudioStreamListener(listener)
    }

    /**
     * Inicia el streaming de audio en tiempo real para una llamada activa.
     * Independiente del sistema de grabación a archivo.
     * @param callId Identificador único de la llamada
     */
    fun startAudioStreaming(callId: String) {
        sipCoreManager?.startAudioStreaming(callId)
    }

    /**
     * Detiene el streaming de audio en tiempo real.
     */
    fun stopAudioStreaming() {
        sipCoreManager?.stopAudioStreaming()
    }

    /**
     * Verifica si el streaming de audio está activo.
     * @return true si el streaming está en curso
     */
    fun isAudioStreaming(): Boolean {
        return sipCoreManager?.isAudioStreaming() ?: false
    }

    fun setRemoteAudioEnabled(enabled: Boolean) {
        sipCoreManager?.setRemoteAudioEnabled(enabled)
    }

    fun isRemoteAudioEnabled(): Boolean {
        return sipCoreManager?.isRemoteAudioEnabled() ?: true
    }

    // ==================== INYECCIÓN DE AUDIO PARA TRADUCCIÓN ====================

    /**
     * Habilitar/deshabilitar el audio local (micrófono) que se envía al peer remoto.
     * Cuando se deshabilita, el micrófono se silencia en WebRTC y el audio traducido
     * puede inyectarse via injectLocalAudio().
     * @param enabled true para habilitar el micrófono original, false para silenciarlo
     */
    fun setLocalAudioEnabled(enabled: Boolean) {
        sipCoreManager?.setLocalAudioEnabled(enabled)
    }

    /**
     * Verifica si el audio local (micrófono) está habilitado.
     * @return true si el micrófono original está activo
     */
    fun isLocalAudioEnabled(): Boolean {
        return sipCoreManager?.isLocalAudioEnabled() ?: true
    }

    /**
     * Inyecta audio PCM traducido que se enviará al peer remoto en lugar del micrófono.
     * Solo funciona cuando setLocalAudioEnabled(false) ha sido llamado previamente.
     * El audio se resamples automáticamente a 48kHz si es necesario.
     *
     * @param pcmData Datos PCM crudos (16-bit signed, little-endian)
     * @param sampleRate Tasa de muestreo del audio (ej: 24000 para audio de OpenAI Realtime API)
     * @param channels Número de canales (default 1 = mono)
     * @param bitsPerSample Bits por muestra (default 16)
     */
    fun injectLocalAudio(pcmData: ByteArray, sampleRate: Int, channels: Int = 1, bitsPerSample: Int = 16) {
        sipCoreManager?.injectLocalAudio(pcmData, sampleRate, channels, bitsPerSample)
    }

    /**
     * Inyecta audio PCM traducido para reproducción local (speaker/auricular).
     * Solo funciona cuando setRemoteAudioEnabled(false) ha sido llamado previamente.
     * Este audio reemplaza la voz original del interlocutor remoto con la traducción.
     *
     * @param pcmData Datos PCM crudos (16-bit signed, little-endian)
     * @param sampleRate Tasa de muestreo del audio (ej: 24000 para audio de OpenAI Realtime API)
     * @param channels Número de canales (default 1 = mono)
     * @param bitsPerSample Bits por muestra (default 16)
     */
    fun injectRemoteAudio(pcmData: ByteArray, sampleRate: Int, channels: Int = 1, bitsPerSample: Int = 16) {
        sipCoreManager?.injectRemoteAudio(pcmData, sampleRate, channels, bitsPerSample)
    }

    // ==================== PERSISTENCIA DE LOGS A ARCHIVO ====================

    /**
     * Habilita o deshabilita la persistencia de logs internos (SIP/WebRTC) a archivo
     * en disco con rotación automática (1 MB por archivo, máximo 3 rotados).
     *
     * Cuando está habilitada, todos los logs que pasen por el [com.eddyslarez.kmpsiprtc.platform.LibraryLogBridge]
     * se escribirán al directorio `baseDir` en archivos `sip_log_current.txt` y
     * `sip_log_<epochMs>.txt`.
     *
     * @param enabled true para activar la persistencia, false para desactivarla.
     * @param baseDir Directorio donde escribir los logs. La app es responsable de
     *                pasar una ruta escribible (filesDir/sip_logs en Android,
     *                Documents/sip_logs en iOS, tmpDir/sip_logs en Desktop).
     */
    fun setLogFileEnabled(enabled: Boolean, baseDir: String) {
        com.eddyslarez.kmpsiprtc.platform.LibraryLogBridge.persister = if (enabled) {
            com.eddyslarez.kmpsiprtc.platform.LogFilePersister(baseDir)
        } else {
            null
        }
    }

    /**
     * Devuelve la lista de rutas absolutas de los archivos de log persistidos
     * (current + rotados), ordenados de más antiguo a más reciente.
     *
     * @return lista de rutas; vacía si la persistencia no está activa.
     */
    fun getLogFiles(): List<String> {
        return com.eddyslarez.kmpsiprtc.platform.LibraryLogBridge.persister?.getLogFiles() ?: emptyList()
    }

    /**
     * Borra todos los archivos de log persistidos. La persistencia sigue activa
     * (si lo estaba) y reabrirá un `sip_log_current.txt` nuevo al próximo log.
     */
    fun clearLogFiles() {
        com.eddyslarez.kmpsiprtc.platform.LibraryLogBridge.persister?.clearLogs()
    }
}

// === EXTENSIONES Y WRAPPERS ===

/**
 * Convierte una IncomingCallInfo (limitada a datos del INVITE) en un CallInfo unificado.
 * Útil cuando la app necesita un solo tipo Call para sistemas como Android TelecomManager
 * o CXCallProvider en iOS, en vez de combinar manualmente IncomingCallInfo + CallInfo.
 *
 * @param localAccount Cuenta local que recibe la llamada (típicamente username@domain del SIP).
 *                     Si se omite, se usa el targetAccount del IncomingCallInfo.
 */
fun KmpSipRtc.IncomingCallInfo.toCallInfo(localAccount: String = this.targetAccount): KmpSipRtc.CallInfo {
    return KmpSipRtc.CallInfo(
        callId = this.callId,
        phoneNumber = this.callerNumber,
        displayName = this.callerName,
        direction = KmpSipRtc.CallDirection.INCOMING,
        startTime = this.timestamp,
        duration = 0,
        isOnHold = false,
        isMuted = false,
        localAccount = localAccount,
        codec = null,
        state = null,
        isCurrentCall = false
    )
}

/**
 * Wrapper para MutableStateFlow (compatibilidad)
 */
private class mutableStateOf<T>(initialValue: T) {
    private val _flow = MutableStateFlow(initialValue)

    var value: T
        get() = _flow.value
        set(value) {
            _flow.value = value
        }
}
