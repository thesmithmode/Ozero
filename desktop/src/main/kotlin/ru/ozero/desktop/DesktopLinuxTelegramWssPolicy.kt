package ru.ozero.desktop

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import ru.ozero.desktop.engines.singbox.PolicyTunTarget
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.singbox.PolicyTunTargetBridge
import ru.ozero.desktop.engines.tgwss.TelegramWssRuntime
import ru.ozero.desktop.engines.warp.DesktopWarpEgressTarget
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.routing.LinuxRouteHandoverIdentity

/** The Linux TGWSS session must own a full policy TUN and its scoped WARP fallback. */
internal fun DesktopAppState.startLinuxTelegramWssPolicy(
    slot: DesktopWarpProfileSlot?,
    consentHandover: Boolean,
    cancellation: DesktopEngineSwitch.Cancellation?,
    activeEngineId: String = "tgwss",
    handoverIdentity: LinuxRouteHandoverIdentity? = null,
): CompletableFuture<DesktopEngineStartOutcome> {
    val ipv6 = userPreferences.ipv6Enabled
    val factories = try {
        configuredLinuxTelegramPolicyFactories(requiredPolicyEngineIds(activeEngineId), slot, ipv6, consentHandover)
    } catch (failure: Exception) {
        return failedBeforeStart(failure.message ?: "Правила требуют недоступный target.")
    }
    return startPreparedDesktopTargets(cancellation, emptyList()) {
        policyRuntime.startTargets(
            targets = emptyList(),
            bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
            targetFactories = factories,
            activeEngineId = activeEngineId,
            consentHandover = consentHandover,
            handoverIdentity = handoverIdentity,
            ipv6Enabled = ipv6,
            dnsServerAddress = policyDnsServerAddress,
        )
    }
}

/** Plan both primary and secondary TGWSS before admitting any native runtime. */
internal fun DesktopAppState.configuredLinuxTelegramPolicyFactories(
    required: Set<String>,
    warpSlot: DesktopWarpProfileSlot?,
    ipv6: Boolean,
    consentHandover: Boolean,
): List<PolicyTunTargetFactory> {
    require("tgwss" in required)
    // This gate protects routes saved on another platform as well as the main
    // connection selector. Do not provision even a primary engine on rejection.
    require(
        System.getProperty("os.name").startsWith("Linux", ignoreCase = true) &&
            DESKTOP_TGWSS_RELEASE_READY
    ) {
        DesktopStrings.get("desktop_tg_unavailable", DesktopStrings.resolveTag(userPreferences.languageTag))
    }
    val slot = checkNotNull(warpSlot) { "Импортируйте профиль WARP перед подключением." }
    check(warpRuntimeSupport.canConnect) { warpRuntimeSupport.connectionUnavailableReason }
    val group = if (required.any { it in LINUX_NATIVE_POLICY_ENGINES }) UUID.randomUUID().toString() else null
    // TGWSS owns its WARP parent exactly once. A grouped native policy uses
    // a Bridge alias even if no rule explicitly chooses WARP itself.
    val prepared = if (group == null) setOf("tgwss") else setOf("tgwss", "warp")
    val additional = configuredProxyTargetFactories(required, prepared, ipv6, consentHandover, slot, group)
    return orderLinuxTelegramPolicyFactories(
        telegramPolicyFactory(slot, consentHandover, ipv6, group),
        group?.let { telegramWarpAliasFactory(it) },
        additional,
    )
}

private fun DesktopAppState.telegramPolicyFactory(
    slot: DesktopWarpProfileSlot,
    consentHandover: Boolean,
    ipv6: Boolean,
    group: String?,
): PolicyTunTargetFactory {
    val owner = NativeAttemptOwner {
        check(telegramWssRuntime.stop().get(150, TimeUnit.SECONDS)) { "Telegram WSS cleanup is pending." }
    }
    return PolicyTunTargetFactory("tgwss", owner) {
        val result = awaitNativeStart(
            telegramWssRuntime.start(slot.profile, slot.name, consentHandover, ipv6, group),
            telegramWssRuntime::cancelStart,
        ) { outcome ->
            if (outcome == TelegramWssRuntime.Result.Active ||
                outcome is TelegramWssRuntime.Result.Failed &&
                !outcome.cleanupComplete
            ) {
                owner.claim()
            }
        }
        check(result == TelegramWssRuntime.Result.Active) { "Telegram WSS or its scoped WARP fallback failed." }
        val target = checkNotNull(warpConnection.egressTarget())
        LinuxTelegramWssPolicyTarget(
            checkNotNull(telegramWssRuntime.listenPort), target,
            ipv6 && warpConnection.fullLinuxFallbackIpv6Available(), owner,
            isAlive = { telegramWssRuntime.state == TelegramWssRuntime.State.ACTIVE },
            exit = telegramWssRuntime.exitSignal(),
            policyGroupId = group,
        )
    }
}

private fun DesktopAppState.telegramWarpAliasFactory(group: String): PolicyTunTargetFactory =
    PolicyTunTargetFactory("warp") {
        PolicyTunTargetBridge.fromWarp(
            "warp", checkNotNull(warpConnection.egressTarget()), AutoCloseable {},
            isAlive = { telegramWssRuntime.state == TelegramWssRuntime.State.ACTIVE },
            exitSignal = telegramWssRuntime.exitSignal(), policyGroupId = group,
        )
    }

/** All native parents must be admitted before TGWSS creates its child relay. */
internal fun orderLinuxTelegramPolicyFactories(
    primary: PolicyTunTargetFactory,
    warpAlias: PolicyTunTargetFactory?,
    additional: List<PolicyTunTargetFactory>,
): List<PolicyTunTargetFactory> = if (warpAlias == null) {
    listOf(primary) + additional
} else {
    val (native, proxies) = additional.partition { it.engineId in LINUX_NATIVE_POLICY_ENGINES }
    native + listOf(primary, warpAlias) + proxies
}

internal class LinuxTelegramWssPolicyTarget(
    override val port: Int,
    warpTarget: DesktopWarpEgressTarget,
    override val supportsIpv6: Boolean,
    private val owner: AutoCloseable,
    private val isAlive: () -> Boolean,
    private val exit: CompletionStage<*>,
    override val policyGroupId: String? = null,
) : PolicyTunTarget {
    override val engineId: String = "tgwss"
    override val upstreamHosts: List<String> = warpTarget.upstreamHosts
    override val isBridge: Boolean = false
    override val interfaceName: String? = null
    override val host: String = "127.0.0.1"
    override val parentHelperLeaseId: String = checkNotNull(warpTarget.parentHelperLeaseId)
    override val startsAfterProtectedRoutes: Boolean = false

    init {
        require(port in 1..65535)
    }

    override fun outboundJson(): JSONObject = JSONObject()
        .put("type", "socks").put("tag", "engine").put("server", host).put("server_port", port)

    override fun startAfterProtectedRoutes(bypassRoutes: Collection<String>) = Unit
    override fun exitSignal(): CompletionStage<*> = exit
    override fun isExited(): Boolean = !isAlive()
    override fun close() = owner.close()
}
