package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.RoutingCheckResult
import ru.ozero.desktop.vpn.routing.RoutingConfigInspector
import ru.ozero.desktop.vpn.routing.RoutingRuleSetFiles
import ru.ozero.desktop.vpn.routing.missingRemote
import ru.ozero.desktop.vpn.routing.RuleSetDomainMatcher
import ru.ozero.desktop.vpn.routing.RuleSetUpdateReport
import ru.ozero.desktop.vpn.routing.SingboxRuleSetDomainMatcher
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig

/**
 * «Проверить домен/процесс»: a value with a path separator, an `.exe` suffix or without a dot is a
 * process; anything else is a domain checked against groups and the rule-set files in use.
 */
internal class DesktopRoutingValueChecker(
    private val files: RoutingRuleSetFiles,
    private val withMatcher: ((RuleSetDomainMatcher) -> RoutingCheckResult) -> RoutingCheckResult,
) : DesktopRoutingChecker {
    override fun check(config: RoutingConfig, value: String): RoutingCheckResult {
        val trimmed = value.trim()
        return if (isProcess(trimmed)) {
            RoutingConfigInspector.checkProcess(config, trimmed)
        } else {
            withMatcher { matcher -> RoutingConfigInspector.checkDomain(config, trimmed, files, matcher) }
        }
    }

    companion object {
        fun isProcess(value: String): Boolean {
            val trimmed = value.trim()
            if ('/' in trimmed || '\\' in trimmed || trimmed.endsWith(".exe", ignoreCase = true)) return true
            // IPv6 literals are invalid domain probes and must not be treated as process names.
            if (trimmed.count { it == ':' } >= 2) return false
            return '.' !in trimmed
        }

        /** Production checker: rule-set lookups run the bundled sing-box (`rule-set match`). */
        fun bundled(files: RoutingRuleSetFiles) = DesktopRoutingValueChecker(files) { block ->
            BundledSingboxRuntime.extract().use { runtime ->
                block(SingboxRuleSetDomainMatcher(runtime.executable, runtime.runtimeDirectory))
            }
        }
    }
}

/** Daily rule-set refresh: downloads when the last successful update is older than a day. */
internal object DesktopRuleSetScheduler {
    const val CHECK_INTERVAL_MILLIS = 60L * 60 * 1000

    fun runIfDue(store: DesktopRuleSetStore, config: () -> RoutingConfig?): RuleSetUpdateReport? {
        if (!store.isUpdateDue()) return null
        return config()?.let(store::update)
    }

    fun runMissing(
        store: DesktopRuleSetStore,
        config: RoutingConfig,
        attempted: MutableSet<RemoteRuleSet>,
    ): RuleSetUpdateReport? {
        val missing = store.missingRemote(config).filterNot { it in attempted }
        if (missing.isEmpty()) return null
        attempted.addAll(missing)
        return store.updateMissingRemote(missing)
    }
}

private fun refreshRuleSets(
    store: DesktopRuleSetStore,
    config: () -> RoutingConfig?,
    scheduled: Boolean,
    attempted: MutableSet<RemoteRuleSet>,
) {
    runCatching {
        val current = config() ?: return@runCatching
        val full = scheduled && DesktopRuleSetScheduler.runIfDue(store) { current } != null
        if (full) {
            attempted.addAll(store.missingRemote(current))
        } else {
            DesktopRuleSetScheduler.runMissing(store, current, attempted)
        }
    }
}

/** Checks hourly while the app runs; failures keep the previous lists and are retried next hour. */
@Composable
internal fun DesktopRuleSetAutoUpdate(
    store: DesktopRuleSetStore,
    policyStore: DesktopRoutingPolicyStore,
    config: () -> RoutingConfig?,
) {
    LaunchedEffect(store, policyStore) {
        val signals = Channel<Boolean>(Channel.UNLIMITED)
        launch {
            while (true) {
                signals.send(true)
                delay(DesktopRuleSetScheduler.CHECK_INTERVAL_MILLIS)
            }
        }
        launch { policyStore.revision.drop(1).collect { signals.send(false) } }
        val attempted = mutableSetOf<RemoteRuleSet>()
        for (scheduled in signals) {
            if (scheduled) attempted.clear()
            withContext(Dispatchers.IO) {
                refreshRuleSets(store, config, scheduled, attempted)
            }
        }
    }
}
