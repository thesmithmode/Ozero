package ru.ozero.desktop

import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopWindowsPackageSmokeTest {
    @Test
    fun `package smoke refuses to run outside Windows before entering installed checks`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        val reportedStages = mutableListOf<String>()

        val failure = assertThrows(IllegalStateException::class.java) {
            DesktopWindowsPackageSmoke.run { stage -> reportedStages.add(stage) }
        }

        assertEquals("Windows package smoke is available only on Windows", failure.message)
        assertEquals(emptyList<String>(), reportedStages)
    }
}
