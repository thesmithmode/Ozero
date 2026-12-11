package ru.ozero.desktop.vpn.windows

import java.lang.reflect.InvocationTargetException
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsEgressGuardRequestValidationMatrixTest {
    @Test
    fun `request validation rejects invalid tunnel endpoint and resource limits`() {
        val tooManyEndpoints = List(513) { index ->
            WindowsEgressGuard.BypassEndpoint("8.8.8.${index % 254 + 1}", index + 2, hardwareInterface = true)
        }
        val route = WindowsEgressGuard.OwnedRoute("0.0.0.0/0", 12, "192.0.2.1", 10)

        listOf(
            "zero tunnel interface" to { validate(tunnelInterfaceIndex = 0) },
            "no upstream endpoint" to { validate(bypassEndpoints = emptyList()) },
            "upstream endpoint limit" to { validate(bypassEndpoints = tooManyEndpoints) },
            "WARP endpoint limit" to {
                validate(
                    warpTelegramEndpoints = List(513) { index ->
                        WindowsEgressGuard.WarpTelegramEndpoint("149.154.175.50", index + 2)
                    },
                )
            },
            "owned route recovery limit" to { validate(ownedRoutes = List(1025) { route }) },
            "protected prefix limit" to { validate(protectedNetworks = List(513) { "10.0.0.0/8" }) },
        ).forEach { (case, action) ->
            assertThrows(IllegalArgumentException::class.java, action, case)
        }

        assertDoesNotThrow { validate(ownedRoutes = listOf(route), protectedNetworks = listOf("10.0.0.0/8")) }
    }

    @Test
    fun `request validation rejects noncanonical and unsafe endpoint tuples`() {
        val valid = WindowsEgressGuard.BypassEndpoint("8.8.8.8", 12, hardwareInterface = true)
        val duplicate = listOf(valid, valid)
        val invalidEndpoints = listOf(
            "noncanonical address" to valid.copy(address = "008.008.008.008"),
            "invalid interface index" to valid.copy(interfaceIndex = 0),
            "tunnel interface" to valid.copy(interfaceIndex = 7),
            "unverified interface" to valid.copy(hardwareInterface = false),
        )

        invalidEndpoints.forEach { (case, endpoint) ->
            assertThrows(IllegalArgumentException::class.java, { validate(bypassEndpoints = listOf(endpoint)) }, case)
        }
        assertThrows(IllegalArgumentException::class.java, { validate(bypassEndpoints = duplicate) }, "duplicate tuple")
    }

    @Test
    fun `request validation rejects invalid protected prefixes and owned route tuples`() {
        val invalidRequests = listOf(
            "noncanonical protected prefix" to { validate(protectedNetworks = listOf("10.1.2.3/24")) },
            "noncanonical route prefix" to {
                validate(ownedRoutes = listOf(WindowsEgressGuard.OwnedRoute("10.1.2.3/24", 12, "10.1.2.1", 10)))
            },
            "zero route interface" to {
                validate(ownedRoutes = listOf(WindowsEgressGuard.OwnedRoute("10.1.2.0/24", 0, "10.1.2.1", 10)))
            },
            "negative route metric" to {
                validate(ownedRoutes = listOf(WindowsEgressGuard.OwnedRoute("10.1.2.0/24", 12, "10.1.2.1", -1)))
            },
            "mixed route address families" to {
                validate(ownedRoutes = listOf(WindowsEgressGuard.OwnedRoute("10.1.2.0/24", 12, "2001:db8::1", 10)))
            },
        )

        invalidRequests.forEach { (case, action) ->
            assertThrows(IllegalArgumentException::class.java, action, case)
        }
    }

    @Test
    fun `underlay flow validation rejects missing interface invalid ports and noncanonical addresses`() {
        val invalidFlows = listOf(
            underlayFlow(interfaceIndex = 0),
            underlayFlow(localPort = 0),
            underlayFlow(localPort = 65_536),
            underlayFlow(localAddress = "192.168.10.020"),
            underlayFlow(remoteAddress = "149.154.175.050"),
            underlayFlow(localAddress = "2001:db8::1"),
        )

        invalidFlows.forEach { flow ->
            assertThrows(IllegalArgumentException::class.java) { flow.validate(tunnelInterfaceIndex = 7) }
        }
    }

    private fun validate(
        tunnelInterfaceIndex: Int = 7,
        bypassEndpoints: List<WindowsEgressGuard.BypassEndpoint> = listOf(
            WindowsEgressGuard.BypassEndpoint("8.8.8.8", 12, hardwareInterface = true),
        ),
        ownedRoutes: List<WindowsEgressGuard.OwnedRoute> = emptyList(),
        protectedNetworks: List<String> = emptyList(),
        warpTelegramEndpoints: List<WindowsEgressGuard.WarpTelegramEndpoint> = emptyList(),
    ) {
        val method = WindowsEgressGuard::class.java.getDeclaredMethod(
            "validateRequest",
            Int::class.javaPrimitiveType,
            List::class.java,
            List::class.java,
            List::class.java,
            List::class.java,
        ).apply { isAccessible = true }

        try {
            method.invoke(
                WindowsEgressGuard,
                tunnelInterfaceIndex,
                bypassEndpoints,
                ownedRoutes,
                protectedNetworks,
                warpTelegramEndpoints,
            )
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    }

    private fun underlayFlow(
        interfaceIndex: Int = 12,
        localAddress: String = "192.168.10.20",
        localPort: Int = 51_234,
        remoteAddress: String = "149.154.175.50",
    ) = WindowsEgressGuard.UnderlayFlow(
        interfaceIndex = interfaceIndex,
        localAddress = localAddress,
        localPort = localPort,
        remoteAddress = remoteAddress,
        remotePort = 443,
    )
}
