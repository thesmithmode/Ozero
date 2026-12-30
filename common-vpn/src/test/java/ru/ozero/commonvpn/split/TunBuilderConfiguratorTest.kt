package ru.ozero.commonvpn.split

import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.SplitTunnelMode
import kotlin.test.assertEquals

class TunBuilderConfiguratorTest : TunBuilderConfiguratorFixture() {
    @Test
    fun allModeAddsDefaultRouteV4Only() {
        val b = recordingBuilder()
        configurator.apply(b, SplitTunnelConfig(mode = SplitTunnelMode.ALL))
        assertEquals(1, b.routeCalls.count { it == "0.0.0.0" to 0 })
        assertEquals(0, b.routeCalls.count { it == "::" to 0 })
        assertEquals(emptyList(), b.allowedCalls)
        assertEquals(emptyList(), b.disallowedCalls)
    }

    @Test
    fun bypassLanAddsV4RoutesOnly() {
        val b = recordingBuilder()
        configurator.apply(b, SplitTunnelConfig(mode = SplitTunnelMode.BYPASS_LAN))
        assertEquals(0, b.routeCalls.count { it == "0.0.0.0" to 0 })
        assertEquals(1, b.routeCalls.count { it == "8.0.0.0" to 7 })
        assertEquals(1, b.routeCalls.count { it == "1.0.0.0" to 8 })
        assertEquals(0, b.routeCalls.count { it == "2000::" to 3 })
        assertEquals(emptyList(), b.disallowedCalls)
    }

    @Test
    fun allowlistDoesNotAddIpv6Route() {
        val b = recordingBuilder()
        configurator.apply(
            b,
            SplitTunnelConfig(mode = SplitTunnelMode.ALLOWLIST, allowlist = setOf("com.x")),
        )
        assertEquals(0, b.routeCalls.count { it == "::" to 0 })
    }

    @Test
    fun allowlistIncludeSelfTrueSkipsKillAllFallbackAndAddsSelfOnlyOnce() {
        val b = recordingBuilder()

        configurator.apply(
            b,
            SplitTunnelConfig(
                mode = SplitTunnelMode.ALLOWLIST,
                allowlist = setOf("ru.ozero.app", "com.example.one"),
            ),
            excludeSelf = false,
        )

        assertEquals(1, b.allowedCalls.count { it == "com.example.one" })
        assertEquals(1, b.allowedCalls.count { it == "ru.ozero.app" })
    }

    @Test
    fun allowlistIncludeSelfTrueContinuesWhenSelfAddFails() {
        val b = recordingBuilder(failedAllowed = setOf("ru.ozero.app"))

        configurator.apply(
            b,
            SplitTunnelConfig(
                mode = SplitTunnelMode.ALLOWLIST,
                allowlist = setOf("ru.ozero.app", "com.example.one"),
            ),
            excludeSelf = false,
        )

        assertEquals(1, b.allowedCalls.count { it == "com.example.one" })
        assertEquals(1, b.allowedCalls.count { it == "ru.ozero.app" })
    }

    @Test
    fun blocklistDoesNotAddIpv6Route() {
        val b = recordingBuilder()
        configurator.apply(
            b,
            SplitTunnelConfig(mode = SplitTunnelMode.BLOCKLIST, blocklist = setOf("com.x")),
        )
        assertEquals(0, b.routeCalls.count { it == "::" to 0 })
    }

    @Test
    fun allowlistAddsRouteAndPackages() {
        val b = recordingBuilder()
        configurator.apply(
            b,
            SplitTunnelConfig(
                mode = SplitTunnelMode.ALLOWLIST,
                allowlist = setOf("com.example.browser", "com.example.app"),
            ),
        )
        assertEquals(1, b.routeCalls.count { it == "0.0.0.0" to 0 })
        assertEquals(1, b.allowedCalls.count { it == "com.example.browser" })
        assertEquals(1, b.allowedCalls.count { it == "com.example.app" })
    }

