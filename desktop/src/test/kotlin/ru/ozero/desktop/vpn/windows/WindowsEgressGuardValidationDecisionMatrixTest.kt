package ru.ozero.desktop.vpn.windows

import java.lang.reflect.InvocationTargetException
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsEgressGuardValidationDecisionMatrixTest {
    @Test
    fun `underlay IPv4 classification accepts addresses immediately outside reserved ranges`() {
        listOf(
            "100.63.255.255", // immediately below 100.64.0.0/10
            "100.128.0.0", // immediately above 100.127.255.255/10
            "172.15.255.255", // immediately below 172.16.0.0/12
            "172.32.0.0", // immediately above 172.31.255.255/12
            "198.17.255.255", // immediately below 198.18.0.0/15
            "198.20.0.0", // immediately above 198.19.255.255/15
            "223.255.255.255", // immediately below 224.0.0.0/4
        ).forEach { address ->
            assertDoesNotThrow({ underlay(remoteAddress = address).validate(tunnelInterfaceIndex = 7) }, address)
        }
    }

    @Test
    fun `underlay IPv4 classification rejects both edges of reserved ranges`() {
        listOf(
            "100.64.0.0",
            "100.127.255.255",
            "172.16.0.0",
            "172.31.255.255",
            "198.18.0.0",
            "198.19.255.255",
            "224.0.0.0",
            "239.255.255.255",
            "240.0.0.0",
            "255.255.255.255",
        ).forEach { address ->
            assertThrows(IllegalArgumentException::class.java) {
                underlay(remoteAddress = address).validate(tunnelInterfaceIndex = 7)
            }
        }
    }

    @Test
    fun `IPv6 global unicast classification covers the inclusive prefix edges and documentation exclusion`() {
        listOf("2000::", "2001:db9::1", "3fff:ffff::1").forEach { address ->
            assertTrue(isGlobalUnicast(address), address)
        }
        listOf("1fff:ffff::1", "4000::1", "2001:db8::1").forEach { address ->
            assertTrue(!isGlobalUnicast(address), address)
        }
    }

    @Test
    fun `underlay flow rejects invalid local ownership and socket boundaries`() {
        val valid = underlay(remoteAddress = "1.1.1.1")
        val invalid = listOf(
            valid.copy(interfaceIndex = 0),
            valid.copy(interfaceIndex = 7),
            valid.copy(localPort = 0),
            valid.copy(localPort = 65_536),
            valid.copy(localAddress = "0.0.0.0"),
            valid.copy(localAddress = "169.254.1.1"),
            valid.copy(localAddress = "224.0.0.1"),
            valid.copy(localAddress = "::1"),
        )
        for (candidate in invalid) {
            assertThrows(IllegalArgumentException::class.java) {
                WindowsWfpConditions.buildUnderlayFlowPermit(7, candidate, interfaceLuid = 0x1234)
            }
        }
    }

    @Test
    fun `WARP flow validation checks each interface tuple address and socket predicate`() {
        val valid = warpFlow()
        val validPlan = mapOf(valid.remoteAddress to valid.interfaceIndex)

        assertDoesNotThrow {
            validateWarpFlow(valid, validPlan, setOf(valid.localAddress))
        }

        listOf(
            "non-positive selected interface" to valid.copy(interfaceIndex = 0),
            "endpoint absent from planned interfaces" to valid,
            "endpoint mapped to another interface" to valid,
            "selected interface name changed" to valid.copy(interfaceName = "different0"),
            "wrong remote port" to valid.copy(remotePort = 8443),
            "non-TCP protocol" to valid.copy(protocol = 17),
            "zero local port" to valid.copy(localPort = 0),
            "local port above uint16" to valid.copy(localPort = 65_536),
            "IPv6 local address" to valid.copy(localAddress = "2001:db8::2"),
            "noncanonical local address" to valid.copy(localAddress = "010.0.0.2"),
            "IPv6 remote endpoint" to valid.copy(remoteAddress = "2001:db8::2"),
            "noncanonical remote endpoint" to valid.copy(remoteAddress = "149.154.175.050"),
            "remote endpoint outside Telegram allowlist" to valid.copy(remoteAddress = "8.8.8.8"),
        ).forEach { (label, candidate) ->
            val interfaces = if (label == "endpoint absent from planned interfaces") {
                emptyMap()
            } else if (label == "endpoint mapped to another interface") {
                mapOf(candidate.remoteAddress to candidate.interfaceIndex + 1)
            } else {
                mapOf(candidate.remoteAddress to candidate.interfaceIndex)
            }
            assertThrows(IllegalArgumentException::class.java, {
                validateWarpFlow(candidate, interfaces, setOf(candidate.localAddress))
            }, label)
        }

        assertThrows(IllegalArgumentException::class.java) {
            validateWarpFlow(valid, validPlan, emptySet())
        }
    }

    @Test
    fun `WARP tuple permit builder refuses each broadening of its exact flow scope`() {
        val valid = warpFlow()
        val invalid = listOf(
            "zero local port" to valid.copy(localPort = 0),
            "local port above uint16" to valid.copy(localPort = 65_536),
            "IPv6 remote endpoint" to valid.copy(remoteAddress = "2001:db8::1"),
            "nonallowlisted remote endpoint" to valid.copy(remoteAddress = "1.0.0.1"),
            "wrong remote port" to valid.copy(remotePort = 80),
            "non-TCP protocol" to valid.copy(protocol = 17),
        )

        invalid.forEach { (label, candidate) ->
            assertThrows(IllegalArgumentException::class.java, {
                WindowsWfpConditions.buildWarpTelegramFlowPermitForTest(candidate, interfaceLuid = 0x1234)
            }, label)
        }

        assertDoesNotThrow {
            WindowsWfpConditions.buildWarpTelegramFlowPermitForTest(valid, interfaceLuid = 0x1234)
        }
    }

    private fun validateWarpFlow(
        flow: WindowsEgressGuard.WarpTelegramFlow,
        plannedInterfaces: Map<String, Int>,
        localAddresses: Set<String>,
        selectedName: String = "warp0",
    ) = WindowsWfpConditions.validateWarpTelegramFlowForTest(
        flow = flow,
        plannedInterfaces = plannedInterfaces,
        interfaceName = selectedName,
        localAddresses = localAddresses,
    )

    private fun underlay(remoteAddress: String) = WindowsEgressGuard.UnderlayFlow(
        interfaceIndex = 12,
        localAddress = "192.168.10.20",
        localPort = 51_234,
        remoteAddress = remoteAddress,
        remotePort = 443,
    )

    private fun warpFlow() = WindowsEgressGuard.WarpTelegramFlow(
        interfaceName = "warp0",
        interfaceIndex = 12,
        localAddress = "10.23.45.67",
        localPort = 52_144,
        remoteAddress = "149.154.175.50",
    )

    private fun isGlobalUnicast(address: String): Boolean {
        val method = WindowsEgressGuard::class.java.getDeclaredMethod("isGlobalUnicast", String::class.java)
            .apply { isAccessible = true }
        return try {
            method.invoke(WindowsEgressGuard, address) as Boolean
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    }
}
