package com.eddyslarez.kmpsiprtc.data.database

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DatabaseFileGuardTest {
    private val path = "/datos/sip_mcn.db"

    private class FakeFiles(vararg initial: String) {
        val present = initial.toMutableSet()
        var moveWorks = true
        var copyWorks = true

        val files = DatabaseFiles(
            exists = { it in present },
            move = { from, to ->
                (moveWorks && from in present).also {
                    if (it) {
                        present -= from
                        present += to
                    }
                }
            },
            copy = { from, to -> (copyWorks && from in present).also { if (it) present += to } },
        )
    }

    private fun guard(files: FakeFiles, stored: Int?) =
        guardDatabaseFile(path, SIP_DATABASE_VERSION, emptyList(), files.files, readVersion = { stored }, checkpoint = {})

    @Test
    fun laVersionActualSeAbreSinTocarla() {
        val files = FakeFiles(path)
        assertEquals(DatabaseFileState.READY, guard(files, stored = SIP_DATABASE_VERSION))
        assertEquals(setOf(path), files.present)
    }

    @Test
    fun laVersion1SinMigracionSeApartaEnVezDeBorrarse() {
        val files = FakeFiles(path, "$path-wal")
        assertEquals(DatabaseFileState.SET_ASIDE, guard(files, stored = 1))
        assertEquals(setOf("$path.bak-1", "$path.bak-1-wal"), files.present)
    }

    @Test
    fun unaVersionMasNuevaTambienSeAparta() {
        assertEquals(StoredDatabaseDecision.SetAside(3), decideStoredDatabase(3, SIP_DATABASE_VERSION, emptyList()))
    }

    @Test
    fun conMigracionSeDejaARoom() {
        assertEquals(StoredDatabaseDecision.Open, decideStoredDatabase(1, 2, listOf(1 to 2)))
        assertTrue(migrationPathExists(1, 3, listOf(1 to 2, 2 to 3)))
        assertFalse(migrationPathExists(1, 3, listOf(2 to 3)))
    }

    @Test
    fun sinRenombrarNiCopiarNoSeBorraNada() {
        val files = FakeFiles(path).apply {
            moveWorks = false
            copyWorks = false
        }
        assertEquals(DatabaseFileState.UNTOUCHED, guard(files, stored = 1))
        assertEquals(setOf(path), files.present)
    }

    @Test
    fun siSoloSePuedeCopiarRoomRehaceLaOriginal() {
        val files = FakeFiles(path).apply { moveWorks = false }
        assertEquals(DatabaseFileState.COPIED, guard(files, stored = 1))
        assertEquals(setOf(path, "$path.bak-1"), files.present)
    }
}
