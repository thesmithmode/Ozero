package ru.ozero.commonvpn.split

import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.SplitTunnelMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class TunBuilderConfiguratorFallbackTest : TunBuilderConfiguratorFixture() {
    @Test
    fun allowlistExcludeSelfTrueWithOnlySelfAddsSelfAsKillAllFallback() {
        val b = recordingBuilder()

        configurator.apply(
            b,
            SplitTunnelConfig(mode = SplitTunnelMode.ALLOWLIST, allowlist = setOf("ru.ozero.app")),
            excludeSelf = true,
        )

        assertEquals(1, b.routeCalls.count { it == "0.0.0.0" to 0 })
        assertEquals(1, b.allowedCalls.count { it == "ru.ozero.app" })
        assertEquals(emptyList(), b.disallowedCalls)
    }

    @Test
    fun allowlistExcludeSelfTrueDoesNotFallbackWhenOtherPackagesSucceed() {
        val b = recordingBuilder()

        configurator.apply(
            b,
            SplitTunnelConfig(
                mode = SplitTunnelMode.ALLOWLIST,
                allowlist = setOf("ru.ozero.app", "com.example.one", "com.example.two"),
            ),
            excludeSelf = true,
        )

        assertEquals(1, b.allowedCalls.count { it == "com.example.one" })
        assertEquals(1, b.allowedCalls.count { it == "com.example.two" })
        assertEquals(0, b.allowedCalls.count { it == "ru.ozero.app" })
    }

    @Test
    fun allowlistExcludeSelfTrueWithEmptySetAddsSelfAsKillAllFallback() {
        val b = recordingBuilder()

        configurator.apply(
            b,
            SplitTunnelConfig(mode = SplitTunnelMode.ALLOWLIST, allowlist = emptySet()),
            excludeSelf = true,
        )

        assertEquals(1, b.allowedCalls.count { it == "ru.ozero.app" })
    }

    @Test
    fun allowlistDefaultFallsBackToSelfWhenAllPackagesFail() {
        val b = recordingBuilder(failedAllowed = setOf("bad.pkg"))

        configurator.apply(
            b,
            SplitTunnelConfig(mode = SplitTunnelMode.ALLOWLIST, allowlist = setOf("bad.pkg")),
        )

        assertEquals(1, b.allowedCalls.count { it == "bad.pkg" })
        assertEquals(1, b.allowedCalls.count { it == "ru.ozero.app" })
    }

    @Test
    fun allowlistExcludeSelfTrueWithAllPackagesFailUsesSelfKillAllFallback() {
        val b = recordingBuilder(failedAllowed = setOf("bad.pkg"))

        configurator.apply(
            b,
            SplitTunnelConfig(mode = SplitTunnelMode.ALLOWLIST, allowlist = setOf("bad.pkg")),
            excludeSelf = true,
        )

        assertEquals(1, b.allowedCalls.count { it == "bad.pkg" })
        assertEquals(1, b.allowedCalls.count { it == "ru.ozero.app" })
    }

    @Test
    fun allowlistExcludeSelfTrueDoesNotFallbackWhenAnyNonSelfPackageAdded() {
        val b = recordingBuilder()

        configurator.apply(
            b,
            SplitTunnelConfig(
                mode = SplitTunnelMode.ALLOWLIST,
                allowlist = setOf("ru.ozero.app", "com.example.one", "com.example.two"),
            ),
            excludeSelf = true,
        )

        assertEquals(1, b.allowedCalls.count { it == "com.example.one" })
        assertEquals(1, b.allowedCalls.count { it == "com.example.two" })
        assertEquals(0, b.allowedCalls.count { it == "ru.ozero.app" })
    }

    @Test
    fun blocklistSkipsSelfEvenWhenPresentInConfig() {
        val b = recordingBuilder()

        configurator.apply(
            b,
            SplitTunnelConfig(
                mode = SplitTunnelMode.BLOCKLIST,
                blocklist = setOf("ru.ozero.app", "com.bank.app", "com.chat.app"),
            ),
        )

        assertEquals(0, b.disallowedCalls.count { it == "ru.ozero.app" })
        assertEquals(1, b.disallowedCalls.count { it == "com.bank.app" })
        assertEquals(1, b.disallowedCalls.count { it == "com.chat.app" })
    }

    @Test
    fun blocklistGracefullyIgnoresPackageNotFoundAndContinues() {
        val b = recordingBuilder(failedDisallowed = setOf("missing.pkg"))

        configurator.apply(
            b,
            SplitTunnelConfig(
                mode = SplitTunnelMode.BLOCKLIST,
                blocklist = setOf("missing.pkg", "ok.pkg"),
            ),
        )

        assertEquals(1, b.disallowedCalls.count { it == "missing.pkg" })
        assertEquals(1, b.disallowedCalls.count { it == "ok.pkg" })
    }

    @Test
    fun blocklistExcludeSelfTrueContinuesWhenSelfExclusionFails() {
        val b = recordingBuilder(failedDisallowed = setOf("ru.ozero.app"))

        configurator.apply(
            b,
            SplitTunnelConfig(mode = SplitTunnelMode.BLOCKLIST, blocklist = setOf("ok.pkg")),
            excludeSelf = true,
        )

        assertEquals(1, b.disallowedCalls.count { it == "ru.ozero.app" })
        assertEquals(1, b.disallowedCalls.count { it == "ok.pkg" })
    }

    @Test
    fun allModeExcludeSelfTrueContinuesWhenSelfExclusionFails() {
        val b = recordingBuilder(failedDisallowed = setOf("ru.ozero.app"))

        configurator.apply(b, SplitTunnelConfig(mode = SplitTunnelMode.ALL), excludeSelf = true)

        assertEquals(1, b.routeCalls.count { it == "0.0.0.0" to 0 })
        assertEquals(1, b.disallowedCalls.count { it == "ru.ozero.app" })
    }

    @Test
    fun bypassLanWithoutExcludeSelfDoesNotTouchApplications() {
        val b = recordingBuilder()

        configurator.apply(b, SplitTunnelConfig(mode = SplitTunnelMode.BYPASS_LAN), excludeSelf = false)

        assertEquals(emptyList(), b.allowedCalls)
        assertEquals(emptyList(), b.disallowedCalls)
    }

    @Test
    fun gracefullyIgnoresPackageNotFound() {
        val b = recordingBuilder(failedAllowed = setOf("missing.pkg"))
        configurator.apply(
            b,
            SplitTunnelConfig(
                mode = SplitTunnelMode.ALLOWLIST,
                allowlist = setOf("missing.pkg", "ok.pkg"),
            ),
        )
        assertEquals(1, b.allowedCalls.count { it == "missing.pkg" })
        assertEquals(1, b.allowedCalls.count { it == "ok.pkg" })
    }

    @Test
    fun defaultAllModeNeverExcludesSelfFromTun() {
        val b = recordingBuilder()

        configurator.apply(b, SplitTunnelConfig(mode = SplitTunnelMode.ALL))

        assertFalse("ru.ozero.app" in b.disallowedCalls)
    }

    @Test
    fun defaultBypassLanModeNeverExcludesSelfFromTun() {
        val b = recordingBuilder()

        configurator.apply(b, SplitTunnelConfig(mode = SplitTunnelMode.BYPASS_LAN))

        assertFalse("ru.ozero.app" in b.disallowedCalls)
    }

    @Test
    fun defaultAllowlistModeNeverExcludesSelfFromTun() {
        val b = recordingBuilder()

        configurator.apply(
            b,
            SplitTunnelConfig(mode = SplitTunnelMode.ALLOWLIST, allowlist = setOf("com.bank.app")),
        )

        assertFalse("ru.ozero.app" in b.disallowedCalls)
    }

    @Test
    fun defaultBlocklistModeNeverExcludesSelfFromTun() {
        val b = recordingBuilder()

        configurator.apply(
            b,
            SplitTunnelConfig(mode = SplitTunnelMode.BLOCKLIST, blocklist = setOf("com.bank.app")),
        )

        assertFalse("ru.ozero.app" in b.disallowedCalls)
    }
}
