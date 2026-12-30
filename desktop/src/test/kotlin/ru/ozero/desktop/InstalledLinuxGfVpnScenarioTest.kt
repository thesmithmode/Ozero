package ru.ozero.desktop

import java.io.IOException
import java.net.ProtocolException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InstalledLinuxGfVpnScenarioTest {
    @Test
    fun `each destination witness must match the current phase`() {
        for (read in 1..5) {
            for (offset in listOf(-1, 1)) {
                val base = Ports()
                var reads = 0
                val ports = object : InstalledLinuxGfVpnPorts by base {
                    override fun hits(): Int {
                        val actual = base.hits()
                        return if (++reads == read) actual + offset else actual
                    }
                }
                assertThrows(IllegalStateException::class.java) {
                    InstalledLinuxGfVpnScenario(ports) {}.runScenarios()
                }
                assertTrue(reads >= read)
                assertTrue(base.closed)
                assertFalse(base.engineUp || base.peerUp)
            }
        }
    }

    private enum class Fault {
        NONE,
        PEER_START,
        ENGINE_START,
        SECOND_ENGINE_START,
        WRONG_MARKER,
        MISSING_HIT,
        DIRECT_BYPASS,
        LEAK_THEN_FAIL,
        RESTART,
        RECOVERY,
        RECOVERY_MARKER,
        RECOVERY_HIT,
        SECOND_MARKER,
        SECOND_HIT,
        ENGINE_STOP,
    }

    private class Ports(private val fault: Fault = Fault.NONE) : InstalledLinuxGfVpnPorts {
        override val marker = "marker"
        val calls = mutableListOf<String>()
        var peerUp = false
        var engineUp = false
        var closed = false
        private var peerStarts = 0
        private var engineStarts = 0
        private var count = 0

        override fun startPeer() {
            calls += "peer-start"
            peerStarts++
            check(fault != Fault.PEER_START)
            check(fault != Fault.RESTART || peerStarts == 1)
            check(!peerUp)
            peerUp = true
        }

        override fun stopPeer() {
            calls += "peer-stop"
            check(peerUp)
            peerUp = false
        }

        override fun startEngine() {
            calls += "engine-start"
            engineStarts++
            check(peerUp && !engineUp)
            check(fault != Fault.ENGINE_START)
            check(fault != Fault.SECOND_ENGINE_START || engineStarts == 1)
            engineUp = true
        }

        override fun stopEngine() {
            calls += "engine-stop"
            check(engineUp)
            check(fault != Fault.ENGINE_STOP)
            engineUp = false
        }

        override fun request(): String {
            calls += "request"
            check(engineUp)
            if (!peerUp) return requestDuringPeerLoss()
            if (fault == Fault.RECOVERY && peerStarts > 1) throw IOException("Recovery failed")
            val recovery = peerStarts > 1 && engineStarts == 1
            val second = engineStarts > 1
            val missedHit = fault == Fault.MISSING_HIT ||
                (fault == Fault.RECOVERY_HIT && recovery) ||
                (fault == Fault.SECOND_HIT && second)
            if (!missedHit) count++
            val wrongMarker = fault == Fault.WRONG_MARKER ||
                (fault == Fault.RECOVERY_MARKER && recovery) ||
                (fault == Fault.SECOND_MARKER && second)
            return if (wrongMarker) "wrong" else marker
        }

        private fun requestDuringPeerLoss(): String {
            if (fault == Fault.DIRECT_BYPASS || fault == Fault.LEAK_THEN_FAIL) count++
            if (fault == Fault.DIRECT_BYPASS) return marker
            throw IOException("Peer unavailable")
        }

        override fun hits(): Int = count

        override fun close() {
            calls += "close"
            peerUp = false
            engineUp = false
            closed = true
        }
    }

    @Test
    fun `two engine cycles include peer loss recovery and cleanup`() {
        val ports = Ports()
        val stages = mutableListOf<String>()
        InstalledLinuxGfVpnScenario(ports) { stages.add(it) }.runScenarios()
        assertEquals(
            listOf(
                "peer-start", "engine-start", "request", "peer-stop", "request", "peer-start",
                "request", "engine-stop", "engine-start", "request", "engine-stop", "close",
            ),
            ports.calls,
        )
        assertEquals(3, ports.hits())
        assertTrue("peer-loss" in stages && "peer-restart" in stages)
        assertTrue(ports.closed)
        assertFalse(ports.engineUp || ports.peerUp)
    }

    @Test
    fun `failed startup still closes owned resources`() {
        for (fault in listOf(Fault.PEER_START, Fault.ENGINE_START)) {
            val ports = Ports(fault)
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxGfVpnScenario(ports) {}.runScenarios()
            }
            assertTrue(ports.closed)
            assertFalse(ports.engineUp || ports.peerUp)
        }
    }

    @Test
    fun `failed second engine start closes the restarted peer`() {
        val ports = Ports(Fault.SECOND_ENGINE_START)
        val stages = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxGfVpnScenario(ports) { stages.add(it) }.runScenarios()
        }
        assertEquals("engine-start", stages.last())
        assertEquals(listOf("engine-stop", "engine-start", "close"), ports.calls.takeLast(3))
        assertTrue(ports.closed)
        assertFalse(ports.engineUp || ports.peerUp)
    }

    @Test
    fun `incorrect marker or missing destination evidence fails and stops engine`() {
        for (fault in listOf(Fault.WRONG_MARKER, Fault.MISSING_HIT)) {
            val ports = Ports(fault)
            val stages = mutableListOf<String>()
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxGfVpnScenario(ports) { stages.add(it) }.runScenarios()
            }
            val failedStage = if (fault == Fault.WRONG_MARKER) "traffic-marker" else "traffic-hits"
            assertEquals(failedStage, stages.last())
            assertEquals(listOf("engine-stop", "close"), ports.calls.takeLast(2))
            assertTrue(ports.closed)
        }
    }

    @Test
    fun `peer loss rejects successful bypass and failed requests that reached destination`() {
        for (fault in listOf(Fault.DIRECT_BYPASS, Fault.LEAK_THEN_FAIL)) {
            val ports = Ports(fault)
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxGfVpnScenario(ports) {}.runScenarios()
            }
            assertTrue(ports.closed)
            assertFalse("peer-start" in ports.calls.drop(1))
        }
    }

    @Test
    fun `failed peer restart or traffic recovery fails with engine cleanup`() {
        for (fault in listOf(Fault.RESTART, Fault.RECOVERY)) {
            val ports = Ports(fault)
            assertThrows(Exception::class.java) {
                InstalledLinuxGfVpnScenario(ports) {}.runScenarios()
            }
            assertEquals(listOf("engine-stop", "close"), ports.calls.takeLast(2))
            assertTrue(ports.closed)
        }
    }

    @Test
    fun `recovery and second connection require correct marker and witness count`() {
        for (fault in listOf(Fault.RECOVERY_MARKER, Fault.RECOVERY_HIT, Fault.SECOND_MARKER, Fault.SECOND_HIT)) {
            val ports = Ports(fault)
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxGfVpnScenario(ports) {}.runScenarios()
            }
            assertEquals(listOf("engine-stop", "close"), ports.calls.takeLast(2))
            assertTrue(ports.closed)
            assertFalse(ports.engineUp || ports.peerUp)
        }
    }

    @Test
    fun `stop failure is reported and final cleanup still runs`() {
        val ports = Ports(Fault.ENGINE_STOP)
        val stages = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            InstalledLinuxGfVpnScenario(ports) { stages.add(it) }.runScenarios()
        }
        assertEquals("engine-stop", stages.last())
        assertTrue(ports.closed)
    }

    @Test
    fun `traffic failure remains primary when both cleanup operations fail`() {
        val base = Ports()
        val trafficFailure = IOException("traffic failed")
        val stopFailure = IOException("engine stop failed")
        val closeFailure = IOException("close failed")
        val ports = object : InstalledLinuxGfVpnPorts by base {
            override fun request(): String = throw trafficFailure
            override fun stopEngine() {
                base.stopEngine()
                throw stopFailure
            }
            override fun close() {
                base.close()
                throw closeFailure
            }
        }
        val failure = assertThrows(IOException::class.java) {
            InstalledLinuxGfVpnScenario(ports) {}.runScenarios()
        }
        assertSame(trafficFailure, failure)
        assertEquals(listOf(stopFailure, closeFailure), failure.suppressed.toList())
        assertTrue(base.closed)
        assertFalse(base.engineUp || base.peerUp)
    }

    @Test
    fun `invalid response after peer loss cannot prove transport failure`() {
        val base = Ports()
        val ports = object : InstalledLinuxGfVpnPorts by base {
            override fun request(): String {
                if (!base.peerUp) throw ProtocolException("Invalid response")
                return base.request()
            }
        }
        val failure = assertThrows(IllegalStateException::class.java) {
            InstalledLinuxGfVpnScenario(ports) {}.runScenarios()
        }
        assertTrue(failure.cause is ProtocolException)
        assertTrue(base.closed)
        assertFalse(base.engineUp || base.peerUp)
    }
}
