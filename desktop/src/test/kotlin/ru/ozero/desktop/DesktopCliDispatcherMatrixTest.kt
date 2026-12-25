package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopCliDispatcherMatrixTest {
    @Test
    fun `every supported smoke command maps to exactly one handler`() {
        val cases = listOf(
            DesktopCliCommand.LINUX_BYE_DPI_UI_SMOKE,
            DesktopCliCommand.LINUX_FIRST_LAUNCH_SMOKE,
            DesktopCliCommand.LINUX_PACKAGE_SMOKE,
            DesktopCliCommand.LINUX_INSTALLED_VPN_SMOKE,
            DesktopCliCommand.LINUX_INSTALLED_VPN_HANDOVER_SMOKE,
            DesktopCliCommand.WINDOWS_PACKAGE_SMOKE,
            DesktopCliCommand.WINDOWS_NETWORK_SERVICE,
            DesktopCliCommand.WINDOWS_NETWORK_SERVICE_HEALTHCHECK,
        )

        cases.forEach { command ->
            assertEquals(command, desktopCliCommand(arrayOf(command.argument)), command.argument)
        }
    }

    @Test
    fun `unknown or malformed command lines fall through to normal startup`() {
        val cases = listOf(
            emptyArray(),
            arrayOf("--unknown"),
            arrayOf("--linux-package-smoke", "extra"),
            arrayOf("extra", "--windows-package-smoke"),
            arrayOf("--LINUX-PACKAGE-SMOKE"),
            arrayOf(" --linux-package-smoke"),
            arrayOf("--linux-package-smoke "),
            arrayOf("--windows-network-service-healthcheck-extra"),
        )

        cases.forEach { args ->
            assertEquals(null, desktopCliCommand(args), args.contentToString())
        }
    }
}
