package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard
import ru.ozero.desktop.vpn.windows.WindowsNativeVpnHandover
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal data class WindowsPipeWaitResult(val succeeded: Boolean, val errorCode: Int)

/** Retries only the transient no-name window while the service recreates its pipe instance. */
internal object WindowsPipeAvailability {
    private const val ERROR_FILE_NOT_FOUND = 2
    private val retryDelayNanos = TimeUnit.MILLISECONDS.toNanos(50)

    fun await(
        timeoutMillis: Long,
        wait: (Int) -> WindowsPipeWaitResult,
        nowNanos: () -> Long = System::nanoTime,
        sleepNanos: (Long) -> Unit = { nanos ->
            val millis = TimeUnit.NANOSECONDS.toMillis(nanos)
            val remainder = (nanos - TimeUnit.MILLISECONDS.toNanos(millis)).toInt()
            Thread.sleep(millis, remainder)
        },
    ) {
        require(timeoutMillis in 1..Int.MAX_VALUE.toLong()) { "Named-pipe wait timeout must be valid" }
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val startedAt = nowNanos()
        var lastError = ERROR_FILE_NOT_FOUND
        while (true) {
            val remainingNanos = timeoutNanos - (nowNanos() - startedAt)
            val waitMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos)
            if (remainingNanos <= 0 || waitMillis <= 0) break
            val result = wait(waitMillis.toInt())
            if (result.succeeded) return
            lastError = result.errorCode
            if (lastError != ERROR_FILE_NOT_FOUND) break
            val remainingAfterWait = timeoutNanos - (nowNanos() - startedAt)
            if (remainingAfterWait <= 0) break
            sleepNanos(minOf(retryDelayNanos, remainingAfterWait))
        }
        throw unavailable(lastError)
    }

    private fun unavailable(errorCode: Int) =
        IllegalStateException("Installed Ozero network service is unavailable (Win32 error $errorCode)")
}

internal class WindowsBrokerServiceStatus : Structure() {
    @JvmField var serviceType: Int = 0

    @JvmField var currentState: Int = 0

    @JvmField var controlsAccepted: Int = 0

    @JvmField var win32ExitCode: Int = 0

    @JvmField var serviceSpecificExitCode: Int = 0

    @JvmField var checkPoint: Int = 0

    @JvmField var waitHint: Int = 0

    @JvmField var processId: Int = 0

    @JvmField var serviceFlags: Int = 0

    override fun getFieldOrder(): List<String> = listOf(
        "serviceType", "currentState", "controlsAccepted", "win32ExitCode", "serviceSpecificExitCode",
        "checkPoint", "waitHint", "processId", "serviceFlags",
    )
}

internal class WindowsBrokerServiceConfig(memory: Pointer) : Structure(memory) {
    @JvmField var serviceType: Int = 0

    @JvmField var startType: Int = 0

    @JvmField var errorControl: Int = 0

    @JvmField var binaryPath: Pointer? = null

    @JvmField var loadOrderGroup: Pointer? = null

    @JvmField var tagId: Int = 0

    @JvmField var dependencies: Pointer? = null

    @JvmField var serviceStartName: Pointer? = null

    @JvmField var displayName: Pointer? = null

    override fun getFieldOrder(): List<String> = listOf(
        "serviceType", "startType", "errorControl", "binaryPath", "loadOrderGroup", "tagId",
        "dependencies", "serviceStartName", "displayName",
    )

    internal fun binaryPathOffset(): Int = fieldOffset("binaryPath")
}

