package ru.ozero.desktop.engines.warp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopWarpConnectCancellationMatrixTest {
    @Test
    fun `returns true for every successful cancellation source combination`() {
        for (mask in 1 until (1 shl 4)) {
            val result = cancellation(
                firstConnect = mask and 1 != 0,
                registration = mask and 2 != 0,
                connection = mask and 4 != 0,
                policyRuntime = mask and 8 != 0,
            )
            assertTrue(result, "Expected a cancellation result for mask $mask")
        }
    }

    @Test
    fun `returns false only when every cancellation source declines`() {
        assertFalse(cancellation())
    }

    @Test
    fun `invokes each cancellation source in order even after success`() {
        val calls = mutableListOf<String>()

        val result = cancelWarpConnectAttempt(
            cancelFirstConnect = {
                calls += "first"
                true
            },
            cancelRegistration = {
                calls += "registration"
                false
            },
            cancelConnection = {
                calls += "connection"
                true
            },
            cancelPolicyRuntime = {
                calls += "runtime"
                false
            },
        )

        assertTrue(result)
        assertEquals(listOf("first", "registration", "connection", "runtime"), calls)
    }

    @Test
    fun `propagates failure and does not invoke later cancellation sources`() {
        val failure = IllegalStateException("registration cancellation failed")
        val calls = mutableListOf<String>()

        val thrown = assertThrows(IllegalStateException::class.java) {
            cancelWarpConnectAttempt(
                cancelFirstConnect = {
                    calls += "first"
                    false
                },
                cancelRegistration = {
                    calls += "registration"
                    throw failure
                },
                cancelConnection = {
                    calls += "connection"
                    true
                },
                cancelPolicyRuntime = {
                    calls += "runtime"
                    true
                },
            )
        }

        assertEquals(failure, thrown)
        assertEquals(listOf("first", "registration"), calls)
    }

    private fun cancellation(
        firstConnect: Boolean = false,
        registration: Boolean = false,
        connection: Boolean = false,
        policyRuntime: Boolean = false,
    ) = cancelWarpConnectAttempt(
        cancelFirstConnect = { firstConnect },
        cancelRegistration = { registration },
        cancelConnection = { connection },
        cancelPolicyRuntime = { policyRuntime },
    )
}
