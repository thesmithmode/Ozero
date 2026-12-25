package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletionStage
import org.json.JSONObject
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease

/**
 * Runs the packaged sing-box through the Linux network helper.
 *
 * sing-box must bring up the policy TUN and create its Bridge TUN, rules and table, which
 * needs CAP_NET_ADMIN. The helper validates the generated policy and starts
 * /usr/libexec/ozero/sing-box as the caller with only that capability.
 */
internal class LinuxHelperPolicyTunProcess(
    private val stopLease: (String, Long) -> Unit = LinuxHelperSessionBroker::stop,
    private val restartLease: (String, Long) -> LinuxHelperSessionLease = LinuxHelperSessionBroker.restartClassifier,
    private val quiesceLease: (String, Long) -> Unit = LinuxHelperSessionBroker.quiesceClassifier,
    private val startLease: (String, JSONObject) -> LinuxHelperSessionLease = { leaseId, payload ->
        LinuxHelperSessionBroker.start(leaseId, payload, START_TIMEOUT_MILLIS)
    },
) : PolicyTunProcess {
    private val lock = Any()
    private var lease: LinuxHelperSessionLease? = null
    private var pendingLeaseId: String? = null
    private var failure: Exception? = null
    private var quiesceRequested = false

    override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State = synchronized(lock) {
        // An exited process still owns its helper lease and protected routes.
        // Do not overwrite that ownership before an explicit Stop retires it.
        if (lease != null) return@synchronized stateLocked()
        if (pendingLeaseId != null) return@synchronized stateLocked()
        failure = null
        quiesceRequested = false
        val payload = JSONObject()
            .put("version", PROTOCOL_VERSION)
            .put("mode", "singbox-run")
            .put("config", configJson)
        val leaseId = UUID.randomUUID().toString()
        pendingLeaseId = leaseId
        lease = try {
            startLease(leaseId, payload).also { pendingLeaseId = null }
        } catch (error: LinuxHelperBrokerException) {
            // A broker that demonstrably never ran owns no root lease. Do not
            // open another authentication dialog just to stop a nonexistent ID.
            if (error.helperDidNotRun) pendingLeaseId = null
            failure = error
            null
        } catch (error: Exception) {
            failure = error
            null
        }
        stateLocked()
    }

    override val supportsRetainedRestart: Boolean get() = true

    override fun restartRetained(): PolicyTunProcess.State = synchronized(lock) {
        val previous = lease ?: return@synchronized stateLocked()
        if (!previous.exitSignal.isDone || pendingLeaseId != null || quiesceRequested) return@synchronized stateLocked()
        failure = null
        try {
            lease = restartLease(previous.leaseId, START_TIMEOUT_MILLIS)
        } catch (error: Exception) {
            // Even a lost response does not establish that the old guard is gone.
            // Keep the same lease ID available for an explicit Stop.
            failure = error
        }
        stateLocked()
    }

    override val supportsRetainedQuiesce: Boolean get() = true

    override fun quiesceRetained(): Boolean = synchronized(lock) {
        val active = lease ?: return@synchronized pendingLeaseId == null
        quiesceRequested = true
        return@synchronized try {
            quiesceLease(active.leaseId, STOP_TIMEOUT_MILLIS)
            failure = null
            true
        } catch (error: Exception) {
            failure = error
            false
        }
    }

    override fun state(): PolicyTunProcess.State = synchronized(lock) { stateLocked() }

    override fun exitSignal(): CompletionStage<Int>? = synchronized(lock) { lease?.exitSignal }

    override fun stop(): PolicyTunProcess.State = synchronized(lock) {
        val active = lease
        val pending = pendingLeaseId
        if (active == null && pending == null) {
            failure = null
            quiesceRequested = false
            return@synchronized PolicyTunProcess.State.Stopped
        }
        return@synchronized try {
            if (active != null) {
                active.stop(STOP_TIMEOUT_MILLIS)
            } else {
                stopLease(requireNotNull(pending), STOP_TIMEOUT_MILLIS)
            }
            lease = null
            pendingLeaseId = null
            failure = null
            quiesceRequested = false
            PolicyTunProcess.State.Stopped
        } catch (error: Exception) {
            PolicyTunProcess.State.Failed("sing-box could not be stopped (${error.javaClass.simpleName}).")
        }
    }

    private fun stateLocked(): PolicyTunProcess.State {
        failure?.let {
            return PolicyTunProcess.State.Failed(
                "sing-box could not be started by the network helper (${it.message ?: it.javaClass.simpleName}).",
                it,
            )
        }
        val active = lease ?: return PolicyTunProcess.State.Stopped
        if (quiesceRequested) return PolicyTunProcess.State.Failed("sing-box classifier suspended after target loss.")
        if (active.exitSignal.isDone) {
            val code = runCatching { active.exitSignal.getNow(null) }.getOrNull()
            return PolicyTunProcess.State.Failed("sing-box exited (exit ${code ?: "unknown"}).")
        }
        return PolicyTunProcess.State.Running(active.ready.pid ?: 0L)
    }

    private companion object {
        const val PROTOCOL_VERSION = 1
        const val START_TIMEOUT_MILLIS = 60_000L
        const val STOP_TIMEOUT_MILLIS = 30_000L
    }
}
