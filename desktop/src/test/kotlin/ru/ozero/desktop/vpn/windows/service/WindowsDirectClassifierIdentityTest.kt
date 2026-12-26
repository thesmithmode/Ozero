package ru.ozero.desktop.vpn.windows.service

import java.nio.file.Path
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsDirectClassifierIdentityTest {
    private val caller = WindowsPipeCaller("S-1-5-21-10", 1, 111, true)
    private val facts = WindowsDirectProcessFacts(
        111, Instant.parse("2026-01-01T00:00:00Z"), Path.of("sing-box.exe").toAbsolutePath().normalize(),
    )

    @Test
    fun `only exact owner child and reciprocal established socket are admitted`() {
        var observed = facts
        var matchingSocket = true
        val identity = WindowsDirectClassifierIdentity(
            inspect = { if (it == 222L) observed else null },
            isPinnedImage = { it == facts.executable },
            ownsPair = { uiPort, uiPid, childPort, childPid ->
                matchingSocket && uiPort == 10001 && uiPid == 111L && childPort == 10002 && childPid == 222L
            },
        )
        val ticket = identity.register(caller, 222, facts.executable)
        assertTrue(ticket.authorize(caller, 10001, 10002))
        assertFalse(ticket.authorize(caller.copy(processId = 112), 10001, 10002))
        assertFalse(ticket.authorize(caller, 0, 10002))
        matchingSocket = false
        assertFalse(ticket.authorize(caller, 10001, 10002))
        matchingSocket = true
        observed = facts.copy(started = facts.started.plusMillis(1))
        assertFalse(ticket.authorize(caller, 10001, 10002))
    }

    @Test
    fun `untrusted parent image or process replacement is rejected during registration`() {
        assertThrows(IllegalArgumentException::class.java) {
            WindowsDirectClassifierIdentity(inspect = { facts.copy(parentPid = 999) }, isPinnedImage = { true })
                .register(caller, 222, facts.executable)
        }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsDirectClassifierIdentity(inspect = { facts }, isPinnedImage = { false })
                .register(caller, 222, facts.executable)
        }
        assertThrows(IllegalArgumentException::class.java) {
            WindowsDirectClassifierIdentity(inspect = { facts }, isPinnedImage = { true })
                .register(caller, 222, facts.executable.resolveSibling("other.exe"))
        }
        var inspections = 0
        assertThrows(IllegalArgumentException::class.java) {
            WindowsDirectClassifierIdentity(
                inspect = { if (inspections++ == 0) facts else facts.copy(started = facts.started.plusMillis(1)) },
                isPinnedImage = { true },
            ).register(caller, 222, facts.executable)
        }
    }

    @Test
    fun `process replaced during socket ownership check is rejected`() {
        var observed = facts
        val identity = WindowsDirectClassifierIdentity(
            inspect = { observed },
            isPinnedImage = { true },
            ownsPair = { _, _, _, _ ->
                observed = facts.copy(started = facts.started.plusMillis(1))
                true
            },
        )
        val ticket = identity.register(caller, 222, facts.executable)
        assertFalse(ticket.authorize(caller, 10001, 10002))
    }

    @Test
    fun `UDP requires both the live TCP control pair and the classifier datagram port`() {
        var udpOwnerMatches = true
        val identity = WindowsDirectClassifierIdentity(
            inspect = { facts },
            isPinnedImage = { true },
            ownsPair = { uiPort, uiPid, childPort, childPid ->
                uiPort == 10001 && uiPid == 111L && childPort == 10002 && childPid == 222L
            },
            ownsUdp = { port, pid -> udpOwnerMatches && port == 10003 && pid == 222L },
        )
        val ticket = identity.register(caller, 222, facts.executable)
        assertTrue(ticket.authorizeDatagram(caller, 10001, 10002, 10003))
        assertFalse(ticket.authorizeDatagram(caller, 10001, 10002, 0))
        assertFalse(ticket.authorizeDatagram(caller, 10001, 10004, 10003))
        udpOwnerMatches = false
        assertFalse(ticket.authorizeDatagram(caller, 10001, 10002, 10003))
    }
}
