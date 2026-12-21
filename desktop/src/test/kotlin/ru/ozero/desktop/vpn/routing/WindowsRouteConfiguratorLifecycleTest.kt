package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsRouteConfiguratorLifecycleTest {
    @Test
    fun `lease removes only its owned routes in reverse order and closes idempotently`() {
        val backend = FakeBackend()
        val configurator = configurator(backend)

        val lease = configurator.activate(plan())
        lease.close()
        lease.close()

        assertEquals(listOf("203.0.113.8/32", "198.18.0.0/15"), backend.added.map { it.destinationPrefix })
        assertEquals(listOf("198.18.0.0/15", "203.0.113.8/32"), backend.removed.map { it.destinationPrefix })
        assertEquals(2, backend.removed.size)
    }

    @Test
    fun `failed activation retains incomplete rollback in a retryable cleanup lease`() {
        val backend = FakeBackend(
            failAddPrefix = "198.18.0.0/15",
            failRemoveOnceFor = "203.0.113.8/32",
        )
        val configurator = configurator(backend)

        val failure = assertThrows(RouteConfigurationException::class.java) {
            configurator.activate(plan())
        }
        val cleanup = failure.pendingCleanup

        assertTrue(failure.message.orEmpty().contains("rollback is incomplete"))
        assertTrue(cleanup != null)
        assertEquals(
            listOf("198.18.0.0/15", "203.0.113.8/32"),
            backend.removed.map { it.destinationPrefix },
        )

        cleanup!!.close()

        assertEquals("203.0.113.8/32", backend.removed.last().destinationPrefix)
        assertFalse(backend.removeFailuresRemain())
    }

    @Test
    fun `conflicting preexisting route aborts before any owned route is installed`() {
        val backend = FakeBackend(existing = listOf(RouteEntry("198.18.0.0/15", 99, "0.0.0.0", 10)))
        val configurator = configurator(backend)

        assertThrows(RouteConfigurationException::class.java) {
            configurator.activate(plan())
        }

        assertTrue(backend.added.isEmpty())
        assertTrue(backend.removed.isEmpty())
    }

    @Test
    fun `non-Windows invocation fails before opening the route backend`() {
        var backendOpened = false
        val configurator = WindowsRouteConfigurator(
            isWindows = { false },
            backendFactory = {
                backendOpened = true
                FakeBackend()
            },
            recoverOrphanedGuard = {},
        )

        assertThrows(IllegalArgumentException::class.java) {
            configurator.activate(plan())
        }

        assertFalse(backendOpened)
    }

    @Test
    fun `matching preexisting bypass route is preserved when the tunnel lease closes`() {
        val backend = FakeBackend(
            existing = listOf(RouteEntry("203.0.113.8/32", 2, "192.0.2.1", 40)),
        )
        val configurator = configurator(backend)

        configurator.activate(plan()).close()

        assertEquals(listOf("198.18.0.0/15"), backend.added.map { it.destinationPrefix })
        assertEquals(listOf("198.18.0.0/15"), backend.removed.map { it.destinationPrefix })
    }

    @Test
    fun `matching preexisting full tunnel routes remain unowned across guarded lease close`() {
        val existing = listOf(
            RouteEntry("203.0.113.8/32", 2, "192.0.2.1", 5),
            RouteEntry("0.0.0.0/0", 7, "0.0.0.0", 6),
        )
        val backend = FakeBackend(existing = existing)
        val guardRequests = mutableListOf<WindowsEgressGuardRequest>()
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = { backend },
            recoverOrphanedGuard = {},
            acquireEgressGuard = { request ->
                guardRequests += request
                AutoCloseable { }
            },
        )
        val fullTunnelPlan = plan().copy(tunnelRoutes = listOf("0.0.0.0/0"))

        val lease = configurator.activate(fullTunnelPlan)

        assertTrue(backend.added.isEmpty())
        assertEquals(1, guardRequests.size)
        assertTrue(guardRequests.single().ownedRoutes.isEmpty())
        lease.close()

        assertTrue(backend.removed.isEmpty())
    }

    @Test
    fun `mixed existing bypass tunnel and WARP routes leave only missing route owned by the lease`() {
        val endpoint = "149.154.175.50"
        val existing = listOf(
            RouteEntry("203.0.113.8/32", 2, "192.0.2.1", 5),
            RouteEntry("0.0.0.0/1", 7, "0.0.0.0", 6),
            RouteEntry("$endpoint/32", 12, "0.0.0.0", 7),
        )
        val backend = FakeBackend(
            existing = existing,
            upstreamsByAddress = mapOf(
                "203.0.113.8" to UpstreamRoute(7, 2, "192.0.2.1", "0.0.0.0/0", true),
                endpoint to UpstreamRoute(7, 12, "0.0.0.0", "$endpoint/32", false),
            ),
            bridgeAdapters = mapOf("ozero-warp" to "BRIDGE|12|ozero-warp|Up|False"),
        )
        var guardRequest: WindowsEgressGuardRequest? = null
        var guardClosed = false
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = { backend },
            recoverOrphanedGuard = {},
            acquireEgressGuard = { request ->
                guardRequest = request
                AutoCloseable { guardClosed = true }
            },
        )
        val plan = RoutePlan(
            interfaceName = "ozero-policy",
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
            bypassRoutes = listOf("203.0.113.8/32"),
            warpTelegramRoutes = listOf(WarpTelegramRoute("ozero-warp", "$endpoint/32")),
        )

        val lease = configurator.activate(plan)

        assertEquals(listOf("128.0.0.0/1"), backend.added.map { it.destinationPrefix })
        assertEquals(listOf("128.0.0.0/1"), guardRequest?.ownedRoutes?.map { it.destinationPrefix })
        assertFalse(guardClosed)
        lease.close()

        assertEquals(listOf("128.0.0.0/1"), backend.removed.map { it.destinationPrefix })
        assertTrue(guardClosed)
        assertTrue(existing.all { route -> backend.removed.none { it.destinationPrefix == route.destinationPrefix } })
    }

    @Test
    fun `IPv4 bypass peer drift after installation rolls back the owned routes`() {
        val backend = FakeBackend(
            routeSelectionsByAddress = mapOf(
                "203.0.113.8" to listOf(
                    UpstreamRoute(7, 2, "192.0.2.1", "0.0.0.0/0", true),
                    UpstreamRoute(7, 2, "192.0.2.254", "0.0.0.0/0", true),
                ),
            ),
        )
        val configurator = configurator(backend)

        val failure = assertThrows(RouteConfigurationException::class.java) {
            configurator.activate(plan())
        }

        assertTrue(failure.message.orEmpty().contains("Could not prove bypass endpoint 203.0.113.8"))
        assertEquals(
            listOf("203.0.113.8/32", "198.18.0.0/15"),
            backend.added.map { it.destinationPrefix },
        )
        assertEquals(
            listOf("198.18.0.0/15", "203.0.113.8/32"),
            backend.removed.map { it.destinationPrefix },
        )
    }

    @Test
    fun `WARP allowlisted host route resolves to its separate owned adapter and is cleaned up`() {
        val endpoint = "149.154.175.50"
        val warpInterface = "ozero-warp"
        val backend = FakeBackend(
            bridgeAdapters = mapOf(warpInterface to "BRIDGE|12|$warpInterface|Up|False"),
        )
        var guardRequest: WindowsEgressGuardRequest? = null
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = { backend },
            recoverOrphanedGuard = {},
            acquireEgressGuard = { request ->
                guardRequest = request
                AutoCloseable { }
            },
        )
        val routePlan = RoutePlan(
            interfaceName = "ozero-policy",
            addresses = listOf("10.64.0.2/32"),
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
            bypassRoutes = listOf("203.0.113.8/32"),
            warpTelegramRoutes = listOf(WarpTelegramRoute(warpInterface, "$endpoint/32")),
        )

        val lease = configurator.activate(routePlan)

        val exactRoute = backend.added.single { it.destinationPrefix == "$endpoint/32" }
        assertEquals(12, exactRoute.interfaceIndex)
        assertEquals("0.0.0.0", exactRoute.nextHop)
        assertEquals(7, guardRequest?.tunnelInterfaceIndex)
        assertEquals(12, guardRequest?.warpTelegramEndpoints?.single()?.interfaceIndex)
        assertTrue(
            guardRequest?.ownedRoutes?.any {
                it.destinationPrefix == "$endpoint/32" && it.interfaceIndex == 12
            } == true
        )
        val selected = backend.findRoute(routePlan.interfaceName, endpoint)
        assertEquals(7, selected.tunnelIfIndex)
        assertEquals(12, selected.interfaceIndex)
        assertEquals("$endpoint/32", selected.selectedPrefix)
        lease.close()
        val removedWarpRoute = backend.removed.single { it.destinationPrefix == "$endpoint/32" }
        assertEquals(12, removedWarpRoute.interfaceIndex)
    }

    @Test
    fun `WARP route verification drift removes every owned route before releasing the guard`() {
        val endpoint = "149.154.175.50"
        val backend = FakeBackend(
            bridgeAdapters = mapOf("ozero-warp" to "BRIDGE|12|ozero-warp|Up|False"),
            routeSelectionsByAddress = mapOf(
                endpoint to listOf(UpstreamRoute(7, 2, "192.0.2.1", "0.0.0.0/0", true)),
            ),
        )
        var guardCloseCount = 0
        var guardRequest: WindowsEgressGuardRequest? = null
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = { backend },
            recoverOrphanedGuard = {},
            acquireEgressGuard = { request ->
                guardRequest = request
                AutoCloseable {
                    assertEquals(backend.added.size, backend.removed.size)
                    guardCloseCount++
                }
            },
        )
        val routePlan = RoutePlan(
            interfaceName = "ozero-policy",
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
            bypassRoutes = listOf("203.0.113.8/32"),
            warpTelegramRoutes = listOf(WarpTelegramRoute("ozero-warp", "$endpoint/32")),
        )

        val failure = assertThrows(RouteConfigurationException::class.java) {
            configurator.activate(routePlan)
        }

        assertEquals("Could not prove Telegram endpoint $endpoint/32 uses the WARP interface", failure.message)
        assertTrue(guardRequest?.ownedRoutes?.any { it.destinationPrefix == "$endpoint/32" } == true)
        assertEquals(4, backend.added.size)
        assertEquals(
            backend.added.map {
                it.destinationPrefix
            }.reversed(),
            backend.removed.map { it.destinationPrefix }
        )
        assertEquals(1, guardCloseCount)
    }

    @Test
    fun `WARP route rejects missing or hardware adapter identities before mutating routes`() {
        val endpoint = "149.154.175.50"
        val routePlan = RoutePlan(
            interfaceName = "ozero-policy",
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
            bypassRoutes = listOf("203.0.113.8/32"),
            warpTelegramRoutes = listOf(WarpTelegramRoute("ozero-warp", "$endpoint/32")),
        )
        listOf(
            FakeBackend(),
            FakeBackend(bridgeAdapters = mapOf("ozero-warp" to "BRIDGE|12|ozero-warp|Up|True")),
            FakeBackend(bridgeAdapters = mapOf("ozero-warp" to "BRIDGE|12|ozero-other|Up|False")),
        ).forEach { backend ->
            val configurator = configurator(backend)

            assertThrows(RouteConfigurationException::class.java) {
                configurator.activate(routePlan)
            }
            assertTrue(backend.added.isEmpty())
            assertTrue(backend.removed.isEmpty())
        }
    }

    @Test
    fun `bypass route is rejected if its selected upstream is the tunnel interface`() {
        val backend = FakeBackend(upstream = UpstreamRoute(7, 7, "192.0.2.1", "0.0.0.0/0", true))
        val configurator = configurator(backend)

        assertThrows(RouteConfigurationException::class.java) {
            configurator.activate(plan())
        }

        assertTrue(backend.added.isEmpty())
        assertTrue(backend.removed.isEmpty())
    }

    @Test
    fun `dual stack bypass startup rejects an ambiguous tunnel adapter snapshot before route mutation`() {
        val backend = FakeBackend(
            upstreamsByAddress = mapOf(
                "203.0.113.8" to UpstreamRoute(7, 2, "192.0.2.1", "0.0.0.0/0", true),
                "2001:db8::8" to UpstreamRoute(8, 3, "2001:db8::1", "::/0", true),
            ),
        )
        val configurator = configurator(backend)
        val dualStackPlan = plan().copy(
            bypassRoutes = listOf("203.0.113.8/32", "2001:db8::8/128"),
            tunnelRoutes = listOf("0.0.0.0/1", "::/1"),
        )

        val failure = assertThrows(RouteConfigurationException::class.java) {
            configurator.activate(dualStackPlan)
        }

        assertEquals(
            "Windows tunnel adapter identity changed while taking the route snapshot",
            failure.message,
        )
        assertTrue(backend.added.isEmpty())
        assertTrue(backend.removed.isEmpty())
    }

    @Test
    fun `dual stack bypass startup leases exact v4 and v6 upstream routes`() {
        val backend = FakeBackend(
            upstreamsByAddress = mapOf(
                "203.0.113.8" to UpstreamRoute(7, 2, "192.0.2.1", "0.0.0.0/0", true),
                "2001:db8::8" to UpstreamRoute(7, 3, "2001:db8::1", "::/0", true),
            ),
        )
        val configurator = configurator(backend)
        val dualStackPlan = plan().copy(
            bypassRoutes = listOf("203.0.113.8/32", "2001:db8::8/128"),
            tunnelRoutes = listOf("0.0.0.0/1", "::/1"),
        )

        val lease = configurator.activate(dualStackPlan)

        assertEquals(
            listOf("203.0.113.8/32" to 2, "2001:db8::8/128" to 3),
            backend.added.take(2).map { it.destinationPrefix to it.interfaceIndex },
        )
        lease.close()
        assertEquals(
            backend.added.map { it.destinationPrefix }.reversed(),
            backend.removed.map { it.destinationPrefix },
        )
    }

    @Test
    fun `WARP route rejects any conflicting host tuple even when a matching one exists`() {
        val expected = RouteEntry("149.154.175.50/32", 12, "0.0.0.0", 10)
        for (conflict in listOf(expected.copy(interfaceIndex = 7), expected.copy(nextHop = "192.0.2.1"))) {
            val backend = FakeBackend(
                existing = listOf(expected, conflict),
                bridgeAdapters = mapOf("ozero-warp" to "BRIDGE|12|ozero-warp|Up|False"),
            )
            val configurator = WindowsRouteConfigurator(
                isWindows = { true },
                backendFactory = { backend },
                recoverOrphanedGuard = {},
                acquireEgressGuard = { error("Conflicts must be detected before guard acquisition") },
            )
            val failure = assertThrows(RouteConfigurationException::class.java) {
                configurator.activate(warpPlan())
            }
            assertEquals("Existing route for 149.154.175.50/32 conflicts with its WARP route", failure.message)
            assertTrue(backend.added.isEmpty())
            assertTrue(backend.removed.isEmpty())
        }
    }

    @Test
    fun `WARP prefix or tunnel drift retains the guard until the failed host removal succeeds`() {
        val selected = UpstreamRoute(7, 12, "0.0.0.0", "149.154.175.50/32", false)
        for (drift in listOf(selected.copy(tunnelIfIndex = 8), selected.copy(selectedPrefix = "149.154.175.0/24"))) {
            val backend = FakeBackend(
                bridgeAdapters = mapOf("ozero-warp" to "BRIDGE|12|ozero-warp|Up|False"),
                upstreamsByAddress = mapOf("149.154.175.50" to drift),
                failRemoveOnceFor = selected.selectedPrefix,
            )
            var released = 0
            val configurator = WindowsRouteConfigurator(
                isWindows = { true },
                backendFactory = { backend },
                recoverOrphanedGuard = {},
                acquireEgressGuard = { AutoCloseable { released++ } },
            )
            val failure = assertThrows(RouteConfigurationException::class.java) {
                configurator.activate(warpPlan())
            }
            assertTrue(failure.cause?.message.orEmpty().contains("Could not prove Telegram endpoint"))
            assertEquals(backend.added.reversed(), backend.removed)
            assertEquals(0, released)
            val retry = checkNotNull(failure.pendingCleanup)
            retry.close()
            retry.close()
            assertEquals(backend.added.reversed() + backend.added.last(), backend.removed)
            assertEquals(1, released)
        }
    }

    @Test
    fun `WARP preflight rejects unguarded policies and disallowed targets before querying Windows`() {
        val configurator = WindowsRouteConfigurator(
            isWindows = { true },
            backendFactory = { error("Invalid plans must fail before route lookup") },
            recoverOrphanedGuard = {},
        )
        assertThrows(IllegalArgumentException::class.java) {
            configurator.activate(warpPlan().copy(tunnelRoutes = listOf("198.18.0.0/15")))
        }
        assertThrows(IllegalArgumentException::class.java) { configurator.verifyEgressTarget(warpPlan()) }
        for (address in listOf("2001:db8::1", "192.0.2.1")) {
            assertThrows(IllegalArgumentException::class.java) {
                configurator.verifyWarpTelegramRoute("ozero-warp", address)
            }
        }
    }

    private fun warpPlan() = plan().copy(
        tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
        warpTelegramRoutes = listOf(WarpTelegramRoute("ozero-warp", "149.154.175.50/32")),
    )

    private fun configurator(backend: FakeBackend) = WindowsRouteConfigurator(
        isWindows = { true },
        backendFactory = { backend },
        recoverOrphanedGuard = {},
    )

    private fun plan() = RoutePlan(
        interfaceName = "ozero-test",
        fwmark = null,
        tunnelRoutes = listOf("198.18.0.0/15"),
        bypassRoutes = listOf("203.0.113.8/32"),
    )

    private class FakeBackend(
        private val existing: List<RouteEntry> = emptyList(),
        private val upstream: UpstreamRoute = UpstreamRoute(7, 2, "192.0.2.1", "0.0.0.0/0", true),
        private val upstreamsByAddress: Map<String, UpstreamRoute> = emptyMap(),
        private val routeSelectionsByAddress: Map<String, List<UpstreamRoute>> = emptyMap(),
        private val bridgeAdapters: Map<String, String> = emptyMap(),
        private val failAddPrefix: String? = null,
        private val failRemoveOnceFor: String? = null,
    ) : WindowsRouteBackend {
        override fun owner(interfaceIndex: Int, expectedName: String) =
            ru.ozero.desktop.vpn.routing.WindowsDnsOwner(
                interfaceIndex,
                "00000000-0000-0000-0000-000000000001",
                expectedName,
            )

        val added = mutableListOf<RouteEntry>()
        val removed = mutableListOf<RouteEntry>()
        private var removeFailureAvailable = failRemoveOnceFor != null
        private val addressLookupCounts = mutableMapOf<String, Int>()

        override fun findRoute(interfaceName: String, address: String): UpstreamRoute {
            routeSelectionsByAddress[address]?.let { selections ->
                val lookupIndex = addressLookupCounts.getOrDefault(address, 0)
                addressLookupCounts[address] = lookupIndex + 1
                return selections[lookupIndex.coerceAtMost(selections.lastIndex)]
            }
            upstreamsByAddress[address]?.let { return it }
            val ownedWarpRoute = if (
                ru.ozero.desktop.engines.tgwss.TelegramDestination.resolve(address, 443) != null
            ) {
                added.singleOrNull { it.destinationPrefix == "$address/32" }
            } else {
                null
            }
            if (ownedWarpRoute != null) {
                return UpstreamRoute(
                    tunnelIfIndex = upstream.tunnelIfIndex,
                    interfaceIndex = ownedWarpRoute.interfaceIndex,
                    nextHop = ownedWarpRoute.nextHop,
                    selectedPrefix = ownedWarpRoute.destinationPrefix,
                    hardwareInterface = false,
                )
            }
            return upstream
        }

        override fun findBridgeAdapter(interfaceName: String) = bridgeAdapters[interfaceName].orEmpty()

        override fun existingRoutes(prefix: String) = existing.filter { it.destinationPrefix == prefix }

        override fun addRoute(entry: RouteEntry) {
            if (entry.destinationPrefix == failAddPrefix) {
                throw RouteConfigurationException("simulated route installation failure")
            }
            added += entry
        }

        override fun removeRoute(entry: RouteEntry) {
            removed += entry
            if (entry.destinationPrefix == failRemoveOnceFor && removeFailureAvailable) {
                removeFailureAvailable = false
                throw RouteConfigurationException("simulated rollback removal failure")
            }
        }

        override fun snapshot(interfaceIndex: Int) = WindowsDnsSnapshot(emptyList(), emptyList())

        override fun set(interfaceIndex: Int, ipv4: List<String>, ipv6: List<String>) = Unit

        fun removeFailuresRemain() = removeFailureAvailable
    }
}
