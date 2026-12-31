package ru.ozero.desktop.engines.gfvpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.SocksCredentials

class XhttpGroupReportTest {
    @Test
    fun `counts distinct profiles and endpoints and reports each observed stage`() {
        val first = XhttpGroupProfile("first", "127.0.0.1", 443)
        val second = XhttpGroupProfile("second", "127.0.0.1", 443)
        val report = XhttpGroupReport(
            4, listOf(first, first, second), setOf("first", "second"), setOf("first", "unknown"),
            setOf("first"), setOf("second", "unknown"),
        )
        assertEquals(
            "lines=4 profiles=2 (50.00%) endpoints=1 parsed=3 (75.00%) " +
                "accepted=1 (25.00%) failed=1 unchecked=0 transferred=0 (0.00%) failed=1 unchecked=1",
            report.toString(),
        )
        assertEquals(
            "lines=4 profiles=2 endpoints=1 parsed=3/4 accepted=1/4 transferred=0/4",
            report.legacy(),
        )
        assertEquals(
            "XHTTP_DIAGNOSTIC synthetic auto known=1 lines=4 profiles=2 profiles_pct=50.00 endpoints=1 " +
                "parsed=3 parsed_pct=75.00 accepted=1 accepted_pct=25.00 accepted_failed=1 " +
                "accepted_unchecked=0 transferred=0 transferred_pct=0.00 transferred_failed=1 " +
                "transferred_unchecked=1 percentage_available=1",
            report.diagnostic("auto"),
        )
        assertEquals(
            "lines=2 profiles=2 (100.00%) endpoints=2 parsed=2 (100.00%) " +
                "accepted=2 (100.00%) failed=0 unchecked=0 transferred=1 (50.00%) failed=0 unchecked=1",
            XhttpGroupReport(
                2, listOf(first, XhttpGroupProfile("third", "127.0.0.1", 8443)),
                setOf("first", "third"), setOf("first", "third"), setOf("first"), setOf("first"),
            ).toString(),
        )
        assertEquals(
            "lines=2 profiles=not checked endpoints=not checked parsed=not checked " +
                "accepted=not checked transferred=not checked",
            XhttpGroupReport(2, null, emptySet(), emptySet(), emptySet(), emptySet()).toString(),
        )
        assertEquals(
            "lines=0 profiles=0 (no data) endpoints=0 parsed=0 (no data) " +
                "accepted=0 (no data) failed=0 unchecked=0 transferred=0 (no data) failed=0 unchecked=0",
            XhttpGroupReport(0, emptyList(), emptySet(), emptySet(), emptySet(), emptySet()).toString(),
        )
    }

    @Test
    fun `probe records start before a failure and does not record an unstarted probe`() {
        var started = false
        val probe = recordedTrafficProbe({ started = true }) { _, _ -> error("probe failure") }
        assertFalse(started)
        assertThrows(IllegalStateException::class.java) { probe(1, SocksCredentials("u", "p")) }
        assertTrue(started)
    }

    @Test
    fun `probe records an unsuccessful result`() {
        var started = false
        val probe = recordedTrafficProbe({ started = true }) { _, _ -> false }
        assertFalse(probe(1, SocksCredentials("u", "p")))
        assertTrue(started)
    }

    @Test
    fun `unknown and empty groups explicitly mark unavailable percentages`() {
        val unknown = XhttpGroupReport(2, null, emptySet(), emptySet(), emptySet(), emptySet())
        val empty = XhttpGroupReport(0, emptyList(), emptySet(), emptySet(), emptySet(), emptySet())
        assertEquals(null, unknown.legacy())
        assertTrue(unknown.diagnostic("CP-005").contains("known=0 lines=2"))
        assertTrue(unknown.diagnostic("CP-005").endsWith("percentage_available=0"))
        assertTrue(empty.diagnostic("CP-024").contains("known=1 lines=0"))
        assertTrue(empty.diagnostic("CP-024").endsWith("percentage_available=0"))
    }

    @Test
    fun `failed batch is started but not accepted`() {
        val batch = XhttpBatchStatus()
        assertEquals("XHTTP_BATCH synthetic CP-005 started=0 accepted=0", batch.diagnostic("CP-005"))
        assertThrows(IllegalStateException::class.java) { batch.check { error("batch failed") } }
        assertEquals("XHTTP_BATCH synthetic CP-005 started=1 accepted=0", batch.diagnostic("CP-005"))
    }

    @Test
    fun `successful batch is accepted only after validation returns`() {
        val batch = XhttpBatchStatus()
        batch.check {
            assertEquals("XHTTP_BATCH synthetic CP-024 started=1 accepted=0", batch.diagnostic("CP-024"))
        }
        assertEquals("XHTTP_BATCH synthetic CP-024 started=1 accepted=1", batch.diagnostic("CP-024"))
    }
}
