package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsPipeCallerValidationTest {
    @Test
    fun `synthetic caller identity accepts a local interactive SID with positive process identity`() {
        assertDoesNotThrow {
            WindowsPipeCaller(
                userSid = "S-1-5-21-100-200-300-1001",
                sessionId = 4,
                processId = 742,
                local = true,
            ).requireInteractiveLocal()
        }
    }

    @Test
    fun `caller identity rejects nonlocal noninteractive and malformed synthetic identities`() {
        val rejected = listOf(
            WindowsPipeCaller("S-1-5-21-1-2-3-1001", 4, 742, local = false),
            WindowsPipeCaller("S-1-5-21-1-2-3-1001", 0, 742, local = true),
            WindowsPipeCaller("S-1-5-21-1-2-3-1001", 4, 0, local = true),
            WindowsPipeCaller("S-1-5", 4, 742, local = true),
            WindowsPipeCaller("S-1-5-21-not-a-number", 4, 742, local = true),
            WindowsPipeCaller("S-1-5-21-1-", 4, 742, local = true),
        )

        rejected.forEach { caller ->
            assertThrows(IllegalArgumentException::class.java) {
                caller.requireInteractiveLocal()
            }
        }
    }
}
