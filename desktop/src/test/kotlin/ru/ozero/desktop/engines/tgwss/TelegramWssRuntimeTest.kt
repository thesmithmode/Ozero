package ru.ozero.desktop.engines.tgwss

import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelegramWssRuntimeTest {
    private val profile = (
        DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32, fd00::2/128
            DNS = 1.1.1.1
            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        ) as DesktopWarpProfileResult.Parsed
        ).profile

    @Test
    fun `proxy and underlay close before egress and failed cleanup can be retried`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events)
        val proxy = FakeProxy(events).apply { failClose = true }
        val runtime = TelegramWssRuntime(egress, proxy)
        try {
            val result = runtime.start(profile, "test", false, true).get(5, TimeUnit.SECONDS)
            assertEquals(TelegramWssRuntime.Result.Active, result)
            assertEquals(12345, runtime.listenPort ?: -1)
            assertFalse(runtime.stop().get(5, TimeUnit.SECONDS))
            assertFalse(events.contains("egress.close"))
            proxy.failClose = false
            assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
            assertNull(runtime.listenPort)
            assertEquals(
                listOf(
                    "egress.start", "egress.config", "proxy.start", "watch",
                    "unwatch", "proxy.close", "proxy.close", "egress.close",
                ),
                events.toList(),
            )
        } finally {
            assertTrue(runtime.stopAndClose())
        }
    }

    @Test
    fun `cancel during egress startup prevents proxy creation and releases acquired lease`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events).apply { blockStart = true }
        val runtime = TelegramWssRuntime(egress, FakeProxy(events))
        try {
            val result = runtime.start(profile, "test", true, false)
            assertTrue(egress.entered.await(5, TimeUnit.SECONDS))
            runtime.cancelStart()
            assertEquals(TelegramWssRuntime.Result.Cancelled, result.get(5, TimeUnit.SECONDS))
            assertEquals(listOf("egress.start", "egress.cancel", "egress.close"), events.toList())
        } finally {
            assertTrue(runtime.stopAndClose())
        }
    }

    @Test
    fun `rejected egress never closes another owners lease`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events).apply { result = TelegramWssRuntime.LeaseResult.REJECTED }
        val runtime = TelegramWssRuntime(egress, FakeProxy(events))
        try {
            val result = runtime.start(profile, "test", false, false).get(5, TimeUnit.SECONDS)
            assertEquals(TelegramWssRuntime.Result.Rejected, result)
            assertEquals(listOf("egress.start"), events.toList())
        } finally {
            assertTrue(runtime.stopAndClose())
        }
    }

    @Test
    fun `cancelled and failed egress never acquire proxy or close unowned lease`() {
        for ((lease, expected) in listOf(
            TelegramWssRuntime.LeaseResult.CANCELLED to TelegramWssRuntime.Result.Cancelled,
            TelegramWssRuntime.LeaseResult.FAILED to TelegramWssRuntime.Result.Failed(true),
        )) {
            val events = Collections.synchronizedList(mutableListOf<String>())
            val runtime = TelegramWssRuntime(FakeEgress(events).apply { result = lease }, FakeProxy(events))
            try {
                assertEquals(expected, runtime.start(profile, "test", false, false).get(5, TimeUnit.SECONDS))
                assertEquals(listOf("egress.start"), events.toList())
                assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
            } finally {
                assertTrue(runtime.stopAndClose())
            }
        }
    }

    @Test
    fun `active runtime rejects a second start without disturbing its lease`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val runtime = TelegramWssRuntime(FakeEgress(events), FakeProxy(events))
        try {
            assertEquals(TelegramWssRuntime.Result.Active, runtime.start(profile, "test", false, false).get())
            assertEquals(TelegramWssRuntime.Result.Rejected, runtime.start(profile, "again", true, true).get())
            assertEquals(12345, runtime.listenPort)
            assertEquals(listOf("egress.start", "egress.config", "proxy.start", "watch"), events.toList())
        } finally {
            assertTrue(runtime.stopAndClose())
        }
    }

    @Test
    fun `unused runtime closes without starting dependencies`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val runtime = TelegramWssRuntime(FakeEgress(events), FakeProxy(events))
        assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
        assertTrue(runtime.stopAndClose())
        assertTrue(runtime.stopAndClose())
        assertEquals(TelegramWssRuntime.Result.Rejected, runtime.start(profile, "test", false, false).get())
        assertTrue(events.isEmpty())
    }

    @Test
    fun `failed startup retains egress until cleanup retry succeeds`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events).apply { failClose = true }
        val proxy = FakeProxy(events).apply { failStart = true }
        val runtime = TelegramWssRuntime(egress, proxy)
        try {
            val result = runtime.start(profile, "test", false, false).get(5, TimeUnit.SECONDS)
            assertEquals(TelegramWssRuntime.Result.Failed(false), result)
            assertEquals(TelegramWssRuntime.State.FAILED, runtime.state)
            egress.failClose = false
            assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
            assertEquals(
                listOf("egress.start", "egress.config", "proxy.start", "proxy.close", "egress.close", "egress.close"),
                events.toList(),
            )
        } finally {
            assertTrue(runtime.stopAndClose())
        }
    }

    @Test
    fun `pending egress cleanup is retried without opening proxy`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events).apply { result = TelegramWssRuntime.LeaseResult.CLEANUP_PENDING }
        val runtime = TelegramWssRuntime(egress, FakeProxy(events))
        try {
            val result = runtime.start(profile, "test", false, false).get(5, TimeUnit.SECONDS)
            assertEquals(TelegramWssRuntime.Result.Failed(true), result)
            assertEquals(listOf("egress.start", "egress.close"), events.toList())
        } finally {
            assertTrue(runtime.stopAndClose())
        }
    }

    @Test
    fun `egress loss closes proxy before releasing the lease`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events)
        val runtime = TelegramWssRuntime(egress, FakeProxy(events))
        try {
            val result = runtime.start(profile, "test", false, false).get(5, TimeUnit.SECONDS)
            assertEquals(TelegramWssRuntime.Result.Active, result)
            checkNotNull(egress.loss).invoke()
            assertTrue(egress.closed.await(5, TimeUnit.SECONDS))
            assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
            assertNull(runtime.listenPort)
            assertTrue(events.indexOf("proxy.close") < events.indexOf("egress.close"))
        } finally {
            assertTrue(runtime.stopAndClose())
        }
    }

    @Test
    fun `secure DNS preflight rejects missing IPv4 and propagates lookup failure`() {
        val ipv4 = InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4))
        val ipv6 = InetAddress.getByAddress(ByteArray(16).apply { this[15] = 1 })
        fun dns(address: InetAddress) = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(address)
        }
        verifyTelegramWssDns(dns(ipv4))
        assertThrows(UnknownHostException::class.java) { verifyTelegramWssDns(dns(ipv6)) }
        assertThrows(UnknownHostException::class.java) {
            verifyTelegramWssDns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException("unavailable")
            })
        }
    }

    @Test
    fun `real child exit releases proxy and egress`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val command = if (windows) listOf("cmd.exe", "/c", "set /p x=") else listOf("/bin/sh", "-c", "read x")
        val child = ProcessBuilder(command).start()
        val egress = FakeEgress(events)
        val proxy = FakeProxy(events).apply { exit = child.onExit().thenApply { it.exitValue() } }
        val runtime = TelegramWssRuntime(egress, proxy)
        try {
            val result = runtime.start(profile, "test", false, true).get(5, TimeUnit.SECONDS)
            assertEquals(TelegramWssRuntime.Result.Active, result)
            child.destroy()
            assertTrue(egress.closed.await(5, TimeUnit.SECONDS))
            assertTrue(events.indexOf("proxy.close") < events.indexOf("egress.close"))
            assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
            assertEquals(TelegramWssRuntime.State.STOPPED, runtime.state)
        } finally {
            child.destroyForcibly()
            assertTrue(runtime.stopAndClose())
        }
    }

    private class FakeEgress(private val events: MutableList<String>) : TelegramWssRuntime.Egress {
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        private val release = CountDownLatch(1)
        var blockStart = false
        var failClose = false
        var loss: (() -> Unit)? = null
        var result = TelegramWssRuntime.LeaseResult.ACTIVE
        override fun start(
            profile: DesktopWarpProfile,
            name: String,
            consent: Boolean,
            ipv6: Boolean,
        ): TelegramWssRuntime.LeaseResult {
            events += "egress.start"
            entered.countDown()
            if (blockStart) check(release.await(5, TimeUnit.SECONDS))
            return result
        }
        override fun cancel() {
            events += "egress.cancel"
            release.countDown()
        }

        override fun config(): String {
            events += "egress.config"
            return "{}"
        }
        override fun watchLoss(onLoss: () -> Unit): AutoCloseable {
            events += "watch"
            loss = onLoss
            return AutoCloseable { events += "unwatch" }
        }
        override fun close() {
            events += "egress.close"
            if (failClose) throw IOException("synthetic cleanup failure")
            closed.countDown()
        }
    }

    private class FakeProxy(private val events: MutableList<String>) : TelegramWssRuntime.Proxy {
        var failClose = false
        var failStart = false
        var exit: CompletableFuture<Int>? = null
        override fun start(config: String): ProxyEngineSession {
            events += "proxy.start"
            if (failStart) throw IOException("synthetic startup failure")
            return ProxyEngineSession("127.0.0.1", 12345, onExit = exit) {}
        }
        override fun close() {
            events += "proxy.close"
            if (failClose) throw IOException("synthetic cleanup failure")
        }
    }
}
