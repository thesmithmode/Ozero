package ru.ozero.desktop.vpn.windows

import java.util.UUID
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
}
