package ru.ozero.enginesingbox

import kotlinx.coroutines.CancellationException
import ru.ozero.enginescore.EngineConfig

/** Platform adapter for resolving routing assets and applying policy before starting sing-box. */
fun interface SingboxRoutingAdapter {
    suspend fun apply(json: String, routingJson: String, ipv6Enabled: Boolean, proxyMode: Boolean): String
}

internal suspend fun SingboxRoutingAdapter?.applyPolicy(
    json: String,
    config: EngineConfig.Singbox,
    proxyMode: Boolean = false,
): String? {
    val policy = config.routingConfigJson ?: return json
    val adapter = this ?: return null
    return try {
        adapter.apply(json, policy, config.ipv6Enabled, proxyMode)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}