    @Test
    fun allowlistDefaultIncludesSelf() {
        val b = recordingBuilder()
        configurator.apply(
            b,
            SplitTunnelConfig(
                mode = SplitTunnelMode.ALLOWLIST,
                allowlist = setOf("ru.ozero.app", "com.example.x"),
            ),
        )
        assertEquals(1, b.allowedCalls.count { it == "com.example.x" })
        assertEquals(1, b.allowedCalls.count { it == "ru.ozero.app" })
    }

    @Test
    fun blocklistDefaultDoesNotAddSelfToDisallowed() {
        val b = recordingBuilder()
        configurator.apply(
            b,
            SplitTunnelConfig(
                mode = SplitTunnelMode.BLOCKLIST,
                blocklist = setOf("com.bank.app"),
            ),
        )
        assertEquals(1, b.routeCalls.count { it == "0.0.0.0" to 0 })
        assertEquals(1, b.disallowedCalls.count { it == "com.bank.app" })
        assertEquals(0, b.disallowedCalls.count { it == "ru.ozero.app" })
    }

    @Test
    fun allowlistIgnoresPackageNotFoundAndContinuesWithOtherPackages() {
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
    fun allowlistEmptySetIncludesOnlySelf() {
        val b = recordingBuilder()
        configurator.apply(b, SplitTunnelConfig(mode = SplitTunnelMode.ALLOWLIST, allowlist = emptySet()))
        assertEquals(1, b.routeCalls.count { it == "0.0.0.0" to 0 })
        assertEquals(1, b.allowedCalls.count { it == "ru.ozero.app" })
    }

    @Test
    fun allowlistExcludeSelfTrueSkipsSelf() {
        val b = recordingBuilder()
        configurator.apply(
            b,
            SplitTunnelConfig(
                mode = SplitTunnelMode.ALLOWLIST,
                allowlist = setOf("ru.ozero.app", "com.example.x"),
            ),
            excludeSelf = true,
        )
        assertEquals(0, b.allowedCalls.count { it == "ru.ozero.app" })
        assertEquals(1, b.allowedCalls.count { it == "com.example.x" })
    }

    @Test
    fun allModeExcludeSelfTrueAddsDisallowed() {
        val b = recordingBuilder()
        configurator.apply(b, SplitTunnelConfig(mode = SplitTunnelMode.ALL), excludeSelf = true)
        assertEquals(1, b.disallowedCalls.count { it == "ru.ozero.app" })
    }

    @Test
    fun bypassLanExcludeSelfTrueAddsDisallowed() {
        val b = recordingBuilder()
        configurator.apply(b, SplitTunnelConfig(mode = SplitTunnelMode.BYPASS_LAN), excludeSelf = true)
        assertEquals(1, b.disallowedCalls.count { it == "ru.ozero.app" })
    }

    @Test
    fun blocklistExcludeSelfTrueAddsSelfToDisallowed() {
        val b = recordingBuilder()
        configurator.apply(
            b,
            SplitTunnelConfig(mode = SplitTunnelMode.BLOCKLIST, blocklist = setOf("com.bank.app")),
            excludeSelf = true,
        )
        assertEquals(1, b.disallowedCalls.count { it == "ru.ozero.app" })
        assertEquals(1, b.disallowedCalls.count { it == "com.bank.app" })
    }

    @Test
    fun blocklistExcludeSelfTrueContinuesWhenSelfAddFails() {
        val b = recordingBuilder(failedDisallowed = setOf("ru.ozero.app"))

        configurator.apply(
            b,
            SplitTunnelConfig(mode = SplitTunnelMode.BLOCKLIST, blocklist = setOf("ok.pkg")),
            excludeSelf = true,
        )

        assertEquals(1, b.disallowedCalls.count { it == "ru.ozero.app" })
        assertEquals(1, b.disallowedCalls.count { it == "ok.pkg" })
    }
}
