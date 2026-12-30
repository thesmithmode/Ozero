package ru.ozero.shared.routing

import org.json.JSONArray
import org.json.JSONObject

/**
 * Restricts FakeIP to address queries. HTTPS and SVCB can carry address hints that bypass FakeIP,
 * so return an empty answer. Other record types require a real resolver on the protected tunnel.
 */
object SingboxPolicyDnsRules {
    fun withQueryTypeGuards(rules: JSONArray, realDnsTag: String): JSONArray {
        require(RoutingEngineOutbound.isValidTag(realDnsTag)) { "The protected DNS tag is invalid" }
        return JSONArray()
            .put(
                JSONObject().put("query_type", JSONArray().put(65).put(64))
                    .put("action", "predefined").put("rcode", "NOERROR"),
            )
            .put(
                JSONObject().put("query_type", JSONArray().put("A").put("AAAA"))
                    .put("invert", true).put("action", "route").put("server", realDnsTag),
            )
            .also { result ->
                for (index in 0 until rules.length()) result.put(rules.getJSONObject(index))
            }
    }

    /** Checks the exact generated prefix. An IPv4-only guard, when present, precedes it. */
    fun requireQueryTypeGuards(rules: JSONArray, realDnsTag: String, offset: Int = 0) {
        require(offset >= 0 && rules.length() >= offset + 2) { "Policy DNS query guards are missing." }
        require(validHints(rules.optJSONObject(offset)) && validOther(rules.optJSONObject(offset + 1), realDnsTag)) {
            "Policy DNS query guards are invalid."
        }
    }

    private fun validHints(hints: JSONObject?): Boolean {
        val hintTypes = hints?.optJSONArray("query_type")
        return hints != null &&
            hints.keys().asSequence().toSet() == setOf("query_type", "action", "rcode") &&
            hints.opt("action") == "predefined" &&
            hints.opt("rcode") == "NOERROR" &&
            hintTypes?.length() == 2 &&
            hintTypes.opt(0) == 65 &&
            hintTypes.opt(1) == 64
    }

    private fun validOther(other: JSONObject?, realDnsTag: String): Boolean {
        val addressTypes = other?.optJSONArray("query_type")
        return other != null &&
            other.keys().asSequence().toSet() == setOf("query_type", "invert", "action", "server") &&
            other.opt("invert") == true &&
            other.opt("action") == "route" &&
            other.opt("server") == realDnsTag &&
            addressTypes?.length() == 2 &&
            addressTypes.opt(0) == "A" &&
            addressTypes.opt(1) == "AAAA"
    }
}
