package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletionStage
import org.json.JSONObject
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
    private val startLease: (String, JSONObject) -> LinuxHelperSessionLease = { leaseId, payload ->
        LinuxHelperSessionBroker.start(leaseId, payload, START_TIMEOUT_MILLIS)
    },
) : PolicyTunProcess {
    private val lock = Any()
    private var lease: LinuxHelperSessionLease? = null
    private var failure: String? = null

    override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State = synchronized(lock) {
        lease?.let { if (!it.exitSignal.isDone) return@synchronized stateLocked() }
        failure = null
        val payload = JSONObject()
            .put("version", PROTOCOL_VERSION)
            .put("mode", "singbox-run")
            .put("config", configJson)
        lease = try {
            startLease(UUID.randomUUID().toString(), payload)
        } catch (error: Exception) {
            failure =
                "sing-box could not be started by the network helper (${error.message ?: error.javaClass.simpleName})."
            null
        }
        stateLocked()
    }

    override fun state(): PolicyTunProcess.State = synchronized(lock) { stateLocked() }

    override fun exitSignal(): CompletionStage<Int>? = synchronized(lock) { lease?.exitSignal }

    override fun stop(): PolicyTunProcess.State = synchronized(lock) {
        val active = lease ?: return@synchronized stateLocked()
        return@synchronized try {
            active.stop(STOP_TIMEOUT_MILLIS)
            lease = null
            failure = null
            PolicyTunProcess.State.Stopped
        } catch (error: Exception) {
            PolicyTunProcess.State.Failed("sing-box could not be stopped (${error.javaClass.simpleName}).")
        }
    }

    private fun stateLocked(): PolicyTunProcess.State {
        failure?.let { return PolicyTunProcess.State.Failed(it) }
        val active = lease ?: return PolicyTunProcess.State.Stopped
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
