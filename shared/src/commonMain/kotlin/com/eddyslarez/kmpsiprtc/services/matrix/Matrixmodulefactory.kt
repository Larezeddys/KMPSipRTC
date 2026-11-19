package com.eddyslarez.kmpsiprtc.services.matrix

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.eddyslarez.kmpsiprtc.platform.log
import net.folivo.trixnity.client.media.createInMemoryMediaStoreModule
import net.folivo.trixnity.client.media.okio.createOkioMediaStoreModule
import net.folivo.trixnity.client.store.repository.createInMemoryRepositoriesModule
import net.folivo.trixnity.client.store.repository.room.createRoomRepositoriesModule
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.SYSTEM
import org.koin.core.module.Module

/**
 * Factory para crear los módulos requeridos por MatrixClient.
 *
 * Estado actual de persistencia:
 *  - **Media cache (Okio)** → ACTIVADO si el basePath es válido. Las imágenes
 *    y archivos descargados se persisten en disco — sobreviven a un restart.
 *  - **Repositorios (Room KMP)** → ACTIVADO. La sesión Matrix sobrevive a
 *    un restart de la app: `next_batch` del sync, account, rooms, eventos,
 *    timeline, etc. quedan en `$basePath/trixnity.db`.
 *
 * Ambos módulos hacen fallback gracioso a in-memory si su inicialización
 * falla (path inválido, permisos, mismatch de API), de forma que la app
 * sigue siendo usable aunque la persistencia tenga algún problema.
 */
object MatrixModuleFactory {
    private const val TAG = "MatrixModuleFactory"
    private const val DATABASE_FILE = "trixnity.db"
    private val DATABASE_COMPANIONS = listOf("", "-wal", "-shm", "-journal")

    /** Cómo quedó el último almacén creado (persistente o en memoria y por qué), para el diagnóstico. */
    @kotlin.concurrent.Volatile
    var lastStoreMode: String = "none"
        private set

    internal fun markInMemory(reason: String) {
        lastStoreMode = "in-memory ($reason)"
    }

    /**
     * Aparta la base de Trixnity dañada (`trixnity.db*` → `*.broken-<hora>`) para crear una limpia con
     * la misma sesión; la media descargada se conserva. Devuelve si quedó algo apartado.
     */
    @OptIn(kotlin.time.ExperimentalTime::class)
    fun quarantinePersistentStore(basePath: String): Boolean {
        val stamp = kotlin.time.Clock.System.now().toEpochMilliseconds()
        var moved = false
        DATABASE_COMPANIONS.forEach { suffix ->
            val source = "$basePath/$DATABASE_FILE$suffix".toPath()
            if (!FileSystem.SYSTEM.exists(source)) return@forEach
            runCatching {
                FileSystem.SYSTEM.atomicMove(source, "$basePath/$DATABASE_FILE$suffix.broken-$stamp".toPath())
                moved = true
            }.onFailure { log.w(TAG) { "No se pudo apartar $DATABASE_FILE$suffix: ${it.message}" } }
        }
        return moved
    }

    /**
     * Módulos in-memory (todo se pierde al cerrar la app).
     * Útil para tests o cuando no se quiere ensuciar disco.
     */
    fun createInMemoryModules(): Pair<Module, Module> {
        log.d(TAG) { "Creating in-memory Matrix modules" }
        if (!lastStoreMode.startsWith("in-memory")) lastStoreMode = "in-memory"
        return Pair(
            createInMemoryRepositoriesModule(),
            createInMemoryMediaStoreModule()
        )
    }

    /** Borra credenciales de Matrix guardadas por versiones antiguas, sin borrar el cache de chats. */
    suspend fun clearPersistedAccountCredentials(basePath: String) {
        val database = matrixRoomDatabaseBuilder(basePath)
            .setDriver(BundledSQLiteDriver())
            .build()
        try {
            database.account().deleteAll()
        } finally {
            database.close()
        }
    }

    /**
     * Módulos persistentes (Room KMP para state + Okio para media).
     *
     * Cada módulo tiene su propio try/catch con fallback a in-memory
     * — si Room falla pero Okio anda, la media persiste igual; y viceversa.
     */
    fun createPersistentModules(basePath: String): Pair<Module, Module> {
        log.d(TAG) { "Creating persistent Matrix modules at: $basePath" }

        val repositories = try {
            val builder = matrixRoomDatabaseBuilder(basePath)
                .setDriver(BundledSQLiteDriver())
            val mod = createRoomRepositoriesModule(databaseBuilder = builder)
            log.d(TAG) { "Trixnity Room repositories enabled at: $basePath/trixnity.db" }
            lastStoreMode = "persistent"
            mod
        } catch (t: Throwable) {
            log.w(TAG) { "Room repositories init failed (${t.message}), falling back to in-memory" }
            markInMemory(describeMatrixFailure(t))
            createInMemoryRepositoriesModule()
        }

        val media = try {
            val mediaPath = "$basePath/media".toPath()
            FileSystem.SYSTEM.createDirectories(mediaPath)
            val mod = createOkioMediaStoreModule(
                basePath = mediaPath,
                fileSystem = FileSystem.SYSTEM,
            )
            log.d(TAG) { "Okio media store enabled at: $mediaPath" }
            mod
        } catch (t: Throwable) {
            log.w(TAG) { "Okio media store init failed (${t.message}), falling back to in-memory" }
            createInMemoryMediaStoreModule()
        }

        return Pair(repositories, media)
    }
}
