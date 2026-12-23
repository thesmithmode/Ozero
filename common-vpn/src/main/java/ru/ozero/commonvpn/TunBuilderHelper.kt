package ru.ozero.commonvpn

import android.net.VpnService
import android.os.Build
import ru.ozero.commondns.PublicDnsServers
import ru.ozero.commonvpn.split.SplitTunnelConfig
import ru.ozero.commonvpn.split.TunBuilderConfigurator
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.TunSpec

/**
 * Строит VpnService.Builder под две архитектурно разные категории движков:
 *
 * 1. `applyEngineTunSpec` — full-IP-stack engines (WARP, URnetwork) с killswitch invariant.
 *    Используют lockdown через setUnderlyingNetworks(null) — необходимо для WiFi↔Mobile
 *    транзиций (P37 incident: без lockdown TUN теряет route).
 *
 * 2. `buildTunBuilder` — local SOCKS5 proxy engines (ByeDPI) с upstream parity.
 *    НЕ применяют lockdown — upstream ByeByeDPI 1.7.5 не вызывает setUnderlyingNetworks,
 *    и наш opt-in вызов ломает QUIC/UDP routing (см. 2026-05-20 investigation,
 *    `byedpi-vpn-pipeline-upstream-divergence` concept article).
 *
 * Per-engine override через `applyUnderlying` parameter в applyLockdown.
 */
