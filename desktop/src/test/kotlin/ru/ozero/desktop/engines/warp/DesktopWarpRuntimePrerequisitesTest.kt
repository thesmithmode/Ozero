package ru.ozero.desktop.engines.warp

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopUiText

class DesktopWarpRuntimePrerequisitesTest {
    @Test
    fun `each pinned platform resource is required before connecting`() {
        val packages = mapOf(
            DesktopWarpPlatform.LINUX_X64 to listOf("amneziawg-go", "awg", "source-manifest.json"),
            DesktopWarpPlatform.WINDOWS_X64 to listOf("amneziawg.exe", "wintun.dll", "source-manifest.json"),
        )
        for ((platform, files) in packages) {
            val root = if (platform == DesktopWarpPlatform.LINUX_X64) "linux-x86_64" else "windows-x86_64"
            val expected = files.map { "/native/warp/$root/$it" }
            for (missing in expected) {
                val support = DesktopWarpSupport.evaluate(
                    platform,
                    hasResource = { it in expected && it != missing },
                    isExecutable = { true },
                    exists = { true },
                    checkWindowsService = {},
                )
                assertTrue(support.canImportProfiles)
                assertFalse(support.canConnect, missing)
                assertEquals(DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY, support.state)
                assertEquals(support.missingRequirements.single(), support.connectionUnavailableReason)
            }
        }
    }

    @Test
    fun `Linux distinguishes helper DNS and tunnel dependencies and accepts either resolver backend`() {
        val helper = "/usr/libexec/ozero/ozero-net-helper"
        val agent = "/usr/libexec/ozero/ozero-auth-agent"
        val pkexec = "/usr/bin/pkexec"
        val resolved = "/usr/bin/resolvectl"
        val nftCandidates = listOf("/usr/sbin/nft", "/sbin/nft", "/bin/nft", "/usr/bin/nft")
        fun inspect(vararg installed: String) = DesktopWarpSupport.evaluate(
            DesktopWarpPlatform.LINUX_X64,
            hasResource = { true },
            isExecutable = { it.toString().replace('\\', '/') in installed },
            exists = { it.toString().replace('\\', '/') in installed },
            checkWindowsService = { throw AssertionError("Windows service requested on Linux") },
        )
        val tun = "/dev/net/tun"
        for (backend in listOf(resolved) + nftCandidates) {
            val available = inspect(helper, agent, pkexec, backend, tun)
            assertTrue(available.canConnect)
            assertEquals("", available.connectionUnavailableReason)
            for (executables in listOf(listOf(helper, pkexec), listOf(helper, agent), listOf(agent, pkexec))) {
                val missing = inspect(*(executables + listOf(backend, tun)).toTypedArray())
                assertEquals(listOf(DesktopUiText.warpLinuxPackagePrerequisite), missing.missingRequirements)
            }
        }
        assertEquals(
            listOf(DesktopUiText.warpLinuxDnsPrerequisite, DesktopUiText.warpLinuxTunPrerequisite),
            inspect(helper, agent, pkexec).missingRequirements,
        )
    }

    @Test
    fun `Windows service failure keeps imports available and hides broker diagnostics`() {
        fun inspect(service: () -> Unit) = DesktopWarpSupport.evaluate(
            DesktopWarpPlatform.WINDOWS_X64,
            hasResource = { true },
            isExecutable = { error("unexpected Linux executable check") },
            exists = { error("unexpected Linux device check") },
            checkWindowsService = service,
        )
        assertTrue(inspect {}.canConnect)
        val unavailable = inspect { throw IOException("private service detail") }
        assertTrue(unavailable.canImportProfiles)
        assertFalse(unavailable.canConnect)
        assertEquals(
            "The privileged Windows VPN service is not installed or unavailable",
            unavailable.missingRequirements.single(),
        )
        assertFalse(unavailable.connectionUnavailableReason.contains("private service detail"))
    }
}
