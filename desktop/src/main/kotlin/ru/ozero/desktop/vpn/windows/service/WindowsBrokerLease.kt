package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard

private const val VERIFY_TIMEOUT_MILLIS = 5_000L

internal sealed class WindowsBrokerLease(
    @Volatile private var connection: WindowsBrokerPipe,
    internal val leaseId: UUID,
    val warpEgressOnly: Boolean,
    private val reconnect: () -> WindowsBrokerPipe,
) : AutoCloseable {
    protected abstract fun isCurrent(): Boolean
    protected abstract fun unregister()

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

    fun attachRoutes(plan: RoutePlan): AutoCloseable {
        require(warpEgressOnly) { "A policy route cannot attach to this Windows service lease" }
        require(plan.warpTelegramRoutes.isNotEmpty()) {
            "Only a WARP policy route plan can attach to the active WARP egress lease"
        }
        return attachWarpPolicy(plan)
    }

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
                synchronized(this@WindowsBrokerLease) {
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
            val active = !closing && !verificationRevoked && connection === pipe && isCurrent()
            check(active) { "Windows network service lease is not active" }
        }
        val response = pipe.exchange(
            WindowsNetworkBrokerProtocol.Request.VerifyLease(UUID.randomUUID(), leaseId, kind),
        )
        val observed = checkNotNull(response.tunnelInterfaceName) { "Windows service lease identity is absent" }
        synchronized(this) {
            val leaseActive = !closing && !verificationRevoked && isCurrent()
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
        unregister()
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
        unregister()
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
