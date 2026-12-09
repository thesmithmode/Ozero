package ru.ozero.desktop

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

class DesktopEngineStartFinalizationTest {
    @Test
    fun `IP metadata failure leaves successfully advanced session started`() = runBlocking {
        var metadataLookupStarted = false
        var metadataResult: Result<DesktopIpInfo>? = null
        var disconnectCalls = 0

        val outcome = finalizeDesktopEngineStart(
            startedOutcome = DesktopEngineStartOutcome.Started,
            advanceActiveSession = { true },
            disconnectSessions = {
                disconnectCalls += 1
                true
            },
            onSessionActive = {
                metadataLookupStarted = true
                metadataResult = Result.failure(IllegalStateException("offline"))
            },
        )

        assertEquals(DesktopEngineStartOutcome.Started, outcome)
        assertTrue(metadataLookupStarted)
        assertTrue(metadataResult?.isFailure == true)
        assertEquals(0, disconnectCalls)
    }

    @Test
    fun `inactive session is cleaned up without starting optional metadata lookup`() = runBlocking {
        var metadataLookupStarted = false
        var disconnectCalls = 0

        val outcome = finalizeDesktopEngineStart(
            startedOutcome = DesktopEngineStartOutcome.Started,
            advanceActiveSession = { false },
            disconnectSessions = {
                disconnectCalls += 1
                true
            },
            onSessionActive = { metadataLookupStarted = true },
        )

        assertEquals("SESSION_NOT_ACTIVE", (outcome as DesktopEngineStartOutcome.Failed).errorCode)
        assertTrue(outcome.cleanupComplete)
        assertFalse(metadataLookupStarted)
        assertEquals(1, disconnectCalls)
    }

    @Test
    fun `cancelled stale start does not verify or start metadata lookup`() = runBlocking {
        var verificationCalls = 0
        var metadataLookupStarted = false
        var disconnectCalls = 0

        val outcome = finalizeDesktopEngineStart(
            startedOutcome = DesktopEngineStartOutcome.Cancelled,
            advanceActiveSession = {
                verificationCalls += 1
                true
            },
            disconnectSessions = {
                disconnectCalls += 1
                true
            },
            onSessionActive = { metadataLookupStarted = true },
        )

        assertEquals(DesktopEngineStartOutcome.Cancelled, outcome)
        assertEquals(0, verificationCalls)
        assertEquals(0, disconnectCalls)
        assertFalse(metadataLookupStarted)
    }

    @Test
    fun `inactive session reports incomplete cleanup and skips active-session work`() = runBlocking {
        var metadataLookupStarted = false
        var disconnectCalls = 0

        val outcome = finalizeDesktopEngineStart(
            startedOutcome = DesktopEngineStartOutcome.Started,
            advanceActiveSession = { false },
            disconnectSessions = {
                disconnectCalls += 1
                false
            },
            onSessionActive = { metadataLookupStarted = true },
        )

        assertEquals("SESSION_NOT_ACTIVE", (outcome as DesktopEngineStartOutcome.Failed).errorCode)
        assertFalse(outcome.cleanupComplete)
        assertEquals(1, disconnectCalls)
        assertFalse(metadataLookupStarted)
    }
}
