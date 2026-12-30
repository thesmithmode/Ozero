package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.autoSubscription
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.singboxfmt.V2RayFmt
import ru.ozero.enginesingbox.RoutedProbeResult

internal class DesktopSingboxServerProbeTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `stuck xhttp cleanup fails the scan within a bounded time and releases idle callbacks only after close`() {
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val first = DesktopSubscriptionProfile.importedXhttp("group", "first", bean)
        val second = first.copy(id = "second")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = AtomicBoolean()
        val idle = CountDownLatch(1)
        val callbacks = java.util.concurrent.atomic.AtomicInteger()
        val results = java.util.concurrent.ConcurrentHashMap<String, DesktopServerProbeResult>()
        val controller = DesktopSingboxServerProbe(createXhttp = { _, _ ->
            entered.countDown()
            while (release.count != 0L) {
                try {
                    release.await()
                } catch (_: InterruptedException) { }
            }
            DesktopXhttpProbeOwner({ error("Late owner must not start") }, { closed.set(true) })
        })
        val executor = Executors.newSingleThreadExecutor()
        try {
            val scan = executor.submit<Boolean> {
                controller.run(listOf(first, second), false, 1) { results.putAll(it) }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val failure = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                scan.get(5, TimeUnit.SECONDS)
            }
            assertTrue(failure.cause is IllegalStateException)
            assertEquals(setOf(first.id), results.keys)
            assertEquals(RoutedProbeResult.Reason.TIMEOUT, results.getValue(first.id).reason)
            assertTrue(controller.busy)
            controller.whenIdle {
                assertTrue(closed.get())
                callbacks.incrementAndGet()
                idle.countDown()
            }
            assertEquals(0, callbacks.get())
            release.countDown()
            assertTrue(idle.await(5, TimeUnit.SECONDS))
            controller.whenIdle { callbacks.incrementAndGet() }
            assertEquals(2, callbacks.get())
            assertFalse(controller.busy)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `timed out xhttp finishes cleanup before the next profile is measured`() {
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val first = DesktopSubscriptionProfile.importedXhttp("group", "first", bean)
        val second = first.copy(id = "second")
        val entered = CountDownLatch(1)
        val timedOut = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = AtomicBoolean()
        val secondStarted = AtomicBoolean()
        val controller = DesktopSingboxServerProbe(
            createXhttp = { _, _ ->
                if (!entered.await(0, TimeUnit.SECONDS)) {
                    entered.countDown()
                    DesktopXhttpProbeOwner({
                        while (release.count != 0L) {
                            try {
                                release.await()
                            } catch (_: InterruptedException) { }
                        }
                        ProxyEngineSession("127.0.0.1", 12345, socksCredentials = SocksCredentials("u", "p")) { }
                    }, { closed.set(true) })
                } else {
                    assertTrue(closed.get())
                    secondStarted.set(true)
                    DesktopXhttpProbeOwner(
                        { ProxyEngineSession("127.0.0.1", 12345, socksCredentials = SocksCredentials("u", "p")) { } },
                        {},
                    )
                }
            },
            probe = { _, _, _, _ -> DesktopServerProbeResult(latencyMs = 42) },
        )
        val results = java.util.concurrent.ConcurrentHashMap<String, DesktopServerProbeResult>()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val scan = executor.submit<Boolean> {
                controller.run(listOf(first, second), false, 1) {
                    results.putAll(it)
                    if (first.id in it) timedOut.countDown()
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(timedOut.await(5, TimeUnit.SECONDS))
            assertEquals(RoutedProbeResult.Reason.TIMEOUT, results.getValue(first.id).reason)
            assertFalse(secondStarted.get())
            release.countDown()
            assertTrue(scan.get(5, TimeUnit.SECONDS))
            assertEquals(42L, results.getValue(second.id).latencyMs)
            assertTrue(secondStarted.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `imported xhttp is measured through its owned socks session and keeps its profile id`() {
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val profile = DesktopSubscriptionProfile.importedXhttp("group", "node", bean)
        val invalid = profile.copy(id = "invalid", importedXhttpJson = "broken")
        val credentials = SocksCredentials("user", "secret")
        var closed = false
        val results = linkedMapOf<String, DesktopServerProbeResult>()
        val controller = DesktopSingboxServerProbe(
            extract = { error("XHTTP must use Xray") },
            createXhttp = { selected, _ ->
                assertEquals(bean.uuid, selected.uuid)
                val session = ProxyEngineSession("127.0.0.1", 12345, socksCredentials = credentials) { closed = true }
                DesktopXhttpProbeOwner({ session }, session::close)
            },
            probe = { port, _, actualCredentials, _ ->
                assertEquals(12345, port)
                assertEquals(credentials, actualCredentials)
                DesktopServerProbeResult(latencyMs = 42)
            },
        )
        assertTrue(controller.run(listOf(profile, invalid), false, 3) { results.putAll(it) })
        assertEquals(42L, results.getValue(profile.id).latencyMs)
        assertTrue(results.getValue(invalid.id).unsupported)
        assertTrue(closed)
        assertFalse(controller.busy)
    }

    @Test
    fun `xhttp deadline includes late startup and closes its owner without starting or probing`() {
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val profile = DesktopSubscriptionProfile.importedXhttp("group", "node", bean)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val started = AtomicBoolean()
        val probed = AtomicBoolean()
        val controller = DesktopSingboxServerProbe(
            createXhttp = { _, _ ->
                entered.countDown()
                while (release.count != 0L) {
                    try {
                        release.await()
                    } catch (_: InterruptedException) { }
                }
                DesktopXhttpProbeOwner({
                    started.set(true)
                    error("Late owner must not start")
                }, { closed.countDown() })
            },
            probe = { _, _, _, _ ->
                probed.set(true)
                error("Late owner must not be probed")
            },
        )
        val results = linkedMapOf<String, DesktopServerProbeResult>()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val scan = executor.submit<Boolean> { controller.run(listOf(profile), false, 1) { results.putAll(it) } }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(scan.get(4, TimeUnit.SECONDS))
            assertEquals(RoutedProbeResult.Reason.TIMEOUT, results.getValue(profile.id).reason)
            assertTrue(controller.busy)
            release.countDown()
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            assertFalse(started.get())
            assertFalse(probed.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `xhttp deadline closes a late started owner without probing`() {
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
        )
        val profile = DesktopSubscriptionProfile.importedXhttp("group", "node", bean)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val probed = AtomicBoolean()
        val controller = DesktopSingboxServerProbe(
            createXhttp = { _, _ ->
                DesktopXhttpProbeOwner({
                    entered.countDown()
                    while (release.count != 0L) {
                        try {
                            release.await()
                        } catch (_: InterruptedException) { }
                    }
                    ProxyEngineSession("127.0.0.1", 12345, socksCredentials = SocksCredentials("u", "p")) { }
                }, { closed.countDown() })
            },
            probe = { _, _, _, _ ->
                probed.set(true)
                error("Late session must not be probed")
            },
        )
        val results = linkedMapOf<String, DesktopServerProbeResult>()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val scan = executor.submit<Boolean> { controller.run(listOf(profile), false, 1) { results.putAll(it) } }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(scan.get(4, TimeUnit.SECONDS))
            assertEquals(RoutedProbeResult.Reason.TIMEOUT, results.getValue(profile.id).reason)
            assertTrue(controller.busy)
            release.countDown()
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            assertFalse(probed.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `cached malformed candidates cannot escape one inbound per supported server`() {
        val profiles = autoSubscription("first.example", "second.example", "third.example").profiles
        val poisoned = JSONObject(profiles.last().profileJson)
        poisoned.getJSONArray("outbounds").getJSONObject(0).put("detour", "external")
        val invalid = profiles.last().copy(profileJson = poisoned.toString())
        val (accepted, rejected) = planDesktopServerProbes(profiles.take(2) + invalid, false)
        assertEquals(profiles.take(2).map { it.id }, accepted.map { it.profileId })
        assertTrue(rejected.getValue(invalid.id).unsupported)
        val credentials = SocksCredentials("test_user", "test_password")
        val config = JSONObject(desktopServerProbeConfig(accepted, listOf(22221, 22222), false, credentials))
        val inbounds = config.getJSONArray("inbounds")
        val outbounds = config.getJSONArray("outbounds")
        val rules = config.getJSONObject("route").getJSONArray("rules")
        repeat(2) { index ->
            assertEquals("probe-in-$index", inbounds.getJSONObject(index).getString("tag"))
            assertEquals("127.0.0.1", inbounds.getJSONObject(index).getString("listen"))
            val user = inbounds.getJSONObject(index).getJSONArray("users").getJSONObject(0)
            assertEquals(credentials.username, user.getString("username"))
            assertEquals(credentials.password, user.getString("password"))
            assertEquals("probe-out-$index", outbounds.getJSONObject(index).getString("tag"))
            assertEquals(profiles[index].name, outbounds.getJSONObject(index).getString("server"))
            assertEquals("probe-in-$index", rules.getJSONObject(index + 2).getJSONArray("inbound").getString(0))
            assertEquals("probe-out-$index", rules.getJSONObject(index + 2).getString("outbound"))
        }
        assertEquals("reject", rules.getJSONObject(rules.length() - 1).getString("action"))
    }

    @Test
    fun `probe batch retry classifier requires a local port and address collision`() {
        assertTrue(isProbePortBindCollision("listen tcp 127.0.0.1:22221: address already in use", listOf(22221)))
        assertTrue(isProbePortBindCollision("EADDRINUSE while binding 127.0.0.1:22222", listOf(22222)))
        assertFalse(isProbePortBindCollision("remote endpoint address already in use", listOf(22221)))
        assertFalse(isProbePortBindCollision("listen tcp 127.0.0.1:22221 failed", listOf(22221)))
        assertFalse(isProbePortBindCollision("listen tcp 127.0.0.1:222210: address already in use", listOf(22221)))
        assertFalse(isProbePortBindCollision("listen tcp 192.0.2.4:22221: address already in use", listOf(22221)))
        assertFalse(isProbePortBindCollision("listen tcp 1127.0.0.1:22221: address already in use", listOf(22221)))
        val dialError = "connect tcp 127.0.0.1:22221: bind: address already in use"
        assertFalse(isProbePortBindCollision(dialError, listOf(22221)))
    }

    @Test
    fun `shutdown during extraction closes recovered private runtime without probing or accepting a second scan`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val runtimePath = Files.createDirectory(root.resolve("runtime"))
        val executable = Files.createFile(runtimePath.resolve("sing-box"))
        val controller = DesktopSingboxServerProbe(
            extract = {
                entered.countDown()
                // Model a copy operation that returns its owned runtime despite interruption.
                var interrupted = false
                while (release.count != 0L) {
                    try {
                        check(release.await(5, TimeUnit.SECONDS))
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (interrupted) Thread.currentThread().interrupt()
                BundledSingboxRuntime(executable, runtimePath)
            },
            probe = { _, _, _, _ -> error("Cancelled scan must not touch a server") },
        )
        val profiles = autoSubscription("test.example").profiles
        val workers = Executors.newFixedThreadPool(2)
        try {
            val scan = workers.submit {
                controller.run(profiles, false, 3) { error("Unexpected result on cancellation") }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(controller.busy)
            assertThrows(IllegalStateException::class.java) { controller.run(profiles, false, 3) {} }
            controller.cancel()
            val stopped = workers.submit<Boolean>(controller::stopAndClose)
            release.countDown()
            scan.get(5, TimeUnit.SECONDS)
            assertTrue(stopped.get(5, TimeUnit.SECONDS))
            assertFalse(controller.busy)
            assertFalse(Files.exists(runtimePath))
            assertThrows(IllegalStateException::class.java) { controller.run(profiles, false, 3) {} }
        } finally {
            release.countDown()
            workers.shutdownNow()
        }
    }
}
