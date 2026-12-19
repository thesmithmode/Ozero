package ru.ozero.desktop.vpn.linux

import org.json.JSONObject
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedStartRequest
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.forwarder.HevRuntimePlatform
import ru.ozero.desktop.vpn.forwarder.HevRuntimeResolver
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit

class LinuxHevPrivilegedProvider internal constructor(
    private val startLease: (String, JSONObject, Long) -> LinuxHelperSessionLease,
) : HevPrivilegedProvider {
    constructor() : this({ leaseId, request, timeout ->
        LinuxHelperSessionBroker.start(leaseId, request, timeout)
    })

    fun cancelPendingStart(): Boolean = runCatching {
        LinuxHelperSessionBroker.cancelPendingStartsAsync(setOf("hev"), CANCEL_TIMEOUT_MILLIS)
    }.getOrDefault(false)

    override fun start(request: HevPrivilegedStartRequest): HevProcessHandle {
        validateRequest(request)
        val leaseId = UUID.randomUUID().toString()
        var lease: LinuxHelperSessionLease? = null
        try {
            lease = startLease(
                leaseId,
                JSONObject(serializeRequest(request)),
                READY_TIMEOUT_SECONDS * 1_000,
            )
            if (lease.ready.ready != READY_LINE || lease.ready.pid != null) {
                lease.stop(LinuxHevPrivilegedProvider.CANCEL_TIMEOUT_MILLIS)
                throw IOException("Ozero Linux privilege helper returned an invalid readiness response")
            }
            if (lease.exitSignal.isDone) throw IOException("Ozero Linux privilege helper exited after readiness")
            return LinuxHevProcessHandle(lease)
        } catch (failure: Throwable) {
            lease?.let { activeLease ->
                runCatching { activeLease.stop(CANCEL_TIMEOUT_MILLIS) }
                    .onFailure(failure::addSuppressed)
            }
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while waiting for the Linux privilege helper", failure)
            }
            if (failure is IOException) throw failure
            throw IOException("Could not start the Linux HEV tunnel", failure)
        }
    }

    private fun validateRequest(request: HevPrivilegedStartRequest) {
        check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux HEV privileged provider can only run on Linux"
        }
        require(request.runtime.platform == HevRuntimePlatform.LINUX_X86_64)
        require(request.runtime == HevRuntimeResolver.current())
        require(request.runtime.wintunDllSha256 == null)
        require(request.proxyEndpoint.port in MIN_SOCKS_PORT..65_535)
        require(request.proxyEndpoint.host == "::1" || isLoopbackIpv4(request.proxyEndpoint.host)) {
            "Proxy endpoint must be a numeric loopback address"
        }
        require(isValidTunnelIpv4(request.tunnel.ipv4Address))
        require(request.tunnel.ipv6Address == null || isValidTunnelIpv6(request.tunnel.ipv6Address))
        require(request.socketMark == REQUIRED_FWMARK)
    }

    private fun serializeRequest(request: HevPrivilegedStartRequest): String =
        JSONObject()
            .put("version", PROTOCOL_VERSION)
            .put("mode", "hev")
            .put("runtimeVersion", request.runtime.version)
            .put("runtimePlatform", request.runtime.platform.name)
            .put("runtimeSha256", request.runtime.executableSha256)
            .put("socksHost", request.proxyEndpoint.host)
            .put("socksPort", request.proxyEndpoint.port)
            .put("interfaceName", request.tunnel.interfaceName)
            .put("ipv4Address", request.tunnel.ipv4Address)
            .put("ipv6Address", request.tunnel.ipv6Address ?: JSONObject.NULL)
            .put("mtu", request.tunnel.mtu)
            .put("udpMode", request.tunnel.udpMode.yamlValue)
            .put("fwmark", request.socketMark)
            .apply {
                request.socksCredentials?.let { credentials ->
                    put("socksUsername", credentials.username)
                    put("socksPassword", credentials.password)
                }
            }
            .toString()

    private fun isLoopbackIpv4(value: String): Boolean {
        val octets = parseIpv4(value) ?: return false
        return octets[0] == 127
    }

    private fun isValidTunnelIpv4(value: String): Boolean {
        val octets = parseIpv4(value) ?: return false
        return octets.any { it != 0 } && octets[0] != 127 && octets[0] !in 224..239
    }

    private fun parseIpv4(value: String): List<Int>? {
        val octets = value.split('.')
        if (octets.size != 4) return null
        val parsed = ArrayList<Int>(4)
        for (octet in octets) {
            if (!octet.matches(Regex("0|[1-9][0-9]{0,2}"))) return null
            val number = octet.toIntOrNull() ?: return null
            if (number !in 0..255) return null
            parsed.add(number)
        }
        return parsed
    }

    private fun isValidTunnelIpv6(value: String): Boolean {
        if (value.length > 45 ||
            '%' in value ||
            ':' !in value ||
            !value.all { it in "0123456789abcdefABCDEF:." }
        ) {
            return false
        }
        return runCatching {
            val address = InetAddress.getByName(value)
            address is Inet6Address &&
                !address.isAnyLocalAddress &&
                !address.isMulticastAddress &&
                !address.isLoopbackAddress
        }.getOrDefault(false)
    }

    private class LinuxHevProcessHandle(
        private val lease: LinuxHelperSessionLease,
    ) : HevProcessHandle {
        private var closed = false
        override val onExit: CompletionStage<Int> get() = lease.exitSignal

        override fun isAlive(): Boolean = !lease.exitSignal.isDone

        override fun awaitExit(timeoutMillis: Long): Boolean {
            require(timeoutMillis >= 0L)
            return try {
                lease.exitSignal.get(timeoutMillis, TimeUnit.MILLISECONDS)
                true
            } catch (_: java.util.concurrent.TimeoutException) {
                false
            } catch (_: java.util.concurrent.ExecutionException) {
                true
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted while waiting for the Linux HEV lease", interrupted)
            }
        }

        override fun exitCodeOrNull(): Int? = if (!lease.exitSignal.isDone ||
            lease.exitSignal.isCompletedExceptionally
        ) {
            null
        } else {
            lease.exitSignal.getNow(null)
        }

        @Synchronized
        override fun close() {
            if (closed) return
            try {
                lease.stop(LinuxHevPrivilegedProvider.CANCEL_TIMEOUT_MILLIS)
                closed = true
            } catch (failure: LinuxHelperBrokerException) {
                if (failure.cause is InterruptedException) Thread.currentThread().interrupt()
                throw IOException("Could not stop the Linux HEV helper lease", failure)
            }
        }
    }

    companion object {
        private const val PROTOCOL_VERSION = 1
        private const val READY_TIMEOUT_SECONDS = 60L
        private const val READY_LINE = "READY"
        private const val CANCEL_TIMEOUT_MILLIS = READY_TIMEOUT_SECONDS * 2_000
        private const val REQUIRED_FWMARK = 438
        private const val MIN_SOCKS_PORT = 1024
    }
}
