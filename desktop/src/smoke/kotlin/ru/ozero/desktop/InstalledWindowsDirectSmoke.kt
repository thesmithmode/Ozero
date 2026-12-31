package ru.ozero.desktop

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import ru.ozero.desktop.engines.singbox.PolicyTunTargetProxy
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunConfig
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunRunner
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

/** Runs only in the isolated acceptance package; the normal service has no Direct registry. */
internal object InstalledWindowsDirectSmoke {
    private val fixedStages = mapOf(
        "sing-box validation timed out." to "config-timeout",
        "sing-box executable is not installed or bundled." to "executable-unavailable",
        "sing-box executable is not executable." to "executable-not-executable",
        "sing-box configuration is empty." to "config-empty",
        "Could not validate config (IOException)." to "validation-io",
        "Could not launch config validation (IOException)." to "validation-launch-io",
        "Could not launch config validation (AccessDeniedException)." to "validation-launch-other-io",
        "Could not launch config validation (NoSuchFileException)." to "validation-launch-other-io",
        "Could not launch config validation (FileSystemException)." to "validation-launch-other-io",
        "Could not validate config (output; IOException)." to "validation-output-io",
        "Could not validate config (stdin-open; IOException)." to "validation-stdin-open-io",
        "Could not validate config (stdin-write; IOException)." to "validation-stdin-write-io",
        "Could not validate config (stdin-close; IOException)." to "validation-stdin-close-io",
        "Could not validate config (wait; IOException)." to "validation-wait-io",
        "Could not validate config (SecurityException)." to "validation-security",
        "Could not validate config (IllegalStateException)." to "validation-state",
        "Could not validate config (IllegalArgumentException)." to "validation-argument",
        "Could not validate config (UnsupportedOperationException)." to "validation-unsupported",
        "Could not validate config (NullPointerException)." to "validation-null",
        "Could not validate config (UncheckedIOException)." to "validation-unchecked-io",
        "Could not validate config (AccessDeniedException)." to "validation-path-denied",
        "Could not validate config (NoSuchFileException)." to "validation-file-absent",
        "Could not validate config (FileSystemException)." to "validation-filesystem",
        "Could not validate config (IllegalThreadStateException)." to "validation-thread-state",
        "Could not validate config (CancellationException)." to "validation-cancelled",
        "Could not validate config (RejectedExecutionException)." to "validation-executor",
        "Sing-box validation failed (InterruptedException)." to "validation-interrupted",
        "Sing-box startup failed (InterruptedException)." to "process-interrupted",
        "sing-box did not start." to "process-not-started",
        "sing-box did not become ready before startup timed out." to "process-timeout",
        "An engine target exited before sing-box started." to "target-before-start",
        "An engine target exited before sing-box became active." to "target-before-active",
        "Classifier service request failed" to "classifier-rpc",
        "Classifier service request was rejected" to "classifier-rejected",
        "Classifier service preparation failed" to "classifier-prepare",
        "Classifier service preparation timed out" to "classifier-timeout",
        "Classifier service state is invalid" to "classifier-state",
        "Windows classifier preparation failed" to "classifier-start",
        "Windows classifier cleanup is incomplete" to "classifier-cleanup",
        "Windows network service could not start HEV" to "hev-start",
        "Windows broker is already in use" to "broker-busy",
        "The Windows policy SOCKS listener did not match the sing-box process." to "listener",
        "sing-box or an engine target exited before protected routes were installed." to "early-exit",
    )

