package com.eddyslarez.kmpsiprtc.data.database

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import com.eddyslarez.kmpsiprtc.platform.AndroidContext
import java.io.File


actual fun getDatabaseBuilder(): RoomDatabase.Builder<SipDatabase> {
    val context: Context = AndroidContext.get()
    val suffix = DatabaseConfig.brandSuffix
    val dbName = "sip$suffix.db"

    return Room.databaseBuilder(
        context.applicationContext,
        SipDatabase::class.java,
        dbName
    ).guardedSipDatabase(context.applicationContext.getDatabasePath(dbName).absolutePath, androidDatabaseFiles)
}

private val androidDatabaseFiles = DatabaseFiles(
    exists = { File(it).exists() },
    move = { from, to -> File(from).renameTo(File(to)) },
    copy = { from, to -> runCatching { File(from).copyTo(File(to), overwrite = false) }.isSuccess },
)

