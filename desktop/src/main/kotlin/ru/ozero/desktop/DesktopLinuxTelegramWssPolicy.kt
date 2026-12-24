package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import ru.ozero.desktop.engines.singbox.PolicyTunTarget
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.tgwss.TelegramWssRuntime
import ru.ozero.desktop.engines.warp.DesktopWarpEgressTarget
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopWarpProfileSlot
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

/** The Linux TGWSS session must own a full policy TUN and its scoped WARP fallback. */
internal fun DesktopAppState.startLinuxTelegramWssPolicy(
    slot: DesktopWarpProfileSlot,
    consentHandover: Boolean,
    cancellation: DesktopEngineSwitch.Cancellation?,
): CompletableFuture<DesktopEngineStartOutcome> {
    if (!System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
        return failedBeforeStart("Полный Telegram WSS fallback пока не реализован для этой платформы.")
    }
    val required = requiredPolicyEngineIds("tgwss")
    if (required.any { it in LINUX_NATIVE_POLICY_ENGINES }) {
        // A second native bridge would have to share the same WARP lease or
        // use coordinated grouped ownership. Do not open competing tunnels.
        return failedBeforeStart("Telegram WSS пока нельзя совмещать с другим нативным Bridge.")
    }
    val ipv6 = userPreferences.ipv6Enabled
    val additional = try {
        configuredProxyTargetFactories(required, setOf("tgwss"), ipv6, consentHandover)
    } catch (failure: Exception) {
        return failedBeforeStart(failure.message ?: "Правила требуют недоступный target.")
    }
    val owner = NativeAttemptOwner {
        check(telegramWssRuntime.stop().get(150, TimeUnit.SECONDS)) { "Telegram WSS cleanup is pending." }
    }
    val primary = PolicyTunTargetFactory("tgwss", owner) {
        val result = awaitNativeStart(
            telegramWssRuntime.start(slot.profile, slot.name, consentHandover, ipv6),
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
        )
    }
    return startPreparedDesktopTargets(cancellation, emptyList()) {
        policyRuntime.startTargets(
            targets = emptyList(),
            bypassLan = userPreferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
            targetFactories = listOf(primary) + additional,
            activeEngineId = "tgwss",
            consentHandover = consentHandover,
            ipv6Enabled = ipv6,
            dnsServerAddress = policyDnsServerAddress,
        )
    }
}

internal class LinuxTelegramWssPolicyTarget(
    override val port: Int,
    warpTarget: DesktopWarpEgressTarget,
    override val supportsIpv6: Boolean,
    private val owner: AutoCloseable,
    private val isAlive: () -> Boolean,
    private val exit: CompletionStage<*>,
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
