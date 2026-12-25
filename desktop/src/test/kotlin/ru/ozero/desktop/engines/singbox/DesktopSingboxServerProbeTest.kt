package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.autoSubscription
import ru.ozero.desktop.vpn.core.SocksCredentials

internal class DesktopSingboxServerProbeTest {
    @TempDir
    lateinit var root: Path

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
