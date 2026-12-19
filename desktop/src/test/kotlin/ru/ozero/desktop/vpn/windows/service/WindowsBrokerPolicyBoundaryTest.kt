package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.Request
import java.util.UUID

class WindowsBrokerPolicyBoundaryTest {
    private val request = UUID(1, 2)
    private val lease = UUID(3, 4)
    private val attachment = UUID(5, 6)
    private val protocol = WindowsNetworkBrokerProtocol
    private val plan = RoutePlan(
        interfaceName = RoutePlan.SINGBOX_LINUX_INTERFACE,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
        warpTelegramRoutes = listOf(WarpTelegramRoute("ozero123456789", "149.154.175.50/32")),
    )

    @Test
    fun `broker limits the combined frame size even when each route string fits`() {
        fun hostRoute(size: Int): String {
            val host = "192.0.2.1/"
            return host + "32".padStart(size - host.length, '0')
        }
        val routes = List(RoutePlan.MAX_PLAN_ENTRIES) { hostRoute(125) }
        val start = Request.Start(request, lease, plan.copy(addresses = routes, tunnelRoutes = routes))
        assertEquals(start, protocol.decodeRequest(protocol.encode(start)))

        val largePlan = start.plan.copy(bypassRoutes = List(4) { hostRoute(128) })
        val failure = assertThrows(IllegalArgumentException::class.java) {
            protocol.encode(start.copy(plan = largePlan))
        }
        assertEquals("Broker frame is too large", failure.message)
    }

    @Test
    fun `encoder rechecks a route list that grew after plan validation`() {
        val routes = MutableList(RoutePlan.MAX_PLAN_ENTRIES) { "198.51.100.8/32" }
        val start = Request.Start(request, lease, plan.copy(bypassRoutes = routes))
        assertEquals(start, protocol.decodeRequest(protocol.encode(start)))
        routes += "192.0.2.7/32"

        val failure = assertThrows(IllegalArgumentException::class.java) { protocol.encode(start) }
        assertEquals("Too many broker plan entries", failure.message)
    }

    @Test
    fun `WARP flow permits require a nonzero unsigned 16 bit socket port`() {
        val flow = Request.PermitWarpFlow(
            request, lease, UUID(7, 8), "ozero123456789", 1, "192.0.2.1", 1, "149.154.175.50",
        )
        listOf(1, 65_535).forEach { port ->
            val permit = flow.copy(localPort = port)
            assertEquals(permit, protocol.decodeRequest(protocol.encode(permit)))
        }
        listOf(0, 65_536).forEach { port ->
            val encoded = protocol.encode(flow.copy(localPort = port))
            assertThrows(IllegalArgumentException::class.java) { protocol.decodeRequest(encoded) }
        }
    }

    @Test
    fun `attachment identity must be distinct even in a forged frame`() {
        val detach = Request.DetachWarpPolicy(request, lease, attachment)
        val attach = Request.AttachWarpPolicy(request, lease, attachment, plan)
        listOf(detach.copy(attachmentId = lease), attach.copy(attachmentId = lease)).forEach {
            assertThrows(IllegalArgumentException::class.java) { protocol.encode(it) }
        }
        listOf(detach, attach).forEach {
            val encoded = protocol.encode(it)
            assertEquals(it, protocol.decodeRequest(encoded))
            encoded.copyInto(encoded, HEADER_BYTES + 32, HEADER_BYTES + 16, HEADER_BYTES + 32)
            val failure = assertThrows(IllegalArgumentException::class.java) { protocol.decodeRequest(encoded) }
            assertEquals("WARP attachment identity must be distinct", failure.message)
        }
    }

    @Test
    fun `attachment cannot smuggle an egress external or untargeted start plan`() {
        val attach = Request.AttachWarpPolicy(request, lease, attachment, plan)
        val prefix = protocol.encode(attach).copyOf(HEADER_BYTES + 48)
        listOf(
            plan.copy(egressOnly = true, tunnelRoutes = emptyList()),
            plan.copy(externalTunnel = true),
            plan.copy(warpTelegramRoutes = emptyList()),
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { protocol.encode(attach.copy(plan = invalid)) }
            val start = protocol.encode(Request.Start(request, lease, invalid))
            val forged = prefix + start.copyOfRange(HEADER_BYTES + 32, start.size)
            val failure = assertThrows(IllegalArgumentException::class.java) { protocol.decodeRequest(forged) }
            assertEquals(
                if (invalid.warpTelegramRoutes.isEmpty()) {
                    "WARP policy attachment requires WARP route targets"
                } else {
                    "WARP policy attachment must be an ordinary Windows policy route plan"
                },
                failure.message,
            )
        }
    }

    @Test
    fun `Windows broker refuses Linux policy routing options`() {
        listOf(
            plan.copy(fwmark = RoutePlan.MARKED_PROXY_FWMARK),
            plan.copy(externalTunnel = true, bridgeRouteTables = listOf(RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_BASE)),
        ).forEach {
            assertThrows(IllegalArgumentException::class.java) { protocol.encode(Request.Start(request, lease, it)) }
        }
    }

    @Test
    fun `oversized route counts fail before entry allocation or reads`() {
        val start = Request.Start(request, lease, plan.copy(warpTelegramRoutes = emptyList()))
        val frame = protocol.encode(start)
        assertEquals(start, protocol.decodeRequest(frame))
        frame[frame.lastIndex] = 65
        val warpFailure = assertThrows(IllegalArgumentException::class.java) { protocol.decodeRequest(frame) }
        assertEquals("Too many WARP Telegram route entries", warpFailure.message)
        frame[frame.lastIndex - 2] = 1
        frame[frame.lastIndex - 1] = 1
        val planFailure = assertThrows(IllegalArgumentException::class.java) { protocol.decodeRequest(frame) }
        assertEquals("Too many broker plan entries", planFailure.message)
    }

    @Test
    fun `WARP profile budget counts encoded bytes and rejects whitespace`() {
        val profile = "é".repeat((WindowsNetworkBrokerProtocol.MAX_FRAME_BYTES - 64) / 2)
        val start = Request.StartWarp(request, lease, profile, bypassLan = false, egressOnly = true)
        assertEquals(start, protocol.decodeRequest(protocol.encode(start)))
        listOf(" \t", profile + "x").forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { protocol.encode(start.copy(configIni = invalid)) }
        }
    }

    private companion object {
        const val HEADER_BYTES = 7
    }
}
