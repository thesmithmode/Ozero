package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyConnection.StartOutcome
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

class DesktopByeDpiSingboxChainOutcomeTest {
    private var closes = 0
    private val chain = AutoCloseable { closes++ }

    @Test
    fun `only rejection transfers cleanup of the unused chain to the caller`() {
        assertSame(DesktopEngineStartOutcome.Started, StartOutcome.Started.toChainOutcome(chain))
        assertSame(DesktopEngineStartOutcome.Cancelled, StartOutcome.Cancelled.toChainOutcome(chain))
        assertEquals(
            DesktopEngineStartOutcome.Failed(true, "startup failure"),
            StartOutcome.Failed("startup failure", true).toChainOutcome(chain),
        )
        assertEquals(0, closes)
        assertSame(DesktopEngineStartOutcome.Rejected, StartOutcome.Rejected.toChainOutcome(chain))
        assertEquals(1, closes)
    }

    @Test
    fun `rejection with failed cleanup reports an incomplete stop without exposing child details`() {
        val result = StartOutcome.Rejected.toChainOutcome { throw IOException("child details") }
            as DesktopEngineStartOutcome.Failed
        assertFalse(result.cleanupComplete)
        assertFalse(result.message.contains("child details"))
    }

    @Test
    fun `failed startup preserves nested Linux route conflict details and ownership`() {
        val failure = LinuxHelperBrokerException(
            message = "private helper diagnostics",
            errorCode = "ROUTE_CONFLICT",
            conflictInterface = "tun1",
            conflictOwner = "vpn",
            handoverManager = "NetworkManager",
        )
        val result = StartOutcome.Failed("route conflict", false, IOException(failure)).toChainOutcome(chain)
        assertEquals(
            DesktopEngineStartOutcome.Failed(
                false, "route conflict", "ROUTE_CONFLICT", "tun1", "vpn", "NetworkManager",
            ),
            result,
        )
        assertEquals(0, closes)
    }
}
