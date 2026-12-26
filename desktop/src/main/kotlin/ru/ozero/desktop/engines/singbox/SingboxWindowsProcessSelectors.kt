package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule

internal const val WINDOWS_PROCESS_SELECTOR_UNSUPPORTED =
    "Windows policy routing cannot use active process name or path rules because the HEV SOCKS bridge " +
        "cannot identify the originating application. Disable or remove those rules."
private val WINDOWS_PROCESS_SELECTOR_KEYS = setOf(
    "process_name",
    "process_name_regex",
    "process_path",
    "process_path_regex",
)

internal fun usesWindowsProcessSelector(rule: DesktopRoutingRule): Boolean =
    rule.enabled && (rule.processNames.isNotEmpty() || rule.processPaths.isNotEmpty())

internal fun containsWindowsProcessSelector(rules: JSONArray?): Boolean = rules?.let { values ->
    scanWindowsProcessSelectors(values)
} == true

private fun containsWindowsProcessSelector(value: JSONObject): Boolean =
    value.keySet().any { key ->
        key in WINDOWS_PROCESS_SELECTOR_KEYS ||
            when (val nested = value.opt(key)) {
                is JSONObject -> containsWindowsProcessSelector(nested)
                is JSONArray -> scanWindowsProcessSelectors(nested)
                else -> false
            }
    }

private fun scanWindowsProcessSelectors(values: JSONArray): Boolean =
    (0 until values.length()).any { index ->
        when (val nested = values.opt(index)) {
            is JSONObject -> containsWindowsProcessSelector(nested)
            is JSONArray -> scanWindowsProcessSelectors(nested)
            else -> false
        }
    }
