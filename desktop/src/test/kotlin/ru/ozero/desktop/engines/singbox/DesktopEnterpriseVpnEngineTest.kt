package ru.ozero.desktop.engines.singbox

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.parentBoundCommand
import ru.ozero.desktop.vpn.core.SocksCredentials

internal class DesktopEnterpriseVpnEngineTest {
    private val source = """
        {"endpoints":[{"type":"ikev2-client","server":"1.1.1.1","server_port":500,
        "remote_id":"vpn.example.org","username":"user","password":"private-token"}]}
    """.trimIndent()

    @Test
    fun `internal health check profile is rejected before process or network startup`(@TempDir temp: Path) {
        val internal = source.dropLast(1) + ",\"health_check_url\":\"https://intranet.example/generate_204\"}"
        val profile = SingboxDesktopProfile.parse(internal)
        assertThrows(IllegalArgumentException::class.java) { DesktopEnterpriseVpnEngine.requireSupported(profile) }
        val fixture = Fixture(temp)
        assertThrows(IllegalArgumentException::class.java) {
            PolicyTunTargetProxy.startOwned(fixture.engine(profile), "", profile.upstreamHosts)
        }
        assertTrue(fixture.commands.isEmpty())
        assertEquals(null, fixture.probedPort)
        assertFalse(Files.exists(fixture.directory))
    }

    @Test
    fun `validated process and policy tunnel use the same private authenticated loopback`(@TempDir temp: Path) {
        val profile = SingboxDesktopProfile.parse(source)
        val fixture = Fixture(temp)
        val target = PolicyTunTargetProxy.startOwned(fixture.engine(profile), "", profile.upstreamHosts)
        try {
            assertEquals(
                listOf("check", "run").map { mode ->
                    parentBoundCommand(listOf(fixture.executable.toString(), mode, "-c", "stdin"))
                },
                fixture.commands,
            )
            assertTrue(fixture.commands.flatten().none { it.contains("private-token") })
            assertEquals(fixture.validation.stdin.toString("UTF-8"), fixture.child.stdin.toString("UTF-8"))
            val generated = JSONObject(fixture.child.stdin.toString("UTF-8"))
            val endpoint = generated.getJSONArray("endpoints").getJSONObject(0)
            assertEquals("private-token", endpoint.getString("password"))
            val inbound = generated.getJSONArray("inbounds").getJSONObject(0)
            assertEquals("127.0.0.1", inbound.getString("listen"))
            assertEquals(target.port, inbound.getInt("listen_port"))
            assertEquals(target.port, fixture.probedPort)
            val user = inbound.getJSONArray("users").getJSONObject(0)
            val outbound = target.outboundJson()
            assertEquals(user.getString("username"), outbound.getString("username"))
            assertEquals(user.getString("password"), outbound.getString("password"))
            assertEquals(fixture.probedCredentials?.password, outbound.getString("password"))
            assertFalse(outbound.toString().contains("private-token"))
            assertEquals(listOf("1.1.1.1"), target.upstreamHosts)
            assertEquals(listOf(fixture.executable), Files.list(fixture.directory).use { it.toList() })
            assertFalse(target.isExited())
            fixture.child.finish(23)
            assertEquals(23, target.exitSignal()!!.toCompletableFuture().get(1, TimeUnit.SECONDS))
            assertTrue(target.isExited())
        } finally {
            target.close()
            target.close()
        }
        assertFalse(Files.exists(fixture.directory))
    }

    @Test
    fun `policy refuses alternate routes and raw config before starting a process`(@TempDir temp: Path) {
        val profile = SingboxDesktopProfile.parse(source)
        val invalid = listOf(
            Triple("singbox", profile.upstreamHosts + "8.8.8.8", ""),
            Triple("byedpi-singbox", profile.upstreamHosts, ""),
            Triple("singbox", profile.upstreamHosts, source),
        )
        for ((id, hosts, config) in invalid) {
            val fixture = Fixture(temp)
            assertThrows(IllegalArgumentException::class.java) {
                PolicyTunTargetProxy.startOwned(fixture.engine(profile), config, hosts, id)
            }
            assertTrue(fixture.commands.isEmpty())
            assertFalse(Files.exists(fixture.directory))
        }
    }

    @Test
    fun `no listener or secret escapes after failed validation or authentication`(@TempDir temp: Path) {
        val profile = SingboxDesktopProfile.parse(source)
        for (code in listOf(1, 0)) {
            val fixture = Fixture(temp, checkCode = code)
            fixture.allowProbe = false
            val failure = assertThrows(IllegalStateException::class.java) { fixture.engine(profile).start("") }
            assertFalse(failure.message.orEmpty().contains("private-token"))
            assertEquals(if (code == 0) 2 else 1, fixture.commands.size)
            if (code == 0) assertFalse(fixture.child.isAlive)
            assertFalse(Files.exists(fixture.directory))
        }
    }