    fun run(reportStage: (String) -> Unit) {
        val prefixes = setOf("0.0.0.0/1", "128.0.0.0/1", "8.8.8.8/32")
        val before = DesktopWindowsPackageSmoke.routeSnapshot(prefixes)
        val target = PolicyTunTargetProxy.start(
            engine = object : DesktopProxyEngine {
                override val id = "singbox"
                override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 9) {}
            },
            configJson = "{}",
            upstreamHosts = listOf("8.8.8.8"),
        )
        reportStage("package:direct-extracting")
        val runner = SingboxPolicyTunRunner.extractWindowsDirectSmoke()
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "direct-ci", "Direct", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(domains = listOf("github.com")), dnsMode = RoutingDnsMode.DIRECT,
                ),
            ),
            privateDirect = false,
        )
        var validationPipeDenied = false
        val result = runCatching {
            reportStage("package:direct-configuring")
            val config = SingboxPolicyTunConfig.build(
                policy, target, ipv6Enabled = false, directDnsAddress = "1.1.1.1", allowWindowsDirect = true,
            )
            reportStage("package:direct-starting")
            val state = runner.start(config, listOf(target), ipv6Enabled = false)
            if (state != SingboxPolicyTunRunner.State.Active) {
                val failure = state as? SingboxPolicyTunRunner.State.Failed
                val category = failureCategory(failure)
                reportStage("package:direct-failed-$category")
                validationPipeDenied = category == "validation-launch-pipe-access-denied"
                throw IllegalStateException("Windows Direct policy did not become active")
            }
            reportStage("package:direct-policy-active")
            verifyDns()
            reportStage("package:direct-dns-verified")
            val connection = URI("https://github.com/").toURL().openConnection(Proxy.NO_PROXY) as HttpsURLConnection
            try {
                connection.connectTimeout = 15_000
                connection.readTimeout = 15_000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("Connection", "close")
                check(connection.responseCode == 200) { "Windows Direct HTTPS response was not successful" }
                connection.inputStream.use { check(it.read() >= 0) { "Windows Direct HTTPS body was empty" } }
            } finally {
                connection.disconnect()
            }
            val evidence = checkNotNull(runner.windowsDirectEvidence) { "Windows Direct evidence is unavailable" }
            check(evidence.first > 0 && evidence.second > 0) { "Windows Direct TCP and UDP flows were not observed" }
            reportStage("package:direct-https-dns-verified")
        }
        val stopped = runCatching {
            var status = runner.stop()
            if (status != SingboxPolicyTunRunner.State.Stopped) status = runner.stop()
            check(status == SingboxPolicyTunRunner.State.Stopped) { "Windows Direct cleanup is incomplete" }
            runner.close()
            check(runner.state() == SingboxPolicyTunRunner.State.Stopped && !runner.hasPendingCleanup()) {
                "Windows Direct runtime cleanup is incomplete"
            }
            target.close()
            check(DesktopWindowsPackageSmoke.routeSnapshot(prefixes) == before) {
                "Windows Direct routes were not restored"
            }
        }
        result.exceptionOrNull()?.let { failure ->
            stopped.exceptionOrNull()?.let(failure::addSuppressed)
            if (validationPipeDenied) {
                runCatching { WindowsChildLaunchDiagnostic.currentMarkers().forEach(reportStage) }
                    .onFailure { runCatching { reportStage("package:direct-child-probe-unavailable-true") } }
            }
            throw failure
        }
        stopped.getOrThrow()
        reportStage("package:direct-routes-restored")
    }

    // Keep the CI log restricted to fixed categories. Raw exception text may contain a path or endpoint.
    internal fun failureCategory(state: SingboxPolicyTunRunner.State.Failed?): String {
        val failure = state?.failure
        // Broker failures cross the route configurator inside a typed wrapper.
        val cause = generateSequence(failure) { it.cause }.take(8)
        val category = cause.mapNotNull { stageForMessage(it.message) }.lastOrNull()
        return category ?: stageForMessage(state?.message) ?: when (failure) {
            is IllegalArgumentException -> "configuration"
            is ru.ozero.desktop.vpn.routing.RouteConfigurationException -> "routes"
            is java.io.IOException -> "io"
            else -> "startup"
        }
    }

    private fun stageForMessage(message: String?): String? {
        if (message == null) return null
        return fixedStages[message] ?: validationWin32Category(message) ?: validationPipeCategory(message) ?: when {
            message.matches(Regex("sing-box config rejected \\(exit -?[0-9]+\\)\\.")) -> "config-rejected"
            message.matches(Regex("sing-box exited during startup \\(exit -?[0-9]+\\)\\.")) -> "process-exit"
            message.matches(Regex("Could not validate config \\([A-Za-z0-9_]+\\)\\.")) -> "validation-error"
            message.matches(Regex("Could not create config \\([A-Za-z0-9_]+\\)\\.")) -> "config-create-error"
            message.matches(Regex("Could not start sing-box \\([A-Za-z0-9_]+\\)\\.")) -> "process-start-error"
            message.matches(Regex("Could not start sing-box \\(IOException; win32=[0-9]{1,5}\\)\\.")) ->
                "process-start-error"
            else -> null
        }
    }

    private fun validationPipeCategory(message: String): String? {
        val match = Regex("Could not launch config validation \\(IOException; createpipe=([0-9]{1,10})\\)\\.")
            .matchEntire(message) ?: return null
        return when (match.groupValues[1]) {
            "5" -> "validation-launch-pipe-access-denied"
            "6" -> "validation-launch-pipe-invalid-handle"
            "8" -> "validation-launch-pipe-memory"
            "87" -> "validation-launch-pipe-invalid-parameter"
            "1450" -> "validation-launch-pipe-resources"
            else -> "validation-launch-pipe-other"
        }
    }

    private fun validationWin32Category(message: String): String? {
        val match = Regex(
            "Could not (validate config|launch config validation) \\(IOException; win32=([0-9]{1,5})\\)\\.",
        ).matchEntire(message) ?: return null
        val prefix = if (match.groupValues[1] == "validate config") "validation" else "validation-launch"
        val reason = when (match.groupValues[2]) {
            "2" -> "file-missing"
            "3" -> "path-missing"
            "5" -> "access-denied"
            "193" -> "invalid-executable"
            "740" -> "elevation-required"
            else -> "win32-other"
        }
        return "$prefix-$reason"
    }

    private fun verifyDns() {
        // A fixed, non-secret A query through the policy TUN; no response contents are logged.
        val query = byteArrayOf(
            0x4f, 0x5a, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0,
            6, 103, 105, 116, 104, 117, 98, 3, 99, 111, 109, 0, 0, 1, 0, 1,
        )
        DatagramSocket().use { socket ->
            socket.soTimeout = 10_000
            socket.connect(InetSocketAddress(InetAddress.getByName("1.1.1.1"), 53))
            socket.send(DatagramPacket(query, query.size))
            val response = DatagramPacket(ByteArray(512), 512)
            socket.receive(response)
            check(validDnsResponse(query, response.data, response.length)) { "Windows Direct DNS response was invalid" }
        }
    }

    internal fun validDnsResponse(query: ByteArray, bytes: ByteArray, length: Int): Boolean {
        if (query.size < 12 || length < query.size + 12 || length > bytes.size) return false
        val matchesId = bytes[0] == query[0] && bytes[1] == query[1]
        val validFlags = bytes[2].toInt() and 0x80 != 0 && bytes[2].toInt() and 0x02 == 0
        val validCode = bytes[3].toInt() and 0x0f == 0
        val oneQuestion = bytes[4] == 0.toByte() && bytes[5] == 1.toByte()
        val hasAnswer = bytes[6] != 0.toByte() || bytes[7] != 0.toByte()
        val sameQuestion = bytes.copyOfRange(12, query.size).contentEquals(query.copyOfRange(12, query.size))
        val headerValid = matchesId && validFlags && validCode
        val contentValid = oneQuestion && hasAnswer && sameQuestion
        return headerValid && contentValid
    }
}
