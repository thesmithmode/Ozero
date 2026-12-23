package ru.ozero.desktop.vpn.routing

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class WindowsRoutePowerShellRunnerTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `find route sanitizes child environment and parses valid route snapshot`() {
        val output = "noise\nROUTE|5|12|192.0.2.1|0.0.0.0/0|42|True\n"
        val fixture = createRunner(output)
        val runner = fixture.runner
        val launches = fixture.launches

        val route = runner.findRoute("Ozero1", "198.51.100.2")

        assertEquals(UpstreamRoute(5, 12, "192.0.2.1", "0.0.0.0/0", true), route)
        val launch = launches.single()
        assertEquals(
            listOf(
                fixture.executable.toString(),
                "-NoLogo",
                "-NoProfile",
                "-NonInteractive",
                "-ExecutionPolicy",
                "Bypass",
                "-EncodedCommand",
                launch.command().last(),
            ),
            launch.command(),
        )
        assertEquals("Ozero1", launch.environment()["OZERO_TUNNEL_ALIAS"])
        assertEquals("198.51.100.2", launch.environment()["OZERO_REMOTE_IP"])
        assertEquals(fixture.modulesDirectory.toString(), launch.environment()["PSModulePath"])
        assertEquals(fixture.modulesDirectory.toString(), launch.environment()["OZERO_TRUSTED_PS_MODULE_PATH"])
        assertFalse(launch.environment().containsKey("HOME"))
        val encodedScript = launch.command().last()
        val decodedScript = String(Base64.getDecoder().decode(encodedScript), StandardCharsets.UTF_16LE)
        val scriptPrefix = "\u0024ProgressPreference = 'SilentlyContinue'\r\n" +
            "\u0024env:PSModulePath = \u0024env:OZERO_TRUSTED_PS_MODULE_PATH"
        assertTrue(decodedScript.startsWith(scriptPrefix))
        assertTrue(decodedScript.contains("Find-NetRoute"))
    }

    @Test
    fun `find route rejects malformed field count numeric values families and flags`() {
        val malformedOutputs = listOf(
            "no route record",
            "ROUTE|1|2|192.0.2.1",
            "ROUTE|x|2|192.0.2.1|0.0.0.0/0|1|True",
            "ROUTE|1|x|192.0.2.1|0.0.0.0/0|1|True",
            "ROUTE|1|2|hostname|0.0.0.0/0|1|True",
            "ROUTE|1|2|192.0.2.1|not-a-prefix|1|True",
            "ROUTE|1|2|192.0.2.1|0.0.0.0/0|x|True",
            "ROUTE|0|2|192.0.2.1|0.0.0.0/0|1|True",
            "ROUTE|1|2|192.0.2.1|0.0.0.0/0|-1|False",
            "ROUTE|1|2|192.0.2.1|0.0.0.0/0|1|maybe",
            "ROUTE|1|2|2001:db8::1|0.0.0.0/0|1|True",
        )

        malformedOutputs.forEach { output ->
            val runner = createRunner(output).runner
            assertThrows(RouteConfigurationException::class.java) {
                runner.findRoute("Ozero1", "198.51.100.2")
            }
        }
    }

    @Test
    fun `existing routes ignores unrelated output and validates route records`() {
        val runner = createRunner("header\nROUTE|12|192.0.2.1|8\nROUTE|7|192.0.2.2|15\n").runner
        assertEquals(
            listOf(
                RouteEntry("198.51.100.2/32", 12, "192.0.2.1", 8),
                RouteEntry("198.51.100.2/32", 7, "192.0.2.2", 15),
            ),
            runner.existingRoutes("198.51.100.2/32"),
        )

        val emptyRunner = createRunner("NONE\n").runner
        assertTrue(emptyRunner.existingRoutes("198.51.100.2/32").isEmpty())

        listOf(
            "ROUTE|x|192.0.2.1|8",
            "ROUTE|0|192.0.2.1|8",
            "ROUTE|1|hostname|8",
            "ROUTE|1|192.0.2.1|-1",
        ).forEach { output ->
            val runner = createRunner(output).runner
            assertThrows(RouteConfigurationException::class.java) {
                runner.existingRoutes("198.51.100.2/32")
            }
        }
    }

    @Test
    fun `bridge adapter output is returned and adapter records are validated by resolver`() {
        val runner = createRunner("BRIDGE|17|Ozero1|Up|False").runner
        val output = runner.findBridgeAdapter("Ozero1")
        assertEquals(17, WindowsBridgeAdapterResolver.interfaceIndexForEgress("Ozero1", output))

        val emptyRunner = createRunner("noise").runner
        val malformedOutput = emptyRunner.findBridgeAdapter("Ozero2")
        assertEquals("noise", malformedOutput)
        assertThrows(RouteConfigurationException::class.java) {
            WindowsBridgeAdapterResolver.interfaceIndexForEgress("Ozero2", malformedOutput)
        }
    }

    @Test
    fun `DNS snapshot parses empty and populated families and rejects invalid records`() {
        val runner = createRunner("DNS|IPv4|STATIC|1.1.1.1,8.8.8.8\nDNS|IPv6|STATIC|2606:4700:4700::1111").runner
        assertEquals(
            WindowsDnsSnapshot(listOf("1.1.1.1", "8.8.8.8"), listOf("2606:4700:4700::1111")),
            runner.snapshot(8),
        )
        val emptyRunner = createRunner("DNS|IPv4|AUTO|\nDNS|IPv6|AUTO|").runner
        assertEquals(WindowsDnsSnapshot(emptyList(), emptyList()), emptyRunner.snapshot(8))
        val dhcp = createRunner("DNS|IPv4|AUTO|192.0.2.53\nDNS|IPv6|AUTO|").runner.snapshot(8)
        assertEquals(WindowsDnsSnapshot(listOf("192.0.2.53"), emptyList(), ipv4Automatic = true), dhcp)
        assertThrows(IllegalArgumentException::class.java) { runner.snapshot(0) }

        listOf(
            "DNS|IPv4|STATIC|1.1.1.1",
            "DNS|IPv4|UNKNOWN|192.0.2.53\nDNS|IPv6|AUTO|",
            "DNS|IPv4|STATIC|\nDNS|IPv6|AUTO|",
            "DNS|IPv4|STATIC|1.1.1.1\nDNS|IPv4|STATIC|8.8.8.8",
            "DNS|IPv4|STATIC|2606:4700:4700::1111\nDNS|IPv6|AUTO|",
            "DNS|IPv4|STATIC|bad-address\nDNS|IPv6|AUTO|",
        ).forEach { output ->
            val badRunner = createRunner(output).runner
            assertThrows(RouteConfigurationException::class.java) { badRunner.snapshot(8) }
        }
    }

    @Test
    fun `DNS and route mutations validate inputs and send trusted script parameters`() {
        val fixture = createRunner("OK")
        val runner = fixture.runner
        val launches = fixture.launches
        val owner = WindowsDnsOwner(8, "00000000-0000-0000-0000-000000000001", "Ozero1")
        val record = WindowsDnsRecord(
            owner,
            WindowsDnsSnapshot(emptyList(), emptyList()),
            WindowsDnsSnapshot(listOf("1.1.1.1"), listOf("2606:4700:4700::1111")),
        )
        runner.apply(record)
        assertEquals("8", launches.single().environment()["OZERO_INTERFACE_INDEX"])
        assertEquals("1.1.1.1,2606:4700:4700::1111", launches.single().environment()["OZERO_DNS_DESIRED"])
        assertEquals(owner.guid, launches.single().environment()["OZERO_TUNNEL_GUID"])
        assertEquals("false", launches.single().environment()["OZERO_DNS_RESTORE"])

        assertThrows(UnsupportedOperationException::class.java) { runner.set(8, emptyList(), emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { runner.apply(record.copy(owner = owner.copy(index = 0))) }
        assertThrows(IllegalArgumentException::class.java) {
            runner.apply(record.copy(owner = owner.copy(name = "Ethernet")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            runner.apply(record.copy(owner = owner.copy(guid = "invalid")))
        }

        val route = RouteEntry("198.51.100.2/32", 12, "192.0.2.1", 7)
        runner.addRoute(route)
        runner.removeRoute(route)
        assertEquals("12", launches[1].environment()["OZERO_INTERFACE_INDEX"])
        assertEquals("192.0.2.1", launches[1].environment()["OZERO_NEXT_HOP"])
        assertEquals("198.51.100.2/32", launches[2].environment()["OZERO_DESTINATION_PREFIX"])
    }

    @Test
    fun `owned DNS restoration and route removal retain identity guards`() {
        val fixture = createRunner("OK")
        val owner = WindowsDnsOwner(8, "00000000-0000-0000-0000-000000000001", "Ozero1")
        val previous = WindowsDnsSnapshot(listOf("192.0.2.53"), emptyList())
        val desired = WindowsDnsSnapshot(listOf("1.1.1.1"), listOf("2606:4700:4700::1111"))
        val record = WindowsDnsRecord(owner, previous, desired)
        fixture.runner.restore(record)
        val dns = fixture.launches.single()
        assertEquals("true", dns.environment()["OZERO_DNS_RESTORE"])
        assertEquals("192.0.2.53", dns.environment()["OZERO_DNS_PREVIOUS"])
        val dnsScript = String(Base64.getDecoder().decode(dns.command().last()), StandardCharsets.UTF_16LE)
        assertTrue(dnsScript.contains("InterfaceGuid"))
        assertTrue(dnsScript.contains("Tunnel DNS changed externally"))
        assertTrue(dnsScript.contains("-ResetServerAddresses"))

        assertThrows(IllegalArgumentException::class.java) {
            fixture.runner.restore(record.copy(desired = WindowsDnsSnapshot(listOf("::1"), emptyList())))
        }
        val route = RouteEntry("198.51.100.2/32", 12, "192.0.2.1", 7)
        assertThrows(IllegalArgumentException::class.java) {
            fixture.runner.removeRoute(route.copy(interfaceIndex = 0))
        }
        assertThrows(IllegalArgumentException::class.java) { fixture.runner.addRoute(route.copy(nextHop = "::1")) }
        assertEquals(1, fixture.launches.size)
        fixture.runner.removeRoute(route)
        val routeScript = String(
            Base64.getDecoder().decode(fixture.launches.last().command().last()),
            StandardCharsets.UTF_16LE,
        )
        assertTrue(routeScript.contains("Owned route identity is ambiguous"))
        assertTrue(routeScript.contains("-ErrorAction Stop"))
        assertTrue(routeScript.contains("RouteMetric"))
    }

    @Test
    fun `noncanonical identities and unknown DNS modes never launch a mutation`() {
        val fixture = createRunner("OK")
        val owner = WindowsDnsOwner(8, "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", "Ozero1")
        val record = WindowsDnsRecord(
            owner,
            WindowsDnsSnapshot(emptyList(), emptyList()),
            WindowsDnsSnapshot(listOf("1.1.1.1"), emptyList()),
        )
        val uppercase = owner.copy(guid = owner.guid.uppercase())
        assertThrows(IllegalArgumentException::class.java) { fixture.runner.isGone(uppercase) }
        assertThrows(IllegalArgumentException::class.java) { fixture.runner.apply(record.copy(owner = uppercase)) }
        assertThrows(IllegalStateException::class.java) {
            fixture.runner.restore(record.copy(previousModeKnown = false))
        }
        val route = RouteEntry("198.51.100.2/32", 12, "192.0.2.1", -1)
        assertThrows(IllegalArgumentException::class.java) { fixture.runner.addRoute(route) }
        assertThrows(IllegalArgumentException::class.java) { fixture.runner.removeRoute(route) }
        assertTrue(fixture.launches.isEmpty())
    }

    @Test
    fun `DNS snapshot ignores non DNS output while retaining both valid families`() {
        val output = "warning|one|two|three\nDNS|IPv4|AUTO|\nDNS|IPv6|STATIC|2001:db8::53"
        assertEquals(
            WindowsDnsSnapshot(emptyList(), listOf("2001:db8::53")),
            createRunner(output).runner.snapshot(8),
        )
    }

    @Test
    fun `interrupted output preserves interrupt and distinguishes queries from committed changes`() {
        val release = CountDownLatch(1)
        fun interruptedProcess(): Process = object : Process() {
            override fun getInputStream(): InputStream = object : InputStream() {
                override fun read(): Int {
                    release.await()
                    return -1
                }
            }
            override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
            override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
            override fun waitFor() = 0
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                Thread.currentThread().interrupt()
                return true
            }
            override fun exitValue() = 0
            override fun destroy() = Unit
        }
        val runner = createRunner("", processLauncher = { interruptedProcess() }).runner
        val route = RouteEntry("198.51.100.2/32", 12, "192.0.2.1", 8)
        try {
            val failure = assertThrows(RouteConfigurationException::class.java) {
                runner.existingRoutes(route.destinationPrefix)
            }
            assertTrue(Thread.interrupted())
            assertEquals("Windows route output read was interrupted", failure.message)
            runner.addRoute(route)
            assertTrue(Thread.interrupted())
        } finally {
            Thread.interrupted()
            release.countDown()
        }
    }

    @Test
    fun `process start and nonzero exit failures preserve useful diagnostics`() {
        val startFailureRunner = createRunner("unused", processLauncher = { throw IOException("spawn failed") }).runner
        val startFailure = assertThrows(RouteConfigurationException::class.java) {
            startFailureRunner.findBridgeAdapter("Ozero1")
        }
        assertTrue(startFailure.message.orEmpty().contains("Could not start Windows PowerShell"))
        assertTrue(startFailure.cause is IOException)

        val exitFailureRunner = createRunner("failure detail", exitCode = 7).runner
        val exitFailure = assertThrows(RouteConfigurationException::class.java) {
            exitFailureRunner.findBridgeAdapter("Ozero1")
        }
        assertTrue(exitFailure.message.orEmpty().contains("status 7"))
        assertFalse(exitFailure.message.orEmpty().contains("failure detail"))
    }

    @Test
    fun `read failures cannot appear as empty routes and successful changes remain owned`() {
        fun brokenProcess(): Process = object : Process() {
            override fun getInputStream(): InputStream = object : InputStream() {
                override fun read(): Int = throw IOException("private address 192.0.2.1")
            }
            override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
            override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
            override fun waitFor() = 0
            override fun waitFor(timeout: Long, unit: TimeUnit) = true
            override fun exitValue() = 0
            override fun destroy() = Unit
        }
        val runner = createRunner("", processLauncher = { brokenProcess() }).runner
        val failure = assertThrows(RouteConfigurationException::class.java) {
            runner.existingRoutes("198.51.100.2/32")
        }
        assertEquals("Could not read Windows route command output", failure.message)
        assertTrue(failure.cause == null)
        val route = RouteEntry("198.51.100.2/32", 12, "192.0.2.1", 8)
        runner.addRoute(route)
        runner.removeRoute(route)
    }

    @Test
    fun `missing ambiguous or truncated route snapshots fail closed`() {
        for (output in listOf(
            "", "noise", "NONE\nROUTE|12|192.0.2.1|8",
            "ROUTE|12|192.0.2.1|8\nROUTE|13", "a".repeat(4097),
        )) {
            assertThrows(RouteConfigurationException::class.java) {
                createRunner(output).runner.existingRoutes("198.51.100.2/32")
            }
        }
        assertTrue(createRunner("NONE\n").runner.existingRoutes("198.51.100.2/32").isEmpty())
    }

    @Test
    fun `adapter ownership and presence require explicit valid PowerShell results`() {
        val guid = "00000000-0000-0000-0000-000000000001"
        val ownerFixture = createRunner("  $guid\n")
        val owner = ownerFixture.runner.owner(17, "Ozero1")
        assertEquals(WindowsDnsOwner(17, guid, "Ozero1"), owner)
        assertEquals(guid, ownerFixture.runner.owner(17, "Ozero1").guid)
        assertEquals("Ozero1", ownerFixture.launches.first().environment()["OZERO_TUNNEL_ALIAS"])
        assertThrows(IllegalArgumentException::class.java) { ownerFixture.runner.owner(0, "Ozero1") }
        assertThrows(IllegalArgumentException::class.java) { ownerFixture.runner.owner(17, "Ethernet") }
        assertEquals(2, ownerFixture.launches.size)
        assertThrows(RouteConfigurationException::class.java) { createRunner("not-a-guid").runner.owner(17, "Ozero1") }

        assertFalse(createRunner(" PRESENT\n").runner.isGone(owner))
        assertTrue(createRunner("ABSENT\n").runner.isGone(owner))
        assertThrows(RouteConfigurationException::class.java) { createRunner("unknown").runner.isGone(owner) }
        assertThrows(IllegalArgumentException::class.java) { ownerFixture.runner.isGone(owner.copy(guid = "bad")) }
        assertEquals(2, ownerFixture.launches.size)
    }

    @Test
    fun `timed out child is forcefully stopped and surfaces timeout error`() {
        val fixture = createRunner("unused", timeout = true)
        val runner = fixture.runner

        val failure = assertThrows(RouteConfigurationException::class.java) {
            runner.findRoute("Ozero1", "198.51.100.2")
        }

        assertEquals("Windows route command timed out", failure.message)
        assertEquals(1, fixture.process?.forcefulShutdownCount)
        assertFalse(fixture.process?.isAlive ?: true)
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `production restore resets the automatic family and restores only the static family`() {
        val mocks = """
            function Get-NetAdapter([switch]__DOLLAR__IncludeHidden) {
                [pscustomobject]@{ ifIndex = 8; HardwareInterface = __DOLLAR__false; Name = 'Ozero1'; InterfaceGuid = __DOLLAR__env:OZERO_TUNNEL_GUID }
            }
            function Get-ItemProperty(__DOLLAR__LiteralPath, __DOLLAR__ErrorAction) {
                __DOLLAR__s = if (__DOLLAR__LiteralPath -match 'Tcpip6') { '2001:db8::77' } else { '192.0.2.53' }
                [pscustomobject]@{ NameServer = __DOLLAR__s }
            }
            function Get-DnsClientServerAddress(__DOLLAR__InterfaceIndex, __DOLLAR__AddressFamily, __DOLLAR__ErrorAction) {
                if (__DOLLAR__InterfaceIndex -ne 8) { throw 'wrong interface' }
                __DOLLAR__s = if (__DOLLAR__AddressFamily -eq 'IPv6') { '2001:db8::77' } else { '192.0.2.53' }
                [pscustomobject]@{ Family = __DOLLAR__AddressFamily; ServerAddresses = @(__DOLLAR__s) }
            }
            function Set-DnsClientServerAddress(__DOLLAR__InputObject, [switch]__DOLLAR__ResetServerAddresses, [string[]]__DOLLAR__ServerAddresses, __DOLLAR__ErrorAction) {
                if (__DOLLAR__InputObject.Family -eq 'IPv4' -and __DOLLAR__ResetServerAddresses) { __DOLLAR__script:changes += 'reset-v4' }
                elseif (__DOLLAR__InputObject.Family -eq 'IPv6' -and (__DOLLAR__ServerAddresses -join ',') -eq '2001:db8::53') {
                    __DOLLAR__script:changes += 'restore-v6'
                } else { throw 'unexpected DNS mutation' }
            }
            __DOLLAR__script:changes = @()
        """.trimIndent().replace("__DOLLAR__", 36.toChar().toString())
        val verify = """
            if ((__DOLLAR__script:changes -join ',') -ne 'reset-v4,restore-v6') {
                throw 'missing reset or restore'
            }
        """.trimIndent().replace("__DOLLAR__", 36.toChar().toString())
        val fixture = createRunner("", processLauncher = { builder ->
            val command = builder.command().toMutableList()
            val systemRoot = Path.of(requireNotNull(System.getenv("SystemRoot")))
            command[0] = systemRoot.resolve("System32/WindowsPowerShell/v1.0/powershell.exe").toString()
            val script = String(Base64.getDecoder().decode(command.last()), StandardCharsets.UTF_16LE)
            command[command.lastIndex] = Base64.getEncoder().encodeToString(
                "$mocks\n$script\n$verify".toByteArray(StandardCharsets.UTF_16LE),
            )
            ProcessBuilder(command).apply {
                environment().putAll(builder.environment().filterKeys { it.startsWith("OZERO_") })
            }.start()
        })
        fixture.runner.restore(
            WindowsDnsRecord(
                WindowsDnsOwner(8, "00000000-0000-0000-0000-000000000001", "Ozero1"),
                WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::53"), ipv4Automatic = true),
                WindowsDnsSnapshot(listOf("192.0.2.53"), listOf("2001:db8::77")),
            ),
        )
        assertEquals(1, fixture.launches.size)
    }

    private fun createRunner(
        output: String,
        exitCode: Int = 0,
        timeout: Boolean = false,
        processLauncher: ((ProcessBuilder) -> Process)? = null,
    ): RunnerFixture {
        val launches = mutableListOf<ProcessBuilder>()
        val executable = fakePowerShellPath()
        var process: FakeProcess? = null
        val runner = WindowsRouteConfigurator.PowerShellRunner(
            systemDirectoryOverride = executable.parent.parent.parent,
            processLauncher = { builder ->
                launches += builder
                processLauncher?.invoke(builder) ?: FakeProcess(output, exitCode, timeout).also { process = it }
            },
        )
        val modulesDirectory = executable.parent.resolve("Modules")
        return RunnerFixture(runner, launches, executable, modulesDirectory) { process }
    }

    private fun fakePowerShellPath(): Path {
        val systemDirectory = temporaryDirectory.resolve("Windows/System32")
        val home = systemDirectory.resolve("WindowsPowerShell/v1.0")
        Files.createDirectories(home.resolve("Modules"))
        val executable = home.resolve("powershell.exe")
        Files.write(executable, byteArrayOf(0))
        return executable
    }

    private data class RunnerFixture(
        val runner: WindowsRouteConfigurator.PowerShellRunner,
        val launches: MutableList<ProcessBuilder>,
        val executable: Path,
        val modulesDirectory: Path,
        val lastProcess: () -> FakeProcess?,
    ) {
        val process: FakeProcess? get() = lastProcess()
    }

    private class FakeProcess(
        output: String,
        private val exitCode: Int,
        timeout: Boolean = false,
    ) : Process() {
        private val input = ByteArrayInputStream(output.toByteArray(StandardCharsets.UTF_8))
        private var alive = timeout
        var forcefulShutdownCount = 0
            private set

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = exitCode
        override fun exitValue(): Int {
            if (alive) throw IllegalThreadStateException("still running")
            return exitCode
        }
        override fun destroy() {
            alive = false
        }
        override fun isAlive(): Boolean = alive
        override fun destroyForcibly(): Process {
            forcefulShutdownCount++
            alive = false
            return this
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
    }
}
