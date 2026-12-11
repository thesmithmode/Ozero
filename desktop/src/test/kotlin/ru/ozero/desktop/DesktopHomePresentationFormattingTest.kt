package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpConnection

class DesktopHomePresentationFormattingTest {
    @Test
    fun `WARP home status formats handshake profile counters and unit boundaries`() {
        val cases = listOf(
            Case(
                snapshot(profile = null, confirmed = false, received = -1L, sent = null),
                "WARP · Ожидание ответа узла",
            ),
            Case(
                snapshot(profile = "  ", confirmed = true, received = 1023L, sent = 1024L),
                "WARP · Узел отвечает · ↓ 1023 B · ↑ 1.0 KB",
            ),
            Case(
                snapshot(profile = "Profile", confirmed = false, received = 1_048_576L, sent = Long.MAX_VALUE),
                "WARP · Profile · Ожидание ответа узла · ↓ 1.0 MB · ↑ 8388608.0 TB",
            ),
            Case(
                snapshot(profile = "Edge", confirmed = true, received = Long.MAX_VALUE, sent = -1L),
                "WARP · Edge · Узел отвечает · ↓ 8388608.0 TB",
            ),
        )

        cases.forEach { case ->
            assertEquals(case.expected, desktopWarpHomeStatus(case.snapshot))
        }
    }

    private fun snapshot(
        profile: String?,
        confirmed: Boolean,
        received: Long?,
        sent: Long?,
    ) = DesktopWarpConnection.Snapshot(
        state = DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
        operationPending = false,
        errorMessage = null,
        activeProfileName = profile,
        peerHandshakeConfirmed = confirmed,
        receivedBytes = received,
        sentBytes = sent,
    )

    private data class Case(val snapshot: DesktopWarpConnection.Snapshot, val expected: String)
}
