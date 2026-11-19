package com.eddyslarez.kmpsiprtc.data.database

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DatabaseFileGuardSqliteTest {
    private val dir: File = Files.createTempDirectory("sip-db-guard").toFile()
    private val db = File(dir, "sip_mcn.db")
    private val files = DatabaseFiles(
        exists = { File(it).exists() },
        move = { from, to -> File(from).renameTo(File(to)) },
        copy = { from, to -> runCatching { File(from).copyTo(File(to)) }.isSuccess },
    )

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun createDatabase(version: Int) {
        val connection = BundledSQLiteDriver().open(db.absolutePath)
        try {
            listOf("PRAGMA journal_mode = WAL", "CREATE TABLE sip_accounts(id TEXT PRIMARY KEY)", "PRAGMA user_version = $version")
                .forEach { sql ->
                    val statement = connection.prepare(sql)
                    try {
                        statement.step()
                    } finally {
                        statement.close()
                    }
                }
        } finally {
            connection.close()
        }
    }

    @Test
    fun laVersionActualNoSeToca() {
        createDatabase(SIP_DATABASE_VERSION)
        assertEquals(DatabaseFileState.READY, guardDatabaseFile(db.absolutePath, SIP_DATABASE_VERSION, emptyList(), files))
        assertTrue(db.exists())
    }

    @Test
    fun laVersion1SeApartaConSusDatos() {
        createDatabase(1)
        assertEquals(DatabaseFileState.SET_ASIDE, guardDatabaseFile(db.absolutePath, SIP_DATABASE_VERSION, emptyList(), files))
        assertFalse(db.exists())
        assertEquals(1, readSqliteUserVersion(File(dir, "sip_mcn.db.bak-1").absolutePath))
    }
}
