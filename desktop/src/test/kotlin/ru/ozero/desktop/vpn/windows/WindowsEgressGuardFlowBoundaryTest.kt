package ru.ozero.desktop.vpn.windows

import com.sun.jna.Memory
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

class WindowsEgressGuardFlowBoundaryTest {
    private val guard = WindowsEgressGuard
    private val warp = WindowsEgressGuard.WarpTelegramFlow("ozero", 12, "10.0.0.1", 50123, "149.154.175.50")
    private val underlay = WindowsEgressGuard.UnderlayFlow(3, "192.168.1.1", 50124, warp.remoteAddress, 443)
    private val direct = WindowsEgressGuard.DirectFlow(3, "192.168.1.1", 50124, warp.remoteAddress, 443, 6)

    @Test
    fun `closed or partially released guards reject both flow types before adapter access`() {
        var closeCalls = 0
        var removals = 0
        val active = AtomicBoolean()
        val lifecycle = WindowsGuardLifecycle(active) {
            WindowsEgressGuard.SemaphoreLease({ 1 }, { if (++closeCalls == 1) 0 else 1 })
        }
        val lease = lifecycle.acquire { { removals++ } }
        val guardLease = guardLease(lease)
        assertThrows(WindowsEgressGuardException::class.java) { guardLease.close() }
        assertTrue(active.get())
        assertTrue(lease.isFiltersRemoved)
        for (closed in listOf(false, true)) {
            if (closed) guardLease.close()
            for ((method, flow) in listOf(
                "permitUnderlayFlow" to underlay,
                "prepareUnderlayFlow" to underlay,
                "prepareDirectFlow" to direct,
                "permitWarpTelegramFlow" to warp,
            )) {
                val failure = assertThrows(IllegalStateException::class.java) { call(guardLease, method, flow) }
                assertEquals("The Windows egress guard is closing", failure.message)
            }
        }
        assertFalse(active.get())
        assertEquals(1, removals)
        assertEquals(2, closeCalls)
    }

