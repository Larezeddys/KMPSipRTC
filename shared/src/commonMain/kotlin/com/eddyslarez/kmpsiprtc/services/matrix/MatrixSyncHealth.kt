package com.eddyslarez.kmpsiprtc.services.matrix

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.folivo.trixnity.clientserverapi.client.SyncState

/**
 * Estado del cliente Matrix tal como lo ve la librería: lo usa la app para pintar la conexión sin
 * mentir y para el diagnóstico que el usuario puede copiar. Las horas son epoch en milisegundos.
 */
data class MatrixSyncDiagnostics(
    val hasClient: Boolean = false,
    val wantSync: Boolean = false,
    val syncState: String? = null,
    val loginState: String? = null,
    val initialSyncDone: Boolean = false,
    val userId: String? = null,
    val deviceId: String? = null,
    val homeserver: String? = null,
    val storePath: String? = null,
    val storeMode: String? = null,
    val clientCreatedAtMs: Long? = null,
    val lastSyncRequestAtMs: Long? = null,
    /** Cabeceras de la última respuesta de `/sync`: el servidor ya contestó y se descarga o se procesa. */
    val lastSyncHeadersAtMs: Long? = null,
    val lastSyncResponseAtMs: Long? = null,
    val syncResponses: Long = 0,
    val lastSyncFailure: String? = null,
    val lastSyncFailureAtMs: Long? = null,
    val lastHttpFailure: String? = null,
    val lastHttpFailureAtMs: Long? = null,
    val lastLoginFailure: String? = null,
    val lastLoginFailureAtMs: Long? = null,
    val syncRestarts: Int = 0,
    val clientRecreations: Int = 0,
    val lastRecovery: String? = null,
    val lastRecoveryAtMs: Long? = null,
    val joinedRooms: Int = 0,
    val invitedRooms: Int = 0,
    val backfilledRooms: Int = 0,
)

/** Qué hace el vigilante cuando el sync no avanza. */
internal enum class MatrixSyncRecovery { RESTART_SYNC, RECREATE_CLIENT }

/**
 * Reglas del vigilante del sync. Trixnity reintenta solo los errores de una petición, pero no sale de
 * una petición colgada en una conexión TCP muerta (tras suspender el equipo o cambiar de red) ni
 * de un bucle detenido: eso lo detecta este vigilante por tiempo sin respuesta de `/sync`.
 */
internal object MatrixSyncPolicy {
    const val TICK_MS = 5_000L

    /** Un tick que llega con este retraso extra significa que el equipo estuvo suspendido. */
    const val WAKE_GAP_MS = 25_000L

    /** Con el long-poll de 30 s, una respuesta más vieja que esto ya no permite decir «conectado». */
    const val FRESH_MS = 45_000L

    /** Plazo de la petición de Trixnity (30 s de long-poll + 10 s) con margen. */
    const val STALL_MS = 75_000L

    /** El primer sync va sin long-poll y Trixnity le da 5 minutos. */
    const val INITIAL_SYNC_STALL_MS = 6 * 60_000L

    const val STOPPED_GRACE_MS = 10_000L

    /** Cada cuántos reinicios sin éxito se rehace el cliente entero. */
    const val RESTARTS_PER_RECREATION = 3

    private val BACKOFF_MS = longArrayOf(0L, 5_000L, 10_000L, 20_000L, 40_000L, 60_000L, 120_000L)

    const val SESSION_REVOKED_MESSAGE = "M_UNKNOWN_TOKEN: the server ended the Matrix session"

    /** Espera mínima desde la recuperación anterior; [attempt] empieza en 1 y nunca se agota. */
    fun backoffMs(attempt: Int): Long = BACKOFF_MS[(attempt - 1).coerceIn(0, BACKOFF_MS.lastIndex)]

    fun isStalled(syncState: SyncState, lastProgressAtMs: Long, nowMs: Long): Boolean {
        val idle = nowMs - lastProgressAtMs
        return when (syncState) {
            SyncState.STOPPED -> idle > STOPPED_GRACE_MS
            SyncState.INITIAL_SYNC -> idle > INITIAL_SYNC_STALL_MS
            else -> idle > STALL_MS
        }
    }

    fun recoveryFor(attempt: Int, canRecreate: Boolean): MatrixSyncRecovery =
        if (canRecreate && attempt > 0 && attempt % (RESTARTS_PER_RECREATION + 1) == 0) {
            MatrixSyncRecovery.RECREATE_CLIENT
        } else {
            MatrixSyncRecovery.RESTART_SYNC
        }

    fun isWake(previousTickAtMs: Long, nowMs: Long): Boolean = nowMs - previousTickAtMs > TICK_MS + WAKE_GAP_MS

    /**
     * «Conectado» solo con una respuesta de `/sync` reciente: STARTED, ERROR o TIMEOUT sin respuesta
     * fresca son una reconexión en curso, y RUNNING sin respuesta en el plazo de la petición es una
     * petición colgada.
     */
    fun connectionState(
        syncState: SyncState,
        loggedOut: Boolean,
        wantSync: Boolean,
        lastSyncResponseAtMs: Long?,
        nowMs: Long,
    ): MatrixConnectionState {
        if (loggedOut) return MatrixConnectionState.Error(SESSION_REVOKED_MESSAGE)
        val age = lastSyncResponseAtMs?.let { nowMs - it }
        return when (syncState) {
            SyncState.RUNNING ->
                if (age == null || age <= STALL_MS) MatrixConnectionState.Connected else MatrixConnectionState.Connecting
            SyncState.STOPPED ->
                if (wantSync) MatrixConnectionState.Connecting else MatrixConnectionState.Disconnected
            else ->
                if (age != null && age <= FRESH_MS) MatrixConnectionState.Connected else MatrixConnectionState.Connecting
        }
    }
}

