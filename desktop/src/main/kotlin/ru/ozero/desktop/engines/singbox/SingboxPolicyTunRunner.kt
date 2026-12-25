package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.security.MessageDigest
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONObject
import ru.ozero.desktop.engines.urnetwork.WindowsUrnetworkInterfaceConfigurator
import ru.ozero.desktop.vpn.core.TunnelOptions
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopProxyChainEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.routing.isMarkedStandaloneByeDpi
import ru.ozero.desktop.vpn.routing.LinuxRouteConfigurator
import ru.ozero.desktop.vpn.routing.LinuxStartupGuardLease
import ru.ozero.desktop.vpn.routing.RoutingHostname
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.UpstreamBypassResolver
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.windows.WintunAdapterLease

internal fun addSuppressedFailure(primary: Throwable, secondary: Throwable) {
    if (primary !== secondary && primary.suppressed.none { it === secondary }) {
        primary.addSuppressed(secondary)
    }
}

/** Starts pinned sing-box only behind helper-owned TUN and protected route leases. */
internal class SingboxPolicyTunRunner(
    private val process: PolicyTunProcess,
    private val deviceFactory: PolicyTunDeviceLeaseFactory,
    private val routeFactory: PolicyTunRouteLeaseFactory,
    private val privateDataDirectory: Path,
    private val interfaceProbe: PolicyTunInterfaceProbe = PlatformPolicyTunInterfaceProbe,
    private val startupTimeoutMillis: Long = 10_000,
    private val pollIntervalMillis: Long = 50,
    private val runtimeOwner: AutoCloseable? = null,
    private val windowsPolicyHev: WindowsPolicyTunBridge? = null,
) : AutoCloseable {
    private val lock = ReentrantLock()
    private var deviceLease: AutoCloseable? = null
    private var routeLease: AutoCloseable? = null

    @Volatile private var targets: List<PolicyTunTarget> = emptyList()
    private var closed = false
    private var observedSession = 0L
    private val targetQuiescence = RetainedTargetQuiescence(lock, process)

    @Volatile private var classifierFailure = false

    @Volatile private var currentState: State = State.Stopped

    @Volatile var effectiveIpv6Enabled: Boolean? = null
        private set

    fun state(): State = currentState

    val retainedTargetIds: List<String> get() = targets.map(PolicyTunTarget::engineId)

    val canRecoverClassifier: Boolean get() = classifierFailure &&
        currentState is State.Failed &&
        process.supportsRetainedRestart

    /** Recover only the classifier, preserving every active engine target and route lease. */
    fun recoverClassifier(): State = lock.withLock {
        val resourcesHeld = deviceLease != null && routeLease != null
        val targetsHealthy = targets.none(PolicyTunTarget::isExited)
        val eligible = canRecoverClassifier && !closed && resourcesHeld
        if (!eligible || !targetsHealthy) {
            classifierFailure = false
            return@withLock currentState
        }
        val replacement = process.restartRetained()
        val ready = replacement is PolicyTunProcess.State.Running && awaitInterface(RoutePlan.SINGBOX_LINUX_INTERFACE)
        if (ready && process.state() is PolicyTunProcess.State.Running && targets.none(PolicyTunTarget::isExited)) {
            classifierFailure = false
            currentState = State.Active
            observeExit()
        } else {
            // A process that may still be alive cannot be replaced a second time.
            classifierFailure = replacement is PolicyTunProcess.State.Failed && targets.none(PolicyTunTarget::isExited)
            val cause = (replacement as? PolicyTunProcess.State.Failed)?.cause
                ?: IllegalStateException("The classifier could not recover.")
            failedState("Classifier recovery failed; protected routes remain leased.", cause)
        }
        currentState
    }

    private fun hasOwnedResources(): Boolean = deviceLease != null || routeLease != null || targets.isNotEmpty()

    fun hasPendingCleanup(): Boolean = hasOwnedResources() || process.state() !is PolicyTunProcess.State.Stopped

    /** Takes ownership of the started proxy target and starts it through policy TUN. */
    fun start(
        configJson: String,
        target: PolicyTunTargetProxy,
        bypassLan: Boolean = false,
        consentHandover: Boolean = false,
        ipv6Enabled: Boolean = true,
    ): State = start(configJson, listOf(target), bypassLan, consentHandover, ipv6Enabled)

    /** Builds the routing config for the supplied targets, then delegates to the lifecycle entrypoint. */
    fun start(
        policy: DesktopRoutingPolicy,
        targets: List<PolicyTunTarget>,
        bypassLan: Boolean = false,
        consentHandover: Boolean = false,
        ipv6Enabled: Boolean = true,
    ): State {
        require(targets.isNotEmpty()) { "At least one live desktop engine target is required." }
        val active = targets.first()
        val sourceJson = SingboxPolicyTunConfig.build(policy, active, targets, ipv6Enabled)
        return start(sourceJson, targets, bypassLan, consentHandover, ipv6Enabled)
    }

    /** Takes target ownership before parsing; it closes or retains them on every return path. */
    fun start(
        configJson: String,
        targets: List<PolicyTunTarget>,
        bypassLan: Boolean = false,
        consentHandover: Boolean = false,
        ipv6Enabled: Boolean = true,
    ): State = lock.withLock {
        check(!closed) { "The sing-box policy TUN runner is closed." }
        when (val state = currentState) {
            State.Starting, State.Active, State.Stopping -> return@withLock state
            is State.Failed -> if (hasOwnedResources()) return@withLock state
            State.Stopped -> Unit
        }
        require(targets.isNotEmpty()) { "At least one live desktop engine target is required." }
        startLocked(configJson, targets, bypassLan, consentHandover, ipv6Enabled)
    }

    private fun startLocked(
        configJson: String,
        targets: List<PolicyTunTarget>,
        bypassLan: Boolean,
        consentHandover: Boolean,
        ipv6Enabled: Boolean,
    ): State {
        effectiveIpv6Enabled = null
        classifierFailure = false
        this.targets = targets.toList()
        val config = try {
            val active = targets.first()
            SingboxPolicyTunConfig.parse(configJson, active, targets, bypassLan, ipv6Enabled)
        } catch (failure: IllegalArgumentException) {
            currentState = State.Failed(
                failure.message ?: "Invalid sing-box policy TUN configuration.",
                failure,
            )
            closeTargetsAfterStartupFailure(failure)
            return currentState
        }
        currentState = State.Starting
        return try {
            checkStartupInterrupted()
            deviceLease = deviceFactory.create(config)
            val processConfig = windowsPolicyHev?.singboxConfig(config) ?: config.sourceJson
            checkStartupInterrupted()
            val deferredTargets = this.targets.filter(PolicyTunTarget::startsAfterProtectedRoutes)
            if (deferredTargets.isEmpty() || windowsPolicyHev != null) {
                if (windowsPolicyHev == null && config.bridgeRouteTables.isNotEmpty()) {
                    if (!interfaceProbe.isConfigured(config.interfaceName)) {
                        return failStartup("The helper-owned policy TUN interface did not become ready.")
                    }
                    routeLease = routeFactory.activate(config, consentHandover)
                }
                checkStartupInterrupted()
                val processState = process.start(
                    processConfig,
                    privateDataDirectory,
                    readinessProbe = { windowsPolicyHev != null || isInterfaceReady(config.interfaceName) },
                    readinessTimeoutMillis = startupTimeoutMillis,
                )
                if (processState !is PolicyTunProcess.State.Running) {
                    val reason = (processState as? PolicyTunProcess.State.Failed)?.failure
                        ?: "sing-box did not start."
                    return failStartup(reason, (processState as? PolicyTunProcess.State.Failed)?.cause)
                }
                if (windowsPolicyHev == null && !awaitInterface(config.interfaceName)) {
                    return failStartup("The owned sing-box TUN interface did not become ready.")
                }
                if (windowsPolicyHev != null && !awaitWindowsPolicyHev(windowsPolicyHev, processState.pid)) {
                    return failStartup("The Windows policy SOCKS listener did not match the sing-box process.")
                }
                if (process.state() !is PolicyTunProcess.State.Running || this.targets.any(PolicyTunTarget::isExited)) {
                    return failStartup("sing-box or an engine target exited before protected routes were installed.")
                }
                checkStartupInterrupted()
                if (routeLease == null) routeLease = routeFactory.activate(config, consentHandover)
                if (deferredTargets.isNotEmpty()) {
                    val bypassRoutes = (routeLease as? ResolvedPolicyTunRouteLease)?.bypassRoutes
                        ?: error("Protected routes did not provide their resolved upstream addresses.")
                    deferredTargets.forEach { it.startAfterProtectedRoutes(bypassRoutes) }
                    if (this.targets.any(PolicyTunTarget::isExited)) {
                        return failStartup("An engine target exited before sing-box became active.")
                    }
                }
            } else {
                if (!interfaceProbe.isConfigured(config.interfaceName)) {
                    return failStartup("The helper-owned policy TUN interface did not become ready.")
                }
                routeLease = routeFactory.activate(config, consentHandover)
                val bypassRoutes = (routeLease as? ResolvedPolicyTunRouteLease)?.bypassRoutes
                    ?: error("Protected routes did not provide their resolved upstream addresses.")
                deferredTargets.forEach { it.startAfterProtectedRoutes(bypassRoutes) }
                checkStartupInterrupted()
                if (this.targets.any(PolicyTunTarget::isExited)) {
                    return failStartup("An engine target exited before sing-box started.")
                }
                val processState = process.start(
                    processConfig,
                    privateDataDirectory,
                    readinessProbe = { isInterfaceReady(config.interfaceName) },
                    readinessTimeoutMillis = startupTimeoutMillis,
                )
                if (processState !is PolicyTunProcess.State.Running) {
                    val reason = (processState as? PolicyTunProcess.State.Failed)?.failure
                        ?: "sing-box did not start."
                    return failStartup(reason, (processState as? PolicyTunProcess.State.Failed)?.cause)
                }
                if (!awaitInterface(config.interfaceName)) {
                    return failStartup("The owned sing-box TUN interface did not become ready.")
                }
            }
            checkStartupInterrupted()
            val current = process.state()
            if (current !is PolicyTunProcess.State.Running || this.targets.any(PolicyTunTarget::isExited)) {
                currentState = State.Failed("sing-box exited during route activation; protected routes remain leased.")
            } else {
                effectiveIpv6Enabled = config.ipv6Enabled
                currentState = State.Active
            }
            observeExit()
            currentState
        } catch (failure: Exception) {
            val pendingCleanup = (failure as? RouteConfigurationException)?.pendingCleanup
            if (pendingCleanup != null) routeLease = pendingCleanup
            val routeFailure = routeLease != null
            val message = if (routeFailure) {
                "Policy TUN startup failed; a protected route or device lease remains until cleanup."
            } else {
                "Policy TUN startup failed (${failure.javaClass.simpleName})."
            }
            if (!routeFailure) cleanupBeforeRoute(failure)
            currentState = State.Failed(message, failure)
            currentState
        }
    }

    private fun checkStartupInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Policy TUN startup cancelled.")
    }

    /** On process failure, leave routes/guard active. Explicit stop removes process → routes → device. */
    fun stop(): State = lock.withLock {
        currentState = State.Stopping
        val stopped = try {
            process.stop()
        } catch (failure: Exception) {
            return@withLock failedState("sing-box did not stop; route protection remains active.", failure)
        }
        if (stopped !is PolicyTunProcess.State.Stopped) {
            val failure = IllegalStateException(
                (stopped as? PolicyTunProcess.State.Failed)?.failure ?: "sing-box did not stop.",
            )
            return@withLock failedState("sing-box did not stop; route protection remains active.", failure)
        }
        // Only a confirmed classifier stop makes its previous exit observers
        // stale. A failed Stop may still need target-loss quiescence.
        observedSession++
        try {
            routeLease?.close()
            routeLease = null
        } catch (failure: Exception) {
            return@withLock failedState("Protected routes could not be released; retry cleanup.", failure)
        }
        try {
            deviceLease?.close()
            deviceLease = null
        } catch (failure: Exception) {
            return@withLock failedState("The TUN device lease could not be released; retry cleanup.", failure)
        }
        try {
            closeTargetsInReverse()
        } catch (failure: Exception) {
            return@withLock failedState("One or more engine targets could not be stopped; retry cleanup.", failure)
        }
        effectiveIpv6Enabled = null
        currentState = State.Stopped
        currentState
    }

    override fun close() = lock.withLock {
        if (stop() == State.Stopped) {
            closed = true
            try {
                runtimeOwner?.close()
            } catch (failure: Exception) {
                currentState = State.Failed("The bundled sing-box runtime could not be removed.", failure)
            }
        }
    }

    private fun isInterfaceReady(name: String): Boolean = interfaceProbe.isReady(name)

    private fun awaitWindowsPolicyHev(bridge: WindowsPolicyTunBridge, processPid: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMillis)
        while (System.nanoTime() < deadline) {
            checkStartupInterrupted()
            if (bridge.isReady(processPid)) return true
            try {
                Thread.sleep(pollIntervalMillis)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Windows policy SOCKS readiness was interrupted.", interrupted)
            }
        }
        return false
    }

    private fun awaitInterface(name: String): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMillis)
        while (System.nanoTime() < deadline) {
            if (process.state() !is PolicyTunProcess.State.Running) return false
            if (isInterfaceReady(name)) return true
            try {
                TimeUnit.MILLISECONDS.sleep(pollIntervalMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return isInterfaceReady(name)
    }

    private fun observeExit() {
        val session = ++observedSession
        process.exitSignal()?.whenComplete { _, _ ->
            markRuntimeFailed(
                session, "sing-box exited unexpectedly; protected routes remain leased.", classifier = true,
            )
        }
        targets.forEach { target ->
            target.exitSignal()?.whenComplete { _, _ ->
                markRuntimeFailed(
                    session,
                    "A selected engine target exited unexpectedly; protected routes remain leased.",
                )
            }
        }
    }

    private fun markRuntimeFailed(session: Long, reason: String, classifier: Boolean = false) {
        val report = report@{
            if (session != observedSession || closed) return@report
            if (currentState == State.Active) {
                classifierFailure = classifier
                currentState = State.Failed(reason)
            } else if (!classifier) {
                // A retained native target loss cannot be repaired by restarting the classifier.
                classifierFailure = false
            }
            if (!classifier) {
                targetQuiescence.schedule(
                    session,
                    isCurrent = {
                        val guardHeld = routeLease != null && currentState is State.Failed
                        session == observedSession && !closed && guardHeld
                    },
                    onFailure = {
                        failedState(
                            "Target lost; classifier quiescence failed. Retry Stop; route leases remain held.",
                            it,
                        )
                    },
                )
            }
        }
        if (lock.tryLock()) {
            try {
                report()
            } finally {
                lock.unlock()
            }
        } else {
            // A helper reader may also deliver the READY response the runner is
            // waiting for. Never block that reader on this lifecycle lock.
            CompletableFuture.runAsync { lock.withLock(report) }
        }
    }

    private fun failStartup(reason: String, cause: Throwable? = null): State {
        val failure = IllegalStateException(reason, cause)
        val stopped = try {
            process.stop()
        } catch (cleanupFailure: Exception) {
            addSuppressedFailure(failure, cleanupFailure)
            return failedState("$reason Cleanup is incomplete; retry stop.", failure)
        }
        if (stopped !is PolicyTunProcess.State.Stopped) {
            val stopFailure = (stopped as? PolicyTunProcess.State.Failed)?.failure ?: "sing-box did not stop."
            addSuppressedFailure(failure, IllegalStateException(stopFailure))
            return failedState("$reason Cleanup is incomplete; retry stop.", failure)
        }
        try {
            routeLease?.close()
            routeLease = null
        } catch (cleanupFailure: Exception) {
            addSuppressedFailure(failure, cleanupFailure)
            return failedState("$reason Protected routes could not be released; retry cleanup.", failure)
        }
        try {
            deviceLease?.close()
            deviceLease = null
        } catch (cleanupFailure: Exception) {
            addSuppressedFailure(failure, cleanupFailure)
            return failedState("$reason TUN cleanup is incomplete; retry stop.", failure)
        }
        try {
            closeTargetsInReverse()
        } catch (cleanupFailure: Exception) {
            addSuppressedFailure(failure, cleanupFailure)
            return failedState("$reason target cleanup is incomplete; retry stop.", failure)
        }
        return failedState(reason, failure)
    }

    private fun cleanupBeforeRoute(primaryFailure: Throwable) {
        val stopped = try {
            process.stop()
        } catch (cleanupFailure: Exception) {
            addSuppressedFailure(primaryFailure, cleanupFailure)
            return
        }
        if (stopped !is PolicyTunProcess.State.Stopped) {
            val reason = (stopped as? PolicyTunProcess.State.Failed)?.failure ?: "sing-box did not stop."
            addSuppressedFailure(primaryFailure, IllegalStateException(reason))
            return
        }
        try {
            deviceLease?.close()
            deviceLease = null
        } catch (cleanupFailure: Exception) {
            addSuppressedFailure(primaryFailure, cleanupFailure)
            return
        }
        closeTargetsAfterStartupFailure(primaryFailure)
    }

    private fun closeTargetsAfterStartupFailure(primaryFailure: Throwable) {
        try {
            closeTargetsInReverse()
        } catch (cleanupFailure: Exception) {
            addSuppressedFailure(primaryFailure, cleanupFailure)
        }
    }

    private fun failedState(message: String, failure: Throwable): State.Failed =
        State.Failed(message, failure).also { currentState = it }

    private fun closeTargetsInReverse() {
        while (targets.isNotEmpty()) {
            val target = targets.last()
            target.close()
            targets = targets.dropLast(1)
        }
    }

    sealed interface State {
        data object Stopped : State
        data object Starting : State
        data object Active : State
        data object Stopping : State
        data class Failed(val message: String, val failure: Throwable? = null) : State
    }

    companion object {
        fun extractBundled(): SingboxPolicyTunRunner = extractWithStartupGuard(null)

        internal fun extractGuardedBundled(guard: LinuxStartupGuardLease): SingboxPolicyTunRunner =
            extractWithStartupGuard(guard)

        private fun extractWithStartupGuard(startupGuard: LinuxStartupGuardLease?): SingboxPolicyTunRunner =
            extractBundled(
                runtimeExtractor = BundledSingboxRuntime::extract,
                operatingSystem = System.getProperty("os.name").orEmpty(),
                copyWintun = { path -> copyWintunRuntime(path) },
                processFactory = { linux, runtime ->
                    if (linux) {
                        LinuxHelperPolicyTunProcess()
                    } else {
                        BundledPolicyTunProcess(DesktopSingboxProcess(runtime.executable))
                    }
                },
                startupGuard = startupGuard,
            )

        internal fun resolveStartupGuardedUpstreams(hosts: List<String>, ipv6Enabled: Boolean): List<String> {
            require(hosts.all(RoutingHostname::isNumericCandidate)) {
                "Startup protection requires separately scoped DNS for upstream hostnames."
            }
            // Never instantiate or call the ordinary external DoH resolver while
            // the loopback-only startup packet gate is active.
            val numericOnly = UpstreamBypassResolver(lookup = {
                throw RouteConfigurationException("Unscoped startup DNS lookup was refused")
            })
            return numericOnly.resolve(hosts, ipv6Enabled)
        }

        internal fun policyRoutePlan(
            config: SingboxPolicyTunConfig,
            hosts: List<String>,
            linux: Boolean,
            consentHandover: Boolean,
        ): RoutePlan {
            hosts.forEach { route ->
                val address = RouteInputs.network(route).address
                require(!InetAddress.getByName(address.literal).isLoopbackAddress) {
                    "Proxy upstream bypass must not point at a loopback interface."
                }
                val fakeIpRange = if (address.family == 4) {
                    SingboxPolicyTunConfig.FAKEIP_INET4_RANGE
                } else {
                    SingboxPolicyTunConfig.FAKEIP_INET6_RANGE
                }
                require(
                    RouteInputs.network("${address.literal}/${fakeIpRange.substringAfter('/')}").prefix != fakeIpRange
                ) {
                    "An upstream bypass route conflicts with the policy TUN FakeIP range."
                }
            }
            require("${config.dnsServerAddress}/32" !in hosts) {
                "The policy DNS server conflicts with an upstream bypass route."
            }
            return RoutePlan(
                interfaceName = config.interfaceName,
                addresses = config.addresses,
                mtu = config.mtu,
                fwmark = if (linux) RoutePlan.MARKED_PROXY_FWMARK else null,
                tunnelRoutes = if (config.bypassLan) {
                    ru.ozero.desktop.vpn.routing.DesktopLanRoutePolicy.tunnelRoutes(
                        includeIpv6 = config.ipv6Enabled,
                    )
                } else {
                    buildList {
                        add("0.0.0.0/1")
                        add("128.0.0.0/1")
                        if (config.ipv6Enabled) {
                            add("::/1")
                            add("8000::/1")
                        }
                    }
                },
                bypassRoutes = hosts,
                dnsServers = listOf(config.dnsServerAddress),
                bypassLan = config.bypassLan,
                externalTunnel = true,
                permittedEgressInterfaces = config.permittedEgressInterfaces,
                bridgeRouteTables = if (linux) config.bridgeRouteTables else emptyList(),
                warpTelegramRoutes = if (linux) emptyList() else config.warpTelegramRoutes,
                consentHandover = consentHandover,
            )
        }

        /** Injectable boundaries keep platform/runtime construction testable without launching helpers. */
        internal fun extractBundled(
            runtimeExtractor: () -> BundledSingboxRuntime,
            operatingSystem: String,
            copyWintun: (Path) -> Unit,
            processFactory: (linux: Boolean, runtime: BundledSingboxRuntime) -> PolicyTunProcess,
        ): SingboxPolicyTunRunner = extractBundled(runtimeExtractor, operatingSystem, copyWintun, processFactory, null)

        private fun extractBundled(
            runtimeExtractor: () -> BundledSingboxRuntime,
            operatingSystem: String,
            copyWintun: (Path) -> Unit,
            processFactory: (linux: Boolean, runtime: BundledSingboxRuntime) -> PolicyTunProcess,
            startupGuard: LinuxStartupGuardLease?,
        ): SingboxPolicyTunRunner {
            require(startupGuard == null || operatingSystem.startsWith("Linux", ignoreCase = true))
            val runtime = runtimeExtractor()
            try {
                val os = operatingSystem
                val linux = os.startsWith("Linux", ignoreCase = true)
                val windows = os.startsWith("Windows", ignoreCase = true)
                require(linux || windows) { "Policy TUN is supported on Windows and Linux only." }
                val deviceFactory = if (linux) {
                    PolicyTunDeviceLeaseFactory { config ->
                        LinuxRouteConfigurator().createSingboxPolicyTunLease(
                            config.addresses,
                            config.mtu,
                            config.parentHelperLeaseId,
                            config.groupedParentHelperLeaseIds,
                            config.linuxByeDpiLeaseId,
                        )
                    }
                } else {
                    PolicyTunDeviceLeaseFactory { AutoCloseable {} }
                }
                val windowsPolicyHev = if (windows) WindowsPolicyHevBridge() else null
                val policyProcess = processFactory(linux, runtime)
                val routeFactory = PolicyTunRouteLeaseFactory { config, consentHandover ->
                    activatePolicyRoute(config, consentHandover, linux, startupGuard, windowsPolicyHev, policyProcess)
                }
                return SingboxPolicyTunRunner(
                    process = policyProcess,
                    deviceFactory = deviceFactory,
                    routeFactory = routeFactory,
                    privateDataDirectory = runtime.runtimeDirectory,
                    runtimeOwner = runtime,
                    windowsPolicyHev = windowsPolicyHev,
                )
            } catch (failure: Throwable) {
                runCatching { runtime.close() }.onFailure { addSuppressedFailure(failure, it) }
                throw failure
            }
        }

        private fun activatePolicyRoute(
            config: SingboxPolicyTunConfig,
            consentHandover: Boolean,
            linux: Boolean,
            startupGuard: LinuxStartupGuardLease?,
            windowsPolicyHev: WindowsPolicyTunBridge?,
            process: PolicyTunProcess,
        ): ResolvedPolicyTunRouteLease {
            val hosts = when {
                linux &&
                    config.upstreamHosts.isEmpty() &&
                    isMarkedStandaloneByeDpi("byedpi", config.linuxByeDpiLeaseId) -> emptyList()
                startupGuard != null -> resolveStartupGuardedUpstreams(config.upstreamHosts, config.upstreamIpv6Enabled)
                else -> UpstreamBypassResolver().resolve(config.upstreamHosts, config.upstreamIpv6Enabled)
            }
            val plan = policyRoutePlan(config, hosts, linux, consentHandover)
            val lease = when {
                startupGuard != null -> LinuxRouteConfigurator().activateGuarded(plan, startupGuard)
                linux -> LinuxRouteConfigurator().activate(plan)
                windowsPolicyHev != null -> windowsPolicyHev.activate(config, plan, process.exitSignal())
                else -> WindowsRouteConfigurator().activate(plan)
            }
            return ResolvedPolicyTunRouteLease(lease, hosts)
        }

        internal fun openWindowsDevice(
            wintunPath: Path,
            options: TunnelOptions,
            configurator: WindowsUrnetworkInterfaceConfigurator = WindowsUrnetworkInterfaceConfigurator(),
            openAdapter: (Path, String, String) -> AutoCloseable = WintunAdapterLease.Companion::openOrCreate,
        ): AutoCloseable {
            val adapter = openAdapter(wintunPath, options.name, WINTUN_TUNNEL_TYPE)
            val deviceLease = RetryableWindowsDeviceLease(adapter) { configurator.cleanup(options) }
            try {
                configurator.requireExpectedWintunAdapter(options, WINTUN_TUNNEL_TYPE)
                configurator.configure(options)
            } catch (failure: Throwable) {
                try {
                    deviceLease.close()
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                    throw RouteConfigurationException(
                        "Windows TUN setup failed and interface cleanup remains pending.",
                        failure,
                        pendingCleanup = deviceLease,
                    )
                }
                throw failure
            }
            return deviceLease
        }

        internal fun copyWintunRuntime(
            destination: Path,
            resource: (String) -> InputStream? = { name ->
                SingboxPolicyTunRunner::class.java.getResourceAsStream(name)
            },
        ) {
            val source =
                resource("/native/warp/windows-x86_64/wintun.dll")
                    ?: throw IOException("A pinned Wintun runtime is missing from the desktop package.")
            source.use {
                val manifestStream = resource("/native/warp/windows-x86_64/source-manifest.json")
                    ?: throw IOException("The pinned Wintun runtime manifest is missing from the desktop package.")
                val manifest = manifestStream.use { it.readNBytes(MAX_MANIFEST_BYTES + 1) }
                require(manifest.isNotEmpty() && manifest.size <= MAX_MANIFEST_BYTES) {
                    "The packaged Wintun source manifest has an invalid size."
                }
                val values = org.json.JSONObject(manifest.toString(Charsets.UTF_8))
                require(
                    values.optString("runtime") == "AmneziaWG" &&
                        values.optString("target") == "windows-x86_64" &&
                        values.optString("wintun_version") == WINTUN_VERSION &&
                        values.optString("wintun_archive_sha256") == WINTUN_ARCHIVE_SHA256
                ) { "The packaged Wintun runtime is not pinned to the expected source release." }
                val expectedHash = values.optString("wintun_dll_sha256")
                require(expectedHash.matches(Regex("[0-9a-f]{64}"))) {
                    "The packaged Wintun runtime hash is missing or invalid."
                }
                val bytes = it.readNBytes(MAX_WINTUN_BYTES + 1)
                require(bytes.isNotEmpty() && bytes.size <= MAX_WINTUN_BYTES) {
                    "The packaged Wintun runtime has an invalid size."
                }
                val actualHash = MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
                require(actualHash == expectedHash) { "The packaged Wintun runtime failed its SHA-256 check." }
                Files.write(destination, bytes)
                bytes.fill(0)
            }
        }

        private const val WINTUN_TUNNEL_TYPE = "sing-tun"
        private const val WINTUN_VERSION = "0.14.1"
        private const val WINTUN_ARCHIVE_SHA256 = "07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51"
        private const val MAX_WINTUN_BYTES = 16 * 1024 * 1024
        private const val MAX_MANIFEST_BYTES = 32 * 1024
    }
}

internal class RetryableWindowsDeviceLease(
    private val adapter: AutoCloseable,
    private val cleanup: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    @Synchronized
    override fun close() {
        if (closed.get()) return
        cleanup()
        adapter.close()
        closed.set(true)
    }
}

/** The target-loss operation is scoped to one protected runner generation, never the broker reader. */
private class RetainedTargetQuiescence(
    private val lock: ReentrantLock,
    private val process: PolicyTunProcess,
) {
    private var requestedSession: Long? = null

    // Called with the runner lock held. The worker reacquires it before any I/O.
    fun schedule(session: Long, isCurrent: () -> Boolean, onFailure: (Throwable) -> Unit) {
        if (!process.supportsRetainedQuiesce || requestedSession == session || !isCurrent()) return
        requestedSession = session
        // Never wait for the helper's reply on the reader delivering a target
        // exit, and don't make explicit Stop compete with a replacement owner.
        runCatching {
            Thread(
                { retryQuiescence(isCurrent, onFailure) }, "ozero-policy-target-loss",
            ).apply { isDaemon = true }.start()
        }.onFailure {
            // If thread creation itself failed, use an existing executor
            // worker rather than abandoning the protected session.
            runCatching { CompletableFuture.runAsync { retryQuiescence(isCurrent, onFailure) } }
                .onFailure(onFailure)
        }
    }

    private fun retryQuiescence(isCurrent: () -> Boolean, onFailure: (Throwable) -> Unit) {
        var failure: Throwable = IllegalStateException("Retained classifier quiescence could not be confirmed.")
        for (backoff in longArrayOf(0, 150, 600)) {
            // A successful explicit Stop invalidates this worker during its
            // backoff; never hold the runner lock while waiting to retry.
            try {
                if (backoff > 0) Thread.sleep(backoff)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                failure = interrupted
                break
            }
            failure = lock.withLock {
                if (!isCurrent()) return
                val result = runCatching { process.quiesceRetained() }
                if (result.getOrDefault(false)) return
                result.exceptionOrNull()
                    ?: (process.state() as? PolicyTunProcess.State.Failed)?.cause
                    ?: failure
            }
        }
        lock.withLock { if (isCurrent()) onFailure(failure) }
    }
}

internal interface PolicyTunProcess {
    fun start(configJson: String, privateDataDirectory: Path): State
    fun start(
        configJson: String,
        privateDataDirectory: Path,
        readinessProbe: () -> Boolean,
        readinessTimeoutMillis: Long,
    ): State = start(configJson, privateDataDirectory)
    fun state(): State
    fun exitSignal(): CompletionStage<Int>?
    val supportsRetainedRestart: Boolean get() = false
    fun restartRetained(): State = State.Failed("Classifier recovery is unavailable on this platform.")
    val supportsRetainedQuiesce: Boolean get() = false
    fun quiesceRetained(): Boolean = false
    fun stop(): State

    sealed interface State {
        data object Stopped : State
        data class Running(val pid: Long) : State
        data class Failed(val failure: String, val cause: Throwable? = null) : State
    }
}

internal class BundledPolicyTunProcess(private val delegate: DesktopSingboxProcess) : PolicyTunProcess {
    override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State =
        delegate.start(configJson, privateDataDirectory).toPolicyState()
    override fun start(
        configJson: String,
        privateDataDirectory: Path,
        readinessProbe: () -> Boolean,
        readinessTimeoutMillis: Long,
    ): PolicyTunProcess.State = delegate.start(
        configJson,
        privateDataDirectory,
        readinessProbe,
        readinessTimeoutMillis,
    ).toPolicyState()
    override fun state(): PolicyTunProcess.State = delegate.state().toPolicyState()
    override fun exitSignal(): CompletionStage<Int>? = delegate.exitSignal()
    override fun stop(): PolicyTunProcess.State = delegate.stop().toPolicyState()

    private fun DesktopSingboxProcess.State.toPolicyState(): PolicyTunProcess.State = when (this) {
        DesktopSingboxProcess.State.Stopped -> PolicyTunProcess.State.Stopped
        is DesktopSingboxProcess.State.ProcessRunning -> PolicyTunProcess.State.Running(pid)
        is DesktopSingboxProcess.State.Failed -> PolicyTunProcess.State.Failed(message)
    }
}

internal fun interface PolicyTunDeviceLeaseFactory {
    fun create(config: SingboxPolicyTunConfig): AutoCloseable
}

internal fun interface PolicyTunRouteLeaseFactory {
    fun activate(config: SingboxPolicyTunConfig, consentHandover: Boolean): AutoCloseable
}

internal class ResolvedPolicyTunRouteLease(
    private val lease: AutoCloseable,
    val bypassRoutes: List<String>,
) : AutoCloseable {
    override fun close() = lease.close()
}

internal fun interface PolicyTunInterfaceProbe {
    /** The interface carries traffic: it is up and a TUN reader (sing-box) is attached. */
    fun isReady(interfaceName: String): Boolean

    /**
     * The helper created and enabled the interface. Before sing-box attaches, a Linux TUN
     * is administratively up but has no carrier, so [isReady] would still be false.
     */
    fun isConfigured(interfaceName: String): Boolean = isReady(interfaceName)
}

internal object PlatformPolicyTunInterfaceProbe : PolicyTunInterfaceProbe {
    private val linuxSysfs = LinuxSysfsInterfaceState(Path.of("/sys/class/net"))

    override fun isReady(interfaceName: String): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().any { network ->
            (network.name == interfaceName || network.displayName == interfaceName) && network.isUp
        }
    }.getOrDefault(false)

    override fun isConfigured(interfaceName: String): Boolean =
        if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            linuxSysfs.isAdministrativelyUp(interfaceName)
        } else {
            isReady(interfaceName)
        }
}

