package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopStrings

internal val desktopStartupKeys = listOf(
    "desktop_start_failed",
    "desktop_start_exhausted",
    "desktop_start_unsafe",
    "desktop_start_busy",
    "desktop_start_switch",
    "desktop_start_previous",
    "desktop_start_previous_timeout",
    "desktop_start_cancelled",
    "desktop_start_ipv4",
    "desktop_start_fptn",
    "desktop_start_token",
    "desktop_start_masque",
    "desktop_start_warp",
    "desktop_start_singbox",
    "desktop_start_setup_singbox",
    "desktop_start_setup_masque",
    "desktop_start_setup_gfvpn",
    "desktop_start_chain_missing",
    "desktop_start_chain_invalid",
    "desktop_start_local",
    "desktop_start_enterprise",
    "desktop_start_local_manual",
    "desktop_start_local_start",
    "desktop_start_local_stop",
    "desktop_start_local_select",
    "desktop_start_probe_bye",
    "desktop_start_probe_sing",
    "desktop_start_routing",
    "desktop_start_lan",
    "desktop_start_bye_config",
    "desktop_start_bye_dns",
    "desktop_start_bye_udp",
    "desktop_start_route_changed",
    "desktop_start_opera_changed",
    "desktop_start_policy_changed",
    "desktop_start_warp_config",
    "desktop_start_warp_busy",
    "desktop_start_warp_missing",
    "desktop_start_warp_policy",
    "desktop_start_warp_ips",
    "desktop_start_warp_catalog",
    "desktop_start_no_network",
    "desktop_start_offline",
    "desktop_start_cleanup",
    "desktop_start_none",
    "desktop_start_stopped",
    "desktop_start_session_changed",
    "desktop_start_auto_missing",
    "desktop_start_auto_duplicate",
    "desktop_start_auto_large",
    "desktop_start_auto_empty",
    "desktop_start_auto_manual",
    "desktop_start_auto_ipv6",
    "desktop_start_bye_os",
    "desktop_start_bye_cpu",
    "desktop_start_singbox_runtime",
    "desktop_start_bye_runtime",
    "desktop_start_bye_windows",
    "desktop_start_route",
    "desktop_start_dns",
    "desktop_start_endpoints",
    "desktop_start_reality",
    "desktop_start_interrupted",
    "desktop_start_probe_cancelled",
)

/** A runtime may return arbitrary text. Accept only complete public reasons, never a matching substring. */
internal class DesktopStartupNotice private constructor(
    private val key: String?,
    private val diagnostic: String?,
    private val exhausted: Boolean,
) {
    fun render(tag: String): String {
        val text = if (key != null) {
            DesktopStrings.get(key, tag)
        } else {
            DesktopUiText.render(checkNotNull(diagnostic), tag)
        }
        return if (exhausted) DesktopStrings.get("desktop_start_exhausted", tag, text) else text
    }

    companion object {
        private val keysByReason by lazy {
            desktopStartupKeys.filterNot { it == "desktop_start_exhausted" }
                .associateBy { DesktopStrings.getExact(it, "ru") } + mapOf(
                "ByeDPI desktop runtime supports Linux and Windows only" to "desktop_start_bye_os",
                "ByeDPI desktop runtime supports x86_64 only" to "desktop_start_bye_cpu",
                "Bundled ByeDPI supports x86_64 only" to "desktop_start_bye_cpu",
                "The bundled sing-box runtime is available on x64 only." to "desktop_start_singbox_runtime",
                "ByeDPI full-tunnel use is unavailable on Windows until process-scoped WFP routing is available" to
                    "desktop_start_bye_windows",
            )
        }

        private fun key(text: String): String? =
            keysByReason[text] ?: gfVpnStartResource(text).takeUnless { it == "desktop_engine_gfvpn_connect" }

        private fun isDiagnostic(text: String): Boolean =
            DesktopUiText.isReasonMessage(text) || DesktopDiagnosticText.isKnown(text)

        fun known(text: String): Boolean = key(text) != null || isDiagnostic(text)

        fun resource(key: String) = DesktopStartupNotice(key, null, false)

        fun reason(
            text: String,
            fallback: String = "desktop_start_failed",
            exhausted: Boolean = false,
        ): DesktopStartupNotice {
            key(text)?.let { return DesktopStartupNotice(it, null, exhausted) }
            val diagnostic = text.removePrefix("WARP сейчас недоступен: ").removeSuffix(".")
                .takeIf(DesktopUiText::isReasonMessage) ?: text
            return if (isDiagnostic(diagnostic)) {
                DesktopStartupNotice(null, diagnostic, exhausted)
            } else {
                resource(fallback)
            }
        }
    }
}
