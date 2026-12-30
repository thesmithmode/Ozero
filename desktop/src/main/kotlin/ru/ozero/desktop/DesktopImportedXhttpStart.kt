package ru.ozero.desktop

import java.util.concurrent.CompletableFuture
import ru.ozero.desktop.engines.gfvpn.GfVpnIpv4Endpoints
import ru.ozero.desktop.engines.gfvpn.GfVpnRuntimeKind
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.ImportedXhttpXrayConfig
import ru.ozero.desktop.engines.singbox.ImportedXhttpDesktopEngine
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopSplitTunnelMode
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.singboxfmt.VLESSBean

internal fun validateImportedXhttpPreflight(bean: VLESSBean, runtime: GfVpnV2Runtime) {
    check(runtime.hasRuntime(GfVpnRuntimeKind.XRAY)) { importedXhttpStartupFailure() }
    ImportedXhttpXrayConfig.build(bean, 1, SocksCredentials("preflight", "preflight"))
}

internal fun importedXhttpStartupFailure(): String = DesktopStrings.getExact("desktop_start_failed", "ru")

internal fun DesktopAppState.startSelectedImportedXhttp(
    consentHandover: Boolean,
    handoverRoute: DesktopVpnRouteOwner?,
    cancellation: DesktopEngineSwitch.Cancellation?,
): CompletableFuture<DesktopEngineStartOutcome> {
    val selected = selectedImportedXhttpRecord ?: return failedBeforeStart(importedXhttpStartupFailure())
    val bean = runCatching { checkNotNull(selectedImportedXhttp()) }.getOrElse {
        return failedBeforeStart(it.publicStartupReason(importedXhttpStartupFailure()))
    }
    return startImportedXhttp(bean, consentHandover, handoverRoute, cancellation) {
        selectedImportedXhttpRecord == selected
    }
}

internal fun DesktopAppState.startImportedXhttp(
    bean: VLESSBean,
    consentHandover: Boolean,
    handoverRoute: DesktopVpnRouteOwner?,
    cancellation: DesktopEngineSwitch.Cancellation?,
    verifyRunningSession: Boolean = false,
    selectionCurrent: () -> Boolean,
): CompletableFuture<DesktopEngineStartOutcome> {
    val preferences = userPreferences
    val attempt = cancellation ?: DesktopEngineSwitch.Cancellation(DesktopEngineOption.SINGBOX.name)
    return prepareGfVpnStart(
        attempt = attempt,
        prepare = {
            runCatching {
                val hosts = GfVpnIpv4Endpoints(ipv6Enabled = preferences.ipv6Enabled)
                    .resolve(listOf(bean.serverAddress))[bean.serverAddress].orEmpty()
                require(hosts.isNotEmpty()) { importedXhttpStartupFailure() }
                hosts
            }
        },
        start = start@{ hosts ->
            if (desktopBackupRestoring || userPreferences != preferences || !selectionCurrent()) {
                return@start CompletableFuture.completedFuture(
                    DesktopEngineStartOutcome.Failed(
                        true, DesktopStrings.getExact("desktop_start_session_changed", "ru"),
                        reason = DesktopEngineStartOutcome.FailureReason.INPUT_CHANGED,
                    ),
                )
            }
            val engine = runCatching {
                ImportedXhttpDesktopEngine.create(
                    GfVpnV2Runtime.bundled(), bean, hosts, preferences.ipv6Enabled, verifyRunningSession,
                )
            }.getOrElse {
                return@start failedBeforeStart(it.publicStartupReason(importedXhttpStartupFailure()))
            }
            connectPolicyProxyEngine(
                engine, "", hosts, preferences.splitTunnelMode == DesktopSplitTunnelMode.BYPASS_LAN,
                "singbox", consentHandover, preferences.ipv6Enabled,
                handoverIdentity = handoverRoute?.let(::desktopLinuxHandoverIdentity), cancellation = attempt,
            )
        },
        failure = { failedBeforeStart(it.publicStartupReason(importedXhttpStartupFailure())) },
    )
}
