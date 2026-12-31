package ru.ozero.desktop.engines.singbox

import ru.ozero.desktop.engines.gfvpn.ImportedXhttpXrayConfig
import ru.ozero.desktop.settings.DESKTOP_SUBSCRIPTION_SOCKS_PORT
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.singboxconfig.ConfigBuilder

internal class DesktopSingboxAutomaticTargetBuilder(
    private val wrapperIds: List<String>,
    private val wrapperKeys: Set<String>,
    private val wrappers: List<String>,
    private val budgets: LongArray,
    private val ipv6Enabled: Boolean,
) {
    fun build(nodes: List<DesktopSingboxCandidate>): Pair<List<DesktopSingboxAutomaticTarget>, Int> {
        val targets = mutableListOf<DesktopSingboxAutomaticTarget>()
        val native = mutableListOf<DesktopSubscriptionProfile>()
        val seenNative = mutableSetOf<String>()
        val seenXhttp = mutableSetOf<String>()
        var count = 0
        for ((_, profile) in nodes) {
            if (count >= budgets.lastIndex) break
            if (profile.importedXhttpJson == null) {
                native += profile
                continue
            }
            if (wrapperIds.isNotEmpty()) continue
            val key = xhttpKey(profile) ?: continue
            if (key in seenXhttp) continue
            val segment = nativeTarget(native, budgets.lastIndex - count, seenNative)
            native.clear()
            if (segment != null) {
                targets += segment.first
                count += segment.second
            }
            if (count >= budgets.lastIndex) break
            targets += DesktopSingboxAutomaticTarget.Xhttp(profile)
            seenXhttp += key
            count++
        }
        val segment = nativeTarget(native, budgets.lastIndex - count, seenNative)
        if (segment != null) {
            targets += segment.first
            count += segment.second
        }
        return targets to count
    }

    private fun nativeTarget(
        profiles: List<DesktopSubscriptionProfile>,
        remaining: Int,
        seen: MutableSet<String>,
    ): Pair<DesktopSingboxAutomaticTarget.Native, Int>? {
        if (profiles.isEmpty() || remaining <= 0) return null
        val candidates = boundedAutomaticCandidates(
            profiles, wrapperIds, wrapperKeys, wrappers.size, budgets, ipv6Enabled, seen, remaining,
        )
        if (candidates.isEmpty()) return null
        val json = ConfigBuilder.buildCachedAutoProxyConfig(
            candidates, wrappers, DESKTOP_SUBSCRIPTION_SOCKS_PORT, ipv6Enabled,
        )
        return DesktopSingboxAutomaticTarget.Native(SingboxDesktopProfile.parse(json)) to candidates.size
    }

    private fun xhttpKey(profile: DesktopSubscriptionProfile): String? = runCatching {
        require(profile.profileJson.isEmpty())
        val bean = checkNotNull(profile.importedXhttpBean())
        require(ipv6Enabled || ':' !in bean.serverAddress)
        ImportedXhttpXrayConfig.node(bean).key
    }.getOrNull()
}
