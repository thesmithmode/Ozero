package ru.ozero.desktop.engines.singbox

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CompletionStage
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnel
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.forwarder.HevSocksUdpMode
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.windows.WindowsHevPrivilegedProvider
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient

/** Bridges the unelevated policy classifier to the service-owned Windows packet tunnel. */
internal interface WindowsPolicyTunBridge {
    fun prepareDirect(config: SingboxPolicyTunConfig, process: PolicyTunProcess) = Unit
    fun registerClassifier(processPid: Long) = Unit
    fun closeDirectTransport() = Unit
    fun releaseDirect() = Unit
    val hasPendingDirect: Boolean get() = false
    val directEvidence: Pair<Int, Int>? get() = null
    fun singboxConfig(config: SingboxPolicyTunConfig): String
    fun isReady(processPid: Long): Boolean
    fun activate(
        config: SingboxPolicyTunConfig,
        routePlan: RoutePlan,
        processExit: CompletionStage<Int>?,
    ): ResolvedPolicyTunRouteLease
}

internal class WindowsPolicyHevBridge(
    private val provider: HevPrivilegedProvider = WindowsHevPrivilegedProvider(),
    private val port: Int = reserveLoopbackPort(),
    private val credentials: SocksCredentials = newCredentials(),
    private val ownsConnectedSocket: (Socket, Long) -> Boolean = WindowsPolicySocksSocketOwnership::isOwned,
    private val captureLeaseVerifier: (String) -> (() -> String) =
        WindowsNetworkBrokerClient.shared::captureHevLeaseVerifier,
) : WindowsPolicyTunBridge {
    private var direct: WindowsPolicyDirectSession? = null

    override val hasPendingDirect: Boolean get() = direct != null
    override val directEvidence: Pair<Int, Int>? get() = direct?.evidence

    override fun prepareDirect(config: SingboxPolicyTunConfig, process: PolicyTunProcess) {
        if (!config.requiresWindowsDirect) return
        check(direct == null) { "A Direct classifier session is already owned" }
        val selectable = process as? WindowsSelectablePolicyProcess
            ?: throw IllegalStateException("Protected Windows classifier selection is unavailable")
        val session = WindowsPolicyDirectSession(selectable)
        direct = session
        session.prepare()
    }

    override fun registerClassifier(processPid: Long) {
        direct?.register(processPid)
    }

    override fun closeDirectTransport() {
        direct?.closeTransport()
    }

    override fun releaseDirect() {
        direct?.release()
        direct = null
    }

    override fun singboxConfig(config: SingboxPolicyTunConfig): String =
        config.windowsHevSourceJson(port, credentials, direct?.endpoint)

    override fun isReady(processPid: Long): Boolean = runCatching {
        require(processPid > 0)
        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), CONNECT_TIMEOUT_MILLIS)
            socket.soTimeout = CONNECT_TIMEOUT_MILLIS
            if (!ownsConnectedSocket(socket, processPid)) return false
            authenticateSingboxSocks(socket)
        }
    }.getOrDefault(false)

    private fun authenticateSingboxSocks(socket: Socket): Boolean {
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        output.write(byteArrayOf(SOCKS_VERSION.toByte(), 1, USERNAME_PASSWORD_METHOD.toByte()))
        output.flush()
        if (input.readUnsignedByte() != SOCKS_VERSION || input.readUnsignedByte() != USERNAME_PASSWORD_METHOD) {
            return false
        }
        val username = SOCKS_USERNAME.toByteArray(Charsets.UTF_8)
        val password = credentials.password.toByteArray(Charsets.UTF_8)
        return try {
            output.writeByte(AUTH_VERSION)
            output.writeByte(username.size)
            output.write(username)
            output.writeByte(password.size)
            output.write(password)
            output.flush()
            input.readUnsignedByte() == AUTH_VERSION && input.readUnsignedByte() == AUTH_SUCCESS
        } finally {
            password.fill(0)
        }
    }

    override fun activate(
        config: SingboxPolicyTunConfig,
        routePlan: RoutePlan,
        processExit: CompletionStage<Int>?,
    ): ResolvedPolicyTunRouteLease {
        val tunnelConfig = HevSocksTunnelConfig(
            interfaceName = config.interfaceName,
            mtu = config.mtu,
            ipv4Address = config.addresses.first { ':' !in it }.substringBefore('/'),
            ipv6Address = config.addresses.firstOrNull { ':' in it }?.substringBefore('/'),
            udpMode = HevSocksUdpMode.UDP,
            startupGraceMillis = STARTUP_GRACE_MILLIS,
        )
        val session = ProxyEngineSession(
            host = "127.0.0.1",
            port = port,
            onExit = processExit,
            socksCredentials = credentials,
            // The runner owns sing-box and stops it before releasing the tunnel.
            closeAction = {},
        )
        val tunnel = HevSocksTunnel.start(session, provider, tunnelConfig, routePlan)
        return try {
            val verify = captureLeaseVerifier(config.interfaceName)
            direct?.activate()
            ResolvedPolicyTunRouteLease(tunnel, routePlan.bypassRoutes, tunnel.processExit, verify)
        } catch (failure: Throwable) {
            try {
                tunnel.close()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
                throw RouteConfigurationException("Windows HEV lease cleanup is incomplete", failure, tunnel)
            }
            throw failure
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MILLIS = 100
        const val STARTUP_GRACE_MILLIS = 250L
        const val SOCKS_USERNAME = "ozero-policy"
        const val SOCKS_VERSION = 5
        const val USERNAME_PASSWORD_METHOD = 2
        const val AUTH_VERSION = 1
        const val AUTH_SUCCESS = 0

        fun reserveLoopbackPort(): Int = ServerSocket().use { server ->
            server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            server.localPort
        }

        fun newCredentials(): SocksCredentials {
            val random = ByteArray(24)
            SecureRandom().nextBytes(random)
            val value = Base64.getUrlEncoder().withoutPadding().encodeToString(random)
            random.fill(0)
            return SocksCredentials(SOCKS_USERNAME, value)
        }
    }
}
