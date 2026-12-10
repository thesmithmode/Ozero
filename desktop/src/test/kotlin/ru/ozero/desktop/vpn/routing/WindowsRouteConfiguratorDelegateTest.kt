package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsRouteConfiguratorDelegateTest {
    @Test
    fun `validated route activation and cleanup are delegated without opening native backend`() {
        val plan = routePlan()
        var delegatedPlan: RoutePlan? = null
        var delegateCloseCount = 0
        var backendOpenCount = 0
        val lease = AutoCloseable { delegateCloseCount++ }
        val delegate = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                delegatedPlan = plan
                return lease
            }
        }
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = {
                backendOpenCount++
                error("delegated activation must not open PowerShell backend")
            },
            recoverOrphanedGuard = { error("delegated activation must not recover native guard") },
            routeDelegate = delegate,
        )

        val actualLease = configurator.activate(plan)
        assertSame(lease, actualLease)
        assertSame(plan, delegatedPlan)
        assertEquals(0, backendOpenCount)

        actualLease.close()
        assertEquals(1, delegateCloseCount)
    }

    @Test
    fun `Windows safety checks reject Linux plan details before delegated activation`() {
        var delegateCalls = 0
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = { error("validation must precede backend access") },
            recoverOrphanedGuard = {},
            routeDelegate = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    delegateCalls++
                    return AutoCloseable {}
                }
            },
        )

        assertThrows(IllegalArgumentException::class.java) {
            configurator.activate(routePlan().copy(fwmark = RoutePlan.MARKED_PROXY_FWMARK))
        }
        assertThrows(IllegalArgumentException::class.java) {
            configurator.activate(routePlan().copy(interfaceName = "eth0"))
        }
        assertEquals(0, delegateCalls)
    }

    private fun routePlan() = RoutePlan(
        interfaceName = "ozero-delegate",
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )
}
