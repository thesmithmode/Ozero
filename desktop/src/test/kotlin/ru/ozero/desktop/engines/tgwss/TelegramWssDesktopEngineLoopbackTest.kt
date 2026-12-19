package ru.ozero.desktop.engines.tgwss

import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerClient
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBrokerTest.FakeBrokerProcess
import ru.ozero.desktop.vpn.linux.currentLinuxUid

class TelegramWssDesktopEngineLoopbackTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val engine = TelegramWssDesktopEngine(
        directSocketGuard = { error("Unexpected direct socket") },
        dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = error("Unexpected DNS")
        },
    )

    private fun config(port: Int) = JSONObject()
        .put("warpSocksPort", if (port == 1080) 1081 else 1080)
        .put("warpSocksUsername", "session")
        .put("warpSocksPassword", "example")
        .put("socksPort", port)
        .toString()

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `local listener closes cleanly without a platform relay`() {
        val os = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "FreeBSD")
            verifyListenerLifecycle()
            verifyOccupiedPort()
        } finally {
            System.setProperty("os.name", os)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `successful sessions and bind failures release their own helper leases`() {
        assumeTrue(currentLinuxUid() > 0)
        val process = FakeBrokerProcess()
        LinuxHelperSessionBrokerClient(launchBroker = { process }, expectedUid = { 1000L }).use { broker ->
            LinuxHelperSessionBroker.installClientForPackageSmoke(broker).use {
                verifyListenerLifecycle()
                verifyOccupiedPort()
                val frames = process.requestBytes.toString(Charsets.UTF_8).lineSequence()
                    .filter(String::isNotBlank).map(::JSONObject).toList()
                assertEquals(listOf("start", "stop", "start", "stop"), frames.map { it.getString("operation") })
                frames.chunked(2).forEach { (start, stop) ->
                    assertEquals("tgwss-underlay", start.getJSONObject("payload").getString("mode"))
                    assertEquals(start.getString("leaseId"), stop.getString("leaseId"))
                }
            }
        }
    }

    private fun verifyListenerLifecycle() {
        val session = engine.start(config(0))
        val signal = checkNotNull(session.onExit).toCompletableFuture()
        session.use {
            assertTrue(it.isAlive())
            assertFalse(signal.isDone)
            assertEquals("127.0.0.1", it.host)
            assertThrows(BindException::class.java) { ServerSocket(it.port, 1, loopback).close() }
        }
        assertEquals(0, signal.get(2, TimeUnit.SECONDS))
        assertFalse(session.isAlive())
        ServerSocket(session.port, 1, loopback).use { assertEquals(session.port, it.localPort) }
    }

    private fun verifyOccupiedPort() {
        ServerSocket(0, 1, loopback).use { occupied ->
            assertThrows(BindException::class.java) { engine.start(config(occupied.localPort)).close() }
            assertFalse(occupied.isClosed)
        }
    }
}
