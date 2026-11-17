package com.eddyslarez.kmpsiprtc.platform

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopLoggerTest {

    private val register = listOf(
        "REGISTER sip:mcn.ru SIP/2.0",
        "Call-ID: 9f2c1d7e-call",
        "CSeq: 2 REGISTER",
        "Authorization: Digest username=\"74951234567\", response=\"d41d8cd98f\"",
        "",
        ""
    ).joinToString("\r\n")

    private val received = mutableListOf<Pair<String, String>>()
    private val console = ByteArrayOutputStream()

    private var savedMinLevel = SipLogConfig.minLevel
    private var savedFull = SipLogConfig.logFullSipMessages
    private var savedBridgeMinLevel = SipLogConfig.bridgeMinLevel
    private var savedBridgeFull = SipLogConfig.bridgeFullSipMessages
    private var savedListener = LibraryLogBridge.listener
    private val savedOut = System.out

    @BeforeTest
    fun setUp() {
        savedMinLevel = SipLogConfig.minLevel
        savedFull = SipLogConfig.logFullSipMessages
        savedBridgeMinLevel = SipLogConfig.bridgeMinLevel
        savedBridgeFull = SipLogConfig.bridgeFullSipMessages
        savedListener = LibraryLogBridge.listener
        SipLogConfig.minLevel = SipLogLevel.WARN
        SipLogConfig.logFullSipMessages = false
        SipLogConfig.bridgeMinLevel = SipLogLevel.DEBUG
        SipLogConfig.bridgeFullSipMessages = true
        LibraryLogBridge.listener = { level, _, message -> received += level to message }
        System.setOut(PrintStream(console, true, "UTF-8"))
    }

    @AfterTest
    fun tearDown() {
        System.setOut(savedOut)
        SipLogConfig.minLevel = savedMinLevel
        SipLogConfig.logFullSipMessages = savedFull
        SipLogConfig.bridgeMinLevel = savedBridgeMinLevel
        SipLogConfig.bridgeFullSipMessages = savedBridgeFull
        LibraryLogBridge.listener = savedListener
    }

    @Test
    fun bridgeReceivesDebugWithFullSipMessageButNoSecrets() {
        DesktopLogger().d("SipMessageHandler") { "Sending:\r\n$register" }

        assertEquals(1, received.size)
        val (level, message) = received.single()
        assertEquals("DEBUG", level)
        assertTrue(message.contains("CSeq: 2 REGISTER"), message)
        assertFalse(message.contains("d41d8cd98f"))
        assertEquals("", console.toString("UTF-8"))
    }

    @Test
    fun consoleKeepsItsOwnLevelAndSummary() {
        DesktopLogger().w("SipMessageHandler") { "Sending:\r\n$register" }

        val printed = console.toString("UTF-8")
        assertTrue(printed.startsWith("WARN  [SipMessageHandler]: Sending: [SIP REGISTER"), printed)
        assertTrue(received.single().second.contains("CSeq: 2 REGISTER"))
    }

    @Test
    fun bridgeLevelIsIndependent() {
        SipLogConfig.bridgeMinLevel = SipLogLevel.WARN

        DesktopLogger().d("T") { "debug" }
        DesktopLogger().e("T") { "error" }

        assertEquals(listOf("ERROR" to "error"), received)
    }

    @Test
    fun noSinkAndConsoleOffSkipsMessageBuilding() {
        LibraryLogBridge.listener = null
        var built = false

        DesktopLogger().d("T") { built = true; "x" }

        assertFalse(built)
    }

    @Test
    fun failingListenerDoesNotReachCaller() {
        LibraryLogBridge.listener = { _, _, _ -> throw IllegalStateException("boom") }

        DesktopLogger().e("T") { "error" }

        assertTrue(console.toString("UTF-8").contains("ERROR [T]: error"))
    }
}
