package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.linuxHelperFailureText
import ru.ozero.desktop.vpn.linux.linuxLocalAuthorizationErrorCodes

class KaringHandoverPolicyMatrixTest {
    private val route = DesktopVpnRouteOwner("tun0", "karing", 7)

    @Test
    fun `authorization failure retains guidance and releases handover ownership`() = runBlocking {
        for (code in linuxLocalAuthorizationErrorCodes) {
            for (failAt in listOf(1, 2)) {
                var checks = 0
                val handover = KaringHandover(
                    linuxPreflight = {
                        if (++checks == failAt) {
                            throw LinuxHelperBrokerException("private detail", errorCode = code)
                        }
                        route
                    },
                    snapshot = { setOf(route) },
                    send = { error("Unexpected command") },
                    windows = { false },
                )
                val result = handover.start(true, true) { error("Unexpected startup") }
                    as DesktopEngineStartOutcome.Failed
                assertEquals("ROUTING_POLICY_UNVERIFIED", result.errorCode)
                assertEquals(linuxHelperFailureText(code, JSONObject()), result.message)
                assertEquals(failAt, checks)
                assertEquals(KaringRestoreResult.SKIPPED, handover.finish(false, true))
                assertEquals(
                    DesktopEngineStartOutcome.Started,
                    handover.start(false, false) { DesktopEngineStartOutcome.Started },
                )
            }
        }
    }

    @Test
    fun `desktop entries require explicit safe launch or installed package proof`() {
        val base = "[Desktop Entry]\nType=Application\nExec=karing %U\n"
        val path = "/usr/share/applications/karing.desktop"
        fun candidate(content: String, location: String = path) =
            KaringLinuxDesktop.candidate(KaringScheme.DesktopEntry(location, content))
        assertEquals(KaringLinuxDesktop.Candidate("karing", true), candidate(base))
        assertNull(candidate(base, "/home/user/.local/share/applications/karing.desktop"))
        assertEquals(
            KaringLinuxDesktop.Candidate("karing", false),
            candidate(base + "MimeType=x-scheme-handler/karing;\n", "/tmp/karing.desktop"),
        )
        for (field in listOf(
            "Hidden=TRUE",
            "DBusActivatable=true",
            "MimeType=x-scheme-handler/other;",
            "Exec=other %U",
            "[Desktop Entry]",
        )) {
            assertNull(candidate(base + field + "\n"), field)
        }
    }
}