class TunBuilderHelper(
    private val service: VpnService,
    private val builderFactory: () -> VpnService.Builder = { service.Builder() },
) {

    fun applyEngineTunSpec(spec: TunSpec, ipv6Enabled: Boolean): VpnService.Builder {
        // Android implicitly allows a family when an address or route is added.
        require(':' !in spec.ipv4Address) { "IPv6 address in IPv4 interface configuration" }
        require(spec.routeCidrsV4.none { ':' in it }) { "IPv6 route in IPv4 configuration" }
        val ipv6Address = spec.ipv6Address?.takeIf { ipv6Enabled && spec.allowFamilyV6 }
        val useIpv6 = ipv6Address != null
        val builder = builderFactory()
            .setSession(spec.sessionName)
            .setMtu(spec.mtu)
            .setBlocking(spec.blocking)
            .addAddress(spec.ipv4Address, spec.ipv4PrefixLength)
        applyLockdown(builder, "applyEngineTunSpec", applyUnderlying = true)
        val dnsServers = spec.dnsServers.ifEmpty { TUN_DNS_SERVERS }
            .filter { dns -> useIpv6 || ':' !in dns }
        // Android uses the underlying network DNS when no VPN DNS was added.
        // Abort construction if every configured server was rejected.
        var addedDns = 0
        dnsServers.forEach { dns ->
            try {
                builder.addDnsServer(dns)
                addedDns++
            } catch (_: IllegalArgumentException) {
                PersistentLoggers.warn(TAG, "Engine DNS rejected")
            }
        }
        check(addedDns > 0) { "No VPN DNS server could be configured" }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { builder.setMetered(false) }
        }
        if (spec.routeAllV4) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && spec.excludeRfc1918) {
                builder.addRoute("0.0.0.0", 0)
                runCatching {
                    builder.excludeRoute(
                        android.net.IpPrefix(java.net.InetAddress.getByName("10.0.0.0"), 8),
                    )
                    builder.excludeRoute(
                        android.net.IpPrefix(java.net.InetAddress.getByName("172.16.0.0"), 12),
                    )
                    builder.excludeRoute(
                        android.net.IpPrefix(java.net.InetAddress.getByName("192.168.0.0"), 16),
                    )
                }.onFailure { PersistentLoggers.warn(TAG, "excludeRoute RFC1918 failed: ${it.message}") }
            } else {
                builder.addRoute("0.0.0.0", 0)
            }
        } else {
            addCidrRoutes(builder, spec.routeCidrsV4, "v4")
        }
        if (ipv6Address != null) {
            builder.addAddress(ipv6Address, spec.ipv6PrefixLength)
            if (spec.routeAllV6) {
                builder.addRoute("::", 0)
            } else {
                addCidrRoutes(builder, spec.routeCidrsV6, "v6")
            }
        }
        return builder
    }

    fun buildTunBuilder(
        splitConfig: SplitTunnelConfig = SplitTunnelConfig(),
        ipv6Enabled: Boolean = false,
        customDnsServers: List<String> = emptyList(),
        applyUnderlying: Boolean = false,
    ): VpnService.Builder {
        val builder = builderFactory()
            .addAddress(TUN_ADDRESS, TUN_PREFIX_LENGTH)
            .setSession(SESSION_NAME)
        applyLockdown(builder, "buildTunBuilder", applyUnderlying = applyUnderlying)
        if (ipv6Enabled) {
            builder.addAddress(TUN_ADDRESS_V6, TUN_PREFIX_LENGTH_V6)
            builder.addRoute("::", 0)
        }
        // Ровно один DNS — паритет с upstream ByeByeDPI.
        // Множественные DNS дублируют lookup через TUN и тормозят resolve.
        val dns = customDnsServers.firstOrNull { ipv6Enabled || ':' !in it } ?: TUN_DNS_SERVERS.first()
        // A missing VPN DNS configuration falls back to the underlying network.
        builder.addDnsServer(dns)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { builder.setMetered(false) }
        }
        TunBuilderConfigurator(service.packageName).apply(builder, splitConfig, excludeSelf = true)
        return builder
    }

    /**
     * Per-engine lockdown через setUnderlyingNetworks(null).
     *
     * applyUnderlying=true (WARP/URnetwork): killswitch invariant. Без вызова при
     * WiFi→Mobile транзиции Android освобождает старый underlying network → TUN теряет
     * route → lockdown breaks. P37 incident зафиксирован sentinel'ом.
     *
     * applyUnderlying=false (ByeDPI): upstream ByeByeDPI 1.7.5 parity. Вызов с null
     * ломает QUIC routing — outgoing UDP socket в byedpi process теряет authoritative
     * underlying network → kernel routes UDP packets через wrong interface → QUIC
     * handshake fail на ~10-15с после connect (YouTube fallback). TCP менее affected
     * (kernel cache route per-socket). Reasoning: `byedpi-vpn-pipeline-upstream-divergence`.
     */
    private fun applyLockdown(builder: VpnService.Builder, callerTag: String, applyUnderlying: Boolean) {
        if (!applyUnderlying) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) return
        runCatching { builder.setUnderlyingNetworks(null) }
            .onFailure { t ->
                PersistentLoggers.warn(
                    TAG,
                    "$callerTag: setUnderlyingNetworks(null) failed: ${t.message}",
                )
            }
    }

    private fun addCidrRoutes(builder: VpnService.Builder, cidrs: List<String>, familyTag: String) {
        cidrs.forEach { cidr ->
            val address = cidr.substringBefore('/').trim()
            val prefix = cidr.substringAfter('/', missingDelimiterValue = "").trim().toIntOrNull()
            require(address.isNotBlank() && prefix != null) { "Invalid required $familyTag route" }
            builder.addRoute(address, prefix)
        }
    }

    @Suppress("UnusedPrivateMember")
    private fun blackholeIpv6(builder: VpnService.Builder, callerTag: String) {
        runCatching {
            builder.addAddress(TUN_ADDRESS_V6, TUN_PREFIX_LENGTH_V6)
            builder.addRoute("::", 0)
        }.onFailure {
            PersistentLoggers.warn(TAG, "$callerTag: blackhole IPv6 failed: ${it.message}")
        }
    }

    companion object {
        const val TUN_ADDRESS = "10.10.10.10"
        const val TUN_PREFIX_LENGTH = 32
        const val TUN_ADDRESS_V6 = "fd00::1"
        const val TUN_PREFIX_LENGTH_V6 = 128
        val TUN_DNS_SERVERS: List<String> = PublicDnsServers.IPV4
        private const val SESSION_NAME = "Ozero"
        private const val TAG = "TunBuilderHelper"
    }
}
