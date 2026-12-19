package ru.ozero.desktop.vpn.routing

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopRoutingPolicySchemaTest {
    private val rule = DesktopRoutingRule(
        id = "browser",
        priority = 1,
        enabled = true,
        processNames = listOf("browser"),
        action = DesktopRoutingAction.DIRECT,
    )
    private val policy = DesktopRoutingPolicy(DesktopRoutingAction.BLOCK, listOf(rule))

    private fun document() = JSONObject(DesktopRoutingPolicyJson.toJson(policy))

    private fun reject(document: JSONObject, message: String) {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            DesktopRoutingPolicyJson.fromJson(document.toString())
        }
        assertEquals(message, failure.message)
    }

    @Test
    fun `schema rejects type coercion and non object groups`() {
        val wrongType = "Routing policy field has an invalid type"
        reject(document().put("groups", "{}"), wrongType)
        reject(document().put("groups", JSONArray().put(JSONObject.NULL)), "Routing policy rule has an invalid type")
        reject(document().put("version", "2"), wrongType)
        for ((key, value) in listOf("enabled" to "true", "priority" to false, "domains" to 7, "id" to 9)) {
            val root = document()
            root.getJSONArray("groups").getJSONObject(0).put(key, value)
            reject(root, wrongType)
        }
    }

    @Test
    fun `selector errors distinguish invalid types lengths and counts`() {
        val cases = listOf(
            JSONArray().put(7) to "Routing selector values must be strings",
            JSONArray().put("a".repeat(2049)) to "Routing selector value is too long",
            JSONArray(List(129) { "app$it" }) to "Routing selector contains too many values",
            JSONArray().put(" /bin/browser") to "Process path must be a bounded absolute path",
            JSONArray().put("/bin/bro\nwer") to "Process path must be a bounded absolute path",
        )
        for ((values, message) in cases) {
            val root = document()
            root.getJSONArray("groups").getJSONObject(0).put("processPaths", values)
            reject(root, message)
        }
    }

    @Test
    fun `oversized policy is rejected before individual groups are parsed`() {
        val root = document().put("groups", JSONArray(List(257) { false }))
        reject(root, "Routing policy contains too many rules")
    }

    @Test
    fun `direct model construction rejects invalid selectors without JSON prevalidation`() {
        val longValue = "a".repeat(2049)
        for (name in listOf(longValue, " app", "app/child")) {
            assertThrows(IllegalArgumentException::class.java) { rule.copy(processNames = listOf(name)) }
        }
        for (path in listOf("/$longValue", "/app ", "relative", "/bin/\u0000app")) {
            assertThrows(IllegalArgumentException::class.java) { rule.copy(processPaths = listOf(path)) }
        }
        for (cidr in listOf("$longValue/8", " 192.0.2.0/24", "192.0.2.0", "192.0.2.1/24")) {
            assertThrows(IllegalArgumentException::class.java) { rule.copy(ipCidrs = listOf(cidr)) }
        }
        assertThrows(IllegalArgumentException::class.java) { rule.copy(domains = listOf(longValue)) }
        assertThrows(IllegalArgumentException::class.java) { rule.copy(domainSuffixes = listOf("EXAMPLE.org")) }
        assertThrows(IllegalArgumentException::class.java) { rule.copy(engineId = "bad tag") }
    }

    @Test
    fun `compiler refuses unsafe fallback tags before emitting any rules`() {
        val active = DesktopRoutingEngineOutbound("proxy")
        val compiler = DesktopRoutingPolicySingboxCompiler
        assertThrows(IllegalArgumentException::class.java) { compiler.compile(policy, active, blockOutboundTag = "") }
        assertThrows(IllegalArgumentException::class.java) { compiler.compile(policy, active, directOutboundTag = "/") }
    }
}
