package ru.ozero.desktop.engines.warp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DesktopWarpProfileBoundaryTest {
    @Test
    fun `platform detection recognizes x64 aliases and handles a missing system name`() {
        val originalName = System.getProperty("os.name")
        val originalArchitecture = System.getProperty("os.arch")
        try {
            System.setProperty("os.arch", "X64")
            System.clearProperty("os.name")
            assertEquals(DesktopWarpPlatform.UNSUPPORTED, DesktopWarpSupport.currentPlatform())
            System.setProperty("os.name", "windows 11")
            assertEquals(DesktopWarpPlatform.WINDOWS_X64, DesktopWarpSupport.currentPlatform())
            System.setProperty("os.arch", "AMD64")
            System.setProperty("os.name", "LINUX")
            val support = DesktopWarpSupport.current()
            assertEquals(DesktopWarpPlatform.LINUX_X64, support.platform)
            assertTrue(support.canImportProfiles)
            assertEquals(support.missingRequirements.isEmpty(), support.canConnect)
            assertEquals(support.missingRequirements.joinToString("; "), support.connectionUnavailableReason)
            assertTrue(support.missingRequirements.all { it.isNotBlank() })
        } finally {
            originalName?.let { System.setProperty("os.name", it) } ?: System.clearProperty("os.name")
            originalArchitecture?.let { System.setProperty("os.arch", it) } ?: System.clearProperty("os.arch")
        }
    }

    @Test
    fun `Linux DNS runtime accepts either resolved or nftables backend`() {
        assertTrue(DesktopWarpSupport.hasDnsBackend(resolvedExecutable = true, nftablesExecutable = false))
        assertTrue(DesktopWarpSupport.hasDnsBackend(resolvedExecutable = false, nftablesExecutable = true))
        assertFalse(DesktopWarpSupport.hasDnsBackend(resolvedExecutable = false, nftablesExecutable = false))
    }

    @Test
    fun `profile parser rejects inputs above character and encoded byte limits`() {
        assertEquals(DesktopWarpProfileResult.TooLarge, DesktopWarpProfile.parse("x".repeat(65_537)))
        assertEquals(DesktopWarpProfileResult.TooLarge, DesktopWarpProfile.parse("é".repeat(32_769)))
        assertEquals(DesktopWarpProfileResult.InvalidProfile, DesktopWarpProfile.parse("[Interface]"))
    }

    @Test
    fun `profile rendering retains imported extensions but runtime config strips unknown fields`() {
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            CustomOption = keep-me-out-of-runtime
            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        )
        assertTrue(parsed is DesktopWarpProfileResult.Parsed)
        val profile = (parsed as DesktopWarpProfileResult.Parsed).profile

        assertTrue(profile.render().contains("CustomOption = keep-me-out-of-runtime"))
        assertFalse(profile.runtimeConfig().contains("CustomOption"))
        assertEquals("DesktopWarpProfile(redacted)", profile.toString())
    }

    @Test
    fun `updated profile uses replacement config while original remains intact`() {
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        )
        assertTrue(parsed is DesktopWarpProfileResult.Parsed)
        val profile = (parsed as DesktopWarpProfileResult.Parsed).profile
        val updated = profile.withConfig(profile.config.copy(mtu = 1360))

        assertEquals(1280, profile.config.mtu)
        assertEquals(1360, updated.config.mtu)
        assertTrue(updated.render().contains("MTU = 1360"))
    }

    @Test
    fun `runtime support summary reflects state and all missing prerequisites`() {
        val ready = DesktopWarpRuntimeSupport(
            state = DesktopWarpRuntimeState.CONNECT_READY,
            platform = DesktopWarpPlatform.LINUX_X64,
            missingRequirements = emptyList(),
            connectionUnavailableReason = "",
        )
        val missing = DesktopWarpRuntimeSupport(
            state = DesktopWarpRuntimeState.CONNECT_READY,
            platform = DesktopWarpPlatform.LINUX_X64,
            missingRequirements = listOf("helper", "tun"),
            connectionUnavailableReason = "helper; tun",
        )
        val importOnly = ready.copy(state = DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY)

        val checking = ready.copy(state = DesktopWarpRuntimeState.CHECKING)
        assertFalse(checking.runtimeAvailable)
        assertFalse(checking.canConnect)
        assertTrue(ready.canImportProfiles)
        assertTrue(ready.runtimeAvailable)
        assertTrue(ready.canConnect)
        assertFalse(missing.runtimeAvailable)
        assertFalse(missing.canConnect)
        assertFalse(importOnly.canConnect)
        assertTrue(ready.toString().contains("canConnect=true"))
        assertTrue(missing.toString().contains("runtimeAvailable=false"))
    }

    @Test
    fun `unknown operating system with x64 architecture remains import-only`() {
        val architecture = System.getProperty("os.arch")
        val operatingSystem = System.getProperty("os.name")
        try {
            System.setProperty("os.arch", "x86_64")
            System.setProperty("os.name", "Unknown test platform")
            val support = DesktopWarpSupport.current()

            assertEquals(DesktopWarpPlatform.UNSUPPORTED, support.platform)
            assertEquals(DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY, support.state)
            assertFalse(support.canConnect)
        } finally {
            if (architecture == null) {
                System.clearProperty("os.arch")
            } else {
                System.setProperty("os.arch", architecture)
            }
            if (operatingSystem == null) {
                System.clearProperty("os.name")
            } else {
                System.setProperty("os.name", operatingSystem)
            }
        }
    }

    @Test
    fun `unsupported architecture reports import-only state and blocks connecting`() {
        val architecture = System.getProperty("os.arch")
        try {
            System.setProperty("os.arch", "unrecognized-test-architecture")
            val support = DesktopWarpSupport.current()

            assertEquals(DesktopWarpPlatform.UNSUPPORTED, support.platform)
            assertEquals(DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY, support.state)
            assertTrue(support.missingRequirements.isNotEmpty())
            assertEquals(support.missingRequirements.joinToString("; "), support.connectionUnavailableReason)
            assertTrue(support.canImportProfiles)
            assertFalse(support.runtimeAvailable)
            assertFalse(support.canConnect)
        } finally {
            if (architecture == null) {
                System.clearProperty("os.arch")
            } else {
                System.setProperty("os.arch", architecture)
            }
        }
    }
}