/** Unprivileged UI client. It talks only to the installed service at its fixed local pipe name. */
class WindowsNetworkBrokerClient internal constructor(
    private val nativeHandoverEnabled: Boolean = false,
    private val handover: WindowsBrokerHandover = WindowsSystemBrokerHandover,
    private val pipeFactory: ((String) -> Unit) -> WindowsNetworkBrokerTransport,
) : RouteConfigurator {
    constructor() : this(true, WindowsSystemBrokerHandover, { onStage -> PipeConnection.open(onStage) })

    @Volatile private var activeLease: BrokerLease? = null

    @Volatile private var activePacket: WindowsBrokerPacketLease? = null

    @Volatile private var activeClassifier: WindowsBrokerClassifierLease? = null

    @Volatile private var classifierStarting = false

    @Volatile private var packetStarting = false

    @Volatile private var networkStarting = false

    @Volatile private var packetRetiring = false

    internal val directBroker: WindowsDirectBroker
        get() = synchronized(this) {
            val route = checkNotNull(activeLease) { "No Windows route lease is active" }
            val classifier = checkNotNull(activeClassifier) { "No Windows classifier lease is active" }
            WindowsDirectBroker(route.leaseId, classifier)
        }

    override fun activate(plan: RoutePlan): AutoCloseable {
        if (activeLease != null) return attachRoutes(plan)
        require(plan.fwmark == null) { "Windows network broker rejects Linux route plans" }
        require(plan.warpTelegramRoutes.isEmpty()) {
            "WARP route targets require an active typed WARP egress lease"
        }
        val borrowed = reserveNetworkConnection()
        return withReservedPacketCleanup(borrowed) { consume ->
            withNativeHandover(nativeHandoverEnabled, handover, plan.consentHandover, plan.egressOnly) {
                activateRoutes(plan, borrowed, consume)
            }
        }
    }

    private fun attachRoutes(plan: RoutePlan): AutoCloseable {
        require(plan.fwmark == null) { "Windows network broker rejects Linux route plans" }
        val existing = synchronized(this) {
            if (networkStarting) throw RouteConfigurationException("Windows network service is already in use")
            checkNotNull(activeLease) { "The Windows service lease is no longer active" }
        }
        require(existing.warpEgressOnly) { "A policy route cannot attach to this Windows service lease" }
        require(plan.warpTelegramRoutes.isNotEmpty()) {
            "Only a WARP policy route plan can attach to the active WARP egress lease"
        }
        return existing.attachWarpPolicy(plan)
    }

    private fun activateRoutes(
        plan: RoutePlan,
        borrowed: WindowsBrokerPipe?,
        consume: () -> Unit,
    ): AutoCloseable {
        require(plan.fwmark == null) { "Windows network broker rejects Linux route plans" }
        require(plan.warpTelegramRoutes.isEmpty()) {
            "WARP route targets require an active typed WARP egress lease"
        }
        consume()
        val connection = borrowed ?: pipeFactory {}
        val leaseId = UUID.randomUUID()
        try {
            connection.exchange(
                WindowsNetworkBrokerProtocol.Request.Start(UUID.randomUUID(), leaseId, plan),
            )
            val ownedConnection = borrowed ?: WindowsSharedBrokerPipe(connection).acquire()
            return BrokerLease(this, ownedConnection, leaseId, reconnect = { pipeFactory {} }).also { active ->
                synchronized(this) {
                    check(activeLease == null) { "A Windows network service lease is already connected" }
                    activeLease = active
                }
            }
        } catch (failure: Throwable) {
            retireFailedPipe(connection, failure)
            throw RouteConfigurationException(
                "Windows network service could not activate the route lease", failure,
            )
        }
    }

    @Synchronized
    private fun reserveNetworkConnection(allowPacket: Boolean = true): WindowsBrokerPipe? {
        val packetBusy = packetStarting || packetRetiring
        val startupBusy = packetBusy || networkStarting || classifierStarting
        val leaseBusy = activeLease != null || (!allowPacket && (activePacket != null || activeClassifier != null))
        if (startupBusy || leaseBusy) {
            throw RouteConfigurationException("Windows network service is already in use")
        }
        networkStarting = true
        return try {
            activeClassifier?.borrow() ?: activePacket?.borrow()
        } catch (failure: Throwable) {
            networkStarting = false
            throw failure
        }
    }

    @Synchronized
    private fun finishNetworkStart() {
        networkStarting = false
    }

    private fun <T> withPacketStartupCleanup(action: () -> T): T {
        val packet = activePacket
        try {
            return action()
        } catch (failure: Throwable) {
            val networkIdle = activeLease == null && !networkStarting
            val classifierIdle = activeClassifier == null
            val cleanupSafe = networkIdle && classifierIdle
            if (packet != null && activePacket === packet && cleanupSafe) {
                packet.retire()
                val pending = rollbackPacketAfterNetworkFailure(packet, failure)
                if (pending != null) {
                    throw RouteConfigurationException("Windows packet tunnel cleanup is incomplete", failure, pending)
                }
            }
            throw failure
        }
    }

    private fun <T> withReservedPacketCleanup(
        borrowed: WindowsBrokerPipe?,
        action: (() -> Unit) -> T,
    ): T {
        var retiring = false
        try {
            return withPacketStartupCleanup {
                var consumed = false
                try {
                    action { consumed = true }
                } catch (failure: Throwable) {
                    if (borrowed != null) {
                        synchronized(this) { packetRetiring = true }
                        retiring = true
                        activePacket?.retire()
                    }
                    if (!consumed && borrowed != null) {
                        runCatching(borrowed::close).onFailure(failure::addSuppressed)
                    }
                    throw failure
                } finally {
                    finishNetworkStart()
                }
            }
        } finally {
            if (retiring) synchronized(this) { packetRetiring = false }
        }
    }

    internal fun startPacketSession(
        kind: WindowsPacketTunnelKind,
        onStage: (String) -> Unit = {},
        openData: (UUID) -> WindowsPacketClientChannel = { id -> PipeConnection.openPacket(id) },
    ): WindowsBrokerPacketSession {
        synchronized(this) {
            val startsIdle = !packetStarting && !networkStarting && !classifierStarting
            val leasesIdle = activePacket == null && activeLease == null && activeClassifier == null
            check(startsIdle && leasesIdle) {
                "A Windows network service lease is already connected"
            }
            packetStarting = true
        }
        try {
            return startPacketSessionReserved(kind, onStage, openData)
        } finally {
            synchronized(this) { packetStarting = false }
        }
    }

    private fun startPacketSessionReserved(
        kind: WindowsPacketTunnelKind,
        onStage: (String) -> Unit,
        openData: (UUID) -> WindowsPacketClientChannel,
    ): WindowsBrokerPacketSession {
        fun report(stage: String) {
            runCatching { onStage(stage) }
        }
        val id = UUID.randomUUID()
        report("control-open-started")
        val shared = WindowsSharedBrokerPipe(pipeFactory {})
        report("control-open-completed")
        val lease = WindowsBrokerPacketLease(
            id, shared, shared.acquire(), reconnect = { pipeFactory {} },
            routeInUse = { activeLease != null || activeClassifier != null || networkStarting || classifierStarting },
            onClosed = { closed ->
                synchronized(this) {
                    if (activePacket === closed) activePacket = null
                }
            },
        )
        synchronized(this) { activePacket = lease }
        var device: WindowsBrokerPacketDevice? = null
        var channel: WindowsPacketClientChannel? = null
        try {
            report("service-start-requested")
            lease.start(kind)
            report("service-start-accepted")
            report("data-open-started")
            val activeChannel = openData(id)
            report("data-open-completed")
            channel = activeChannel
            val name = when (kind) {
                WindowsPacketTunnelKind.FPTN -> "ozero-fptn"
                WindowsPacketTunnelKind.URNETWORK -> "OzeroUrnet"
            }
            val activeDevice = WindowsBrokerPacketDevice(name, activeChannel)
            device = activeDevice
            lease.attachData(activeDevice)
            activeDevice.start()
            report("device-ready")
            return WindowsBrokerPacketSession(activeDevice, lease)
        } catch (failure: Throwable) {
            val dataCleanup = device ?: channel?.let { data ->
                AutoCloseable {
                    data.close()
                    data.release()
                }
            } ?: retainedPacketStartCleanup(failure)
            val cleanup = WindowsPacketStartupCleanup(listOfNotNull(dataCleanup, lease))
            try {
                cleanup.close()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
                throw RouteConfigurationException("Windows packet tunnel cleanup is incomplete", failure, cleanup)
            }
            throw RouteConfigurationException("Windows packet tunnel could not start", failure)
        }
    }

    internal fun prepareClassifier(
        programData: java.nio.file.Path = java.nio.file.Path.of(
            checkNotNull(System.getenv("ProgramData")) { "ProgramData is unavailable" },
        ),
    ): WindowsBrokerClassifierLease {
        val packet = synchronized(this) {
            val packetBusy = packetStarting || packetRetiring
            val busy = packetBusy || networkStarting || classifierStarting
            check(!busy && activeLease == null && activeClassifier == null) { "Windows broker is already in use" }
            classifierStarting = true
            activePacket
        }
        try {
            val acquire: () -> WindowsBrokerPipe = if (packet != null) {
                packet::borrow
            } else {
                val shared = WindowsSharedBrokerPipe(pipeFactory {})
                shared::acquire
            }
            val lease = WindowsBrokerClassifierLease(
                UUID.randomUUID(), acquire(), acquire, reconnect = { pipeFactory {} },
                routeInUse = { activeLease != null || networkStarting },
                onClosed = { closed ->
                    synchronized(this) {
                        if (activeClassifier === closed) activeClassifier = null
                    }
                },
                programData = programData,
            )
            synchronized(this) { activeClassifier = lease }
            try {
                lease.prepare()
                return lease
            } catch (failure: Throwable) {
                try {
                    lease.close()
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                    throw RouteConfigurationException("Windows classifier cleanup is incomplete", failure, lease)
                }
                throw RouteConfigurationException("Windows classifier preparation failed", failure)
            }
        } finally {
            synchronized(this) { classifierStarting = false }
        }
    }

    /** Starts WARP through the installed system service; no local process or elevation path exists here. */
    internal fun startWarpSession(
        configIni: String,
        bypassLan: Boolean,
        egressOnly: Boolean,
        onStage: (String) -> Unit = {},
    ): WindowsWarpBrokerSession = startWarpSession(configIni, bypassLan, egressOnly, false, onStage)

    internal fun startWarpSession(
        configIni: String,
        bypassLan: Boolean,
        egressOnly: Boolean,
        consentHandover: Boolean,
        onStage: (String) -> Unit = {},
    ): WindowsWarpBrokerSession {
        reserveNetworkConnection(allowPacket = false)
        var brokerStarted = false
        try {
            runCatching { onStage("native-handover-started") }
            return withNativeHandover(nativeHandoverEnabled, handover, consentHandover, egressOnly, onStage) {
                brokerStarted = true
                runCatching { onStage("native-handover-completed") }
                startWarpSessionInternal(configIni, bypassLan, egressOnly, onStage)
            }
        } catch (failure: Throwable) {
            if (!brokerStarted) runCatching { onStage("native-handover-failed") }
            throw failure
        } finally {
            finishNetworkStart()
        }
    }

    private fun startWarpSessionInternal(
        configIni: String,
        bypassLan: Boolean,
        egressOnly: Boolean,
        onStage: (String) -> Unit,
    ): WindowsWarpBrokerSession {
        val reportStage: (String) -> Unit = { stage -> runCatching { onStage(stage) } }
        reportStage("broker-pipe-open-started")
        val connection = pipeFactory { stage -> reportStage(safePipeOpenStage(stage)) }
        reportStage("broker-pipe-open-completed")
        val leaseId = UUID.randomUUID()
        try {
            reportStage("broker-start-request-started")
            val response = connection.exchange(
                WindowsNetworkBrokerProtocol.Request.StartWarp(
                    UUID.randomUUID(), leaseId, configIni, bypassLan, egressOnly,
                ),
                reportStage,
            )
            reportStage("broker-start-response-accepted")
            val interfaceName = requireNotNull(response.tunnelInterfaceName) {
                "Windows network service did not return the WARP tunnel identity"
            }
            val ownedConnection = WindowsSharedBrokerPipe(connection).acquire()
            val lease = BrokerLease(this, ownedConnection, leaseId, warpEgressOnly = egressOnly) { pipeFactory {} }
            reportStage("broker-lease-publication-started")
            synchronized(this) {
                check(activeLease == null) { "A Windows network service lease is already connected" }
                activeLease = lease
            }
            reportStage("broker-lease-published")
            return WindowsWarpBrokerSession(
                interfaceName,
                lease,
                verifyLease = { lease.verify(WindowsVerifiedLeaseKind.WARP, interfaceName) },
                checkLease = lease::checkWarpHealth,
            )
        } catch (failure: Throwable) {
            reportStage("broker-start-client-failed")
            connection.close()
            throw RouteConfigurationException("Windows network service could not start the WARP tunnel", failure)
        }
    }

    internal fun startHevSession(
        request: WindowsNetworkBrokerProtocol.Request.StartHev,
        guard: WindowsAutoGuard? = null,
    ): HevProcessHandle {
        val borrowed = reserveNetworkConnection()
        return withReservedPacketCleanup(borrowed) { consume ->
            withNativeHandover(nativeHandoverEnabled, handover, consent = false, egressOnly = false) {
                consume()
                startHevSessionAfterNativeHandover(request, borrowed, guard)
            }
        }
    }

    private fun startHevSessionAfterNativeHandover(
        request: WindowsNetworkBrokerProtocol.Request.StartHev,
        borrowed: WindowsBrokerPipe?,
        guard: WindowsAutoGuard?,
    ): HevProcessHandle {
        val connection = borrowed ?: pipeFactory {}
        try {
            guard?.requestIssued(request.leaseId)
            connection.exchange(request)
            val ownedConnection = borrowed ?: WindowsSharedBrokerPipe(connection).acquire()
            val lease = BrokerLease(this, ownedConnection, request.leaseId, reconnect = { pipeFactory {} })
            synchronized(this) {
                check(activeLease == null) { "A Windows network service lease is already connected" }
                activeLease = lease
            }
            guard?.started(request.leaseId)
            return BrokerHevProcessHandle(lease, guard)
        } catch (failure: Throwable) {
            retireFailedPipe(connection, failure)
            throw RouteConfigurationException("Windows network service could not start HEV", failure)
        }
    }

    internal fun newAutoGuard(): WindowsAutoGuard {
        fun guardExchange(request: WindowsNetworkBrokerProtocol.Request) {
            val connection = pipeFactory {}
            try {
                connection.exchange(request)
            } finally {
                connection.close()
            }
        }
        return WindowsAutoGuard(object : WindowsAutoGuardBroker {
            override fun transfer(id: UUID) {
                val lease = synchronized(this@WindowsNetworkBrokerClient) { activeLease?.takeIf { it.leaseId == id } }
                if (lease != null) {
                    lease.transferToGuard()
                } else {
                    guardExchange(WindowsNetworkBrokerProtocol.Request.TransferHevToGuard(UUID.randomUUID(), id))
                }
            }

            override fun stopHev(id: UUID) {
                val lease = synchronized(this@WindowsNetworkBrokerClient) { activeLease?.takeIf { it.leaseId == id } }
                if (lease != null) {
                    lease.close()
                } else {
                    val connection = pipeFactory {}
                    try {
                        check(connection.stop(WindowsNetworkBrokerProtocol.Request.Stop(UUID.randomUUID(), id))) {
                            "Windows network service rejected the stop request"
                        }
                    } finally {
                        connection.close()
                    }
                }
            }

            override fun stopGuard(id: UUID) = guardExchange(
                WindowsNetworkBrokerProtocol.Request.StopHevGuard(UUID.randomUUID(), id),
            )
        })
    }

    internal fun permitWarpTelegramFlow(flow: WindowsEgressGuard.WarpTelegramFlow): AutoCloseable {
        val lease = activeLease ?: throw IllegalStateException("No Windows route lease is connected to the service")
        return lease.permitWarpTelegramFlow(flow)
    }

    /** Captures one HEV lease, so a replacement lease cannot satisfy a later recheck. */
    internal fun captureHevLeaseVerifier(expectedInterfaceName: String): () -> String {
        val lease = checkNotNull(activeLease) { "No Windows HEV service lease is active" }
        return { lease.verify(WindowsVerifiedLeaseKind.HEV, expectedInterfaceName) }
    }

    /** Authenticated, read-only transport check used by the installed-service CI smoke. */
    fun healthCheck() {
        healthCheck(UUID.randomUUID()) {}
    }

    /** Emits only fixed stage names; the request ID links this client trace to the service journal. */
    internal fun healthCheck(requestId: UUID, onStage: (String) -> Unit) {
        val reportStage: (String) -> Unit = { stage -> runCatching { onStage(stage) } }
        val active = activeLease
        if (active != null) {
            reportStage("active-lease-health-entered")
            try {
                active.healthCheck()
            } catch (failure: Throwable) {
                reportStage("active-lease-health-failed")
                throw failure
            }
            reportStage("active-lease-health-returned")
            return
        }
        check(!packetStarting && !networkStarting) { "Windows network service startup is in progress" }
        val packet = activePacket
        if (packet != null) {
            packet.healthCheck()
            return
        }
        reportStage("pipe-open-entered")
        val connection = pipeFactory { stage -> reportStage(safePipeOpenStage(stage)) }
        reportStage("pipe-open-returned")
        try {
            connection.exchange(
                WindowsNetworkBrokerProtocol.Request.Health(requestId, UUID.randomUUID()),
                reportStage,
            )
        } catch (failure: Throwable) {
            reportStage("health-check-failed")
            throw failure
        } finally {
            reportStage("pipe-close-entered")
            connection.close()
            reportStage("pipe-closed")
        }
    }

    internal class BrokerLease(
        private val client: WindowsNetworkBrokerClient,
        @Volatile private var connection: WindowsBrokerPipe,
        internal val leaseId: UUID,
        val warpEgressOnly: Boolean = false,
        private val reconnect: () -> WindowsBrokerPipe = { PipeConnection.open() },
    ) : AutoCloseable {
        // A failed stop may have already removed part of the service-owned network state.
        private var closing = false

        @Volatile private var verificationRevoked = false
        private val verificationInFlight = AtomicBoolean(false)
        private val healthProbe = WindowsBrokerHealthProbe()
        private var stopOutcomeUnknown = false
        private var stopConfirmed = false
        private var transferConfirmed = false
        private val flows = linkedMapOf<UUID, FlowLease>()
        private var policyAttachment: BrokerPolicyAttachment? = null

        @Synchronized
        fun attachWarpPolicy(plan: RoutePlan): AutoCloseable {
            check(!closing) { "Windows network service lease is closing" }
            check(policyAttachment == null) { "A WARP policy route is already attached" }
            val attachmentId = UUID.randomUUID()
            connection.exchange(
                WindowsNetworkBrokerProtocol.Request.AttachWarpPolicy(
                    UUID.randomUUID(), leaseId, attachmentId, plan,
                ),
            )
            lateinit var attachment: BrokerPolicyAttachment
            attachment = BrokerPolicyAttachment(
                ownerLock = this,
                detach = {
                    connection.exchange(
                        WindowsNetworkBrokerProtocol.Request.DetachWarpPolicy(
                            UUID.randomUUID(), leaseId, attachmentId,
                        ),
                    )
                },
                onDetached = {
                    synchronized(this@BrokerLease) {
                        if (policyAttachment === attachment) policyAttachment = null
                    }
                },
            )
            policyAttachment = attachment
            return attachment
        }

        @Synchronized
        fun permitWarpTelegramFlow(flow: WindowsEgressGuard.WarpTelegramFlow): AutoCloseable {
            check(!closing) { "Windows network service lease is closing" }
            val id = UUID.randomUUID()
            connection.exchange(
                WindowsNetworkBrokerProtocol.Request.PermitWarpFlow(
                    requestId = UUID.randomUUID(),
                    leaseId = leaseId,
                    flowId = id,
                    interfaceName = flow.interfaceName,
                    interfaceIndex = flow.interfaceIndex,
                    localAddress = flow.localAddress,
                    localPort = flow.localPort,
                    remoteAddress = flow.remoteAddress,
                ),
            )
            return FlowLease(id).also { flows[id] = it }
        }

        @Synchronized
        fun healthCheck(timeoutMillis: Long = 5_000): WindowsNetworkBrokerProtocol.Response {
            check(!closing && !verificationRevoked) { "Windows network service lease is closed" }
            val pipe = connection
            return try {
                healthProbe.exchange(
                    pipe, WindowsNetworkBrokerProtocol.Request.Health(UUID.randomUUID(), leaseId), timeoutMillis,
                )
            } catch (failure: InterruptedException) {
                closing = true
                verificationRevoked = true
                runCatching { (pipe as? WindowsAbortableBrokerPipe)?.abort() }.onFailure(failure::addSuppressed)
                Thread.currentThread().interrupt()
                throw failure
            } catch (failure: Throwable) {
                closing = true
                verificationRevoked = true
                runCatching { (pipe as? WindowsAbortableBrokerPipe)?.abort() }.onFailure(failure::addSuppressed)
                throw failure
            }
        }

        fun verify(kind: WindowsVerifiedLeaseKind, expectedInterfaceName: String): String {
            check(verificationInFlight.compareAndSet(false, true)) {
                "Windows lease verification is already in progress"
            }
            val pipe = connection
            val result = CompletableFuture<String>()
            try {
                Thread(
                    {
                        val outcome = runCatching { verifyOnPipe(pipe, kind, expectedInterfaceName) }
                        verificationInFlight.set(false)
                        outcome.fold(result::complete, result::completeExceptionally)
                    },
                    "ozero-windows-lease-verifier",
                ).apply { isDaemon = true }.start()
            } catch (failure: Throwable) {
                verificationInFlight.set(false)
                throw failure
            }
            return awaitVerification(result, pipe)
        }

        private fun awaitVerification(result: CompletableFuture<String>, pipe: WindowsBrokerPipe): String = try {
            result.get(VERIFY_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (timeout: TimeoutException) {
            verificationRevoked = true
            val failure = IllegalStateException("Windows service lease verification timed out", timeout)
            runCatching { (pipe as? WindowsAbortableBrokerPipe)?.abort() }.onFailure(failure::addSuppressed)
            throw failure
        } catch (interrupted: InterruptedException) {
            verificationRevoked = true
            val failure = IllegalStateException("Windows service lease verification was interrupted", interrupted)
            runCatching { (pipe as? WindowsAbortableBrokerPipe)?.abort() }.onFailure(failure::addSuppressed)
            Thread.currentThread().interrupt()
            throw failure
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }

        private fun verifyOnPipe(
            pipe: WindowsBrokerPipe,
            kind: WindowsVerifiedLeaseKind,
            expectedInterfaceName: String,
        ): String {
            synchronized(this) {
                val active = !closing && !verificationRevoked && connection === pipe && client.activeLease === this
                check(active) { "Windows network service lease is not active" }
            }
            val response = pipe.exchange(
                WindowsNetworkBrokerProtocol.Request.VerifyLease(UUID.randomUUID(), leaseId, kind),
            )
            val observed = checkNotNull(response.tunnelInterfaceName) { "Windows service lease identity is absent" }
            synchronized(this) {
                val leaseActive = !closing && !verificationRevoked && client.activeLease === this
                check(observed == expectedInterfaceName && leaseActive) {
                    "Windows service lease identity changed"
                }
            }
            return observed
        }

        @Synchronized
        fun checkWarpHealth() {
            if (stopConfirmed) return
            check(!closing) { "Windows network service lease is closing" }
            healthCheck()
        }

        @Synchronized
        fun transferToGuard() {
            check(!stopConfirmed) { "Windows network service lease is closed" }
            closing = true
            if (!transferConfirmed) {
                if (verificationRevoked) {
                    connection.close()
                    verificationRevoked = false
                    stopOutcomeUnknown = true
                }
                if (stopOutcomeUnknown) {
                    connection = reconnect()
                    stopOutcomeUnknown = false
                }
                try {
                    connection.exchange(
                        WindowsNetworkBrokerProtocol.Request.TransferHevToGuard(UUID.randomUUID(), leaseId),
                    )
                } catch (failure: Throwable) {
                    stopOutcomeUnknown = true
                    retireFailedPipe(connection, failure)
                    throw failure
                }
                transferConfirmed = true
                healthProbe.close()
            }
            try {
                connection.close()
            } catch (failure: Throwable) {
                stopOutcomeUnknown = true
                throw failure
            }
            stopConfirmed = true
            synchronized(client) {
                if (client.activeLease === this) client.activeLease = null
            }
        }

        @Synchronized
        override fun close() {
            if (stopConfirmed) return
            closing = true
            if (transferConfirmed) {
                connection.close()
                transferConfirmed = false
                stopOutcomeUnknown = true
            }
            if (verificationRevoked) {
                connection.close()
                verificationRevoked = false
                stopOutcomeUnknown = true
            }
            if (stopOutcomeUnknown) {
                connection = reconnect()
                stopOutcomeUnknown = false
            }
            val stopped = try {
                connection.stop(WindowsNetworkBrokerProtocol.Request.Stop(UUID.randomUUID(), leaseId))
            } catch (failure: Throwable) {
                stopOutcomeUnknown = true
                retireFailedPipe(connection, failure)
                throw failure
            }
            if (!stopped) {
                throw RouteConfigurationException(
                    "Windows network service rejected the stop request",
                    DefinitiveWindowsBrokerStopRejection(),
                )
            }
            stopConfirmed = true
            healthProbe.close()
            flows.values.forEach(FlowLease::markClosed)
            flows.clear()
            policyAttachment?.markClosed()
            synchronized(client) {
                if (client.activeLease === this) client.activeLease = null
            }
            runCatching(connection::close)
        }

        @Synchronized
        private fun releaseFlow(id: UUID) {
            val flow = flows[id] ?: return
            connection.exchange(
                WindowsNetworkBrokerProtocol.Request.ReleaseWarpFlow(UUID.randomUUID(), leaseId, id),
            )
            flows.remove(id)
            flow.markClosed()
        }

        private inner class FlowLease(private val id: UUID) : AutoCloseable {
            private val flowClosed = AtomicBoolean(false)
            override fun close() {
                if (!flowClosed.get()) releaseFlow(id)
            }
            fun markClosed() {
                flowClosed.set(true)
            }
        }
    }

    internal class BrokerHevProcessHandle(
        private val lease: BrokerLease,
        private val guard: WindowsAutoGuard? = null,
    ) : HevProcessHandle {
        private val exit = CompletableFuture<Int>()
        private val stateLock = Any()
        private var stopping = false
        private var outcomeClaimed = false
        private val poller = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "ozero-windows-hev-status").apply { isDaemon = true }
        }
        private val poll: ScheduledFuture<*> = poller.scheduleWithFixedDelay(
            ::pollExit,
            250,
            250,
            TimeUnit.MILLISECONDS,
        )
        override val onExit: CompletionStage<Int> = exit
        override val ownsRoutePlan: Boolean = true

        private fun pollExit() {
            synchronized(stateLock) { if (stopping || outcomeClaimed) return }
            try {
                val status = lease.healthCheck().processExitCode
                if (status != null && claimPollOutcome()) {
                    poll.cancel(false)
                    poller.shutdown()
                    exit.complete(status)
                }
            } catch (failure: Throwable) {
                recordHealthFailure(failure)
            }
        }

        internal fun recordHealthFailure(failure: Throwable) {
            if (claimPollOutcome()) {
                poll.cancel(false)
                poller.shutdown()
                exit.completeExceptionally(failure)
            }
        }

        private fun claimPollOutcome(): Boolean = synchronized(stateLock) {
            if (stopping || outcomeClaimed) return@synchronized false
            outcomeClaimed = true
            true
        }

        override fun isAlive(): Boolean = !exit.isDone && lease.healthCheck().processExitCode == null

        override fun awaitExit(timeoutMillis: Long): Boolean {
            require(timeoutMillis >= 0L)
            return try {
                exit.get(timeoutMillis, TimeUnit.MILLISECONDS)
                true
            } catch (_: TimeoutException) {
                false
            } catch (failure: ExecutionException) {
                throw IllegalStateException("Windows service HEV status failed", failure.cause)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted while waiting for service HEV", interrupted)
            }
        }

        override fun exitCodeOrNull(): Int? {
            if (!exit.isDone) return null
            return try {
                exit.getNow(null)
            } catch (failure: java.util.concurrent.CompletionException) {
                throw IllegalStateException("Windows service HEV status failed", failure.cause)
            }
        }

        override fun close() {
            synchronized(stateLock) { stopping = true }
            poll.cancel(false)
            poller.shutdown()
            if (guard != null) guard.closeHev(lease.leaseId) else lease.close()
            val publish = synchronized(stateLock) {
                if (outcomeClaimed) return@synchronized false
                outcomeClaimed = true
                true
            }
            if (publish) exit.complete(0)
        }
    }

    companion object {
        val shared = WindowsNetworkBrokerClient()

        private const val VERIFY_TIMEOUT_MILLIS = 5_000L

        internal fun isTrustedServiceIdentity(
            pipeServerPid: Int,
            servicePid: Int,
            serviceState: Int,
            serviceCommand: String,
            expectedCommand: String,
        ): Boolean =
            pipeServerPid > 0 &&
                servicePid == pipeServerPid &&
                serviceState == 4 &&
                serviceCommand.equals(expectedCommand, ignoreCase = true)
    }

    internal class PipeConnection private constructor(
        private val handle: Pointer,
        private val api: Api,
    ) : WindowsNetworkBrokerTransport, WindowsCancellableBrokerPipe {
        private val input = DataInputStream(HandleInputStream(handle, api))
        private val output = DataOutputStream(HandleOutputStream(handle, api))

        @Synchronized
        override fun exchange(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response =
            exchange(request) {}

        @Synchronized
        override fun exchange(
            request: WindowsNetworkBrokerProtocol.Request,
            onStage: (String) -> Unit,
        ): WindowsNetworkBrokerProtocol.Response = exchangeResponse(request, onStage, rejectNegativeResponse = true)

        @Synchronized
        override fun exchangeAllowRejection(
            request: WindowsNetworkBrokerProtocol.Request,
        ): WindowsNetworkBrokerProtocol.Response = exchangeResponse(request, {}, rejectNegativeResponse = false)

        @Synchronized
        override fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean =
            exchangeResponse(request, {}, rejectNegativeResponse = false).ok

        private fun exchangeResponse(
            request: WindowsNetworkBrokerProtocol.Request,
            onStage: (String) -> Unit,
            rejectNegativeResponse: Boolean,
        ): WindowsNetworkBrokerProtocol.Response {
            onStage("request-write-entered")
            WindowsNetworkBrokerProtocol.writeFrame(output, WindowsNetworkBrokerProtocol.encode(request))
            onStage("request-write-complete")
            onStage("response-read-entered")
            val response = WindowsNetworkBrokerProtocol.decodeResponse(WindowsNetworkBrokerProtocol.readFrame(input))
            onStage("response-decoded")
            require(response.requestId == request.requestId) {
                "Windows network service response did not match request"
            }
            onStage("response-correlated")
            if (!response.ok) {
                onStage("response-rejected-code-${response.errorCode}")
                if (rejectNegativeResponse) {
                    throw RouteConfigurationException(
                        "Windows network service rejected request (${response.errorCode})",
                    )
                }
            }
            return response
        }

        override fun close() {
            api.close(handle)
        }

        override fun cancelPendingIo() {
            api.cancelControlIo(handle)
        }

        companion object {
            private const val PIPE = "\\\\.\\pipe\\OzeroNetworkBroker"
            private const val PACKET_PIPE = "\\\\.\\pipe\\OzeroNetworkPacket"
            private const val DIRECT_PIPE = "\\\\.\\pipe\\OzeroNetworkDirect-"
            private const val WAIT_TIMEOUT = 10_000
            private const val GENERIC_READ = 0x80000000.toInt()
            private const val GENERIC_WRITE = 0x40000000
            private const val OPEN_EXISTING = 3

            fun open(onStage: (String) -> Unit = {}): PipeConnection = open(Api(), onStage)

            /** Injectable native boundary for deterministic SCM and pipe tests. */
            internal fun open(
                api: Api,
                onStage: (String) -> Unit = {},
                requireWindows: Boolean = true,
            ): PipeConnection {
                check(!requireWindows || System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
                    "Windows network service is available only on Windows"
                }
                onStage("wait-pipe-entered")
                WindowsPipeAvailability.await(
                    timeoutMillis = WAIT_TIMEOUT.toLong(),
                    wait = { remainingMillis ->
                        val waitSucceeded = api.waitNamedPipe(WString(PIPE), remainingMillis) != 0
                        val waitError = if (waitSucceeded) 0 else api.lastError()
                        onStage("wait-pipe-returned succeeded=$waitSucceeded win32Error=$waitError")
                        WindowsPipeWaitResult(waitSucceeded, waitError)
                    },
                )
                onStage("create-pipe-handle-entered")
                val handle = api.createFile(
                    WString(PIPE), GENERIC_READ or GENERIC_WRITE, 0, Pointer.NULL,
                    OPEN_EXISTING, 0, Pointer.NULL,
                )
                val opened = handle != null && Pointer.nativeValue(handle) != -1L
                val openError = if (opened) 0 else api.lastError()
                onStage("create-pipe-handle-returned succeeded=$opened win32Error=$openError")
                check(opened) {
                    "Could not connect to installed Ozero network service"
                }
                try {
                    onStage("service-identity-check-entered")
                    api.verifyServiceServer(handle, onStage)
                    onStage("service-identity-verified")
                    return PipeConnection(handle, api)
                } catch (failure: Throwable) {
                    api.close(handle)
                    throw failure
                }
            }

            internal fun openPacket(leaseId: UUID): WindowsPacketClientChannel = openPacket(Api(), leaseId)

            internal fun openPacket(
                api: Api,
                leaseId: UUID,
                requireWindows: Boolean = true,
            ): WindowsPacketClientChannel = openData(api, leaseId, PACKET_PIPE, requireWindows)

            internal fun openDirect(flowId: UUID): WindowsPacketClientChannel =
                openData(Api(), flowId, DIRECT_PIPE + flowId, requireWindows = true)

            private fun openData(
                api: Api,
                leaseId: UUID,
                pipeName: String,
                requireWindows: Boolean,
            ): WindowsPacketClientChannel {
                check(!requireWindows || System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
                    "Windows packet service is available only on Windows"
                }
                WindowsPipeAvailability.await(WAIT_TIMEOUT.toLong(), wait = { timeout ->
                    val succeeded = api.waitNamedPipe(WString(pipeName), timeout) != 0
                    WindowsPipeWaitResult(succeeded, if (succeeded) 0 else api.lastError())
                })
                val handle = api.createFile(
                    WString(pipeName), GENERIC_READ or GENERIC_WRITE, 0, Pointer.NULL,
                    OPEN_EXISTING, 0x40000000, Pointer.NULL,
                )
                check(handle != null && Pointer.nativeValue(handle) != 0L && Pointer.nativeValue(handle) != -1L) {
                    "Could not connect to installed Windows packet service"
                }
                var channel: PacketClientChannel? = null
                try {
                    api.verifyServiceServer(handle) {}
                    val active = PacketClientChannel(handle, api)
                    channel = active
                    active.output.writeLong(leaseId.mostSignificantBits)
                    active.output.writeLong(leaseId.leastSignificantBits)
                    active.output.flush()
                    active.awaitReady()
                    return active
                } catch (failure: WindowsPacketStartFailure) {
                    val cleanup = channel?.let { active -> AutoCloseable { active.release() } }
                        ?: AutoCloseable {
                            failure.retained.close()
                            api.closePacketHandle(handle)
                        }
                    failPacketOpen(failure, cleanup, failure.cause ?: failure)
                } catch (failure: Throwable) {
                    val cleanup = channel?.let { active -> AutoCloseable { active.release() } }
                        ?: AutoCloseable { api.closePacketHandle(handle) }
                    failPacketOpen(failure, cleanup, failure)
                }
            }
        }
    }

    private class PacketClientChannel(private val handle: Pointer, private val api: Api) : WindowsPacketClientChannel {
        private val io = api.newPacketIo(handle)
        override val input = DataInputStream(io.input)
        override val output = DataOutputStream(io.output)
        private var aborted = false
        private var released = false

        fun awaitReady() {
            val response = ByteArray(1)
            check(io.read(response, 0, 1, 5_000) == 1 && response[0] == 1.toByte()) {
                "Windows packet service did not authenticate the lease"
            }
        }

        @Synchronized
        override fun close() {
            if (aborted || released) return
            io.cancel()
            aborted = true
        }

        @Synchronized
        override fun release() {
            if (released) return
            close()
            io.close()
            api.closePacketHandle(handle)
            released = true
        }
    }

    internal class WindowsWarpBrokerSession(
        val interfaceName: String,
        private val lease: AutoCloseable,
        private val verifyLease: () -> String = {
            throw IllegalStateException("Windows WARP lease verification is unavailable")
        },
        private val checkLease: () -> Unit = {},
    ) : AutoCloseable {
        private val exit = CompletableFuture<Int>()
        private var poll: ScheduledFuture<*>? = null

        fun verifyWarpLease(): String = verifyLease()

        @Synchronized
        fun observeExit(executor: ScheduledExecutorService): CompletionStage<Int> {
            if (poll == null && !exit.isDone) {
                poll = executor.scheduleWithFixedDelay(::pollLease, 1, 1, TimeUnit.SECONDS)
            }
            return exit
        }

        private fun pollLease() {
            try {
                checkLease()
            } catch (failure: Throwable) {
                synchronized(this) { poll?.cancel(false) }
                exit.completeExceptionally(failure)
            }
        }

        override fun close() {
            synchronized(this) { poll?.cancel(false) }
            lease.close()
            exit.complete(0)
        }
    }

    internal open class Api(
        private val nativeCalls: WindowsNetworkServiceNativeCalls = JnaWindowsNetworkServiceNativeCalls(),
        private val programFilesPath: () -> String? = { System.getenv("ProgramFiles") },
    ) {
        companion object {
            private const val SERVICE_NAME = "OzeroNetworkBroker"
            private const val SC_MANAGER_CONNECT = 0x0001
            private const val SERVICE_QUERY_CONFIG = 0x0001
            private const val SERVICE_QUERY_STATUS = 0x0004
            private const val SERVICE_RUNNING = 4
            private const val SC_STATUS_PROCESS_INFO = 0
            private const val MAX_SERVICE_CONFIG_BYTES = 64 * 1024
        }

        internal fun lastError(): Int = nativeCalls.lastError()

        open fun waitNamedPipe(name: WString, timeout: Int): Int =
            nativeCalls.kernelInt("WaitNamedPipeW", arrayOf(name, timeout))
        open fun createFile(
            name: WString,
            access: Int,
            share: Int,
            security: Pointer?,
            creation: Int,
            flags: Int,
            template: Pointer?,
        ): Pointer? = nativeCalls.kernelPointer(
            "CreateFileW", arrayOf(name, access, share, security, creation, flags, template),
        )

        open fun read(handle: Pointer, memory: Memory, length: Int): Int {
            val count = Memory(4)
            check(nativeCalls.kernelInt("ReadFile", arrayOf(handle, memory, length, count, Pointer.NULL)) != 0) {
                "Windows network service pipe read failed"
            }
            return count.getInt(0)
        }

        open fun write(handle: Pointer, memory: Memory, length: Int): Int {
            val count = Memory(4)
            check(nativeCalls.kernelInt("WriteFile", arrayOf(handle, memory, length, count, Pointer.NULL)) != 0) {
                "Windows network service pipe write failed"
            }
            return count.getInt(0)
        }

        open fun close(handle: Pointer) {
            nativeCalls.kernelInt("CloseHandle", arrayOf(handle))
        }

        internal open fun newPacketIo(handle: Pointer): WindowsPacketDuplexIo =
            WindowsOverlappedPacketIo(handle, nativeCalls)

        open fun cancelControlIo(handle: Pointer) {
            val cancelled = nativeCalls.kernelInt("CancelIoEx", arrayOf(handle, Pointer.NULL)) != 0
            val error = if (cancelled) 0 else nativeCalls.lastError()
            check(cancelled || error == 1168) { "Could not cancel Windows broker control I/O" }
        }

        open fun closePacketHandle(handle: Pointer) {
            check(nativeCalls.kernelInt("CloseHandle", arrayOf(handle)) != 0) {
                "Could not release Windows packet pipe handle"
            }
        }

        open fun verifyServiceServer(pipe: Pointer, onStage: (String) -> Unit) {
            val (readPid, pipeServerPid, pidError) = queryPipeServerPid(pipe)
            onStage("service-identity-pid succeeded=$readPid win32Error=$pidError")
            check(readPid) { "Could not authenticate network service process" }
            var manager: Pointer? = null
            var service: Pointer? = null
            try {
                manager = openServiceManager(onStage)
                service = openBrokerService(manager, onStage)
                val status = queryBrokerStatus(service, onStage)
                val command = queryBrokerCommand(service, onStage)
                val expectedCommand = expectedBrokerCommand(onStage)
                requireTrustedServiceIdentity(pipeServerPid, status, command, expectedCommand, onStage)
            } finally {
                service?.takeIf { Pointer.nativeValue(it) != 0L }?.let {
                    closeServiceHandle(it)
                }
                manager?.takeIf { Pointer.nativeValue(it) != 0L }?.let {
                    closeServiceHandle(it)
                }
            }
        }

        internal open fun queryPipeServerPid(pipe: Pointer): Triple<Boolean, Int, Int> {
            val pidOut = Memory(4)
            val readPid = nativeCalls.kernelInt("GetNamedPipeServerProcessId", arrayOf(pipe, pidOut)) != 0
            return Triple(readPid, pidOut.getInt(0), if (readPid) 0 else nativeCalls.lastError())
        }

        internal open fun openServiceManager(onStage: (String) -> Unit): Pointer? {
            val handle = nativeCalls.advapiPointer(
                "OpenSCManagerW", arrayOf(Pointer.NULL, Pointer.NULL, SC_MANAGER_CONNECT),
            )
            val opened = handle != null && Pointer.nativeValue(handle) != 0L
            val error = if (opened) 0 else nativeCalls.lastError()
            onStage("service-identity-scm-open succeeded=$opened win32Error=$error")
            check(opened) { "Could not query installed network service (Win32 error $error)" }
            return handle
        }

        internal open fun openBrokerService(manager: Pointer?, onStage: (String) -> Unit): Pointer? {
            val handle = nativeCalls.advapiPointer(
                "OpenServiceW", arrayOf(manager, WString(SERVICE_NAME), SERVICE_QUERY_CONFIG or SERVICE_QUERY_STATUS),
            )
            val opened = handle != null && Pointer.nativeValue(handle) != 0L
            val error = if (opened) 0 else nativeCalls.lastError()
            onStage("service-identity-scm-service-open succeeded=$opened win32Error=$error")
            check(opened) { "Could not query installed network service (Win32 error $error)" }
            return handle
        }

        internal open fun queryBrokerStatus(service: Pointer?, onStage: (String) -> Unit): WindowsBrokerServiceStatus {
            val status = WindowsBrokerServiceStatus()
            val bytesNeeded = Memory(Integer.BYTES.toLong())
            val queried = nativeCalls.advapiInt(
                "QueryServiceStatusEx",
                arrayOf(service, SC_STATUS_PROCESS_INFO, status.pointer, status.size(), bytesNeeded),
            ) != 0
            val error = if (queried) 0 else nativeCalls.lastError()
            onStage("service-identity-scm-status succeeded=$queried win32Error=$error")
            check(queried) { "Could not query installed network service status (Win32 error $error)" }
            status.read()
            return status
        }

        internal open fun queryBrokerCommand(service: Pointer?, onStage: (String) -> Unit): String {
            val requiredBytes = Memory(Integer.BYTES.toLong())
            nativeCalls.advapiInt("QueryServiceConfigW", arrayOf(service, Pointer.NULL, 0, requiredBytes))
            val configSize = requiredBytes.getInt(0)
            val sizeError = nativeCalls.lastError()
            onStage("service-identity-scm-config-size bytes=$configSize win32Error=$sizeError")
            check(configSize in 1..MAX_SERVICE_CONFIG_BYTES) {
                "Installed network service configuration size is invalid (Win32 error $sizeError)"
            }
            val configBuffer = Memory(configSize.toLong())
            val queried = nativeCalls.advapiInt(
                "QueryServiceConfigW", arrayOf(service, configBuffer, configSize, requiredBytes),
            ) != 0
            val error = if (queried) 0 else nativeCalls.lastError()
            onStage("service-identity-scm-config succeeded=$queried win32Error=$error")
            check(queried) { "Could not query installed network service configuration (Win32 error $error)" }
            return WindowsBrokerServiceConfig(configBuffer).also { it.read() }.binaryPath?.getWideString(0).orEmpty()
        }

        internal open fun expectedBrokerCommand(onStage: (String) -> Unit): String {
            val programFiles = programFilesPath()
            onStage("service-identity-program-files-present=${programFiles != null}")
            checkNotNull(programFiles) { "ProgramFiles is required for the Windows network service" }
            val expected = "$programFiles\\Ozero\\Ozero.exe".replace('/', '\\')
            return "\"$expected\" --windows-network-service"
        }

        internal open fun closeServiceHandle(handle: Pointer) {
            nativeCalls.advapiInt("CloseServiceHandle", arrayOf(handle))
        }

        private fun requireTrustedServiceIdentity(
            pipeServerPid: Int,
            status: WindowsBrokerServiceStatus,
            command: String,
            expectedCommand: String,
            onStage: (String) -> Unit,
        ) {
            val matches = isTrustedServiceIdentity(
                pipeServerPid,
                status.processId,
                status.currentState,
                command,
                expectedCommand,
            )
            onStage(
                "service-identity-scm-matches=$matches pipePid=$pipeServerPid servicePid=${status.processId} " +
                    "serviceRunning=${status.currentState == SERVICE_RUNNING}",
            )
            require(matches) { "Named-pipe server is not the running installed Ozero network service" }
        }
    }

    private class HandleInputStream(private val handle: Pointer, private val api: Api) : java.io.InputStream() {
        override fun read(): Int {
            val byte = ByteArray(1)
            return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 0xff
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val memory = Memory(length.toLong())
            val count = api.read(handle, memory, length)
            if (count == 0) return -1
            memory.read(0, buffer, offset, count)
            return count
        }
    }

    private class HandleOutputStream(private val handle: Pointer, private val api: Api) : java.io.OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()))
        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            var written = 0
            while (written < length) {
                val size = minOf(length - written, 16 * 1024)
                val memory = Memory(size.toLong())
                memory.write(0, buffer, offset + written, size)
                val count = api.write(handle, memory, size)
                check(count > 0) { "Windows network service pipe write made no progress" }
                written += count
            }
        }
    }
}

