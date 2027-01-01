package ru.ozero.app.ui.splittunnel

import ru.ozero.shared.routing.RoutingConfigCodec
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupActionKind

data class AndroidRoutingPolicyState(
    val config: RoutingConfig? = null,
    val loaded: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
    val writeAttempt: Long = 0,
    val lastWrite: AndroidRoutingWriteResult? = null,
)

data class AndroidRoutingWriteResult(val attempt: Long, val error: String?)

/** An unreadable policy must never be replaced with defaults without an explicit reset. */
internal fun decodeRoutingPolicy(json: String?): AndroidRoutingPolicyState =
    try {
        AndroidRoutingPolicyState(
            config = json?.let(RoutingConfigCodec::fromJson) ?: RoutingConfig(),
            loaded = true,
        )
    } catch (_: Exception) {
        AndroidRoutingPolicyState(loaded = true, error = "Не удалось прочитать сохранённые правила.")
    }

private val androidPackageName = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*")

internal fun validateAndroidGroup(group: RoutingGroup, sdkInt: Int) {
    require(group.action.kind != RoutingGroupActionKind.ENGINE) { "Android does not support per-group engines" }
    require(group.sources.processPaths.isEmpty() && group.sources.userIds.isEmpty()) {
        "Desktop selectors are unsupported"
    }
    require(group.sources.processNames.all(androidPackageName::matches)) { "Invalid package name" }
    require(sdkInt >= 29 || group.sources.processNames.isEmpty()) { "Package routing requires Android 10" }
}