    @Test
    fun `session shutdown stops only its child and the runtime cannot be reused`(@TempDir temp: Path) {
        val profile = SingboxDesktopProfile.parse(source)
        val first = Fixture(temp)
        val second = Fixture(temp)
        val engine = first.engine(profile)
        val session = engine.start("")
        second.engine(profile).start("").use {
            assertFalse(first.probedCredentials == second.probedCredentials)
            session.close()
            assertFalse(first.child.isAlive)
            assertThrows(IllegalStateException::class.java) { engine.start("") }
            engine.close()
            assertTrue(second.child.isAlive)
        }
        assertFalse(second.child.isAlive)
    }

    @Test
    fun `openconnect passes certificate name and IPv6 policy to its child`(@TempDir temp: Path) {
        val source = """{"endpoints":[{"type":"openconnect","server":"https://1.1.1.1:8443",
                "tls":{"server_name":"vpn.example.org"},"username":"synthetic-openconnect-user",
                "password":"synthetic-openconnect-password"}]}"""
        for (invalid in listOf("192.0.2.1", "127.0.0.1", "10.0.0.1")) {
            assertThrows(IllegalArgumentException::class.java) {
                SingboxDesktopProfile.parse(source.replace("1.1.1.1", invalid))
            }
        }
        val profile = SingboxDesktopProfile.parse(source)
        for (enabled in listOf(false, true)) {
            val fixture = Fixture(temp)
            fixture.engine(profile, enabled).start("").use {
                assertEquals(
                    listOf("check", "run").map { mode ->
                        parentBoundCommand(listOf(fixture.executable.toString(), mode, "-c", "stdin"))
                    },
                    fixture.commands,
                )
                assertTrue(
                    fixture.commands.flatten().none {
                        it.contains("synthetic-openconnect-user") || it.contains("synthetic-openconnect-password")
                    },
                )
                assertEquals(fixture.validation.stdin.toString("UTF-8"), fixture.child.stdin.toString("UTF-8"))
                val json = JSONObject(fixture.child.stdin.toString("UTF-8"))
                val endpoint = json.getJSONArray("endpoints").getJSONObject(0)
                assertEquals("synthetic-openconnect-user", endpoint.getString("username"))
                assertEquals("synthetic-openconnect-password", endpoint.getString("password"))
                assertEquals("https://1.1.1.1:8443", endpoint.getString("server"))
                val tls = endpoint.getJSONObject("tls")
                assertEquals(setOf("server_name"), tls.keys().asSequence().toSet())
                assertEquals("vpn.example.org", tls.getString("server_name"))
                assertEquals(!enabled, endpoint.optBoolean("ipv6_disabled"))
                assertEquals(!enabled, endpoint.has("ipv6_disabled"))
                val rules = json.getJSONObject("route").getJSONArray("rules")
                assertEquals(
                    !enabled,
                    (0 until rules.length()).any { index ->
                        rules.getJSONObject(index).optInt("ip_version") == 6 &&
                            rules.getJSONObject(index).optString("action") == "reject"
                    },
                )
            }
        }
    }

    private class Fixture(temp: Path, checkCode: Int = 0) {
        val directory = Files.createTempDirectory(temp, "runtime")
        val executable = Files.writeString(directory.resolve("sing-box"), "fixture").also {
            it.toFile().setExecutable(true)
        }
        val commands = mutableListOf<List<String>>()
        val validation = Child().apply { finish(checkCode) }
        val child = Child()
        var allowProbe = true
        var probedPort: Int? = null
        var probedCredentials: SocksCredentials? = null

        fun engine(profile: SingboxDesktopProfile, ipv6Enabled: Boolean = false) = DesktopEnterpriseVpnEngine(
            runtime = BundledSingboxRuntime(executable, directory),
            profile = profile,
            ipv6Enabled = ipv6Enabled,
            process = DesktopSingboxProcess(executable, processStarter = { builder ->
                commands.add(builder.command().toList())
                if ("check" in builder.command()) validation else child
            }),
            readinessTimeoutMillis = 10,
            probe = { port, credentials ->
                probedPort = port
                probedCredentials = credentials
                allowProbe
            },
        )
    }

    private class Child : Process() {
        private val exit = CompletableFuture<Int>()
        val stdin = ByteArrayOutputStream()
        override fun getOutputStream() = stdin
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = exit.get()
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = exit.isDone
        override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else exit.get()
        override fun pid() = 42L
        override fun isAlive() = !exit.isDone
        override fun onExit(): CompletableFuture<Process> = exit.thenApply { this }
        override fun destroy() = finish(0)
        fun finish(code: Int) {
            exit.complete(code)
        }
    }
}