    @Test
    fun `active guard rejects stale and unplanned adapter tuples before creating a WFP session`() {
        val loopback = checkNotNull(NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress()))
        val lifecycle = WindowsGuardLifecycle(AtomicBoolean()) { WindowsEgressGuard.SemaphoreLease({ 1 }, { 1 }) }
        guardLease(lifecycle.acquire { {} }).use { lease ->
            val missing = assertThrows(IllegalArgumentException::class.java) {
                call(lease, "permitWarpTelegramFlow", warp.copy(interfaceName = "ozero-missing-adapter"))
            }
            assertEquals("WARP scoped interface does not exist", missing.message)
            val stale = assertThrows(IllegalArgumentException::class.java) {
                call(lease, "permitWarpTelegramFlow", warp.copy(interfaceName = loopback.name, interfaceIndex = 0))
            }
            assertEquals("WARP scoped flow interface identity changed", stale.message)
            assertThrows(IllegalArgumentException::class.java) {
                val unplanned = warp.copy(interfaceName = loopback.name, interfaceIndex = loopback.index)
                call(lease, "permitWarpTelegramFlow", unplanned)
            }
            assertThrows(IllegalArgumentException::class.java) {
                call(lease, "permitUnderlayFlow", underlay.copy(interfaceIndex = 7))
            }
        }
    }

    @Test
    fun `noncanonical IPv6 flow literals are rejected before family validation`() {
        for (candidate in listOf(
            underlay.copy(localAddress = "2001:0db8::1"),
            underlay.copy(remoteAddress = "2001:0db8::1"),
        )) {
            val failure = assertThrows(IllegalArgumentException::class.java) { candidate.validate(7) }
            assertEquals("Underlay flow addresses must be canonical numeric literals", failure.message)
        }
    }

    @Test
    fun `endpoint preflight distinguishes noncanonical addresses from unsupported WARP families`() {
        val upstream = WindowsEgressGuard.BypassEndpoint("2001:db8::1", 3, true)
        val invalid = upstream.copy(address = "2001:0db8::1")
        fun validate(
            endpoint: WindowsEgressGuard.BypassEndpoint,
            targets: List<WindowsEgressGuard.WarpTelegramEndpoint>,
        ) {
            call(guard, "validateRequest", 7, listOf(endpoint), emptyList<Any>(), emptyList<String>(), targets)
        }
        validate(upstream, emptyList())
        val failure = assertThrows(IllegalArgumentException::class.java) { validate(invalid, emptyList()) }
        assertEquals("WFP endpoint address must be canonical numeric IP", failure.message)
        for (address in listOf(upstream.address, invalid.address)) {
            val rejected = assertThrows(IllegalArgumentException::class.java) {
                validate(upstream, listOf(WindowsEgressGuard.WarpTelegramEndpoint(address, 12)))
            }
            assertEquals("WARP scoped endpoint must be a canonical IPv4 literal", rejected.message)
        }
    }

    @Test
    fun `zero length prefixes cannot match across address families`() {
        val v4 = InetAddress.getByName("192.0.2.1").address
        val v6 = InetAddress.getByName("2001:db8::1").address
        assertEquals(true, call(guard, "matchesPrefix", v4, "0.0.0.0/0"))
        assertEquals(true, call(guard, "matchesPrefix", v6, "::/0"))
        assertEquals(false, call(guard, "matchesPrefix", v4, "::/0"))
        assertEquals(false, call(guard, "matchesPrefix", v6, "0.0.0.0/0"))
        assertEquals(true, call(guard, "isGlobalUnicast", "2001:cb8::1"))
        assertEquals(false, call(guard, "isGlobalUnicast", "2001:db8::1"))
    }

    @Test
    fun `invalid adapter index fails before native LUID resolution`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            WindowsWfpConditions.buildWarpTelegramFlowPermit(warp.copy(interfaceIndex = 0))
        }
        assertEquals("Invalid network interface index", failure.message)
    }

    @Test
    fun `WFP unsigned condition values reject truncation and preserve the high bit`() {
        for ((method, maximum) in listOf("uint8Value" to 255, "uint16Value" to 65535)) {
            for (invalid in listOf(-1, maximum + 1)) {
                assertThrows(IllegalArgumentException::class.java) { call(guard, method, invalid) }
            }
            for (value in listOf(0, maximum)) {
                val condition = call(guard, method, value) as WindowsWfpNative.ConditionUnion
                val encoded = if (maximum == 255) {
                    condition.getPointer().getByte(0).toInt()
                } else {
                    condition.getPointer().getShort(0).toInt()
                }
                assertEquals(value, encoded and maximum)
            }
        }
        val field = WindowsWfpNative.Guid.NULL
        for (invalid in listOf(0, 65536)) {
            val failure =
                assertThrows(IllegalArgumentException::class.java) { call(guard, "portCondition", field, invalid) }
            assertEquals("WFP flow port is invalid", failure.message)
        }
        for (port in listOf(1, 65535)) {
            val condition = call(guard, "portCondition", field, port) as WindowsEgressGuard.ConditionSpec
            assertEquals(port, condition.value.uint16.toInt() and 65535)
        }
    }

    @Test
    fun `a missing WFP object is only benign for the matching lookup`() {
        var status = 0
        val api = object : WindowsWfpRuntime.WfpNativeApi {
            override fun fwpm(name: String, vararg args: Any?): Int = when (name) {
                "FwpmEngineOpen0" -> {
                    (args.last() as Memory).setPointer(0, Pointer(1))
                    0
                }
                "FwpmEngineClose0" -> 0
                "FwpmProviderGetByKey0", "FwpmSubLayerGetByKey0", "FwpmFilterGetByKey0" -> status
                else -> error("Unexpected WFP operation")
            }
            override fun fwpmVoid(name: String, vararg args: Any?) = error("No record was allocated")
        }
        WindowsWfpRuntime.WfpEngine(api = api).use { engine ->
            status = 0x80320005.toInt()
            assertFalse(engine.providerExists())
            assertThrows(WindowsEgressGuardException::class.java) { engine.sublayerExists() }
            status = 0x80320007.toInt()
            assertFalse(engine.sublayerExists())
            assertThrows(WindowsEgressGuardException::class.java) { engine.readMarker() }
            status = 0x80320003.toInt()
            assertNull(engine.readMarker())
            assertThrows(WindowsEgressGuardException::class.java) { engine.providerExists() }
        }
    }

    private fun guardLease(lease: WindowsGuardLifecycle.Lease): AutoCloseable {
        val type = WindowsWfpLease::class.java.declaredClasses.single { it.simpleName == "GuardLease" }
        val constructor = type.declaredConstructors.single().apply { isAccessible = true }
        return constructor.newInstance(lease, 7, 3, emptyMap<String, Int>()) as AutoCloseable
    }

    private fun call(receiver: Any, name: String, vararg arguments: Any): Any? {
        val method = receiver.javaClass.declaredMethods.single { it.name == name }
        method.isAccessible = true
        return try {
            method.invoke(receiver, *arguments)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    }
}
