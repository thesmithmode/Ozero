package ru.ozero.desktop

import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.fptn.FptnCredentialRejected
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.fptn.FptnDesktopToken
import ru.ozero.desktop.engines.fptn.FptnDesktopTokenParser
import ru.ozero.desktop.engines.fptn.FptnTokenParseResult
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyTunTargetBridge
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.linux.linuxHelperFailureDetails

/** Installed FPTN app and helper with the real pinned upstream peer in a private network lab. */
internal object InstalledLinuxFptnPolicySmoke {
    private const val PEER = InstalledLinuxPolicyTunSmoke.FPTN_PEER
    private const val PORT = 4430
    private const val SNI = "example.test"
    private const val DESTINATION = "203.0.113.10"

    // Use a different TCP 4-tuple for each installed FPTN session after teardown.
    private val httpPorts = listOf(18080, 18081)
    private const val TUN = "ozero-fptn"
    private const val CLASSIFIER = RoutePlan.SINGBOX_LINUX_INTERFACE
    private const val PHYSICAL = "fptn-physical"
    private const val TUNNEL = "fptn-tunnel"

    fun exercise(dependencies: RunDependencies) {
        // The common installed lab already checked root-owned namespace receipt,
        // exact client interface and isolated peer/default route.
        val token = readSyntheticToken()
        FptnDesktopConnection().use { connection ->
            verifyWrongCredentials(dependencies, connection, token)
            BundledSingboxRuntime.extract().use { bundle ->
                val store = InstalledLinuxPolicyTunSmoke.createLabPolicyStore(
                    bundle.runtimeDirectory.resolve("fptn-policy.json"),
                )
                DesktopPolicyRuntime(store).use { runtime ->
                    verifyCycle(dependencies, connection, runtime, token, terminating = false)
                    verifyCycle(dependencies, connection, runtime, token, terminating = true)
                }
            }
        }
        println("OZERO_INSTALLED_FPTN_POLICY_TRAFFIC_CLEANUP_OK")
    }

    private fun readSyntheticToken(): FptnDesktopToken {
        val path = Path.of("/run/ozero-policy-lab/fptn-token")
        check(
            Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                Files.getOwner(path, LinkOption.NOFOLLOW_LINKS).name == "root" &&
                !Files.isWritable(path) &&
                Files.size(path) in 1..4096,
        )
        val token = (FptnDesktopTokenParser.parse(Files.readString(path)) as? FptnTokenParseResult.Parsed)
            ?.token ?: error("Invalid synthetic FPTN token")
        val server = token.servers.single()
        check(
            server.host == PEER &&
                server.port == PORT &&
                server.md5Fingerprint.matches(Regex("[0-9a-f]{32}")) &&
                token.username == "testuser" &&
                token.password.matches(Regex("[0-9a-f]{48}")),
        ) { "The installed FPTN lab accepts only its synthetic local peer" }
        return token
    }

    private fun verifyWrongCredentials(
        dependencies: RunDependencies,
        connection: FptnDesktopConnection,
        token: FptnDesktopToken,
    ) {
        val replacement = if (token.password.first() == '0') '1' else '0'
        val wrong = token.copy(password = replacement + token.password.drop(1))
        val result = connection.connectEgressAsync(
            wrong, token.servers.single(), SNI,
        ).get(100, TimeUnit.SECONDS)
        check(result == FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP) {
            "Wrong FPTN credentials did not fail with completed native cleanup"
        }
        requireCredentialRejection(connection.snapshot().diagnosticFailure)
        check(connection.disconnectAndWait())
        requirePhysical(dependencies, httpPorts.first())
        println("OZERO_INSTALLED_FPTN_AUTH_FAILURE_CLEANUP_OK")
    }

    internal fun requireCredentialRejection(failure: Throwable?) {
        check(failure is FptnCredentialRejected) {
            "The native FPTN credential rejection was not observed (${fptnSmokeFailureCategory(failure)})"
        }
    }