internal interface WindowsBrokerHandover {
    fun <T> run(consent: Boolean, onStage: (String) -> Unit, start: () -> T): T
}

private object WindowsSystemBrokerHandover : WindowsBrokerHandover {
    override fun <T> run(consent: Boolean, onStage: (String) -> Unit, start: () -> T): T =
        WindowsNativeVpnHandover.withHandover(consent, onStage, start)
}

private fun retireFailedPipe(connection: WindowsBrokerPipe, failure: Throwable) {
    if (connection is WindowsAbortableBrokerPipe) {
        runCatching(connection::abort).onFailure(failure::addSuppressed)
    }
    runCatching(connection::close).onFailure(failure::addSuppressed)
}

private fun retainedPacketStartCleanup(failure: Throwable): AutoCloseable? =
    (failure as? WindowsPacketStartFailure)?.retained

private fun rollbackPacketAfterNetworkFailure(
    packet: WindowsBrokerPacketLease?,
    failure: Throwable,
): AutoCloseable? {
    packet ?: return null
    repeat(2) {
        try {
            packet.close()
            return null
        } catch (cleanupFailure: Throwable) {
            failure.addSuppressed(cleanupFailure)
        }
    }
    return packet
}

private fun failPacketOpen(failure: Throwable, cleanup: AutoCloseable, cause: Throwable): Nothing {
    try {
        cleanup.close()
    } catch (cleanupFailure: Throwable) {
        failure.addSuppressed(cleanupFailure)
        throw WindowsPacketStartFailure(cleanup, failure)
    }
    throw cause
}

