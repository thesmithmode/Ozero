package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsNetworkServiceStartupRecoveryRetryBranchTest {
    @Test
    fun `successful recovery does not report failure or delay`() {
        var attempts = 0
        var reports = 0
        var delays = 0

        WindowsNetworkServiceStartupRecovery { delays++ }.recover(
            recover = { attempts++ },
            onFailure = { reports++ },
        )

        assertEquals(1, attempts)
        assertEquals(0, reports)
        assertEquals(0, delays)
    }

    @Test
    fun `each failed recovery reports before delaying and then retries`() {
        val events = mutableListOf<String>()
        var attempts = 0
        val failures = listOf(IllegalStateException("first"), IllegalArgumentException("second"))

        WindowsNetworkServiceStartupRecovery { events += "delay" }.recover(
            recover = {
                attempts++
                events += "recover-$attempts"
                if (attempts <= failures.size) throw failures[attempts - 1]
            },
            onFailure = { failure ->
                assertSame(failures[events.count { it.startsWith("recover-") } - 1], failure)
                events += "reported"
            },
        )

        assertEquals(
            listOf(
                "recover-1", "reported", "delay",
                "recover-2", "reported", "delay",
                "recover-3",
            ),
            events,
        )
        assertEquals(3, attempts)
    }

    @Test
    fun `retry delay failure exits recovery with the delay error`() {
        var attempts = 0
        var reports = 0
        val delayFailure = IllegalStateException("retry delay failed")

        val thrown = assertThrows(IllegalStateException::class.java) {
            WindowsNetworkServiceStartupRecovery { throw delayFailure }.recover(
                recover = {
                    attempts++
                    error("recovery pending")
                },
                onFailure = { reports++ },
            )
        }

        assertSame(delayFailure, thrown)
        assertEquals(1, attempts)
        assertEquals(1, reports)
    }
}