    private fun verifyCycle(
        dependencies: RunDependencies,
        connection: FptnDesktopConnection,
        runtime: DesktopPolicyRuntime,
        token: FptnDesktopToken,
        terminating: Boolean,
    ) {
        val httpPort = httpPorts[if (terminating) 1 else 0]
        requirePhysical(dependencies, httpPort)
        println("OZERO_INSTALLED_FPTN_EGRESS_STARTING")
        val working = token.servers.single()
        val candidates = if (terminating) listOf(working) else listOf(working.copy(port = PORT + 1), working)
        val started = connection.connectEgressAsync(
            token.copy(servers = candidates), candidates, SNI, automatic = !terminating,
        ).get(100, TimeUnit.SECONDS)
        if (started != FptnDesktopConnection.StartAttemptResult.ACTIVE) {
            val category = fptnSmokeFailureCategory(connection.snapshot().diagnosticFailure)
            println("OZERO_INSTALLED_FPTN_START_FAILURE category=$category")
            error("Native FPTN egress did not start: $started ($category)")
        }
        if (!terminating) println("OZERO_INSTALLED_FPTN_AUTO_FALLBACK_READY")
        val egress = checkNotNull(connection.activeEgressTarget())
        val address = egress.addresses.single { ':' !in it }.substringBefore('/')
        check(address.matches(Regex("[0-9.]{7,15}")))
        println("OZERO_INSTALLED_FPTN_EGRESS_V4=$address")
        System.out.flush()
        // The root-owned private harness checks the actual unprivileged
        // process, attached kernel TUN and original helper lease before
        // allowing classifier startup. Do not race the observation with Stop.
        awaitNativeTunProof(if (terminating) 2 else 1)
        val target = PolicyTunTargetBridge.fromFptn(
            "fptn",
            egress,
            AutoCloseable { check(connection.disconnectAndWait()) },
        )
        InstalledLinuxPolicyGroupsSmoke.verifyAndDisconnect(
            disconnect = { runtime.disconnect().get(60, TimeUnit.SECONDS) },
            stopped = { runtime.snapshot().state == DesktopVpnController.State.STOPPED },
        ) {
            val result = runtime.startTargets(
                listOf(target), bypassLan = false, ipv6Enabled = false, dnsServerAddress = "1.1.1.1",
            ).get(100, TimeUnit.SECONDS)
            check(result == DesktopProxyConnection.StartOutcome.Started) { "FPTN policy did not start" }
            check(runtime.snapshot().liveEngineIds == listOf("fptn"))
            val stage = "OZERO_INSTALLED_FPTN_CYCLE_${if (terminating) 2 else 1}"
            println("${stage}_CLASSIFIER_READY")
            InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, DESTINATION, CLASSIFIER)
            InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, PEER, "lab0")
            println("${stage}_NUMERIC_HTTP_STARTED")
            check(requestInstalledHttpMarker(DESTINATION, httpPort) == TUNNEL) {
                "The FPTN policy did not use the real native peer"
            }
            println("${stage}_NUMERIC_HTTP_OK")
            println("${stage}_FAKEIP_DNS_STARTED")
            val fakeIp = InstalledLinuxPolicyTunSmoke.queryFakeIp(InetSocketAddress("1.1.1.1", InstalledDnsProbe.PORT))
            println("${stage}_FAKEIP_DNS_OK")
            InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, fakeIp, CLASSIFIER)
            println("${stage}_FAKEIP_HTTP_STARTED")
            check(requestInstalledHttpMarker(fakeIp, httpPort) == TUNNEL) {
                "The FPTN policy did not resolve the controlled DNS name through its native peer"
            }
            println("${stage}_FAKEIP_HTTP_OK")
            println("OZERO_INSTALLED_FPTN_POLICY_TRAFFIC_OK")
            if (!terminating) {
                System.out.flush()
                awaitInstalledHttpsProbe("OZERO_INSTALLED_FPTN_HTTPS_LAB", "fptn-https-control", "FPTN")
            }
            if (terminating) verifyTargetLoss(dependencies, runtime, httpPort)
        }
        check(connection.snapshot().state == DesktopVpnController.State.STOPPED)
        requirePhysical(dependencies, httpPort)
        println("OZERO_INSTALLED_FPTN_POLICY_STOP_OK")
    }

    private fun awaitNativeTunProof(cycle: Int) {
        val receipt = Path.of("/run/ozero-policy-lab/fptn-tun-proof-$cycle")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!Files.exists(receipt, LinkOption.NOFOLLOW_LINKS) && System.nanoTime() < deadline) {
            Thread.sleep(20)
        }
        check(
            Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS) &&
                Files.getOwner(receipt, LinkOption.NOFOLLOW_LINKS).name == "root" &&
                !Files.isWritable(receipt) &&
                Files.size(receipt) == 9L &&
                Files.readString(receipt) == "verified\n",
        ) { "The installed FPTN native TUN ownership proof was unavailable" }
    }

    internal fun fptnSmokeFailureCategory(failure: Throwable?): String {
        val helperCode = linuxHelperFailureDetails(failure)?.errorCode
        if (helperCode != null && helperCode.matches(Regex("[A-Z_]{1,64}"))) return "helper_$helperCode"
        return when (failure?.message) {
            "FPTN authentication failed" -> "native_auth"
            "FPTN server could not be reached" -> "native_resolve"
            "FPTN tunnel could not start" -> "native_tun"
            "FPTN connection failed" -> "native_generic"
            "FPTN host runner readiness timed out" -> "native_timeout"
            "FPTN host runner exited before readiness" -> "native_early_exit"
            "FPTN host runner closed its event stream" -> "native_event_eof"
            "FPTN host runner returned an unexpected event" -> "native_event_mismatch"
            "FPTN host runner exited during route activation" -> "native_exit_before_publication"
            else -> "unclassified"
        }
    }

    private fun verifyTargetLoss(dependencies: RunDependencies, runtime: DesktopPolicyRuntime, httpPort: Int) {
        // The private Python harness signals only the exact synthetic FPTN
        // child of this installed launcher using a pidfd.
        println("OZERO_INSTALLED_FPTN_KILL_READY")
        System.out.flush()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (runtime.snapshot().state != DesktopVpnController.State.FAILED && System.nanoTime() < deadline) {
            Thread.sleep(20)
        }
        check(runtime.snapshot().state == DesktopVpnController.State.FAILED)
        check(runtime.snapshot().reservedEngineIds == listOf("fptn"))
        InstalledLinuxRetainedGuardSmoke.requireProtectedDestination(dependencies, DESTINATION)
        InstalledLinuxPolicyTunSmoke.requireUnavailable { requestInstalledHttpMarker(DESTINATION, httpPort) }
        InstalledLinuxRetainedGuardSmoke.requireProtectedDestination(dependencies, DESTINATION)
        println("OZERO_INSTALLED_FPTN_FAILURE_GUARD_OK")
    }

    private fun requirePhysical(dependencies: RunDependencies, httpPort: Int) {
        for (name in listOf(TUN, CLASSIFIER)) {
            check(dependencies.ip("link", "show", "dev", name).exitCode != 0) {
                "An owned FPTN lab interface remained: $name"
            }
        }
        InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, DESTINATION, "lab0")
        check(requestInstalledHttpMarker(DESTINATION, httpPort) == PHYSICAL) {
            "The controlled physical HTTP decoy is not reachable after cleanup"
        }
    }
}
