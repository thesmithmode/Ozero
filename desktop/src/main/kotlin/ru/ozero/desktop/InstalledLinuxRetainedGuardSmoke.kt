package ru.ozero.desktop

import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.vpn.routing.RoutePlan

/** The installed isolated lab's fail-closed proof after a selected target exits. */
internal object InstalledLinuxRetainedGuardSmoke {
    /**
     * After a target dies, the classifier is terminally quiesced, so Linux may
     * remove split routes when its leased TUN addresses disappear. Require the
     * exact independent guard and rule, rather than requiring a live TUN route
     * or treating an arbitrary route-inspection failure as successful protection.
     */
    fun requireProtectedDestination(dependencies: RunDependencies, destination: String) {
        val family = if (':' in destination) "-6" else "-4"
        val routes = JSONArray(dependencies.output("-j", family, "route", "show", "table", "20280"))
        val entries = (0 until routes.length()).map(routes::getJSONObject)
        val guards = entries.filter { it.optString("type") == "unreachable" }
        check(guards.size == 1 && isExpectedGuard(guards.single(), family)) {
            "The independent $family unreachable default guard was lost"
        }
        val expected = if (family == "-4") setOf("0.0.0.0/1", "128.0.0.0/1") else setOf("::/1", "8000::/1")
        val seen = mutableSetOf<String>()
        check(entries.filterNot { it in guards }.all { isExpectedSplitRoute(it, expected, seen) }) {
            "A foreign route appeared in the protected $family table"
        }
        val rules = JSONArray(dependencies.output("-j", "-N", family, "rule", "show"))
        val tunnelRules = (0 until rules.length()).map(rules::getJSONObject).filter {
            it.opt("priority") == 19000
        }
        check(tunnelRules.size == 1 && isExpectedTunnelRule(tunnelRules.single())) {
            "The independent $family policy lookup rule was lost"
        }
        val lookup = dependencies.ip(family, "route", "get", destination)
        if (lookup.exitCode == 0) {
            val devices = lookup.stdout.split(Regex("\\s+")).zipWithNext()
            check(devices.contains("dev" to RoutePlan.SINGBOX_LINUX_INTERFACE)) {
                "$destination is no longer protected by the policy TUN"
            }
        } else {
            val knownUnreachable =
                setOf("RTNETLINK answers: Network is unreachable", "RTNETLINK answers: No route to host")
            check(lookup.exitCode == 2 && lookup.stdout.trim() in knownUnreachable) {
                "The protected $family route lookup did not return a verified unreachable route"
            }
        }
    }

    private fun isExpectedGuard(route: JSONObject, family: String): Boolean {
        val deviceAllowed = !route.has("dev") || family == "-6" && route.optString("dev") == "lo"
        val allowedKeys = setOf("type", "dst", "dev", "metric", "flags", "pref", "protocol", "scope", "table")
        return route.optString("dst") == "default" &&
            route.opt("metric") == 32767 &&
            deviceAllowed &&
            route.keys().asSequence().all { it in allowedKeys }
    }

    private fun isExpectedSplitRoute(route: JSONObject, expected: Set<String>, seen: MutableSet<String>): Boolean {
        val prohibited =
            setOf("gateway", "via", "multipath", "nexthops", "nhid", "encap", "from", "src", "tos", "dsfield")
        if (route.keys().asSequence().any { it in prohibited }) return false
        if (route.optString("type", "unicast") != "unicast") return false
        val destination = route.optString("dst")
        return route.optString("dev") == RoutePlan.SINGBOX_LINUX_INTERFACE &&
            destination in expected &&
            seen.add(destination)
    }

    private fun isExpectedTunnelRule(rule: JSONObject): Boolean =
        rule.optString("table") == "20280" &&
            rule.optString("src") == "all" &&
            rule.keys().asSequence().all { it in setOf("priority", "src", "table") }

    private fun RunDependencies.output(vararg args: String): String {
        val result = ip(*args)
        check(result.exitCode == 0) { "Retained guard inspection failed: ${args.joinToString(" ")}" }
        return result.stdout
    }
}
