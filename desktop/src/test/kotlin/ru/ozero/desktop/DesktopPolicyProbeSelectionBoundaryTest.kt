package ru.ozero.desktop

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy

class DesktopPolicyProbeSelectionBoundaryTest {
    @Test
    fun `platform probes are created on verification and never on unsupported hosts`() = runBlocking {
        val calls = mutableListOf<String>()
        val linuxFailure = IllegalStateException("linux fixture")
        val windowsFailure = IllegalStateException("windows fixture")
        val session = PolicySession(
            DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
            "OPERA",
            "1.1.1.1",
        )
        fun select(os: String) = desktopPolicyProbeFor(
            os,
            linux = {
                calls += "linux"
                throw linuxFailure
            },
            windows = { _ ->
                calls += "windows"
                throw windowsFailure
            },
        )

        val linux = requireNotNull(select("lInUx"))
        val windows = requireNotNull(select("wInDoWs 11"))
        assertNull(select("Mac OS X"))
        assertNull(select(""))
        assertEquals(emptyList<String>(), calls)
        repeat(2) { assertSame(linuxFailure, runCatching { linux.verify(session) }.exceptionOrNull()) }
        assertSame(windowsFailure, runCatching { windows.verify(session) }.exceptionOrNull())
        assertEquals(listOf("linux", "linux", "windows"), calls)
    }
}