internal class MatrixSyncHealthRecorder(private val clock: () -> Long) {
    private val _state = MutableStateFlow(MatrixSyncDiagnostics())
    val state: StateFlow<MatrixSyncDiagnostics> = _state.asStateFlow()

    fun update(transform: (MatrixSyncDiagnostics) -> MatrixSyncDiagnostics) = _state.update(transform)

    fun syncRequested() = update { it.copy(lastSyncRequestAtMs = clock()) }

    fun syncHeadersReceived() = update { it.copy(lastSyncHeadersAtMs = clock()) }

    fun syncResponded() = update { it.copy(lastSyncResponseAtMs = clock(), syncResponses = it.syncResponses + 1) }

    fun httpFailed(description: String) = update { it.copy(lastHttpFailure = description, lastHttpFailureAtMs = clock()) }

    fun syncFailed(description: String) = update { it.copy(lastSyncFailure = description, lastSyncFailureAtMs = clock()) }

    fun loginFailed(error: Throwable) =
        update { it.copy(lastLoginFailure = describeMatrixFailure(error), lastLoginFailureAtMs = clock()) }

    fun loginFailed(description: String) =
        update { it.copy(lastLoginFailure = description, lastLoginFailureAtMs = clock()) }

    fun recovered(reason: String, recreated: Boolean) = update {
        it.copy(
            syncRestarts = if (recreated) it.syncRestarts else it.syncRestarts + 1,
            clientRecreations = if (recreated) it.clientRecreations + 1 else it.clientRecreations,
            lastRecovery = reason,
            lastRecoveryAtMs = clock(),
        )
    }
}

/** Fallos del almacén de Trixnity que se pueden sortear sin cerrar la sesión. */
internal enum class MatrixStoreProblem {
    /** Base corrupta o con migración imposible: se aparta y se crea otra. */
    DAMAGED,

    /** Bloqueada por otro proceso, sin permisos o sin SQLite nativo: se usa memoria. */
    UNAVAILABLE,
}

private val NATIVE_LOAD_ERRORS = setOf("UnsatisfiedLinkError", "NoClassDefFoundError", "ExceptionInInitializerError")
private val STORE_UNAVAILABLE_MARKERS = listOf(
    "database is locked", "database table is locked", "sqlite_busy", "sqlite_locked",
    "unable to open database", "sqlite_cantopen", "readonly database", "sqlite_readonly",
)
private val STORE_DAMAGE_MARKERS = listOf(
    "malformed", "not a database", "sqlite_corrupt", "sqlite_notadb", "disk image",
    "migration", "cannot verify the data integrity", "no such table", "no such column",
)

internal fun matrixStoreProblem(error: Throwable): MatrixStoreProblem? {
    val chain = generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.take(8).toList()
    val text = chain.joinToString(" ") { "${it::class.simpleName} ${it.message.orEmpty()}" }.lowercase()
    return when {
        chain.any { it::class.simpleName in NATIVE_LOAD_ERRORS } && "sqlite" in text -> MatrixStoreProblem.UNAVAILABLE
        STORE_UNAVAILABLE_MARKERS.any { it in text } -> MatrixStoreProblem.UNAVAILABLE
        STORE_DAMAGE_MARKERS.any { it in text } -> MatrixStoreProblem.DAMAGED
        else -> null
    }
}

private val ACCESS_TOKEN_QUERY = Regex("(access_token=)[^&\\s\"]+")
private val BEARER_TOKEN = Regex("(Bearer\\s+)[A-Za-z0-9._~+/=-]+")

/** Clase y mensaje con su cadena de causas, sin tokens: basta para saber por qué no conecta. */
fun describeMatrixFailure(error: Throwable, maxDepth: Int = 4): String {
    val parts = mutableListOf<String>()
    var current: Throwable? = error
    while (current != null && parts.size < maxDepth) {
        val name = current::class.simpleName ?: "Throwable"
        val message = current.message?.take(300)?.let(::redactMatrixSecrets)
        parts += if (message.isNullOrBlank()) name else "$name: $message"
        val next = current.cause
        current = if (next === current) null else next
    }
    return parts.joinToString(" <- ")
}

fun redactMatrixSecrets(text: String): String =
    text.replace(ACCESS_TOKEN_QUERY, "$1***").replace(BEARER_TOKEN, "$1***")

/**
 * Cuerpo de un 401 `M_UNKNOWN_TOKEN` marcado como `soft_logout` para que Trixnity pare el sync sin borrar el
 * almacén (ver `SoftLogoutOnRevokedToken` en `MatrixManager.kt`); nulo si no hay que tocarlo.
 */
internal fun softLogoutErrorBody(body: String): String? {
    val error = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
    val hardLogout = runCatching {
        error["errcode"]?.jsonPrimitive?.contentOrNull == "M_UNKNOWN_TOKEN" &&
            error["soft_logout"]?.jsonPrimitive?.booleanOrNull != true
    }.getOrDefault(false)
    if (!hardLogout) return null
    return JsonObject(error + ("soft_logout" to JsonPrimitive(true))).toString()
}
