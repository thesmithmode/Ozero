package ru.ozero.enginescore

import ru.ozero.enginescore.settings.HostsMode

sealed class EngineConfig {
    abstract val engineId: EngineId

    data class ByeDpi(
        val args: String = "-Kt,h -o1 -e97 -An -Ku -a1 -An",
        val socksPort: Int = 1080,
        val hostsMode: HostsMode = HostsMode.DISABLED,
        val hosts: List<String> = emptyList(),
    ) : EngineConfig() {
        override val engineId = EngineId.BYEDPI
    }

    data class Urnetwork(
        val jwtToken: String,
        val apiUrl: String = "https://api.urnetwork.com",
        val region: String? = null,
        val mode: String = "consumer",
        val socksPort: Int = 10810,
    ) : EngineConfig() {
        override val engineId = EngineId.URNETWORK
        override fun toString(): String =
            "Urnetwork(jwtToken=***, apiUrl=$apiUrl, region=$region, mode=$mode, socksPort=$socksPort)"
    }

    data object Warp : EngineConfig() {
        override val engineId = EngineId.WARP
    }

    data class WarpProxy(
        val socksPort: Int = 10811,
    ) : EngineConfig() {
        override val engineId = EngineId.WARP
    }

    data class MasterDns(
        val configToml: String,
        val resolvers: List<String>,
        val socksPort: Int = 18000,
    ) : EngineConfig() {
        override val engineId = EngineId.MASTERDNS
        override fun toString(): String =
            "MasterDns(configToml=***, resolvers=${resolvers.size} entries, socksPort=$socksPort)"
    }

    data class Singbox(
        val beanBlob: ByteArray,
        val protocolType: Int,
        val autoSelectBeanBlobs: List<ByteArray> = emptyList(),
        val autoSelectProfileIds: List<Long> = emptyList(),
        val chainBeanBlobs: List<ByteArray> = emptyList(),
        val chainProfileIds: List<Long> = emptyList(),
        val missingChainProfileIds: Set<Long> = emptySet(),
        val wireGuardConfig: WireGuardOutboundConfig? = null,
        val proxyMode: Boolean = false,
        val dnsServers: List<String> = DEFAULT_DNS_SERVERS,
        val ipv6Enabled: Boolean = false,
        val profileId: Long? = null,
        val routingConfigJson: String? = null,
    ) : EngineConfig() {
        override val engineId = EngineId.SINGBOX
        override fun toString(): String =
            "Singbox(protocol=$protocolType, blobSize=${beanBlob.size}, auto=${autoSelectBeanBlobs.size}" +
                ", chain=${chainBeanBlobs.size}" +
                "${if (wireGuardConfig != null) ", wg=$wireGuardConfig" else ""}, proxyMode=$proxyMode)"

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Singbox) return false
            return protocolType == other.protocolType &&
                profileId == other.profileId &&
                beanBlob.contentEquals(other.beanBlob) &&
                autoSelectBeanBlobs.size == other.autoSelectBeanBlobs.size &&
                autoSelectBeanBlobs.zip(other.autoSelectBeanBlobs).all { (a, b) -> a.contentEquals(b) } &&
                autoSelectProfileIds == other.autoSelectProfileIds &&
                chainBeanBlobs.size == other.chainBeanBlobs.size &&
                chainBeanBlobs.zip(other.chainBeanBlobs).all { (a, b) -> a.contentEquals(b) } &&
                chainProfileIds == other.chainProfileIds &&
                missingChainProfileIds == other.missingChainProfileIds &&
                wireGuardConfig == other.wireGuardConfig &&
                proxyMode == other.proxyMode &&
                dnsServers == other.dnsServers &&
                ipv6Enabled == other.ipv6Enabled &&
                routingConfigJson == other.routingConfigJson
        }

        override fun hashCode(): Int {
            var result = 31 * protocolType + beanBlob.contentHashCode()
            result = 31 * result + (profileId?.hashCode() ?: 0)
            for (blob in autoSelectBeanBlobs) result = 31 * result + blob.contentHashCode()
            result = 31 * result + autoSelectProfileIds.hashCode()
            for (blob in chainBeanBlobs) result = 31 * result + blob.contentHashCode()
            result = 31 * result + chainProfileIds.hashCode()
            result = 31 * result + missingChainProfileIds.hashCode()
            result = 31 * result + (wireGuardConfig?.hashCode() ?: 0)
            result = 31 * result + proxyMode.hashCode()
            result = 31 * result + dnsServers.hashCode()
            result = 31 * result + ipv6Enabled.hashCode()
            result = 31 * result + (routingConfigJson?.hashCode() ?: 0)
            return result
        }

        companion object {
            val DEFAULT_DNS_SERVERS: List<String> = listOf("9.9.9.9", "149.112.112.112")
        }
    }

    data class Opera(
        val region: String = "EU",
        val selection: String = "fastest",
        val proxyMode: Boolean = false,
        val ipv6Enabled: Boolean = false,
        val serverAddress: String? = null,
    ) : EngineConfig() {
        override val engineId = EngineId.OPERA
    }

    data class TelegramWss(val socksPort: Int = 10812, val tunnelMode: Boolean = true) : EngineConfig() {
        override val engineId = EngineId.TGWSS
    }

    data object GfVpn : EngineConfig() {
        override val engineId = EngineId.GFVPN
    }

    data class Masque(
        val profileJson: String,
        val transport: String,
        val ipv6Enabled: Boolean = false,
    ) : EngineConfig() {
        override val engineId = EngineId.MASQUE
        override fun toString(): String = "Masque(profile=***, transport=$transport, ipv6=$ipv6Enabled)"
    }

    data class Fptn(
        val token: String = "",
        val selectedServerName: String? = null,
        val bypassMethod: String = DEFAULT_BYPASS_METHOD,
        val sniDomain: String = DEFAULT_SNI_DOMAIN,
        val autoSelect: Boolean = true,
        val reconnectOnNetworkChange: Boolean = true,
        val reconnectOnIpChange: Boolean = false,
        val maxReconnectAttempts: Int = 5,
        val reconnectPauseSeconds: Int = 2,
        val resetServerOnDisconnect: Boolean = true,
    ) : EngineConfig() {
        override val engineId = EngineId.FPTN
        override fun toString(): String =
            "Fptn(token=***, server=$selectedServerName, method=$bypassMethod, sni=$sniDomain)"

        companion object {
            const val DEFAULT_BYPASS_METHOD: String = "SNI"
            const val DEFAULT_SNI_DOMAIN: String = "ads.x5.ru"
        }
    }
}
