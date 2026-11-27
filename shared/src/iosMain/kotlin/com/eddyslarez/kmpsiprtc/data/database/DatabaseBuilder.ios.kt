@file:OptIn(ExperimentalForeignApi::class)

package com.eddyslarez.kmpsiprtc.data.database

import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSUserDomainMask

actual fun getDatabaseBuilder(): RoomDatabase.Builder<SipDatabase> {
    val suffix = DatabaseConfig.brandSuffix
    val dbFilePath = documentDirectory() + "/sip$suffix.db"
    return Room.databaseBuilder<SipDatabase>(name = dbFilePath).guardedSipDatabase(dbFilePath, iosDatabaseFiles)
}

private val iosDatabaseFiles = DatabaseFiles(
    exists = { NSFileManager.defaultManager.fileExistsAtPath(it) },
    move = { from, to -> NSFileManager.defaultManager.moveItemAtPath(from, toPath = to, error = null) },
    copy = { from, to -> NSFileManager.defaultManager.copyItemAtPath(from, toPath = to, error = null) },
)

private fun documentDirectory(): String {
    val documentDirectory = NSFileManager.defaultManager.URLForDirectory(
        directory = NSDocumentDirectory,
        inDomain = NSUserDomainMask,
        appropriateForURL = null,
        create = false,
        error = null
    )
    return requireNotNull(documentDirectory?.path)
}
