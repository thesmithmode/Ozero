package ru.ozero.desktop.engines.masque

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class DesktopMasqueFallbackLifecycleTest : DesktopMasqueLifecycleFixture() {
    @Test
    fun `a busy real loopback port retries the same selected H2 transport using a fresh workspace`() {
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        java.net.ServerSocket(0, 1, loopback).use { owner ->
            val old = owner.localPort
            val fresh = java.net.ServerSocket(0, 1, loopback).use { it.localPort }
            val seen = mutableListOf<Int>()
            val runtime = DesktopMasqueRuntime(
                allocateLoopbackPort = { if (seen.isEmpty()) old else fresh },
                launch = { cmd, _, marker ->
                    val chosen = cmd[cmd.indexOf("--port") + 1].toInt()
                    seen += chosen
                    assertTrue("--http2" in cmd)
                    if (chosen == old) {
                        assertThrows(java.net.BindException::class.java) {
                            java.net.ServerSocket(old, 1, loopback).use { }
                        }
                        FakeProcess(output = "listen tcp 127.0.0.1:$old: bind: address already in use").also {
                            it.finish()
                        }
                    } else {
                        assertEquals(1L, Files.list(privateRoot()).use { it.count() })
                        publishTestMasqueReady(marker)
                        FakeProcess(forceAfter = 1)
                    }
                },
                nanoTime = { 0L }, sleep = { error("Unexpected wait") }, readinessProbe = { true },
            )
            adapter(runtime).use { live ->
                val session = live.start(PROFILE_JSON, MasqueTransport.H2)
                assertEquals(fresh, session.port)
                assertEquals(listOf(old, fresh), seen)
            }
            assertFalse(Files.list(privateRoot()).use { it.findAny().isPresent })
        }
    }

    @Test
    fun `repeated collisions are bounded and unrelated socket failures never request a retry`() {
        var attempts = 0
        val runtime = DesktopMasqueRuntime(
            allocateLoopbackPort = { 31000 + attempts },
            launch = { cmd, _, _ ->
                val port = cmd[cmd.indexOf("--port") + 1].toInt()
                attempts++
                FakeProcess(output = "listen tcp 127.0.0.1:$port: bind: address already in use").also { it.finish() }
            },
            nanoTime = { 0L }, sleep = { error("Unexpected wait") }, readinessProbe = { false },
        )
        val a = adapter(runtime)
        assertThrows(MasqueException::class.java) { a.start(PROFILE_JSON, MasqueTransport.H3) }
        assertEquals(2, attempts)
        assertFalse(Files.list(privateRoot()).use { it.findAny().isPresent })
        assertTrue(
            isMasqueLocalBindCollision(
                "failed: listen tcp 127.0.0.1:31000: bind: Only one usage of each socket address is normally permitted.",
                31000,
            )
        )
        for (wrong in listOf(
            "listen tcp 127.0.0.1:31001: bind: address already in use",
            "listen tcp 192.0.2.5:31000: bind: address already in use",
            "listen tcp 127.0.0.1:31000: bind: permission denied",
            "connect tcp 127.0.0.1:31000: bind: address already in use",
            "notlisten tcp 127.0.0.1:31000: bind: address already in use",
        )) {
            assertFalse(isMasqueLocalBindCollision(wrong, 31000))
        }
    }

    @Test
    fun `AUTO continues to H2 after an H3 process launch failure`() {
        val h2 = FakeProcess(forceAfter = 1)
        val commands = mutableListOf<List<String>>()
        val runtime = DesktopMasqueRuntime(
            launch = { command, _, marker ->
                commands += command
                if ("--http2" !in command) throw IOException("test launch failure")
                assertEquals(1, Files.list(privateRoot()).use { it.count() })
                publishTestMasqueReady(marker)
                h2
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { 0L },
            sleep = { error("Unexpected readiness delay") },
            readinessProbe = { true },
        )
        val adapter = adapter(runtime)

        val session = adapter.start(
            DesktopMasqueLifecycleFixture.PROFILE_JSON,
            MasqueTransport.AUTO,
            ipv6Enabled = false,
        )

        assertEquals(MasqueTransport.H2, session.transport)
        assertEquals(listOf(false, true), commands.map { "--http2" in it })
        adapter.stop()
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `explicit H3 launch failure retains the reason without trying H2`() {
        var launches = 0
        val runtime = DesktopMasqueRuntime(
            launch = { _, _, _ ->
                launches++
                throw IOException("test launch failure")
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { 0L },
            sleep = { error("Unexpected readiness delay") },
            readinessProbe = { false },
        )
        val error = assertThrows(MasqueException::class.java) {
            adapter(runtime).start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H3, ipv6Enabled = false)
        }

        assertEquals(1, launches)
        assertTrue(error.message.orEmpty().contains("H3/IPv4: could not launch usque: test launch failure"))
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `AUTO transport falls back from H3 to H2 and removes failed attempt workspace`() {
        val h3Process = FakeProcess()
        val h2Process = FakeProcess(forceAfter = 1)
        val processes = listOf(h3Process, h2Process)
        val commands = mutableListOf<List<String>>()
        var launchIndex = 0
        var now = 0L
        val runtime = DesktopMasqueRuntime(
            launch = { command, _, readyMarker ->
                commands += command
                val process = processes[launchIndex]
                if (launchIndex == 1) publishTestMasqueReady(readyMarker)
                launchIndex++
                process
            },
            allocateLoopbackPort = { 43_124 + launchIndex },
            nanoTime = { now },
            sleep = { now += it * 1_000_000L },
            readinessProbe = { true },
        )
        val adapter = adapter(runtime)

        val session = adapter.start(
            DesktopMasqueLifecycleFixture.PROFILE_JSON,
            MasqueTransport.AUTO,
            ipv6Enabled = false,
        )

        assertEquals(MasqueTransport.H2, session.transport)
        assertFalse("--http2" in commands[0])
        assertTrue("--http2" in commands[1])
        assertTrue("--no-tunnel-ipv6" in commands[0])
        assertTrue("9.9.9.9" in commands[0])
        assertFalse(h3Process.isAlive)
        assertTrue(h2Process.isAlive)
        assertEquals(1, Files.list(privateRoot()).use { it.count() })

        adapter.stop()

        assertFalse(h2Process.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `AUTO permits H2 readiness after the H3 deadline and cleans up H3 first`() {
        val h3 = FakeProcess()
        val h2 = FakeProcess(forceAfter = 1)
        var now = 0L
        var h2Started = 0L
        var marker: Path? = null
        var launches = 0
        val runtime = DesktopMasqueRuntime(
            launch = { _, _, ready ->
                if (launches++ == 0) {
                    h3
                } else {
                    assertFalse(h3.isAlive)
                    h2Started = now
                    marker = ready
                    h2
                }
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { now },
            sleep = { millis ->
                now += millis * 1_000_000L
                if (now - h2Started >= 7_000_000_000L) marker?.let { publishTestMasqueReady(it) }
            },
            readinessProbe = { true },
        )
        val adapter = adapter(runtime)
        val session = adapter.start(
            DesktopMasqueLifecycleFixture.PROFILE_JSON,
            MasqueTransport.AUTO,
            ipv6Enabled = false,
        )

        assertEquals(MasqueTransport.H2, session.transport)
        assertEquals(3_000_000_000L, h2Started)
        assertTrue(now - h2Started >= 7_000_000_000L)
        assertTrue(h2.isAlive)
        adapter.stop()
        assertFalse(h2.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `a repeated automatic connection tries the verified H2 path first and recovers H3 after a failure`() {
        val commands = mutableListOf<Boolean>()
        var now = 0L
        var allowH2 = true
        val runtime = DesktopMasqueRuntime(
            launch = { command, _, ready ->
                val h2 = "--http2" in command
                commands += h2
                FakeProcess(forceAfter = 1).apply {
                    if (h2 == allowH2) publishTestMasqueReady(ready) else finish()
                }
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { now },
            sleep = { now += it * 1_000_000L },
            readinessProbe = { true },
        )
        val first = adapter(runtime)
        val profile = DesktopMasqueLifecycleFixture.PROFILE_JSON
        first.use { assertEquals(MasqueTransport.H2, it.start(profile, MasqueTransport.AUTO).transport) }
        assertEquals(listOf(false, true), commands)
        commands.clear()

        // The factory stages a new adapter for the next session.
        DesktopMasqueAdapter(directory.resolve("usque"), privateRoot(), runtime).use { second ->
            assertEquals(MasqueTransport.H2, second.start(profile, MasqueTransport.AUTO).transport)
            assertEquals(listOf(true), commands)
            commands.clear()
            allowH2 = false
            assertEquals(MasqueTransport.H3, second.start(profile, MasqueTransport.AUTO).transport)
            assertEquals(listOf(true, false), commands)
            commands.clear()
            assertEquals(MasqueTransport.H3, second.start(profile, MasqueTransport.AUTO).transport)
            assertEquals(listOf(false), commands)
        }
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `recent H2 applies only to matching automatic endpoints and expires despite repeated success`() {
        val profile = MasqueProfile.parse(DesktopMasqueLifecycleFixture.PROFILE_JSON)
        val changed = JSONObject(profile.exportJson()).put("endpoint_v4", "192.0.2.91")
        val different = MasqueProfile.parse(changed.toString())
        val history = MasqueTransportHistory()
        val h3 = MasqueAttempt(MasqueTransport.H3, 6_000)
        val quickH3 = MasqueAttempt(MasqueTransport.H3, 3_000)
        val h2 = MasqueAttempt(MasqueTransport.H2, 20_000)
        history.verified(profile, MasqueTransport.H2, false, 0L)
        assertEquals(listOf(h3), history.plan(profile, MasqueTransport.H3, false, 1L))
        assertEquals(listOf(h2), history.plan(profile, MasqueTransport.H2, true, 1L))
        assertEquals(listOf(h2, h3), history.plan(profile, MasqueTransport.AUTO, false, 1L))
        assertEquals(listOf(quickH3, h2), history.plan(different, MasqueTransport.AUTO, false, 1L))
        assertEquals(listOf(quickH3, h2), history.plan(profile, MasqueTransport.AUTO, true, 1L))
        history.verified(profile, MasqueTransport.H2, false, 299_000_000_000L)
        assertEquals(listOf(quickH3, h2), history.plan(profile, MasqueTransport.AUTO, false, 300_000_000_000L))
    }

    @Test
    fun `dual stack attempts honor IPv6 setting for every transport`() {
        val commands = mutableListOf<List<String>>()
        val runtime = runtime(FakeProcess().apply { finish() }, ready = false, onLaunch = { commands += it })
        val adapter = adapter(runtime)
        val profile = JSONObject(DesktopMasqueLifecycleFixture.PROFILE_JSON)
            .put("endpoint_v6", "2001:db8::8")
            .put("endpoint_h2_v4", "192.0.2.2")
            .put("endpoint_h2_v6", "2001:db8::9")
            .toString()

        for (transport in MasqueTransport.entries) {
            for (enabled in listOf(false, true)) {
                commands.clear()
                assertThrows(MasqueException::class.java) { adapter.start(profile, transport, enabled) }
                val protocols = if (transport == MasqueTransport.AUTO) {
                    listOf(MasqueTransport.H3, MasqueTransport.H2)
                } else {
                    listOf(transport)
                }
                val expected = protocols.flatMap { protocol ->
                    val h2 = protocol == MasqueTransport.H2
                    if (enabled) listOf(h2 to false, h2 to true) else listOf(h2 to false)
                }
                assertEquals(expected, commands.map { ("--http2" in it) to ("--ipv6" in it) })
                commands.forEach { command ->
                    assertEquals(!enabled, "--no-tunnel-ipv6" in command)
                    assertEquals(if (enabled) 0 else 2, command.count { it == "--dns" })
                }
            }
        }
    }

    @Test
    fun `IPv6 endpoint fallback retries with the IPv6 endpoint flag`() {
        val ipv4Attempt = FakeProcess()
        val ipv6Attempt = FakeProcess(forceAfter = 1)
        val processes = listOf(ipv4Attempt, ipv6Attempt)
        val commands = mutableListOf<List<String>>()
        var launchIndex = 0
        var now = 0L
        val runtime = DesktopMasqueRuntime(
            launch = { command, _, readyMarker ->
                commands += command
                val process = processes[launchIndex]
                if (launchIndex == 1) publishTestMasqueReady(readyMarker)
                launchIndex++
                process
            },
            allocateLoopbackPort = { 43_124 + launchIndex },
            nanoTime = { now },
            sleep = { now += it * 1_000_000L },
            readinessProbe = { true },
        )
        val adapter = adapter(runtime)
        val profile = JSONObject(DesktopMasqueLifecycleFixture.PROFILE_JSON)
            .put("endpoint_v6", "2001:db8::8")
            .toString()

        val session = adapter.start(profile, MasqueTransport.H3, ipv6Enabled = true)

        assertEquals(MasqueTransport.H3, session.transport)
        assertFalse("--ipv6" in commands[0])
        assertTrue("--ipv6" in commands[1])
        assertFalse("--http2" in commands[1])
        assertFalse(ipv4Attempt.isAlive)
        assertTrue(ipv6Attempt.isAlive)

        adapter.stop()

        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `isReady requires a successful probe while process and ready marker remain`() {
        val process = FakeProcess(forceAfter = 1)
        var probeReady = true
        val runtime = runtime(process, ready = true, probe = { probeReady })
        val adapter = adapter(runtime)
        adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H2, ipv6Enabled = true)

        probeReady = false

        assertFalse(adapter.isReady())
        assertTrue(process.isAlive)

        probeReady = true
        assertTrue(adapter.isReady())
        adapter.stop()
        assertFalse(process.isAlive)
    }

    @Test
    fun `process exit during a successful probe invalidates readiness`() {
        val child = FakeProcess()
        var probes = 0
        val runtime = runtime(child, ready = true, probe = {
            probes++
            if (probes == 2) child.finish()
            true
        })
        val adapter = adapter(runtime)
        try {
            adapter.start(DesktopMasqueLifecycleFixture.PROFILE_JSON, MasqueTransport.H2)
            assertFalse(adapter.isReady())
            assertEquals(2, probes)
        } finally {
            adapter.stop()
        }
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `stale session close does not stop a replacement using the same port`() {
        val firstProcess = FakeProcess()
        val replacementProcess = FakeProcess(forceAfter = 1)
        val processes = listOf(firstProcess, replacementProcess)
        var launchIndex = 0
        val runtime = DesktopMasqueRuntime(
            launch = { _, _, readyMarker ->
                publishTestMasqueReady(readyMarker)
                processes[launchIndex++]
            },
            allocateLoopbackPort = { 43_124 },
            nanoTime = { 0L },
            sleep = {},
            readinessProbe = { true },
        )
        val adapter = adapter(runtime)
        val config = JSONObject()
            .put("profileJson", DesktopMasqueLifecycleFixture.PROFILE_JSON)
            .put("transport", "H2")
            .put("ipv6Enabled", true)
            .toString()
        val staleSession = adapter.start(config)
        val currentSession = adapter.start(config)

        staleSession.close()

        assertTrue(replacementProcess.isAlive)
        assertTrue(adapter.isReady())
        assertEquals(1, Files.list(privateRoot()).use { it.count() })

        currentSession.close()
        assertFalse(replacementProcess.isAlive)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `start config rejects invalid fields before launching a process`() {
        val process = FakeProcess()
        var launches = 0
        val runtime = runtime(process, ready = true, onLaunch = { launches++ })
        val adapter = adapter(runtime)
        val valid = JSONObject()
            .put("profileJson", DesktopMasqueLifecycleFixture.PROFILE_JSON)
            .put("transport", "H2")
            .put("ipv6Enabled", true)
        val invalidConfigs = listOf(
            "not-json",
            valid.deepCopy().put("unknown", true).toString(),
            valid.deepCopy().apply { remove("profileJson") }.toString(),
            valid.deepCopy().apply { remove("transport") }.toString(),
            valid.deepCopy().apply { remove("ipv6Enabled") }.toString(),
            valid.deepCopy().put("profileJson", 1).toString(),
            valid.deepCopy().put("transport", 1).toString(),
            valid.deepCopy().put("ipv6Enabled", "true").toString(),
            valid.deepCopy().put("transport", "H4").toString(),
        )

        invalidConfigs.forEach { config ->
            assertThrows(IllegalArgumentException::class.java) { adapter.start(config) }
        }

        assertEquals(0, launches)
        assertTrue(Files.list(privateRoot()).use { it.findAny().isEmpty })
    }
}