internal fun safePipeOpenStage(stage: String): String = when {
    stage == "wait-pipe-entered" -> "broker-pipe-wait-started"
    stage.startsWith("wait-pipe-returned ") -> stage.safeWin32Result("wait-pipe-returned", "broker-pipe-wait")
    stage == "create-pipe-handle-entered" -> "broker-pipe-handle-create-started"
    stage.startsWith("create-pipe-handle-returned ") ->
        stage.safeWin32Result("create-pipe-handle-returned", "broker-pipe-handle-create")
    stage == "service-identity-check-entered" -> "broker-service-identity-check-started"
    stage.startsWith("service-identity-pid ") ->
        stage.safeWin32Result("service-identity-pid", "broker-service-pid-query")
    stage.startsWith("service-identity-scm-open ") ->
        stage.safeWin32Result("service-identity-scm-open", "broker-scm-open")
    stage.startsWith("service-identity-scm-service-open ") ->
        stage.safeWin32Result("service-identity-scm-service-open", "broker-scm-service-open")
    stage.startsWith("service-identity-scm-status ") ->
        stage.safeWin32Result("service-identity-scm-status", "broker-scm-service-status")
    stage.startsWith("service-identity-scm-config-size ") -> stage.safeWin32Code("broker-scm-config-size")
    stage.startsWith("service-identity-scm-config ") ->
        stage.safeWin32Result("service-identity-scm-config", "broker-scm-config")
    stage == "service-identity-program-files-present=true" -> "broker-program-files-present"
    stage == "service-identity-program-files-present=false" -> "broker-program-files-missing"
    stage.startsWith("service-identity-scm-matches=true ") -> "broker-service-identity-matched"
    stage.startsWith("service-identity-scm-matches=false ") -> "broker-service-identity-rejected"
    stage == "service-identity-verified" -> "broker-service-identity-verified"
    else -> "broker-pipe-open-stage-unclassified"
}

