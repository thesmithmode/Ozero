package ru.ozero.desktop.vpn.windows

import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsEgressRecoveryRecordLimitsTest {
    @Test
    fun `decoder rejects empty and oversized marker payloads before parsing JSON`() {
        assertThrows(WindowsEgressGuardException::class.java) { decode(ByteArray(0)) }
        assertThrows(WindowsEgressGuardException::class.java) { decode(ByteArray(1_000_001)) }
    }

    @Test
    fun `decoder rejects absent or empty filter and route arrays and invalid filter identity`() {
        listOf(
            document(filters = null),
            document(routes = null),
            document(filters = JSONArray()),
            document(filters = JSONArray().put("not-a-uuid")),
        ).forEach { json ->
            assertThrows(WindowsEgressGuardException::class.java) {
                decode(json.toString().toByteArray(StandardCharsets.UTF_8))
            }
        }
    }

    @Test
    fun `decoder rejects recovery metadata exceeding filter and route count bounds`() {
        val tooManyFilters = JSONArray().put(WindowsEgressGuard.MARKER_FILTER_KEY)
        repeat(1_024) { tooManyFilters.put(UUID.randomUUID().toString()) }
        assertThrows(WindowsEgressGuardException::class.java) {
            decode(document(filters = tooManyFilters).toString().toByteArray(StandardCharsets.UTF_8))
        }

        val tooManyRoutes = JSONArray()
        repeat(1_025) { tooManyRoutes.put(JSONObject()) }
        assertThrows(WindowsEgressGuardException::class.java) {
            decode(document(routes = tooManyRoutes).toString().toByteArray(StandardCharsets.UTF_8))
        }
    }

    @Test
    fun `decoder wraps malformed route objects and invalid route values`() {
        val invalidRoute = JSONObject()
            .put("prefix", "192.0.2.0/24")
            .put("interfaceIndex", 0)
            .put("nextHop", "192.0.2.1")
            .put("metric", 1)
        listOf("not-an-object", invalidRoute).forEach { route ->
            val bytes = document(routes = JSONArray().put(route)).toString().toByteArray(StandardCharsets.UTF_8)
            val failure = assertThrows(WindowsEgressGuardException::class.java) { decode(bytes) }
            assertNotNull(failure.cause)
        }
    }

    @Test
    fun `encoder rejects recovery records larger than the marker byte budget`() {
        val oversizedKeys = List(800) { index -> "$index-${"x".repeat(1_500)}" }
        val record = WindowsEgressGuard.RecoveryRecord(UUID.randomUUID(), oversizedKeys, emptyList())

        assertThrows(IllegalArgumentException::class.java) { record.encode() }
    }

    private fun decode(bytes: ByteArray) = WindowsEgressGuard.RecoveryRecord.decode(
        WindowsEgressGuard.RECOVERY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
    )

    private fun document(
        filters: JSONArray? = JSONArray().put(WindowsEgressGuard.MARKER_FILTER_KEY),
        routes: JSONArray? = JSONArray(),
    ): JSONObject = JSONObject()
        .put("version", 1)
        .put("owner", "34f3cfb4-10aa-4024-b1c3-41a2b3604e11")
        .also { if (filters != null) it.put("filters", filters) }
        .also { if (routes != null) it.put("routes", routes) }
}