internal class LinuxSysfsInterfaceState(private val root: Path) {
    fun isAdministrativelyUp(interfaceName: String): Boolean {
        if (!LINUX_INTERFACE_NAME.matches(interfaceName)) return false
        val flags = runCatching { Files.readString(root.resolve(interfaceName).resolve("flags")).trim() }
            .getOrNull()
            ?.removePrefix("0x")
            ?.toLongOrNull(radix = 16)
            ?: return false
        return flags and IFF_UP != 0L
    }

    private companion object {
        val LINUX_INTERFACE_NAME = Regex("[A-Za-z0-9_.-]{1,15}")
        const val IFF_UP = 0x1L
    }
}

/**
 * A proxy-only bridge target. TUN engines are rejected by this contract until their
 * separate no-default-route bridge is implemented; the target must not own an OS route lease.
 */
internal interface PolicyTunTarget : DesktopPolicyTunOutboundTarget, AutoCloseable {
    val startsAfterProtectedRoutes: Boolean
    fun startAfterProtectedRoutes(bypassRoutes: Collection<String>)
    fun exitSignal(): CompletionStage<*>?
    fun isExited(): Boolean
    fun revisionReader(): (() -> String?)? = null
}

internal data class PolicyTunTargetFactory(
    val engineId: String,
    val cleanupAfterFailedStart: AutoCloseable? = null,
    val create: () -> PolicyTunTarget,
)

