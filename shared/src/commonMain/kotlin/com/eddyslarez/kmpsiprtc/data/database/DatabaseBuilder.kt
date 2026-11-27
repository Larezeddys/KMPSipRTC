package com.eddyslarez.kmpsiprtc.data.database



import androidx.room.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

/**
 * Construye la instancia de SipDatabase con la configuración común. Sin borrado destructivo: una base de una
 * versión sin migración ya la apartó `getDatabaseBuilder` antes de llegar aquí.
 */
fun buildSipDatabase(
    builder: RoomDatabase.Builder<SipDatabase>
): SipDatabase {
    return builder
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .addMigrations(*SIP_DATABASE_MIGRATIONS.toTypedArray())
        .build()
}

/**
 * Builder de cada plataforma, con el archivo ya revisado por [guardedSipDatabase].
 */
expect fun getDatabaseBuilder(): RoomDatabase.Builder<SipDatabase>