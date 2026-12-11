package ru.ozero.desktop.engines.singbox

import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.fptn.DesktopFptnEgressTarget
import ru.ozero.desktop.engines.warp.DesktopWarpEgressTarget
import ru.ozero.desktop.vpn.routing.RoutePlan

class SingboxPolicyBridgeExitTest {
    @Test
    fun `FPTN bridge distinguishes missing interface from completed process and releases its owner`() {
        val exit = CompletableFuture<Int>()
        val readiness = CompletableFuture<Unit>()
        var present = true
        var closed = false
        val target = DesktopFptnEgressTarget(
            RoutePlan.FPTN_WINDOWS_INTERFACE,
            listOf("10.2.0.2/32", "fd00::2/128"),
            1400,
            listOf("192.0.2.1"),
            null,
            readiness,
            exit,
            processAlive = { true },
            interfaceExists = { present },
        )
        val bridge = PolicyTunTargetBridge.fromFptn("fptn", target) { closed = true }
        bridge.use {
            assertTrue(it.supportsIpv6)
            assertSame(exit, it.exitSignal())
            assertTrue(it.isExited())
            readiness.complete(Unit)
            assertFalse(it.isExited())
            present = false
            assertTrue(it.isExited())
            present = true
            assertFalse(it.isExited())
            exit.complete(19)
            assertTrue(it.isExited())
            assertEquals(19, it.exitSignal()?.toCompletableFuture()?.get())
            assertFalse(closed)
        }
        assertTrue(closed)
    }

    @Test
    fun `WARP bridge reports loss of its runtime even when its exit signal is pending`() {
        val target = DesktopWarpEgressTarget(
            "ozero-warp", 1280, listOf("10.0.0.2/32"), listOf("192.0.2.1"),
            parentHelperLeaseId = null, ready = true, peerHandshakeConfirmed = false,
        )
        var alive = true
        val exit = CompletableFuture<Int>()
        var closed = false
        val bridge = PolicyTunTargetBridge.fromWarp("warp", target, AutoCloseable { closed = true }, { alive }, exit)
        bridge.use {
            assertFalse(it.supportsIpv6)
            assertFalse(it.isExited())
            assertSame(exit, it.exitSignal())
            assertEquals(target.interfaceName, it.outboundJson().getString("interface"))
            alive = false
            assertTrue(it.isExited())
            assertFalse(exit.isDone)
        }
        assertTrue(closed)
    }
}