internal class PolicyTunTargetProxy private constructor(
    override val engineId: String,
    override val host: String,
    override val port: Int,
    override val upstreamHosts: List<String>,
    private val session: ProxyEngineSession,
    private val engineOwner: AutoCloseable?,
    private val routingTarget: ru.ozero.desktop.vpn.routing.DesktopRoutingProxyTarget,
    private val markedByeDpiSupportsIpv6: Boolean,
) : PolicyTunTarget {
    private var closed = false

    override val isBridge: Boolean = false
    override val supportsIpv6: Boolean = engineId.lowercase() in IPV6_PROXY_ENGINES || markedByeDpiSupportsIpv6
    override val interfaceName: String? = null
    override val parentHelperLeaseId: String? = null
    override val linuxByeDpiLeaseId: String? get() = session.linuxByeDpiLeaseId
    override val startsAfterProtectedRoutes: Boolean = false
    override fun startAfterProtectedRoutes(bypassRoutes: Collection<String>) = Unit
    override fun outboundJson(): JSONObject = JSONObject(routingTarget.singboxOutboundJson()).put("tag", "engine")

    override fun exitSignal(): CompletionStage<Int>? = session.onExit

    override fun isExited(): Boolean = !session.isAlive()

    override fun revisionReader(): (() -> String?)? = session.readRevision

    @Synchronized
    override fun close() {
        if (closed) return
        var failure: Throwable? = null
        try {
            routingTarget.close()
        } catch (error: Throwable) {
            failure = error
        }
        try {
            session.close()
        } catch (error: Throwable) {
            if (failure == null) failure = error else addSuppressedFailure(failure, error)
        }
        try {
            engineOwner?.close()
        } catch (error: Throwable) {
            if (failure == null) failure = error else addSuppressedFailure(failure, error)
        }
        failure?.let { throw IllegalStateException("The selected proxy target did not stop cleanly", it) }
        closed = true
    }

    companion object {
        private val IPV6_PROXY_ENGINES = setOf("singbox", "masque", "byedpi-singbox")

        internal fun supportsEngine(engine: DesktopProxyEngine): Boolean =
            engine.id in ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory.supportedEngineIds() ||
                engine.id == "singbox" ||
                engine.id == "byedpi" &&
                System.getProperty("os.name").startsWith("Linux", ignoreCase = true) ||
                engine is ru.ozero.desktop.engines.gfvpn.StagedGfVpnV2Engine ||
                engine is DesktopProxyChainEngine

        fun start(
            engine: DesktopProxyEngine,
            configJson: String,
            upstreamHosts: List<String>,
            routingEngineId: String = engine.id,
        ): PolicyTunTargetProxy = startWithOwnership(engine, configJson, upstreamHosts, routingEngineId, false)

        /** Factories transfer their newly allocated owner even if input admission fails. */
        fun startOwned(
            engine: DesktopProxyEngine,
            configJson: String,
            upstreamHosts: List<String>,
            routingEngineId: String = engine.id,
        ): PolicyTunTargetProxy = startWithOwnership(engine, configJson, upstreamHosts, routingEngineId, true)

        private fun validateAdmission(
            engine: DesktopProxyEngine,
            routingEngineId: String,
            upstreamHosts: List<String>,
            configJson: String,
        ) {
            require(supportsEngine(engine)) {
                "Only a desktop SOCKS proxy engine can be used as policy TUN egress."
            }
            require(ru.ozero.desktop.vpn.routing.DesktopRoutingPolicyJson.isRoutingIdentifier(routingEngineId)) {
                "Desktop routing engine identifier is invalid."
            }
            require((engine.id == "byedpi") == (routingEngineId == "byedpi")) {
                "Standalone ByeDPI cannot masquerade as another policy target."
            }
            val automaticOpera = engine.id == ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory.OPERA_ID &&
                routingEngineId == "opera" &&
                ru.ozero.desktop.engines.opera.OperaDesktopConfig.parse(configJson).serverAddress == null
            val standaloneByeDpi = engine.id == "byedpi" && routingEngineId == "byedpi"
            require(upstreamHosts.isNotEmpty() || standaloneByeDpi || automaticOpera) {
                "A proxy target must declare upstream bypass endpoints."
            }
        }

        private fun resolvedOperaUpstreamHosts(session: ProxyEngineSession, declared: List<String>): List<String> {
            val selected = session.operaSelectedUpstreamHost ?: return declared.also {
                require(it.isNotEmpty()) { "Automatic Opera did not report its selected endpoint" }
            }
            require(
                ru.ozero.desktop.engines.opera.OperaServerAddress
                    .parse("selected.example,$selected:1").ipv4 == selected &&
                    ru.ozero.desktop.vpn.core.DesktopInternetVerifier.isGlobalAddress(selected)
            ) { "Invalid selected Opera upstream address" }
            return listOf(selected)
        }

        private fun startWithOwnership(
            engine: DesktopProxyEngine,
            configJson: String,
            upstreamHosts: List<String>,
            routingEngineId: String,
            ownsBeforeAdmission: Boolean,
        ): PolicyTunTargetProxy {
            val owner = engine as? AutoCloseable
            try {
                validateAdmission(engine, routingEngineId, upstreamHosts, configJson)
            } catch (failure: Throwable) {
                if (ownsBeforeAdmission) failPolicyTargetStartup(failure, listOfNotNull(owner))
                throw failure
            }
            val session = try {
                engine.start(configJson)
            } catch (failure: Throwable) {
                failPolicyTargetStartup(failure, listOfNotNull(owner))
            }
            val (routingTarget, protectedHosts) = try {
                val selectedHosts = when {
                    engine is ru.ozero.desktop.engines.gfvpn.StagedGfVpnV2Engine ->
                        engine.engine.policyUpstreamHosts(upstreamHosts)
                    engine.id == ru.ozero.desktop.vpn.core.DesktopProxyEngineFactory.OPERA_ID ->
                        resolvedOperaUpstreamHosts(session, upstreamHosts)
                    else -> upstreamHosts
                }
                ru.ozero.desktop.vpn.routing.DesktopRoutingProxyTarget.fromRunningSession(
                    session = session,
                    engineId = routingEngineId,
                    upstreamHosts = selectedHosts,
                ) to selectedHosts
            } catch (failure: Throwable) {
                failPolicyTargetStartup(failure, listOfNotNull(session, owner))
            }
            return PolicyTunTargetProxy(
                engineId = routingEngineId,
                host = session.host,
                port = session.port,
                upstreamHosts = protectedHosts.distinct(),
                session = session,
                engineOwner = owner,
                routingTarget = routingTarget,
                markedByeDpiSupportsIpv6 = isMarkedStandaloneByeDpi(routingEngineId, session.linuxByeDpiLeaseId) &&
                    supportsByeDpiPolicyIpv6(configJson),
            )
        }
    }
}

