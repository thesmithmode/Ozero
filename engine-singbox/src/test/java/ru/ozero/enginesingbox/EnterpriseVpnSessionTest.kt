package ru.ozero.enginesingbox

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.enginescore.EngineConfig
import ru.ozero.singboxconfig.PersistedProtocol
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertIs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EnterpriseVpnSessionTest {
    @Test
    fun `default launcher rejects a missing or non executable endpoint before accepting a child`(
        @TempDir root: File,
    ) = runTest {
        val binary = root.resolve("endpoint")
        val session = EnterpriseVpnSession(testEnterpriseBean(), config(proxy = true), binary)
        assertFailsWith<IllegalStateException> { session.start(14000) }
        binary.writeText("#!/bin/sh\ncat > \"\$0.received\"\nexit 1\n")
        assertTrue(binary.setExecutable(false, false))
        assertFailsWith<IllegalStateException> { session.start(14000) }
        val received = root.resolve("endpoint.received")
        assertFalse(received.exists())
        assertTrue(binary.setExecutable(true))
        try {
            assertFailsWith<IllegalStateException> { session.start(14000) }
            val listener = JSONObject(received.readText()).getJSONArray("inbounds").getJSONObject(0)
            assertEquals("127.0.0.1", listener.getString("listen"))
            assertFalse(session.isReady())
        } finally {
            session.stop()
        }
    }

    @Test
    fun `failed TUN launch retains its protector until stop and permits a fresh start afterwards`() = runTest {
        val protection = mockk<EndpointProtection>(relaxed = true)
        every { protection.path } returns "@ozero-12345678-9abc-4def-8012-3456789abcde"
        val process = childProcess(ByteArrayOutputStream())
        var launches = 0
        val session = EnterpriseVpnSession(
            testEnterpriseBean(), config(proxy = false), File("unused"),
            launch = {
                if (++launches == 1) throw java.io.IOException("launch failed")
                process
            },
            protectServer = { protection },
            awaitListener = { _, _, _ -> true },
        )
        assertFailsWith<java.io.IOException> { session.start(14000) }
        assertFailsWith<IllegalStateException> { session.start(14000) }
        assertEquals(1, launches)
        assertFalse(session.isReady())
        session.stop()
        verify(exactly = 1) { protection.close() }
        session.start(14000)
        assertFailsWith<IllegalStateException> { session.start(14000) }
        assertEquals(2, launches)
        assertTrue(session.isReady())
        session.stop()
        verify(exactly = 2) { protection.close() }
        verify(exactly = 1) { process.destroy() }
    }

    @Test
    fun `unconfirmed process termination blocks restart but releases socket protection`() = runTest {
        val protection = mockk<EndpointProtection>(relaxed = true)
        every { protection.path } returns "@ozero-12345678-9abc-4def-8012-3456789abcde"
        val process = childProcess(ByteArrayOutputStream())
        every { process.destroy() } returns Unit
        every { process.destroyForcibly() } returns process
        val session = EnterpriseVpnSession(
            testEnterpriseBean(), config(proxy = false), File("unused"),
            launch = { process }, protectServer = { protection }, awaitListener = { _, _, _ -> true },
        )
        session.start(14000)
        assertFailsWith<IllegalStateException> { session.stop() }
        assertFalse(session.isReady())
        assertFailsWith<IllegalStateException> { session.start(14000) }
        every { process.exitValue() } returns 0
        session.stop()
        verify(exactly = 1) { protection.close() }
    }

    @Test
    fun `SOCKS readiness requires password authentication and a successful reply`() {
        val downgrade = ByteArrayOutputStream()
        assertFalse(authenticateEndpointSocks(byteArrayOf(5, 0).inputStream(), downgrade, "u", "p"))
        assertContentEquals(byteArrayOf(5, 1, 2), downgrade.toByteArray())
        val rejected = ByteArrayOutputStream()
        assertFalse(authenticateEndpointSocks(byteArrayOf(5, 2, 1, 1).inputStream(), rejected, "u", "p"))
        val accepted = ByteArrayOutputStream()
        assertTrue(authenticateEndpointSocks(byteArrayOf(5, 2, 1, 0).inputStream(), accepted, "u", "p"))
        assertContentEquals(byteArrayOf(5, 1, 2, 1, 1, 117, 1, 112), accepted.toByteArray())
    }

    @Test
    fun `configured internal check uses only the configured routed probe`() = runTest {
        val process = childProcess(ByteArrayOutputStream())
        val bean = testEnterpriseBean().apply { healthCheckUrl = "https://intranet.example/generate_204" }
        var target = ""
        var port = 0
        val session = EnterpriseVpnSession(
            bean, config(proxy = true), File("unused"),
            launch = { process }, awaitListener = { _, _, _ -> true },
            internalProbe = { url ->
                target = url
                SingboxRoutedProbe { checkedPort ->
                    port = checkedPort
                    4L
                }
            },
        )
        session.start(14000)
        assertIs<RoutedProbeResult.Success>(session.probe(14000, SingboxRoutedProbe { error("public probe used") }))
        assertEquals(bean.healthCheckUrl, target)
        assertEquals(14000, port)
        session.stop()
    }

    @Test
    fun `child exit invalidates an otherwise successful route probe`() = runTest {
        val process = childProcess(ByteArrayOutputStream())
        val session = EnterpriseVpnSession(
            testEnterpriseBean(), config(proxy = true), File("unused"),
            launch = { process },
            awaitListener = { _, _, _ -> true },
        )
        session.start(14000)
        val response = session.probe(
            14000,
            SingboxRoutedProbe {
                process.destroy()
                10L
            },
        )
        assertIs<RoutedProbeResult.Failure>(response)
        session.stop()
        verify(exactly = 1) { process.destroy() }
    }

    @Test
    fun `enterprise credentials go only to stdin and the bridge uses per-session SOCKS credentials`() = runTest {
        val passwords = mutableSetOf<String>()
        for (protocol in listOf("ikev2", "openconnect")) {
            val input = ByteArrayOutputStream()
            val process = childProcess(input)
            val session = EnterpriseVpnSession(
                testEnterpriseBean(protocol), config(proxy = true), File("/lib/libozero_endpoint.so"),
                launch = { command ->
                    assertEquals(listOf("/lib/libozero_endpoint.so", "run", "-c", "stdin"), command.command())
                    assertTrue(command.redirectErrorStream())
                    assertFalse(command.environment().values.contains("private-password"))
                    process
                },
                awaitListener = { _, _, _ -> true },
            )
            val bridge = session.start(14000)
            val sidecar = JSONObject(input.toString("UTF-8"))
            assertEquals("private-password", sidecar.getJSONArray("endpoints").getJSONObject(0).getString("password"))
            assertFalse(bridge.contains("private-password"))
            assertFalse(bridge.contains("private-user"))
            val listener = sidecar.getJSONArray("inbounds").getJSONObject(0)
            assertEquals("127.0.0.1", listener.getString("listen"))
            val credentials = listener.getJSONArray("users").getJSONObject(0)
            val outbound = JSONObject(bridge).getJSONArray("outbounds").getJSONObject(0)
            assertEquals(listener.getInt("listen_port"), outbound.getInt("server_port"))
            assertEquals(credentials.getString("username"), outbound.getString("username"))
            assertEquals(credentials.getString("password"), outbound.getString("password"))
            assertTrue(passwords.add(outbound.getString("password")))
            assertTrue(session.isReady())
            session.stop()
            assertFalse(session.isReady())
            verify(exactly = 1) { process.destroy() }
        }
    }

    @Test
    fun `TUN requires a socket protector before any process is created`() = runTest {
        var launched = false
        val session = EnterpriseVpnSession(
            testEnterpriseBean(), config(proxy = false), File("unused"),
            launch = {
                launched = true
                error("unexpected")
            },
            protectServer = { error("VPN service unavailable") },
        )
        assertFailsWith<IllegalStateException> { session.start(14000) }
        assertFalse(launched)
    }

    @Test
    fun `failed readiness never publishes the pending endpoint and closes the protection socket`() = runTest {
        val protection = mockk<EndpointProtection>(relaxed = true)
        every { protection.path } returns "@ozero-12345678-9abc-4def-8012-3456789abcde"
        val input = ByteArrayOutputStream()
        val process = childProcess(input)
        val session = EnterpriseVpnSession(
            testEnterpriseBean(), config(proxy = false), File("unused"),
            launch = { process },
            awaitListener = { _, _, _ -> false },
            protectServer = { protection },
        )
        assertFailsWith<IllegalStateException> { session.start(14000) }
        assertFalse(session.isReady())
        val endpoint = JSONObject(input.toString("UTF-8")).getJSONArray("endpoints").getJSONObject(0)
        assertEquals(protection.path, endpoint.getString("protect_path"))
        session.stop()
        verify(exactly = 1) { process.destroy() }
        verify(exactly = 1) { protection.close() }
    }

    @Test
    fun `openconnect passes certificate name and IPv6 policy to its child`() = runTest {
        for (enabled in listOf(false, true)) {
            val input = ByteArrayOutputStream()
            val bean = testEnterpriseBean("openconnect")
            val session = EnterpriseVpnSession(
                bean, config(proxy = true).copy(ipv6Enabled = enabled), File("unused"),
                launch = { childProcess(input) },
                awaitListener = { _, _, _ -> true },
            )
            try {
                session.start(14000)
                val json = JSONObject(input.toString("UTF-8"))
                val endpoint = json.getJSONArray("endpoints").getJSONObject(0)
                val tls = endpoint.getJSONObject("tls")
                assertEquals(setOf("server_name"), tls.keys().asSequence().toSet())
                assertEquals(bean.serverName, tls.getString("server_name"))
                assertEquals(!enabled, endpoint.optBoolean("ipv6_disabled"))
                val rules = json.getJSONObject("route").getJSONArray("rules")
                assertEquals(
                    !enabled,
                    (0 until rules.length()).any {
                        rules.getJSONObject(it).optInt("ip_version") == 6 &&
                            rules.getJSONObject(it).optString("action") == "reject"
                    },
                )
            } finally {
                session.stop()
            }
        }
    }

    private fun config(proxy: Boolean) = EngineConfig.Singbox(
        byteArrayOf(), PersistedProtocol.ENTERPRISE_VPN.id, profileId = 12, proxyMode = proxy,
    )

    private fun childProcess(input: ByteArrayOutputStream): Process = mockk {
        var alive = true
        every { outputStream } returns input
        every { inputStream } returns "private-password".byteInputStream()
        every { exitValue() } answers { if (alive) throw IllegalThreadStateException() else 0 }
        every { destroy() } answers { alive = false }
    }
}
