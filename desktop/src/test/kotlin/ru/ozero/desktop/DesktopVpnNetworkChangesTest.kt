package ru.ozero.desktop

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopVpnNetworkChangesTest {
    @Test
    fun `unsupported platforms emit an initial polling event without starting a native monitor`() {
        val original = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Unsupported")
            runBlocking {
                repeat(2) {
                    assertEquals(Unit, withTimeout(2_000) { DesktopVpnNetworkChanges.events().first() })
                }
            }
        } finally {
            if (original == null) System.clearProperty("os.name") else System.setProperty("os.name", original)
        }
    }
}