/** Wrapper for already-started WARP/FPTN/URnetwork targets whose interfaces are pinned by bridge. */
internal class PolicyTunTargetBridge(
    private val outboundTarget: DesktopPolicyTunBridgeTarget,
    private val targetOwner: AutoCloseable,
    private val exited: () -> Boolean,
    private val exit: CompletionStage<*>?,
    private val startAfterRoutes: ((Collection<String>) -> Unit)? = null,
) : PolicyTunTarget {
    override val engineId: String get() = outboundTarget.engineId
    override val upstreamHosts: List<String> get() = outboundTarget.upstreamHosts
    override val isBridge: Boolean = true
    override val supportsIpv6: Boolean get() = outboundTarget.supportsIpv6
    override val interfaceName: String get() = outboundTarget.interfaceName
    override val host: String? = null
    override val port: Int? = null
    override val parentHelperLeaseId: String? get() = outboundTarget.parentHelperLeaseId
    override val policyGroupId: String? get() = outboundTarget.policyGroupId
    override val startsAfterProtectedRoutes: Boolean get() = startAfterRoutes != null
    override fun outboundJson(): JSONObject = outboundTarget.outboundJson()
    override fun startAfterProtectedRoutes(bypassRoutes: Collection<String>) {
        startAfterRoutes?.invoke(bypassRoutes)
    }
    override fun exitSignal(): CompletionStage<*>? = exit
    override fun isExited(): Boolean = runCatching(exited).getOrDefault(true)
    override fun close() = targetOwner.close()

    companion object {
        fun fromFptn(
            engineId: String,
            target: ru.ozero.desktop.engines.fptn.DesktopFptnEgressTarget,
            owner: AutoCloseable,
        ) = fromFptn(engineId, target, owner, null)

        fun fromFptn(
            engineId: String,
            target: ru.ozero.desktop.engines.fptn.DesktopFptnEgressTarget,
            owner: AutoCloseable,
            policyGroupId: String?,
        ) = PolicyTunTargetBridge(
            DesktopPolicyTunBridgeTarget(
                engineId,
                target.interfaceName,
                target.upstreamHosts,
                target.parentHelperLeaseId,
                supportsIpv6 = target.addresses.any { it.substringBefore('/').contains(':') },
                policyGroupId = policyGroupId,
            ),
            owner,
            exited = { target.exit.isDone || !target.isReady() },
            exit = target.exit,
        )

        fun fromWarp(
            engineId: String,
            target: ru.ozero.desktop.engines.warp.DesktopWarpEgressTarget,
            owner: AutoCloseable,
            isAlive: () -> Boolean,
            exitSignal: CompletionStage<*>? = target.exitSignal,
            policyGroupId: String? = null,
        ) = PolicyTunTargetBridge(
            DesktopPolicyTunBridgeTarget(
                engineId,
                target.interfaceName,
                target.upstreamHosts,
                target.parentHelperLeaseId,
                supportsIpv6 = target.addresses.any { it.substringBefore('/').contains(':') },
                policyGroupId = policyGroupId,
            ),
            owner,
            exited = { exitSignal?.toCompletableFuture()?.isDone == true || !target.ready || !isAlive() },
            exit = exitSignal,
        )

        fun fromUrnetwork(
            engineId: String,
            target: ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressTarget,
            owner: AutoCloseable,
        ) = fromUrnetwork(engineId, target, owner, null)

        fun fromUrnetwork(
            engineId: String,
            target: ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressTarget,
            owner: AutoCloseable,
            policyGroupId: String?,
        ) = PolicyTunTargetBridge(
            DesktopPolicyTunBridgeTarget(
                engineId,
                target.metadata.interfaceName,
                target.metadata.controlPlaneEndpoints.map { it.address }.distinct(),
                target.metadata.parentHelperLeaseId,
                supportsIpv6 = target.metadata.addresses.any { it.substringBefore('/').contains(':') },
                policyGroupId = policyGroupId,
            ),
            owner,
            exited = {
                target.currentState in setOf(
                    ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressTarget.State.FAILED,
                    ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopEgressTarget.State.STOPPED,
                )
            },
            exit = target.exitSignal(),
            startAfterRoutes = { bypassRoutes -> target.start(bypassRoutes) },
        )
    }
}

/** The user may explicitly disable IPv6 in the native arguments. */
private fun supportsByeDpiPolicyIpv6(config: String): Boolean = runCatching {
    val args = JSONObject(config).optString("args", ru.ozero.desktop.settings.DesktopByeDpiSettings.DEFAULT_ARGS)
    val options = checkNotNull(ru.ozero.desktop.engines.byedpi.ByeDpiDesktopArguments.parse(args))
    "-X" !in options && "--no-ipv6" !in options
}.getOrDefault(false)