private fun String.safeWin32Result(prefix: String, stageCode: String): String {
    val result = Regex("^${Regex.escape(prefix)} succeeded=(true|false) ").find(this)?.groupValues?.get(1)
        ?: return "$stageCode-result-unavailable"
    if (result == "true") return "$stageCode-succeeded"
    return safeWin32Code("$stageCode-failed")
}

private fun String.safeWin32Code(stageCode: String): String {
    val errorCode = Regex("win32Error=(\\d+)$").find(this)?.groupValues?.get(1)?.toLongOrNull()
    return if (errorCode != null && errorCode in 0..0xFFFF_FFFEL) {
        "$stageCode-win32-$errorCode"
    } else {
        "$stageCode-win32-unknown"
    }
}

private fun <T> withNativeHandover(
    enabled: Boolean,
    handover: WindowsBrokerHandover,
    consent: Boolean,
    egressOnly: Boolean,
    onStage: (String) -> Unit = {},
    start: () -> T,
): T = if (enabled && !egressOnly) {
    handover.run(consent, onStage, start)
} else {
    start()
}

internal interface WindowsBrokerPipe : AutoCloseable {
    fun exchange(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response

    fun exchangeAllowRejection(request: WindowsNetworkBrokerProtocol.Request): WindowsNetworkBrokerProtocol.Response =
        exchange(request)

    /** Returns false only after a well-formed, correlated broker response rejects Stop. */
    fun stop(request: WindowsNetworkBrokerProtocol.Request.Stop): Boolean = exchange(request).ok
}

internal interface WindowsNetworkBrokerTransport : WindowsBrokerPipe {
    fun exchange(request: WindowsNetworkBrokerProtocol.Request, onStage: (String) -> Unit):
        WindowsNetworkBrokerProtocol.Response
}

internal class DefinitiveWindowsBrokerStopRejection : Exception(null, null, false, false)

internal class BrokerPolicyAttachment(
    private val ownerLock: Any,
    private val detach: () -> Unit,
    private val onDetached: () -> Unit,
) : AutoCloseable {
    private var closed = false

    override fun close() {
        synchronized(ownerLock) {
            if (closed) return
            detach()
            onDetached()
            closed = true
        }
    }

    fun markClosed() {
        synchronized(ownerLock) {
            onDetached()
            closed = true
        }
    }
}
