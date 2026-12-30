package ru.ozero.desktop.vpn.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.DesktopVpnRouteOwner
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.linuxHelperFailureText
import ru.ozero.desktop.vpn.linux.linuxLocalAuthorizationErrorCodes

class KaringHandoverRevalidationFailureTest {
    private val route = DesktopVpnRouteOwner("tun0", "Karing", 7)

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun `changed privileged ifindex never disconnects the observed owner`(changedAt: Int) = runBlocking {
        val observed = route.copy(interfaceIndex = 7)
        var checks = 0
        val handover = KaringHandover(
            linuxPreflight = {
                checks++
                observed.copy(interfaceIndex = if (checks == changedAt) 8 else 7)
            },
            snapshot = { setOf(observed) },
            send = { error("An interface with changed identity must not be disconnected") },
            windows = { false },
        )
        val result = handover.start(true, true, expectedRoute = observed) { error("Unexpected startup") }
        assertEquals(changedAt, checks)
        assertEquals("ROUTE_CONFLICT", (result as DesktopEngineStartOutcome.Failed).errorCode)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
    }

    @Test
    fun `older helper without interface identity cannot authorize Karing handover`() = runBlocking {
        val observed = route.copy(interfaceIndex = 7)
        val handover = KaringHandover(
            linuxPreflight = {
                parseKaringPreflight(JSONObject().put("interface", "tun0").put("owner", "karing"))
            },
            snapshot = { setOf(observed) },
            send = { error("An older helper must not authorize a disconnect") },
            windows = { false },
        )
        val result = handover.start(true, true, expectedRoute = observed) { error("Unexpected start") }
        assertEquals("ROUTING_POLICY_UNVERIFIED", (result as DesktopEngineStartOutcome.Failed).errorCode)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun `preflight errors do not dispatch or expose helper details`(failureCheck: Int) = runBlocking {
        val codes = linuxLocalAuthorizationErrorCodes.toList() + listOf("ROUTES_UNAVAILABLE", null)
        for (code in codes) {
            var checks = 0
            val handover = KaringHandover(
                linuxPreflight = {
                    if (++checks == failureCheck) {
                        throw LinuxHelperBrokerException("private helper details", errorCode = code)
                    }
                    route
                },
                snapshot = { setOf(route) },
                send = { error("Unexpected command") },
                windows = { false },
            )
            val failure = handover.start(true, true) { error("Unexpected start") } as DesktopEngineStartOutcome.Failed
            val expected = if (code != null && code in linuxLocalAuthorizationErrorCodes) {
                linuxHelperFailureText(code, JSONObject())
            } else {
                "Не удалось проверить маршруты VPN."
            }
            assertEquals(failureCheck, checks)
            assertEquals("ROUTING_POLICY_UNVERIFIED", failure.errorCode)
            assertEquals(expected, failure.message)
            assertFalse(failure.message.contains("private helper details"))
            assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
        }
    }

    @Test
    fun `authorization failure on revalidation never dispatches a disconnect`() = runBlocking {
        var checks = 0
        val handover = KaringHandover(
            linuxPreflight = {
                if (++checks == 1) {
                    route
                } else {
                    throw LinuxHelperBrokerException(
                        "denied",
                        errorCode = "POLKIT_CANCELLED",
                    )
                }
            },
            snapshot = { setOf(route) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val failure = handover.start(true, true) { error("Unexpected start") } as DesktopEngineStartOutcome.Failed
        assertEquals(2, checks)
        assertEquals("ROUTING_POLICY_UNVERIFIED", failure.errorCode)
        assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
    }

    @Test
    fun `cancellation during revalidation propagates without dispatch`() {
        var checks = 0
        val handover = KaringHandover(
            linuxPreflight = {
                if (++checks == 1) route else throw CancellationException("cancelled")
            },
            snapshot = { setOf(route) },
            send = { error("Unexpected command") },
            windows = { false },
        )
        assertThrows(CancellationException::class.java) {
            runBlocking { handover.start(true, true) { error("Unexpected start") } }
        }
        assertEquals(2, checks)
    }

    @Test
    fun `ambiguous routes after preflight do not disconnect either tunnel`() = runBlocking {
        var observations = 0
        var checks = 0
        val handover = KaringHandover(
            linuxPreflight = {
                checks++
                route
            },
            snapshot = {
                if (++observations == 1) setOf(route) else setOf(route, DesktopVpnRouteOwner("tun1", "Other"))
            },
            send = { error("Unexpected command") },
            windows = { false },
        )
        val failure = handover.start(true, true) { error("Unexpected start") } as DesktopEngineStartOutcome.Failed
        assertEquals("ROUTE_CONFLICT", failure.errorCode)
        assertEquals("tun0", failure.conflictInterface)
        assertEquals(2, checks)
    }

    @Test
    fun `unknown or replaced route during revalidation never dispatches or starts`() = runBlocking {
        for (replacement in listOf(null, setOf(DesktopVpnRouteOwner("tun1", "Other", 8)))) {
            var observations = 0
            var checks = 0
            var commands = 0
            var starts = 0
            val handover = KaringHandover(
                linuxPreflight = {
                    checks++
                    route
                },
                snapshot = { if (++observations == 1) setOf(route) else replacement },
                send = {
                    commands++
                    true
                },
                windows = { false },
            )
            val result = handover.start(true, true) {
                starts++
                DesktopEngineStartOutcome.Started
            }
            assertEquals(0, commands)
            assertEquals(0, starts)
            val failure = result as DesktopEngineStartOutcome.Failed
            assertEquals("ROUTE_CONFLICT", failure.errorCode)
            assertEquals("tun0", failure.conflictInterface)
            assertEquals(2, checks)
            assertEquals(2, observations)
            assertEquals(KaringRestoreResult.SKIPPED, handover.finish())
        }
    }
}
