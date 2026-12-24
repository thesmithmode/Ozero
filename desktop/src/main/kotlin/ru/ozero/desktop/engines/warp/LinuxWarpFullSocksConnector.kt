package ru.ozero.desktop.engines.warp

import java.net.InetAddress
import java.net.InetSocketAddress
import ru.ozero.desktop.vpn.linux.LinuxTelegramUnderlayRelay
import ru.ozero.desktop.vpn.routing.DnsOverHttpsUpstreamResolver

internal class LinuxWarpFullSocksConnector(
    private val session: LinuxTelegramUnderlayRelay.Session,
    ipv6Enabled: Boolean,
) : WarpTargetSocketConnector {
    constructor(parentLeaseId: String, interfaceName: String, ipv6Enabled: Boolean) : this(
        LinuxTelegramUnderlayRelay().startWarpFullEgress(parentLeaseId, interfaceName, ipv6Enabled),
        ipv6Enabled,
    )

    override val supportsFullFallback: Boolean = true
    private val resolverTransport = try {
        DnsOverHttpsUpstreamResolver(
            socketFactory = session.fullWarpDnsSocketFactory(),
            ipv4Only = !ipv6Enabled,
        )
    } catch (failure: Throwable) {
        runCatching(session::close).onFailure(failure::addSuppressed)
        throw failure
    }

    private val resolver = resolverTransport.asOkHttpDns(ipv6Enabled = ipv6Enabled)

    override fun resolveHostnameOverWarp(host: String): Array<InetAddress> = resolver.lookup(host).toTypedArray()

    override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection =
        WarpTargetSocketConnection(target, session.connectFullWarpTarget(target, timeoutMillis))

    override fun openUdpAssociation(): WarpScopedDatagramAssociation = session.openFullWarpUdpAssociation()

    override fun close() {
        try {
            resolverTransport.close()
        } finally {
            session.close()
        }
    }
}
