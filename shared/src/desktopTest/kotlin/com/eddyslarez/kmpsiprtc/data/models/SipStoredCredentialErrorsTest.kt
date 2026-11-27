package com.eddyslarez.kmpsiprtc.data.models

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SipStoredCredentialErrorsTest {

    @AfterTest
    fun tearDown() {
        SipStoredCredentialErrors.listener = null
        SipStoredCredentialErrors.resolve("100", "mcn.ru")
        SipStoredCredentialErrors.resolve("200", "mcn.ru")
    }

    @Test
    fun eachAccountIsNotifiedOnce() {
        val notified = mutableListOf<SipStoredCredentialError>()
        SipStoredCredentialErrors.listener = { notified += it }

        SipStoredCredentialErrors.report("100", "mcn.ru")
        SipStoredCredentialErrors.report("100", "mcn.ru")
        SipStoredCredentialErrors.report("200", "mcn.ru")

        assertEquals(
            listOf(SipStoredCredentialError("100", "mcn.ru"), SipStoredCredentialError("200", "mcn.ru")),
            notified
        )
        assertEquals(2, SipStoredCredentialErrors.errors.value.size)
    }

    @Test
    fun resolvedAccountCanBeReportedAgain() {
        val notified = mutableListOf<SipStoredCredentialError>()
        SipStoredCredentialErrors.listener = { notified += it }

        SipStoredCredentialErrors.report("100", "mcn.ru")
        SipStoredCredentialErrors.resolve("100", "mcn.ru")
        assertTrue(SipStoredCredentialErrors.errors.value.isEmpty())
        SipStoredCredentialErrors.report("100", "mcn.ru")

        assertEquals(2, notified.size)
    }

    @Test
    fun failingListenerStillRecordsTheError() {
        SipStoredCredentialErrors.listener = { throw IllegalStateException("boom") }

        SipStoredCredentialErrors.report("100", "mcn.ru")

        assertEquals(setOf(SipStoredCredentialError("100", "mcn.ru")), SipStoredCredentialErrors.errors.value)
    }
}
