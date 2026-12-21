package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.DesktopVpnRouteOwner
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.linuxHelperFailureText

class LinuxAuthorizationRetryTest {
    private val codes = listOf(
        "POLKIT_CANCELLED", "POLKIT_FAILED", "AUTH_AGENT_DISPLAY_UNAVAILABLE",
        "AUTH_AGENT_REGISTRATION_FAILED", "AUTH_AGENT_SECURITY_FAILED", "AUTH_AGENT_LAUNCH_FAILED",
    )

    @Test
    fun `authorization failure stops fallback until the next connect`() {
        val coordinator = DesktopAutoConnectCoordinator()
        try {
            for (code in codes) {
                val starts = mutableListOf<String>()
                val result = coordinator.connect(
                    priority = listOf("WARP", "OPERA"), eligible = { true }, allowFallback = true,
                    start = { engine ->
                        starts += engine
                        CompletableFuture.completedFuture(DesktopEngineStartOutcome.Failed(true, "denied", code))
                    },
                ).get(5, TimeUnit.SECONDS)
                assertEquals(DesktopAutoConnectCoordinator.Result.Blocked("WARP", "denied"), result, code)
                assertEquals(listOf("WARP"), starts, code)
                val nextClick = coordinator.connect(
                    priority = listOf("WARP"), eligible = { true }, allowFallback = true,
                    start = { CompletableFuture.completedFuture(DesktopEngineStartOutcome.Started) },
                ).get(5, TimeUnit.SECONDS)
                assertEquals(DesktopAutoConnectCoordinator.Result.Connected("WARP"), nextClick, code)
            }
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `preflight uses local authorization guidance and preserves routing failure`() = runBlocking {
        for (code in codes) {
            val handover = KaringHandover(
                snapshot = { setOf(DesktopVpnRouteOwner("tun0", "tun0")) },
                send = { error("unexpected handover") },
                windows = { false },
                linuxPreflight = { throw LinuxHelperBrokerException("private", errorCode = code) },
            )
            val result = handover.start(true, true) { error("unexpected start") } as DesktopEngineStartOutcome.Failed
            assertEquals("ROUTING_POLICY_UNVERIFIED", result.errorCode, code)
            assertEquals(linuxHelperFailureText(code, JSONObject()), result.message, code)
        }
    }
}
