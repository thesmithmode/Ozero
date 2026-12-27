package ru.ozero.desktop.engines.singbox

import ru.ozero.desktop.vpn.windows.WindowsHevPrivilegedProvider
import ru.ozero.desktop.vpn.windows.service.WindowsAutoGuard
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient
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
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONObject
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopProxyChainEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.routing.isMarkedStandaloneByeDpi
import ru.ozero.desktop.vpn.routing.LinuxRouteConfigurator
import ru.ozero.desktop.vpn.routing.LinuxStartupGuardLease
import ru.ozero.desktop.vpn.routing.RoutingHostname
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.LinuxRouteHandoverIdentity
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.UpstreamBypassResolver
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

private fun checkStartupInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("Policy TUN startup cancelled.")
}

internal fun addSuppressedFailure(primary: Throwable, secondary: Throwable) {
    if (primary !== secondary && primary.suppressed.none { it === secondary }) {
        primary.addSuppressed(secondary)
    }
}

private fun awaitWindowsPolicyHev(
    bridge: WindowsPolicyTunBridge,
    processPid: Long,
    timeoutMillis: Long,
    pollMillis: Long,
    checkInterrupted: () -> Unit,
): Boolean {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    while (System.nanoTime() < deadline) {
        checkInterrupted()
        if (bridge.isReady(processPid)) return true
        try {
            Thread.sleep(pollMillis)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Windows policy SOCKS readiness was interrupted.", interrupted)
        }
    }
    return false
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
    private val allowWindowsDirectSmoke: Boolean = false,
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

    fun primaryTargetExited(): Boolean {
        if (currentState !is State.Failed) return false
        val target = targets.firstOrNull() ?: return false
        return runCatching {
            val exit = target.exitSignal()?.toCompletableFuture() ?: return false
            exit.isDone && !exit.isCompletedExceptionally && target.isExited()
        }.getOrDefault(false)
    }

    val retainedTargetIds: List<String> get() = targets.map(PolicyTunTarget::engineId)

    internal fun captureWindowsLeaseVerifier(): (() -> String)? = lock.withLock {
        (routeLease as? ResolvedPolicyTunRouteLease)?.verifyServiceLease
    }

    internal val windowsDirectEvidence: Pair<Int, Int>?
        get() = lock.withLock { windowsPolicyHev?.directEvidence }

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

    private val hasOwnedResources: Boolean get() =
        deviceLease != null || routeLease != null || targets.isNotEmpty() || windowsPolicyHev?.hasPendingDirect == true

    fun hasPendingCleanup(): Boolean = hasOwnedResources || process.state() !is PolicyTunProcess.State.Stopped

    /** Takes ownership of the started proxy target and starts it through policy TUN. */
    fun start(
        configJson: String,
        target: PolicyTunTargetProxy,
        bypassLan: Boolean = false,
        consentHandover: Boolean = false,
        ipv6Enabled: Boolean = true,
        handoverIdentity: LinuxRouteHandoverIdentity? = null,
    ): State = start(configJson, listOf(target), bypassLan, consentHandover, ipv6Enabled, handoverIdentity)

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
        handoverIdentity: LinuxRouteHandoverIdentity? = null,
    ): State = lock.withLock {
        check(!closed) { "The sing-box policy TUN runner is closed." }
        when (val state = currentState) {
            State.Starting, State.Active, State.Stopping -> return@withLock state
            is State.Failed -> if (hasOwnedResources) return@withLock state
            State.Stopped -> Unit
        }
        require(targets.isNotEmpty()) { "At least one live desktop engine target is required." }
        startLocked(configJson, targets, bypassLan, consentHandover, ipv6Enabled, handoverIdentity)
    }

    private fun startLocked(
        configJson: String,
        targets: List<PolicyTunTarget>,
        bypassLan: Boolean,
        consentHandover: Boolean,
        ipv6Enabled: Boolean,
        handoverIdentity: LinuxRouteHandoverIdentity?,
    ): State {
        effectiveIpv6Enabled = null
        classifierFailure = false
        this.targets = targets.toList()
        val config = try {
            val active = targets.first()
            SingboxPolicyTunConfig.parse(
                configJson, active, targets, bypassLan, ipv6Enabled, allowWindowsDirect = allowWindowsDirectSmoke,
            )
        } catch (failure: IllegalArgumentException) {
            currentState = State.Failed(
                failure.message ?: "Invalid sing-box policy TUN configuration.",
                failure,
            )
            closeTargetsAfterStartupFailure(failure)
            return currentState
        }
        currentState = State.Starting
        var preparingDirect = true
        return try {
            checkStartupInterrupted()
            windowsPolicyHev?.prepareDirect(config, process)
            preparingDirect = false
            deviceLease = deviceFactory.create(config)
            val processConfig = windowsPolicyHev?.singboxConfig(config) ?: config.sourceJson
            val leaseSlot = PolicyTunRouteLeaseSlot(routeLease)
            val startup = PolicyTunStartup(
                config = config,
                processConfig = processConfig,
                privateDataDirectory = privateDataDirectory,
                process = process,
                targets = this.targets,
                routeLease = leaseSlot,
                routeFactory = PolicyTunRouteLeaseFactory { plan, consent ->
                    routeFactory.activate(plan, consent, handoverIdentity)
                },
                interfaceProbe = interfaceProbe,
                windowsPolicyHev = windowsPolicyHev,
                startupTimeoutMillis = startupTimeoutMillis,
                awaitInterface = ::awaitInterface,
                awaitWindowsPolicyHev = { bridge, pid ->
                    awaitWindowsPolicyHev(
                        bridge,
                        pid,
                        startupTimeoutMillis,
                        pollIntervalMillis,
                        ::checkStartupInterrupted,
                    )
                },
                checkInterrupted = ::checkStartupInterrupted,
                consentHandover = consentHandover,
            )
            val startupFailure = try {
                startup.start()
            } finally {
                routeLease = leaseSlot.lease
            }
            if (startupFailure != null) return failStartup(startupFailure, startup.failureCause)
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
        } catch (rejected: UrnetworkPolicyStartRejected) {
            // The SDK never published this target. Roll back in the same order as an
            // unsuccessful classifier start, retaining the owner if any step fails.
            failStartup("URnetwork egress startup failed.", rejected.cause)
        } catch (failure: Exception) {
            val pendingCleanup = if (preparingDirect) {
                null
            } else {
                (failure as? RouteConfigurationException)?.pendingCleanup
            }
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

    /** On process failure, leave routes/guard active. Explicit stop removes process → routes → device. */
    fun stop(): State = lock.withLock {
        currentState = State.Stopping
        try {
            windowsPolicyHev?.closeDirectTransport()
        } catch (failure: Exception) {
            return@withLock failedState("Direct flows could not be stopped; route protection remains active.", failure)
        }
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
            windowsPolicyHev?.releaseDirect()
        } catch (failure: Exception) {
            return@withLock failedState(
                "The protected classifier runtime could not be released; retry cleanup.", failure,
            )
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

    private fun awaitInterface(name: String): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMillis)
        while (System.nanoTime() < deadline) {
            if (process.state() !is PolicyTunProcess.State.Running) return false
            if (interfaceProbe.isReady(name)) return true
            try {
                TimeUnit.MILLISECONDS.sleep(pollIntervalMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return interfaceProbe.isReady(name)
    }

    private fun observeExit() {
        val session = ++observedSession
        (routeLease as? ResolvedPolicyTunRouteLease)?.transportExit?.whenComplete { _, failure ->
            val reason = if (failure == null) {
                "Windows HEV exited unexpectedly. Stop the session to release its resources."
            } else {
                "Windows HEV broker status was lost. Stop the session to clean up."
            }
            markRuntimeFailed(session, reason)
        }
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
        try {
            windowsPolicyHev?.closeDirectTransport()
        } catch (cleanupFailure: Exception) {
            addSuppressedFailure(failure, cleanupFailure)
            return failedState("$reason Direct cleanup is incomplete; retry stop.", failure)
        }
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
            windowsPolicyHev?.releaseDirect()
        } catch (cleanupFailure: Exception) {
            addSuppressedFailure(failure, cleanupFailure)
            return failedState("$reason Classifier cleanup is incomplete; retry stop.", failure)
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
        try {
            windowsPolicyHev?.closeDirectTransport()
        } catch (cleanupFailure: Exception) {
            addSuppressedFailure(primaryFailure, cleanupFailure)
            return
        }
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
            windowsPolicyHev?.releaseDirect()
        } catch (cleanupFailure: Exception) {
            addSuppressedFailure(primaryFailure, cleanupFailure)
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
        fun extractBundled(): SingboxPolicyTunRunner = extractWithStartupGuard(null, directSmoke = false)

        internal fun extractWindowsDirectSmoke(): SingboxPolicyTunRunner =
            extractWithStartupGuard(null, directSmoke = true)

        internal fun extractGuardedBundled(guard: LinuxStartupGuardLease): SingboxPolicyTunRunner =
            extractWithStartupGuard(guard, directSmoke = false)

        internal fun extractWindowsGuardedBundled(guard: WindowsAutoGuard): SingboxPolicyTunRunner =
            extractWithStartupGuard(null, directSmoke = false, windowsAutoGuard = guard)

        private fun extractWithStartupGuard(
            startupGuard: LinuxStartupGuardLease?,
            directSmoke: Boolean,
            windowsAutoGuard: WindowsAutoGuard? = null,
        ): SingboxPolicyTunRunner =
            extractBundled(
                runtimeExtractor = BundledSingboxRuntime::extract,
                operatingSystem = System.getProperty("os.name").orEmpty(),
                processFactory = { linux, runtime ->
                    if (linux) {
                        LinuxHelperPolicyTunProcess()
                    } else if (directSmoke) {
                        WindowsSelectablePolicyProcess(runtime.executable)
                    } else {
                        BundledPolicyTunProcess(DesktopSingboxProcess(runtime.executable))
                    }
                },
                startupGuard = startupGuard,
                directSmoke = directSmoke,
                windowsAutoGuard = windowsAutoGuard,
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
            handoverIdentity: LinuxRouteHandoverIdentity? = null,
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
                handoverIdentity = handoverIdentity,
            )
        }

        /** Injectable boundaries keep platform/runtime construction testable without launching helpers. */
        internal fun extractBundled(
            runtimeExtractor: () -> BundledSingboxRuntime,
            operatingSystem: String,
            processFactory: (linux: Boolean, runtime: BundledSingboxRuntime) -> PolicyTunProcess,
        ): SingboxPolicyTunRunner = extractBundled(runtimeExtractor, operatingSystem, processFactory, null, false, null)

        private fun extractBundled(
            runtimeExtractor: () -> BundledSingboxRuntime,
            operatingSystem: String,
            processFactory: (linux: Boolean, runtime: BundledSingboxRuntime) -> PolicyTunProcess,
            startupGuard: LinuxStartupGuardLease?,
            directSmoke: Boolean,
            windowsAutoGuard: WindowsAutoGuard?,
        ): SingboxPolicyTunRunner {
            require(startupGuard == null || operatingSystem.startsWith("Linux", ignoreCase = true))
            require(windowsAutoGuard == null || operatingSystem.startsWith("Windows", ignoreCase = true))
            val runtime = runtimeExtractor()
            try {
                val os = operatingSystem
                val linux = os.startsWith("Linux", ignoreCase = true)
                val windows = os.startsWith("Windows", ignoreCase = true)
                require(linux || windows) { "Policy TUN is supported on Windows and Linux only." }
                require(!directSmoke || windows) { "Windows Direct smoke requires Windows." }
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
                val windowsPolicyHev = if (windows) {
                    WindowsPolicyHevBridge(
                        WindowsHevPrivilegedProvider(WindowsNetworkBrokerClient.shared, windowsAutoGuard),
                    )
                } else {
                    null
                }
                val policyProcess = processFactory(linux, runtime)
                val routeFactory = object : PolicyTunRouteLeaseFactory {
                    override fun activate(config: SingboxPolicyTunConfig, consentHandover: Boolean): AutoCloseable =
                        activatePolicyRoute(
                            config, consentHandover, linux, startupGuard, windowsPolicyHev, policyProcess, null,
                            windowsAutoGuard?.guarded == true,
                        )

                    override fun activate(
                        config: SingboxPolicyTunConfig,
                        consentHandover: Boolean,
                        identity: LinuxRouteHandoverIdentity?,
                    ): AutoCloseable = activatePolicyRoute(
                        config, consentHandover, linux, startupGuard, windowsPolicyHev, policyProcess, identity,
                        windowsAutoGuard?.guarded == true,
                    )
                }
                return SingboxPolicyTunRunner(
                    process = policyProcess,
                    deviceFactory = deviceFactory,
                    routeFactory = routeFactory,
                    privateDataDirectory = runtime.runtimeDirectory,
                    runtimeOwner = runtime,
                    windowsPolicyHev = windowsPolicyHev,
                    allowWindowsDirectSmoke = directSmoke,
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
            handoverIdentity: LinuxRouteHandoverIdentity?,
            guardedWindows: Boolean,
        ): ResolvedPolicyTunRouteLease {
            val hosts = when {
                linux &&
                    config.upstreamHosts.isEmpty() &&
                    isMarkedStandaloneByeDpi("byedpi", config.linuxByeDpiLeaseId) -> emptyList()
                startupGuard != null || guardedWindows ->
                    resolveStartupGuardedUpstreams(config.upstreamHosts, config.upstreamIpv6Enabled)
                else -> UpstreamBypassResolver().resolve(config.upstreamHosts, config.upstreamIpv6Enabled)
            }
            val plan = policyRoutePlan(config, hosts, linux, consentHandover, handoverIdentity)
            val lease = when {
                startupGuard != null -> LinuxRouteConfigurator().activateGuarded(plan, startupGuard)
                linux -> LinuxRouteConfigurator().activate(plan)
                windowsPolicyHev != null -> return windowsPolicyHev.activate(config, plan, process.exitSignal())
                else -> WindowsRouteConfigurator().activate(plan)
            }
            return ResolvedPolicyTunRouteLease(lease, hosts)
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

        private const val WINTUN_VERSION = "0.14.1"
        private const val WINTUN_ARCHIVE_SHA256 = "07c256185d6ee3652e09fa55c0b673e2624b565e02c4b9091c79ca7d2f24ef51"
        private const val MAX_WINTUN_BYTES = 16 * 1024 * 1024
        private const val MAX_MANIFEST_BYTES = 32 * 1024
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

    fun activate(
        config: SingboxPolicyTunConfig,
        consentHandover: Boolean,
        identity: LinuxRouteHandoverIdentity?,
    ): AutoCloseable = activate(config, consentHandover)
}

internal class ResolvedPolicyTunRouteLease(
    private val lease: AutoCloseable,
    val bypassRoutes: List<String>,
    val transportExit: CompletionStage<Int>? = null,
    val verifyServiceLease: (() -> String)? = null,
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
    fun realityFailureReader(): (() -> Boolean)? = null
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
    override val enterpriseDns: Boolean,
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

    override fun realityFailureReader(): (() -> Boolean)? = session.realityVerificationFailed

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
            if (engine is DesktopEnterpriseVpnEngine) {
                require(routingEngineId == engine.id && upstreamHosts == engine.upstreamHosts) {
                    "A manual VPN target must use its own endpoint."
                }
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
                    engine is DesktopEnterpriseVpnEngine -> engine.upstreamHosts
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
                enterpriseDns = engine is DesktopEnterpriseVpnEngine,
                markedByeDpiSupportsIpv6 = isMarkedStandaloneByeDpi(routingEngineId, session.linuxByeDpiLeaseId) &&
                    supportsByeDpiPolicyIpv6(configJson),
            )
        }
    }
}

private class UrnetworkPolicyStartRejected(cause: Exception) : IOException("URnetwork startup rejected", cause)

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
            startAfterRoutes = { bypassRoutes ->
                try {
                    target.start(bypassRoutes, policyOwnsCleanup = true)
                } catch (failure: Exception) {
                    throw UrnetworkPolicyStartRejected(failure)
                }
            },
        )
    }
}

/** The user may explicitly disable IPv6 in the native arguments. */
private fun supportsByeDpiPolicyIpv6(config: String): Boolean = runCatching {
    val args = JSONObject(config).optString("args", ru.ozero.desktop.settings.DesktopByeDpiSettings.DEFAULT_ARGS)
    val options = checkNotNull(ru.ozero.desktop.engines.byedpi.ByeDpiDesktopArguments.parse(args))
    "-X" !in options && "--no-ipv6" !in options
}.getOrDefault(false)
