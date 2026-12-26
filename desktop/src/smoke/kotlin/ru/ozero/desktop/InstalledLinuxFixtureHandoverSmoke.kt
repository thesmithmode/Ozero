package ru.ozero.desktop

import java.net.InetSocketAddress
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.KaringScheme
import ru.ozero.desktop.vpn.core.finishKaringHandover
import ru.ozero.desktop.vpn.core.parseKaringPreflight
import ru.ozero.desktop.vpn.core.startWithKaringHandover
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker

/** Synthetic competitor, only after the installed policy lab has checked its private namespace. */
internal object InstalledLinuxFixtureHandoverSmoke {
    fun exercise(
        scenario: InstalledHandoverHttpsScenario,
        dependencies: InstalledLinuxVpnLifecycleSmoke.RunDependencies,
        startAndStop: () -> Unit,
    ) = runBlocking {
        val engine = scenario.engine
        val marker = Path.of("/run/ozero-policy-lab/handover-fixture")
        check(Files.getOwner(marker).name == "root" && !Files.isWritable(marker))
        val fields = Files.readString(marker).trim().split(" ")
        check(fields.size == 2 && fields[0] == engine && UUID.fromString(fields[1]).toString() == fields[1])
        val attempt = fields[1]
        startFixtureCompetitor()
        val owner = checkNotNull(DesktopVpnRoutes.snapshot()).single()
        check(owner.interfaceName == "foreign0" && (owner.interfaceIndex ?: 0) > 0)
        verifyFixtureTraffic(dependencies)
        val wrongAttempt = UUID.randomUUID().toString()
        var wrongInvoked = false
        val wrong = startWithKaringHandover(
            consent = true, systemVpn = true, engineId = engine,
            expectedRoute = owner.copy(interfaceIndex = checkNotNull(owner.interfaceIndex) + 1),
        ) {
            wrongInvoked = true
            DesktopEngineStartOutcome.Started
        }
        check(wrong is DesktopEngineStartOutcome.Failed && !wrongInvoked)
        check(DesktopVpnRoutes.snapshot() == setOf(owner))
        println("OZERO_FIXTURE_HANDOVER_OWNER_REJECTED engine=$engine attempt=$wrongAttempt")

        var invoked = false
        var released = false
        val result = InstalledHandoverHttpsEvidence.capture(
            scenario.flag, Path.of("/run/ozero-policy-lab", scenario.directory),
        ) {
            startWithKaringHandover(
                consent = true, systemVpn = true, engineId = engine, expectedRoute = owner,
                onHandoverReleased = { released = true },
            ) {
                check(released && DesktopVpnRoutes.snapshot()?.isEmpty() == true)
                println("OZERO_FIXTURE_HANDOVER_RELEASED engine=$engine attempt=$attempt")
                invoked = true
                startAndStop()
                DesktopEngineStartOutcome.Started
            }
        }
        check(result == DesktopEngineStartOutcome.Started && invoked)
        println("OZERO_FIXTURE_HANDOVER_HTTPS_OK engine=$engine attempt=$attempt")
        finishKaringHandover(success = true)
        check(DesktopVpnRoutes.snapshot()?.isEmpty() == true)
        check(KaringScheme.send(true))
        val restored = checkNotNull(awaitOwner(true))
        val verified = checkNotNull(parseKaringPreflight(LinuxHelperSessionBroker.karingPreflight()))
        check(restored.interfaceName == verified.interfaceName && restored.interfaceIndex == verified.interfaceIndex)
        verifyFixtureTraffic(dependencies)
        println("OZERO_FIXTURE_HANDOVER_RESTORED engine=$engine attempt=$attempt")
        check(KaringScheme.sendVerified(false, restored))
        awaitOwner(false)
        println("OZERO_FIXTURE_HANDOVER_CLEANUP engine=$engine attempt=$attempt")
    }

    private fun verifyFixtureTraffic(dependencies: InstalledLinuxVpnLifecycleSmoke.RunDependencies) {
        InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, "203.0.113.27", "foreign0")
        Socket().use { socket ->
            socket.connect(InetSocketAddress("203.0.113.27", 18097), 4_000)
            socket.soTimeout = 4_000
            socket.getOutputStream().write("fixture-tunnel".toByteArray(Charsets.US_ASCII))
            val response = socket.getInputStream().readNBytes("fixture-peer-ok".length)
            check(response.toString(Charsets.US_ASCII) == "fixture-peer-ok")
        }
    }

    private suspend fun awaitOwner(present: Boolean): DesktopVpnRouteOwner? {
        repeat(100) {
            val observed = DesktopVpnRoutes.snapshot()
            val owner = observed?.singleOrNull()
            if (present && owner?.interfaceName == "foreign0" && (owner.interfaceIndex ?: 0) > 0) return owner
            if (!present && observed?.isEmpty() == true) return null
            delay(100)
        }
        error("Fixture owner did not reach the expected state")
    }

    internal fun startFixtureCompetitor() {
        SocketChannel.open(StandardProtocolFamily.UNIX).use { socket ->
            socket.connect(UnixDomainSocketAddress.of("/run/ozero-handover/control.sock"))
            val output = Channels.newOutputStream(socket)
            output.write("connect\n".toByteArray(Charsets.US_ASCII))
            output.flush()
            check(Channels.newInputStream(socket).bufferedReader(Charsets.US_ASCII).readLine() == "ok")
        }
    }
}
