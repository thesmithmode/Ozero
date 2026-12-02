package ru.ozero.desktop

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class DesktopLinuxPackageSmokeTest {
    @Test
    fun `package smoke exercises production failure lifecycle and diagnostics`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))

        DesktopLinuxPackageSmoke.run()
    }
}
