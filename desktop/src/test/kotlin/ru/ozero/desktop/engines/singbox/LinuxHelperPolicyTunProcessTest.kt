package ru.ozero.desktop.engines.singbox

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxHelperReady
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule

class LinuxHelperPolicyTunProcessTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `starts sing-box through the helper with the generated config`() {
        val payloads = mutableListOf<JSONObject>()
        val stops = mutableListOf<Long>()
        val exit = CompletableFuture<Int>()
        val process = LinuxHelperPolicyTunProcess { leaseId, payload ->
            payloads += payload
            LinuxHelperSessionLease(leaseId, LinuxHelperReady("READY", pid = 4321), exit) { stops += it }
        }

        assertEquals(PolicyTunProcess.State.Stopped, process.state())
        assertNull(process.exitSignal())
        assertEquals(PolicyTunProcess.State.Running(4321), process.start("{\"a\":1}", directory))
        assertEquals(PolicyTunProcess.State.Running(4321), process.start("{\"a\":2}", directory))
        assertSame(exit, process.exitSignal())

        assertEquals(1, payloads.size)
        assertEquals(1, payloads.single().getInt("version"))
        assertEquals("singbox-run", payloads.single().getString("mode"))
        assertEquals("{\"a\":1}", payloads.single().getString("config"))

