package com.eddyslarez.kmpsiprtc.data.database

import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.eddyslarez.kmpsiprtc.platform.log

internal const val SIP_DATABASE_VERSION = 2

/**
 * Migraciones de la base de la librería, con la versión 2 como base (sus esquemas están en `shared/schemas`).
 * Al subir la versión se añade aquí la migración desde la anterior.
 */
internal val SIP_DATABASE_MIGRATIONS: List<Migration> = emptyList()

private const val TAG = "SipDatabase"
private val SQLITE_COMPANION_SUFFIXES = listOf("-wal", "-shm", "-journal")

internal sealed interface StoredDatabaseDecision {
    data object Open : StoredDatabaseDecision
    data class SetAside(val storedVersion: Int) : StoredDatabaseDecision
}

internal enum class DatabaseFileState {
    /** No hay base, es de esta versión o Room sabe migrarla. */
    READY,

    /** Era de una versión sin migración: se renombró a `.bak-<versión>` y Room crea una nueva. */
    SET_ASIDE,

    /** No se pudo renombrar pero sí copiar: la copia guarda los datos y Room puede rehacer la original. */
    COPIED,

    /** No se pudo apartar: se deja como está y Room fallará al abrirla en vez de borrarla. */
    UNTOUCHED,
}

internal class DatabaseFiles(
    val exists: (path: String) -> Boolean,
    val move: (from: String, to: String) -> Boolean,
    val copy: (from: String, to: String) -> Boolean,
)

internal fun decideStoredDatabase(
    storedVersion: Int?,
    currentVersion: Int,
    migrations: Collection<Pair<Int, Int>>,
): StoredDatabaseDecision = when {
    storedVersion == null || storedVersion <= 0 || storedVersion == currentVersion -> StoredDatabaseDecision.Open
    migrationPathExists(storedVersion, currentVersion, migrations) -> StoredDatabaseDecision.Open
    else -> StoredDatabaseDecision.SetAside(storedVersion)
}

/** El mismo recorrido que hace Room (`MigrationContainer.findMigrationPath`): voraz, el salto más largo primero. */
internal fun migrationPathExists(from: Int, to: Int, migrations: Collection<Pair<Int, Int>>): Boolean {
    if (from == to) return true
    val upgrade = to > from
    var current = from
    while (if (upgrade) current < to else current > to) {
        val targets = migrations.filter { it.first == current }.map { it.second }
        val next = if (upgrade) {
            targets.filter { it in (current + 1)..to }.maxOrNull()
        } else {
            targets.filter { it in to until current }.minOrNull()
        } ?: return false
        current = next
    }
    return true
}

internal fun backupPathFor(path: String, storedVersion: Int, exists: (String) -> Boolean): String {
    val base = "$path.bak-$storedVersion"
    if (SQLITE_COMPANION_SUFFIXES.none { exists(base + it) } && !exists(base)) return base
    var attempt = 2
    while (exists("$base-$attempt") || SQLITE_COMPANION_SUFFIXES.any { exists("$base-$attempt$it") }) attempt++
    return "$base-$attempt"
}

/**
 * Antes de que Room abra la base: si es de una versión a la que no lleva ninguna migración (o de una versión más
 * nueva), se aparta con sus `-wal`/`-shm` en vez de dejar que se borre. La versión se lee con `PRAGMA
 * user_version`, que es donde Room la guarda.
 */
internal fun guardDatabaseFile(
    path: String,
    currentVersion: Int,
    migrations: Collection<Pair<Int, Int>>,
    files: DatabaseFiles,
    readVersion: (String) -> Int? = ::readSqliteUserVersion,
    checkpoint: (String) -> Unit = ::checkpointSqliteWal,
): DatabaseFileState {
    if (!files.exists(path)) return DatabaseFileState.READY
    val decision = decideStoredDatabase(readVersion(path), currentVersion, migrations)
    if (decision !is StoredDatabaseDecision.SetAside) return DatabaseFileState.READY

    runCatching { checkpoint(path) }
    val backup = backupPathFor(path, decision.storedVersion, files.exists)
    val name = fileNameOf(path)
    val backupName = fileNameOf(backup)
    val companions = SQLITE_COMPANION_SUFFIXES.filter { files.exists(path + it) }

    if (files.move(path, backup)) {
        companions.forEach { suffix -> files.move(path + suffix, backup + suffix) }
        log.w(tag = TAG) {
            "$name es de la versión ${decision.storedVersion} y no hay migración a $currentVersion: apartada como $backupName"
        }
        return DatabaseFileState.SET_ASIDE
    }
    val copied = files.copy(path, backup) && companions.all { suffix -> files.copy(path + suffix, backup + suffix) }
    if (copied) {
        log.w(tag = TAG) {
            "$name es de la versión ${decision.storedVersion} y no hay migración a $currentVersion: no se pudo " +
                "renombrar, copiada como $backupName y se rehace"
        }
        return DatabaseFileState.COPIED
    }
    log.e(tag = TAG) {
        "$name es de la versión ${decision.storedVersion} sin migración a $currentVersion y no se pudo apartar: se deja intacta"
    }
    return DatabaseFileState.UNTOUCHED
}

/** Prepara el archivo de la base de la librería; si la base vieja quedó copiada, Room puede rehacer la original. */
internal fun RoomDatabase.Builder<SipDatabase>.guardedSipDatabase(
    path: String,
    files: DatabaseFiles,
): RoomDatabase.Builder<SipDatabase> {
    val state = guardDatabaseFile(
        path = path,
        currentVersion = SIP_DATABASE_VERSION,
        migrations = SIP_DATABASE_MIGRATIONS.map { it.startVersion to it.endVersion },
        files = files,
    )
    return if (state == DatabaseFileState.COPIED) fallbackToDestructiveMigration(dropAllTables = true) else this
}

internal fun readSqliteUserVersion(path: String): Int? = try {
    val connection = BundledSQLiteDriver().open(path)
    try {
        val statement = connection.prepare("PRAGMA user_version")
        try {
            if (statement.step()) statement.getLong(0).toInt() else null
        } finally {
            statement.close()
        }
    } finally {
        connection.close()
    }
} catch (e: Exception) {
    log.w(tag = TAG) { "No se pudo leer la versión de ${fileNameOf(path)} (${e::class.simpleName}): la abre Room" }
    null
}

internal fun checkpointSqliteWal(path: String) {
    val connection = BundledSQLiteDriver().open(path)
    try {
        val statement = connection.prepare("PRAGMA wal_checkpoint(TRUNCATE)")
        try {
            statement.step()
        } finally {
            statement.close()
        }
    } finally {
        connection.close()
    }
}

private fun fileNameOf(path: String): String = path.substringAfterLast('/').substringAfterLast('\\')
