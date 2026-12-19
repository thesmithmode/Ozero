package ru.ozero.desktop.engines.warp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopWarpProfileParsingMatrixTest {
    @Test
    fun `profile parser rejects malformed and incomplete interface peer matrices`() {
        val malformedProfiles = listOf(
            "",
            " \n\t ",
            "not a WireGuard profile",
            "[Peer]\nPublicKey = ${DesktopWarpAutoConfig.CLOUDFLARE_WARP_PEER_PUBKEY}",
            validConfig.replace(Regex("(?m)^PrivateKey = .*\\n"), ""),
            validConfig.replace(Regex("(?m)^Address = .*\\n"), ""),
            validConfig.replace(Regex("(?m)^PublicKey = .*\\n"), ""),
            validConfig.replace(Regex("(?m)^Endpoint = .*\\n"), ""),
        )

        malformedProfiles.forEachIndexed { index, profile ->
            assertEquals(
                DesktopWarpProfileResult.InvalidProfile,
                DesktopWarpProfile.parse(profile),
                "malformed profile $index should be rejected",
            )
        }
    }

    @Test
    fun `profile at exact UTF-8 byte limit is parsed and rendered`() {
        val exactProfile = validConfig + "\n" + "\n".repeat(65_536 - validConfig.length - 1)

        assertEquals(65_536, exactProfile.toByteArray(Charsets.UTF_8).size)
        val result = DesktopWarpProfile.parse(exactProfile)

        assertTrue(result is DesktopWarpProfileResult.Parsed)
        assertTrue((result as DesktopWarpProfileResult.Parsed).profile.render().startsWith("[Interface]"))
    }

    @Test
    fun `runtime config keeps recognized peer and interface fields but excludes unknown options`() {
        val source = validConfig.replace("MTU = 1280", "MTU = 1360\nPrivateExtension = don't-execute")
        val result = DesktopWarpProfile.parse(source) as DesktopWarpProfileResult.Parsed
        val runtime = result.profile.runtimeConfig()

        assertTrue(runtime.contains("MTU = 1360"))
        assertTrue(runtime.contains("PublicKey = ${DesktopWarpAutoConfig.CLOUDFLARE_WARP_PEER_PUBKEY}"))
        assertTrue(runtime.contains("AllowedIPs = 0.0.0.0/0, ::/0"))
        assertTrue("PrivateExtension" !in runtime)
        assertEquals("DesktopWarpProfile(redacted)", result.profile.toString())
    }

    @Test
    fun `absolute and relative peer names share the same 253 character limit`() {
        val longest = (List(3) { "a".repeat(63) } + "b".repeat(61)).joinToString(".")
        fun parse(host: String) = DesktopWarpProfile.parse(validConfig.replace("engage.cloudflareclient.com", host))
        for (suffix in listOf("", ".")) {
            assertTrue(parse(longest + suffix) is DesktopWarpProfileResult.Parsed)
            assertEquals(DesktopWarpProfileResult.InvalidProfile, parse(longest + "x" + suffix))
        }
    }

    private companion object {
        val validConfig = """
            [Interface]
            PrivateKey = AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=
            Address = 172.16.0.2, 2606:4700:110:8af5:7421:75f0:3c0f:f366
            DNS = 1.1.1.1, 2606:4700:4700::1111
            MTU = 1280

            [Peer]
            PublicKey = ${DesktopWarpAutoConfig.CLOUDFLARE_WARP_PEER_PUBKEY}
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = engage.cloudflareclient.com:4500
            PersistentKeepalive = 25
        """.trimIndent()
    }
}
