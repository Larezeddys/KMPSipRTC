package com.eddyslarez.kmpsiprtc.platform

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopDataDirsTest {

    @Test
    fun windowsUsesAppData() {
        val dir = DesktopDataDirs.resolveBaseDir(
            osName = "Windows 11",
            env = mapOf("APPDATA" to "C:\\Users\\ana\\AppData\\Roaming"),
            userHome = "C:\\Users\\ana",
            appName = "KMPSipRTC-mcn"
        )
        assertEquals(File("C:\\Users\\ana\\AppData\\Roaming", "KMPSipRTC-mcn"), dir)
    }

    @Test
    fun windowsWithoutAppDataFallsBackToRoaming() {
        val dir = DesktopDataDirs.resolveBaseDir("Windows 10", emptyMap(), "/home/ana", "App")
        assertEquals(File(File(File("/home/ana", "AppData"), "Roaming"), "App"), dir)
    }

    @Test
    fun macUsesApplicationSupport() {
        val dir = DesktopDataDirs.resolveBaseDir("Mac OS X", emptyMap(), "/Users/ana", "KMPSipRTC-kompaas")
        assertEquals(File("/Users/ana/Library/Application Support/KMPSipRTC-kompaas"), dir)
    }

    @Test
    fun linuxHonoursXdgDataHome() {
        val dir = DesktopDataDirs.resolveBaseDir("Linux", mapOf("XDG_DATA_HOME" to "/data/ana"), "/home/ana", "MCN SuperApp")
        assertEquals(File("/data/ana/mcn-superapp"), dir)
    }

    @Test
    fun linuxIgnoresRelativeXdgAndUsesLocalShare() {
        val dir = DesktopDataDirs.resolveBaseDir("Linux", mapOf("XDG_DATA_HOME" to "rel"), "/home/ana", "KMPSipRTC-mcn")
        assertEquals(File("/home/ana/.local/share/kmpsiprtc-mcn"), dir)
    }

    @Test
    fun legacyDatabaseIsUsedInPlaceWithItsWal() = withTempDir { root ->
        val legacy = File(root, "legacy/sip_database.db").apply { parentFile.mkdirs(); writeText("db") }
        val wal = File(legacy.path + "-wal").apply { writeText("wal") }
        val target = File(root, "new/sip_database.db")

        assertEquals(legacy, DesktopDataDirs.chooseLocation(legacy, target))
        assertEquals("db", legacy.readText())
        assertEquals("wal", wal.readText())
        assertFalse(target.exists())
    }

    @Test
    fun existingTargetWinsAndLegacyIsKept() = withTempDir { root ->
        val legacy = File(root, "legacy/sip_database.db").apply { parentFile.mkdirs(); writeText("old") }
        val target = File(root, "new/sip_database.db").apply { parentFile.mkdirs(); writeText("new") }

        assertEquals(target, DesktopDataDirs.chooseLocation(legacy, target))
        assertTrue(legacy.exists())
    }

    @Test
    fun newInstallUsesTarget() = withTempDir { root ->
        val legacy = File(root, ".mcn-softphone/matrix")
        val target = File(root, "app/matrix")

        assertEquals(target, DesktopDataDirs.chooseLocation(legacy, target))
    }

    @Test
    fun legacyMatrixStoreBeatsEmptyTargetFolder() = withTempDir { root ->
        val legacy = File(root, ".mcn-softphone/matrix").apply { mkdirs() }
        File(legacy, "last_user").writeText("@ana:mcn.ru")
        val target = File(root, "app/matrix").apply { mkdirs() }

        assertEquals(legacy, DesktopDataDirs.chooseLocation(legacy, target))
        assertTrue(File(legacy, "last_user").exists())
    }

    @Test
    fun emptyLegacyFolderIsIgnored() = withTempDir { root ->
        val legacy = File(root, ".mcn-softphone/matrix").apply { mkdirs() }
        val target = File(root, "app/matrix")

        assertEquals(target, DesktopDataDirs.chooseLocation(legacy, target))
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("kmpsiprtc-dirs").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
