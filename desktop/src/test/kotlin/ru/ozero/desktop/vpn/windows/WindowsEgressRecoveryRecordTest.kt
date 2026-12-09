package ru.ozero.desktop.vpn.windows

import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsEgressRecoveryRecordTest {
    @Test
    fun `recovery record round trips canonical IPv4 and IPv6 routes`() {
        val record = WindowsEgressGuard.RecoveryRecord(
            owner = UUID.fromString("34f3cfb4-10aa-4024-b1c3-41a2b3604e11"),
            filterKeys = listOf(
                WindowsEgressGuard.MARKER_FILTER_KEY,
                "a26106e7-3a2b-4ee5-97f4-63f20eac537e",
            ),
            routes = listOf(
                WindowsEgressGuard.OwnedRoute("0.0.0.0/0", 12, "192.0.2.1", 25),
                WindowsEgressGuard.OwnedRoute("::/0", 13, "2001:db8::1", 35),
                WindowsEgressGuard.OwnedRoute("149.154.175.50/32", 14, "0.0.0.0", 45),
            ),
        )

        val decoded = WindowsEgressGuard.RecoveryRecord.decode(
            WindowsEgressGuard.RECOVERY_PREFIX + record.encode(),
        )

        assertEquals(record.owner, decoded.owner)
        assertEquals(record.filterKeys, decoded.filterKeys)
        assertEquals(record.routes, decoded.routes)
        assertEquals("149.154.175.50/32", decoded.routes.last().destinationPrefix)
    }

    @Test
    fun `recovery record rejects routes with mixed address families`() {
        val record = WindowsEgressGuard.RecoveryRecord(
            owner = UUID.fromString("34f3cfb4-10aa-4024-b1c3-41a2b3604e11"),
            filterKeys = listOf(WindowsEgressGuard.MARKER_FILTER_KEY),
            routes = listOf(WindowsEgressGuard.OwnedRoute("0.0.0.0/0", 12, "2001:db8::1", 25)),
        )

        assertThrows(IllegalArgumentException::class.java) {
            WindowsEgressGuard.RecoveryRecord.decode(
                WindowsEgressGuard.RECOVERY_PREFIX + record.encode(),
            )
        }
    }

    @Test
    fun `recovery record requires the Ozero marker filter key`() {
        val record = WindowsEgressGuard.RecoveryRecord(
            owner = UUID.fromString("34f3cfb4-10aa-4024-b1c3-41a2b3604e11"),
            filterKeys = listOf("a26106e7-3a2b-4ee5-97f4-63f20eac537e"),
            routes = emptyList(),
        )

        assertThrows(WindowsEgressGuardException::class.java) {
            WindowsEgressGuard.RecoveryRecord.decode(
                WindowsEgressGuard.RECOVERY_PREFIX + record.encode(),
            )
        }
    }

    @Test
    fun `recovery marker rejects malformed ownership metadata before route recovery`() {
        val owner = "34f3cfb4-10aa-4024-b1c3-41a2b3604e11"
        val invalidDocuments = listOf(
            WindowsEgressGuardException::class.java to document(version = 2, owner = owner),
            WindowsEgressGuardException::class.java to document(owner = "not-a-uuid"),
            WindowsEgressGuardException::class.java to document(
                filters = listOf(
                    WindowsEgressGuard.MARKER_FILTER_KEY,
                    WindowsEgressGuard.MARKER_FILTER_KEY,
                ),
            ),
            IllegalArgumentException::class.java to document(
                routes = listOf(route("10.0.0.1/24", 2, "10.0.0.1", 1)),
            ),
            IllegalArgumentException::class.java to document(
                routes = listOf(route("10.0.0.0/24", 0, "10.0.0.1", 1)),
            ),
        )

        invalidDocuments.forEach { (exceptionType, document) ->
            val encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(document.toByteArray(StandardCharsets.UTF_8))
            assertThrows(exceptionType) {
                WindowsEgressGuard.RecoveryRecord.decode(WindowsEgressGuard.RECOVERY_PREFIX + encoded)
            }
        }
    }

    @Test
    fun `recovery marker rejects unknown prefixes and invalid base64`() {
        listOf("other:$", WindowsEgressGuard.RECOVERY_PREFIX + "*").forEach { description ->
            assertThrows(WindowsEgressGuardException::class.java) {
                WindowsEgressGuard.RecoveryRecord.decode(description)
            }
        }
    }

    private fun document(
        version: Int = 1,
        owner: String = "34f3cfb4-10aa-4024-b1c3-41a2b3604e11",
        filters: List<String> = listOf(WindowsEgressGuard.MARKER_FILTER_KEY),
        routes: List<JSONObject> = emptyList(),
    ): String = JSONObject()
        .put("version", version)
        .put("owner", owner)
        .put("filters", JSONArray(filters))
        .put("routes", JSONArray(routes))
        .toString()

    private fun route(prefix: String, interfaceIndex: Int, nextHop: String, metric: Int) =
        JSONObject()
            .put("prefix", prefix)
            .put("interfaceIndex", interfaceIndex)
            .put("nextHop", nextHop)
            .put("metric", metric)
}
