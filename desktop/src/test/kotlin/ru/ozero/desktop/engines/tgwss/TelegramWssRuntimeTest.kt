package ru.ozero.desktop.engines.tgwss

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import ru.ozero.desktop.cancelDesktopTelegramStart
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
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
    fun `grouped Telegram start forwards only its explicit WARP ownership and closes once`() {
        val group = "09c7ef09-5515-4d22-91cf-5fce81df09b4"
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events)
        val runtime = TelegramWssRuntime(egress, FakeProxy(events))
        try {
            assertEquals(
                TelegramWssRuntime.Result.Active,
                runtime.start(profile, "grouped", false, true, group).get(5, TimeUnit.SECONDS),
            )
            assertEquals(group, egress.admittedGroup)
            assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
            assertEquals(1, events.count { it == "egress.start" })
            assertEquals(1, events.count { it == "egress.close" })
            assertTrue(events.indexOf("proxy.close") < events.indexOf("egress.close"))
        } finally {
            assertTrue(runtime.stopAndClose())
        }
    }

    @Test
    fun `interrupted close preserves interruption and permits cleanup retry`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val proxy = FakeProxy(events).apply { blockClose = true }
        val runtime = TelegramWssRuntime(FakeEgress(events), proxy)
        try {
            assertEquals(
                TelegramWssRuntime.Result.Active,
                runtime.start(profile, "test", false, false).get(5, TimeUnit.SECONDS),
            )
            Thread.currentThread().interrupt()
            assertFalse(runtime.stopAndClose())
            assertTrue(Thread.currentThread().isInterrupted)
            Thread.interrupted()
            assertTrue(proxy.closeEntered.await(5, TimeUnit.SECONDS))
            assertFalse(events.contains("egress.close"))
        } finally {
            Thread.interrupted()
            proxy.releaseClose.countDown()
            assertTrue(runtime.stopAndClose())
        }
        assertEquals(1, events.count { it == "proxy.close" })
        assertEquals(1, events.count { it == "egress.close" })
    }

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
    fun `desktop cancellation reaches Telegram startup and policy`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events).apply { blockStart = true }
        val runtime = TelegramWssRuntime(egress, FakeProxy(events))
        try {
            val result = runtime.start(profile, "test", false, false)
            assertTrue(egress.entered.await(5, TimeUnit.SECONDS))
            assertTrue(
                cancelDesktopTelegramStart(runtime) {
                    events += "policy.cancel"
                    false
                },
            )
            assertEquals(TelegramWssRuntime.Result.Cancelled, result.get(5, TimeUnit.SECONDS))
            assertTrue(events.contains("egress.cancel"))
            assertTrue(events.contains("policy.cancel"))
            assertFalse(events.contains("proxy.start"))
        } finally {
            assertTrue(runtime.stopAndClose())
        }
    }

    @Test
    fun `cancel failure does not hide stop future or prevent later cleanup`() {
        for (explicitStop in listOf(false, true)) {
            val events = Collections.synchronizedList(mutableListOf<String>())
            val egress = FakeEgress(events).apply {
                blockStart = true
                failCancel = true
            }
            val runtime = TelegramWssRuntime(egress, FakeProxy(events))
            try {
                val start = runtime.start(profile, "test", false, false)
                assertTrue(egress.entered.await(5, TimeUnit.SECONDS))
                val stopped = if (explicitStop) {
                    runtime.stop()
                } else {
                    runtime.cancelStart()
                    null
                }
                assertEquals(TelegramWssRuntime.Result.Cancelled, start.get(5, TimeUnit.SECONDS))
                assertTrue((stopped ?: runtime.stop()).get(5, TimeUnit.SECONDS))
                assertEquals(listOf("egress.start", "egress.cancel", "egress.close"), events.toList())
            } finally {
                assertTrue(runtime.stopAndClose())
            }
        }
    }

    @Test
    fun `a pending cancellation cannot reach the next session`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events).apply {
            blockStart = true
            blockCancel = true
        }
        val runtime = TelegramWssRuntime(egress, FakeProxy(events))
        try {
            val first = runtime.start(profile, "first", false, false)
            assertTrue(egress.entered.await(5, TimeUnit.SECONDS))
            val cancellation = CompletableFuture.runAsync { runtime.cancelStart() }
            assertTrue(egress.cancelEntered.await(5, TimeUnit.SECONDS))
            assertEquals(TelegramWssRuntime.Result.Cancelled, first.get(5, TimeUnit.SECONDS))
            assertEquals(TelegramWssRuntime.State.STOPPED, runtime.state)
            assertEquals(
                TelegramWssRuntime.Result.Rejected,
                runtime.start(profile, "second", false, false).get(5, TimeUnit.SECONDS),
            )
            egress.releaseCancel.countDown()
            cancellation.get(5, TimeUnit.SECONDS)
            assertEquals(
                TelegramWssRuntime.Result.Active,
                runtime.start(profile, "second", false, false).get(5, TimeUnit.SECONDS),
            )
        } finally {
            egress.releaseCancel.countDown()
            assertTrue(runtime.stopAndClose())
        }
    }

    @Test
    fun `loss reported during watch setup fails the startup and releases its lease`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events).apply { loseOnWatch = true }
        val runtime = TelegramWssRuntime(egress, FakeProxy(events))
        try {
            assertEquals(
                TelegramWssRuntime.Result.Failed(true),
                runtime.start(profile, "test", false, false).get(5, TimeUnit.SECONDS),
            )
            assertNull(runtime.listenPort)
            assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
            assertEquals(
                listOf(
                    "egress.start", "egress.config", "proxy.start", "watch",
                    "unwatch", "proxy.close", "egress.close",
                ),
                events.toList(),
            )
        } finally {
            assertTrue(runtime.stopAndClose())
        }
    }

    @Test
    fun `already lost WARP lease cannot publish Active while its observer dispatcher is busy`() = runTest {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val dispatcher = StandardTestDispatcher(testScheduler)
        DesktopWarpConnection().use { stoppedWarp ->
            val watcher = TelegramWssRuntime.WarpEgress(stoppedWarp, dispatcher)
            val egress = object : TelegramWssRuntime.Egress by FakeEgress(events) {
                override fun watchLoss(onLoss: () -> Unit) = watcher.watchLoss(onLoss)
            }
            val runtime = TelegramWssRuntime(egress, FakeProxy(events))
            try {
                // No scheduled observer work is run before the startup result.
                assertEquals(
                    TelegramWssRuntime.Result.Failed(true),
                    runtime.start(profile, "lost", false, false).get(5, TimeUnit.SECONDS),
                )
                assertNull(runtime.listenPort)
                assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
                assertEquals(
                    listOf("egress.start", "egress.config", "proxy.start", "proxy.close", "egress.close"),
                    events.toList(),
                )
            } finally {
                assertTrue(runtime.stopAndClose())
                testScheduler.runCurrent()
            }
        }
    }

    @Test
    fun `proxy exit during startup reports failure and cleans up`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val proxy = FakeProxy(events).apply { exit = CompletableFuture.completedFuture(1) }
        val runtime = TelegramWssRuntime(FakeEgress(events), proxy)
        try {
            assertEquals(
                TelegramWssRuntime.Result.Failed(true),
                runtime.start(profile, "test", false, false).get(5, TimeUnit.SECONDS),
            )
            assertNull(runtime.listenPort)
            assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
            assertEquals(1, events.count { it == "proxy.close" })
            assertEquals(1, events.count { it == "egress.close" })
        } finally {
            assertTrue(runtime.stopAndClose())
        }
    }

    @Test
    fun `policy owner observes unexpected loss only for the current owned attempt`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events)
        val runtime = TelegramWssRuntime(egress, FakeProxy(events))
        try {
            assertEquals(
                TelegramWssRuntime.Result.Active,
                runtime.start(profile, "first", false, false).get(5, TimeUnit.SECONDS),
            )
            val first = runtime.exitSignal().toCompletableFuture()
            assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
            assertFalse(first.isDone)
            assertEquals(
                TelegramWssRuntime.Result.Active,
                runtime.start(profile, "second", false, false).get(5, TimeUnit.SECONDS),
            )
            val second = runtime.exitSignal().toCompletableFuture()
            checkNotNull(egress.loss).invoke()
            assertTrue(second.get(5, TimeUnit.SECONDS) is IllegalStateException)
            assertFalse(first.isDone)
            assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
        } finally {
            assertTrue(runtime.stopAndClose())
        }
    }

    @Test
    fun `old loss callback cannot stop a later session`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events)
        val runtime = TelegramWssRuntime(egress, FakeProxy(events))
        try {
            assertEquals(
                TelegramWssRuntime.Result.Active,
                runtime.start(profile, "first", false, false).get(5, TimeUnit.SECONDS),
            )
            val oldLoss = checkNotNull(egress.loss)
            assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
            assertEquals(
                TelegramWssRuntime.Result.Active,
                runtime.start(profile, "second", false, false).get(5, TimeUnit.SECONDS),
            )
            oldLoss()
            assertEquals(TelegramWssRuntime.State.ACTIVE, runtime.state)
            assertEquals(12345, runtime.listenPort)
            assertEquals(1, events.count { it == "egress.close" })
        } finally {
            assertTrue(runtime.stopAndClose())
        }
    }

    @Test
    fun `repeated stop waits for held cleanup without closing the lease twice`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events)
        val proxy = FakeProxy(events).apply { blockClose = true }
        val runtime = TelegramWssRuntime(egress, proxy)
        try {
            assertEquals(
                TelegramWssRuntime.Result.Active,
                runtime.start(profile, "test", false, false).get(5, TimeUnit.SECONDS),
            )
            val first = runtime.stop()
            assertTrue(proxy.closeEntered.await(5, TimeUnit.SECONDS))
            val second = runtime.stop()
            assertTrue(first === second)
            assertFalse(first.isDone)
            assertFalse(second.isDone)
            assertEquals(
                TelegramWssRuntime.Result.Rejected,
                runtime.start(profile, "new", false, false).get(5, TimeUnit.SECONDS),
            )
            proxy.releaseClose.countDown()
            assertTrue(first.get(5, TimeUnit.SECONDS))
            assertTrue(second.get(5, TimeUnit.SECONDS))
            assertEquals(1, events.count { it == "proxy.close" })
            assertEquals(1, events.count { it == "egress.close" })
        } finally {
            proxy.releaseClose.countDown()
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
    fun `failed close retains dependencies for retry while rejecting new starts`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events)
        val proxy = FakeProxy(events).apply { failClose = true }
        val runtime = TelegramWssRuntime(egress, proxy)
        try {
            assertEquals(
                TelegramWssRuntime.Result.Active,
                runtime.start(profile, "test", false, false).get(5, TimeUnit.SECONDS),
            )
            assertFalse(runtime.stopAndClose())
            assertEquals(TelegramWssRuntime.State.FAILED, runtime.state)
            assertNull(runtime.listenPort)
            assertEquals(TelegramWssRuntime.Result.Rejected, runtime.start(profile, "test", false, false).get())
            assertEquals(listOf("unwatch", "proxy.close"), events.takeLast(2))
            assertFalse(events.contains("egress.close"))

            proxy.failClose = false
            assertTrue(runtime.stopAndClose())
            assertEquals(TelegramWssRuntime.State.STOPPED, runtime.state)
            assertEquals(listOf("proxy.close", "egress.close"), events.takeLast(2))
            assertTrue(runtime.stopAndClose())
        } finally {
            proxy.failClose = false
            assertTrue(runtime.stopAndClose())
        }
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
    fun `loss with failed proxy cleanup retains the lease until stop succeeds`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val egress = FakeEgress(events)
        val proxy = FakeProxy(events).apply { failClose = true }
        val runtime = TelegramWssRuntime(egress, proxy)
        try {
            assertEquals(
                TelegramWssRuntime.Result.Active,
                runtime.start(profile, "first", false, false).get(5, TimeUnit.SECONDS),
            )
            val oldLoss = checkNotNull(egress.loss)
            oldLoss()
            assertTrue(proxy.closeEntered.await(5, TimeUnit.SECONDS))
            assertFalse(runtime.stop().get(5, TimeUnit.SECONDS))
            assertFalse(events.contains("egress.close"))
            assertEquals(TelegramWssRuntime.State.FAILED, runtime.state)
            assertEquals(TelegramWssRuntime.Result.Rejected, runtime.start(profile, "blocked", false, false).get())

            proxy.failClose = false
            assertTrue(runtime.stop().get(5, TimeUnit.SECONDS))
            assertEquals(1, events.count { it == "egress.close" })
            assertEquals(
                TelegramWssRuntime.Result.Active,
                runtime.start(profile, "second", false, false).get(5, TimeUnit.SECONDS),
            )
            oldLoss()
            assertEquals(TelegramWssRuntime.State.ACTIVE, runtime.state)
            assertEquals(12345, runtime.listenPort)
        } finally {
            proxy.failClose = false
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
        val cancelEntered = CountDownLatch(1)
        val releaseCancel = CountDownLatch(1)
        var blockCancel = false
        var failCancel = false
        var loseOnWatch = false
        var failClose = false
        var loss: (() -> Unit)? = null
        var result = TelegramWssRuntime.LeaseResult.ACTIVE
        var admittedGroup: String? = null
        override fun start(
            profile: DesktopWarpProfile,
            name: String,
            consent: Boolean,
            ipv6: Boolean,
            policyGroupId: String?,
        ): TelegramWssRuntime.LeaseResult {
            admittedGroup = policyGroupId
            events += "egress.start"
            entered.countDown()
            if (blockStart) check(release.await(5, TimeUnit.SECONDS))
            return result
        }
        override fun cancel() {
            events += "egress.cancel"
            release.countDown()
            cancelEntered.countDown()
            if (blockCancel) check(releaseCancel.await(5, TimeUnit.SECONDS))
            if (failCancel) throw IOException("synthetic cancellation failure")
        }

        override fun config(): String {
            events += "egress.config"
            return "{}"
        }
        override fun watchLoss(onLoss: () -> Unit): AutoCloseable {
            events += "watch"
            loss = onLoss
            if (loseOnWatch) onLoss()
            return AutoCloseable { events += "unwatch" }
        }
        override fun close() {
            events += "egress.close"
            if (failClose) throw IOException("synthetic cleanup failure")
            closed.countDown()
        }
    }

    private class FakeProxy(private val events: MutableList<String>) : TelegramWssRuntime.Proxy {
        val closeEntered = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        var blockClose = false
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
            closeEntered.countDown()
            if (blockClose) check(releaseClose.await(5, TimeUnit.SECONDS))
            if (failClose) throw IOException("synthetic cleanup failure")
        }
    }
}
