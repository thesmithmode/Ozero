package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsNetworkServiceStartupRecoveryObserverFailureTest {
    @Test
    fun `failure observer exception aborts retry loop without hiding the observer failure`() {
        var recoveryAttempts = 0
        var delayAttempts = 0
        val observerFailure = IllegalStateException("journal observer failed")
        val recovery = WindowsNetworkServiceStartupRecovery { delayAttempts++ }

        val thrown = assertThrows(IllegalStateException::class.java) {
            recovery.recover(
                recover = {
                    recoveryAttempts++
                    error("recovery is still pending")
                },
                onFailure = { throw observerFailure },
            )
        }

        assertSame(observerFailure, thrown)
        assertEquals(1, recoveryAttempts)
        assertEquals(0, delayAttempts)
    }
}
