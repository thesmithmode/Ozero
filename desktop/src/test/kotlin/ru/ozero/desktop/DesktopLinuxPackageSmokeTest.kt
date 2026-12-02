package ru.ozero.desktop

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopLinuxPackageSmokeTest {
    @Test
    fun `package smoke exercises production failure lifecycle and diagnostics`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))

        DesktopLinuxPackageSmoke.run()
    }

    @Test
    fun `unit smoke does not invoke installed helper launcher`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        var installedHelperInvoked = false

        DesktopLinuxPackageSmoke.run(installedPackageSmoke = false) {
            installedHelperInvoked = true
        }

        assertFalse(installedHelperInvoked)
    }

    @Test
    fun `installed package smoke invokes helper with persisted diagnostics`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        var invocationCount = 0
        var diagnosticsPersistedBeforeHelper = false

        DesktopLinuxPackageSmoke.run(installedPackageSmoke = true) { store ->
            invocationCount += 1
            val entries = store.readRecent()
            val failureLogged = entries.any {
                it.contains("failure: java.lang.IllegalStateException")
            }
            val stackTraceLogged = entries.any {
                it.contains("at ru.ozero.desktop.DesktopLinuxPackageSmoke")
            }
            diagnosticsPersistedBeforeHelper = failureLogged && stackTraceLogged
        }

        assertEquals(1, invocationCount)
        assertTrue(diagnosticsPersistedBeforeHelper)
    }
}