        assertEquals(PolicyTunProcess.State.Stopped, process.stop())
        assertEquals(listOf(30_000L), stops)
        assertEquals(PolicyTunProcess.State.Stopped, process.stop())
    }

    @Test
    fun `authorization failure before helper startup never requests a second authorization to stop`() {
        var starts = 0
        val process = LinuxHelperPolicyTunProcess(
            stopLease = { _, _ -> error("No helper lease was created") },
            startLease = { leaseId, _ ->
                if (starts++ == 0) throw LinuxHelperBrokerException("Cancelled", helperDidNotRun = true)
                LinuxHelperSessionLease(leaseId, LinuxHelperReady("READY", pid = 42), CompletableFuture()) {}
            },
        )
        assertTrue(process.start("{}", directory) is PolicyTunProcess.State.Failed)
        assertEquals(PolicyTunProcess.State.Stopped, process.stop())
        assertEquals(PolicyTunProcess.State.Stopped, process.state())
        assertEquals(PolicyTunProcess.State.Running(42), process.start("{}", directory))
        assertEquals(PolicyTunProcess.State.Stopped, process.stop())
        assertEquals(2, starts)
    }

    @Test
    fun `reports helper failures and unexpected exits`() {
        var attempt = 0
        val exit = CompletableFuture<Int>()
        val process = LinuxHelperPolicyTunProcess { leaseId, _ ->
            attempt++
            if (attempt == 1) throw IllegalStateException("denied")
            LinuxHelperSessionLease(leaseId, LinuxHelperReady("READY"), exit) {}
        }

        val failed = process.start("{}", directory)
        assertTrue(failed is PolicyTunProcess.State.Failed && failed.failure.contains("denied"), failed.toString())
        assertEquals(PolicyTunProcess.State.Stopped, process.stop())
        assertEquals(PolicyTunProcess.State.Running(0), process.start("{}", directory))
        exit.complete(1)
        val exited = process.state()
        assertTrue(exited is PolicyTunProcess.State.Failed && exited.failure.contains("exit 1"), exited.toString())

        val restarted = CompletableFuture<Int>()
        restarted.completeExceptionally(IllegalStateException("broker"))
        val crashed = LinuxHelperPolicyTunProcess { leaseId, _ ->
            LinuxHelperSessionLease(leaseId, LinuxHelperReady("READY", pid = 7), restarted) {}
        }
        val crashState = crashed.start("{}", directory)
        assertTrue(crashState is PolicyTunProcess.State.Failed && crashState.failure.contains("unknown"))
        val anonymous = LinuxHelperPolicyTunProcess { _, _ -> throw IllegalStateException() }
        val anonymousState = anonymous.start("{}", directory)
        assertTrue(anonymousState is PolicyTunProcess.State.Failed && anonymousState.failure.contains("IllegalState"))
    }

    @Test
    fun `exited classifier preserves its helper lease until explicit cleanup`() {
        val starts = mutableListOf<String>()
        val stops = mutableListOf<String>()
        val exits = mutableListOf<CompletableFuture<Int>>()
        val process = LinuxHelperPolicyTunProcess { leaseId, _ ->
            starts += leaseId
            val exit = CompletableFuture<Int>().also(exits::add)
            LinuxHelperSessionLease(leaseId, LinuxHelperReady("READY"), exit) { stops += leaseId }
        }
        assertEquals(PolicyTunProcess.State.Running(0), process.start("{}", directory))
        exits.single().complete(17)
        assertTrue(process.state() is PolicyTunProcess.State.Failed)
        assertTrue(process.start("{}", directory) is PolicyTunProcess.State.Failed)
        assertEquals(1, starts.size)
        assertSame(exits.single(), process.exitSignal())
        assertTrue(stops.isEmpty())
        assertEquals(PolicyTunProcess.State.Stopped, process.stop())
        assertEquals(starts, stops)
        assertEquals(PolicyTunProcess.State.Running(0), process.start("{}", directory))
        assertEquals(2, starts.distinct().size)
        assertEquals(PolicyTunProcess.State.Stopped, process.stop())
        assertEquals(starts, stops)
    }

    @Test
    fun `retained recovery reuses the original helper lease and a failed attempt never stops it`() {
        val starts = mutableListOf<String>()
        val retries = mutableListOf<String>()
        val stops = mutableListOf<String>()
        val firstExit = CompletableFuture<Int>()
        val secondExit = CompletableFuture<Int>()
        val process = LinuxHelperPolicyTunProcess(
            restartLease = { id, _ ->
                retries += id
                if (retries.size == 1) error("recovery failed")
                LinuxHelperSessionLease(id, LinuxHelperReady("READY", pid = 8), secondExit) { stops += id }
            },
            startLease = { id, _ ->
                starts += id
                LinuxHelperSessionLease(id, LinuxHelperReady("READY", pid = 7), firstExit) { stops += id }
            },
        )
        assertEquals(PolicyTunProcess.State.Running(7), process.start("{}", directory))
        assertEquals(PolicyTunProcess.State.Running(7), process.restartRetained())
        assertTrue(retries.isEmpty())
        firstExit.complete(17)
        assertTrue(process.restartRetained() is PolicyTunProcess.State.Failed)
        assertTrue(stops.isEmpty())
        assertEquals(PolicyTunProcess.State.Running(8), process.restartRetained())
        assertEquals(listOf(starts.single(), starts.single()), retries)
        assertSame(secondExit, process.exitSignal())
        assertEquals(PolicyTunProcess.State.Stopped, process.stop())
        assertEquals(starts, stops)
    }

    @Test
    fun `quiescence retains the exact lease on failure and never allows restart`() {
        val startIds = mutableListOf<String>()
        val quiesceIds = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        val exit = CompletableFuture<Int>()
        var quiesceFails = true
        val process = LinuxHelperPolicyTunProcess(
            restartLease = { _, _ -> error("A target-loss classifier cannot restart") },
            quiesceLease = { id, _ ->
                quiesceIds += id
                if (quiesceFails) error("termination failed")
                exit.complete(-15)
            },
            startLease = { id, _ ->
                startIds += id
                LinuxHelperSessionLease(id, LinuxHelperReady("READY", pid = 7), exit) { stopped += id }
            },
        )
        assertTrue(process.quiesceRetained())
        assertEquals(PolicyTunProcess.State.Running(7), process.start("{}", directory))
        assertFalse(process.quiesceRetained())
        assertTrue(process.state() is PolicyTunProcess.State.Failed)
        assertTrue(stopped.isEmpty())
        assertTrue(process.restartRetained() is PolicyTunProcess.State.Failed)
        quiesceFails = false
        assertTrue(process.quiesceRetained())
        assertEquals(-15, exit.get(2, TimeUnit.SECONDS))
        assertTrue(process.restartRetained() is PolicyTunProcess.State.Failed)
        assertEquals(listOf(startIds.single(), startIds.single()), quiesceIds)
        assertTrue(stopped.isEmpty())
        assertEquals(PolicyTunProcess.State.Stopped, process.stop())
        assertEquals(startIds, stopped)
    }

    @Test
    fun `failed start retries cleanup for the same lease before another start`() {
        val starts = mutableListOf<String>()
        val stops = mutableListOf<String>()
        var cleanupFails = true
        val process = LinuxHelperPolicyTunProcess(
            stopLease = { leaseId, _ ->
                stops += leaseId
                if (cleanupFails) throw IllegalStateException("busy")
            },
            startLease = { leaseId, _ ->
                starts += leaseId
                throw IllegalStateException("start failed")
            },
        )

        assertTrue(process.start("{}", directory) is PolicyTunProcess.State.Failed)
        assertTrue(process.stop() is PolicyTunProcess.State.Failed)
        assertTrue(process.start("{}", directory) is PolicyTunProcess.State.Failed)
        assertEquals(1, starts.size)
        cleanupFails = false
        assertEquals(PolicyTunProcess.State.Stopped, process.stop())
        assertEquals(listOf(starts.single(), starts.single()), stops)
    }

    @Test
    fun `stop failure keeps the lease for a retry`() {
        var failStop = true
        val process = LinuxHelperPolicyTunProcess { leaseId, _ ->
            LinuxHelperSessionLease(leaseId, LinuxHelperReady("READY", pid = 9), CompletableFuture()) {
                if (failStop) throw IllegalStateException("busy")
            }
        }
        process.start("{}", directory)

        assertTrue(process.stop() is PolicyTunProcess.State.Failed)
        assertEquals(PolicyTunProcess.State.Running(9), process.state())
        failStop = false
        assertEquals(PolicyTunProcess.State.Stopped, process.stop())
    }

    @Test
    fun `the Linux helper accepts every generated policy shape`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))
        val policy = DesktopRoutingPolicy(
            DesktopRoutingAction.ENGINE,
            listOf(
                DesktopRoutingRule(
                    id = "browsers",
                    priority = 10,
                    enabled = true,
                    processNames = listOf("firefox"),
                    processPaths = listOf("/usr/bin/chromium"),
                    action = DesktopRoutingAction.DIRECT,
                ),
                DesktopRoutingRule(
                    id = "sites",
                    priority = 5,
                    enabled = true,
                    domains = listOf("example.com"),
                    domainSuffixes = listOf("example.org"),
                    action = DesktopRoutingAction.ENGINE,
                    engineId = "warp",
                ),
                DesktopRoutingRule(
                    id = "lan",
                    priority = 1,
                    enabled = true,
                    ipCidrs = listOf("10.0.0.0/8", "fd00::/8"),
                    action = DesktopRoutingAction.BLOCK,
                ),
            ),
        )
        val configs = listOf(
            SingboxPolicyTunConfig.build(DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), socks()),
            SingboxPolicyTunConfig.build(DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), bridge()),
            SingboxPolicyTunConfig.build(policy, bridge()),
            SingboxPolicyTunConfig.build(policy, socks(), listOf(socks(), bridge())),
        )
        val output = runHelperValidator(configs)

        assertEquals(
            listOf("ok:null", "ok:ozero5ac374258", "ok:ozero5ac374258", "ok:ozero5ac374258"),
            output,
        )
    }

    private fun runHelperValidator(configs: List<String>): List<String> {
        val helper = Path.of("linux", "ozero-net-helper").toAbsolutePath()
        val script = """
            import importlib.machinery, importlib.util, json, sys
            loader = importlib.machinery.SourceFileLoader("ozero_helper", sys.argv[1])
            spec = importlib.util.spec_from_loader(loader.name, loader)
            helper = importlib.util.module_from_spec(spec)
            loader.exec_module(helper)
            for config in json.load(sys.stdin):
                try:
                    result = helper.validate_singbox_run_request({"version": 1, "mode": "singbox-run", "config": config})
                    print("ok:" + str(result["bridgeInterface"]).replace("None", "null"))
                except helper.HelperError as error:
                    print("rejected:" + str(error))
        """.trimIndent()
        val scriptFile = Files.writeString(directory.resolve("validate.py"), script)
        val process = ProcessBuilder("python3", scriptFile.toString(), helper.toString())
            .redirectErrorStream(true)
            .start()
        process.outputStream.use { it.write(JSONArray(configs).toString().toByteArray()) }
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS)) { "helper validator timed out" }
        assertEquals(0, process.exitValue(), output)
        return output.lines().filter(String::isNotBlank)
    }

    private fun socks() = object : DesktopPolicyTunOutboundTarget {
        override val engineId = "opera"
        override val upstreamHosts = listOf("opera.example")
        override val isBridge = false
        override val interfaceName: String? = null
        override val host = "127.0.0.1"
        override val port = 24000
        override val parentHelperLeaseId: String? = null
        override fun outboundJson(): JSONObject = JSONObject()
            .put("type", "socks")
            .put("tag", "engine")
            .put("server", host)
            .put("server_port", port)
    }

    private fun bridge() = DesktopPolicyTunBridgeTarget(
        engineId = "warp",
        interfaceName = "ozero5ac374258",
        upstreamHosts = listOf("162.159.192.1"),
    )
}
