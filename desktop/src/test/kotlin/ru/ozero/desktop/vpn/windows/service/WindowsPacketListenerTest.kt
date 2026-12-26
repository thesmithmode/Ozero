package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.PacketTunnelDevice

class WindowsPacketListenerTest {
    private val owner = WindowsPipeCaller("S-1-5-21-100", 1, 123, true)
    private val id = UUID.randomUUID()

    @Test
    fun `only matching native caller and live control lease reaches packet pump`() {
        val wrongLease = Session(owner, UUID.randomUUID())
        val wrongPid = Session(owner.copy(processId = 124), id)
        val retired = Session(owner, id)
        val valid = Session(owner, id)
        val sessions = ArrayDeque(listOf(wrongLease, wrongPid, retired, valid))
        var checks = 0
        val listener = WindowsPacketListener(owner, id, device(), { sessions.removeFirst() }) { caller, lease ->
            assertEquals(owner, caller)
            assertEquals(id, lease)
            checks++
            if (checks == 1) throw SecurityException("retired")
        }
        try {
            listener.start()
            listener.failure.get(5, TimeUnit.SECONDS) // The accepted fixture has an EOF data stream.
            assertFalse(wrongLease.authenticated)
            assertTrue(wrongPid.authenticated)
            assertTrue(retired.authenticated)
            assertTrue(valid.authenticated)
            assertEquals(0, wrongPid.outputBytes.size())
            assertEquals(0, retired.outputBytes.size())
            assertEquals(listOf<Byte>(1), valid.outputBytes.toByteArray().toList())
            assertTrue(wrongLease.released && wrongPid.released && retired.released)
            assertFalse(valid.released)
            assertEquals(2, checks)
        } finally {
            listener.close()
        }
        assertTrue(valid.released)
    }

    @Test
    fun `closing cancels an unconnected listener without waiting for a client`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = Session(
            owner, id,
            awaitConnection = {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                false
            },
            onAbort = { release.countDown() },
        )
        val listener = WindowsPacketListener(owner, id, device(), { session }) { _, _ -> error("no client") }
        listener.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        listener.close()
        listener.close()
        assertTrue(session.released)
        assertFalse(listener.failure.isDone)
    }

    @Test
    fun `failed pipe recreation retains its native cleanup for listener close`() {
        val rejected = Session(owner, UUID.randomUUID())
        var opens = 0
        var released = 0
        val listener = WindowsPacketListener(
            owner, id, device(),
            openPipe = {
                opens++
                if (opens == 1) {
                    rejected
                } else {
                    throw WindowsPacketListenerStartFailure(AutoCloseable { released++ }, IllegalStateException("open"))
                }
            },
            requireOwner = { _, _ -> error("wrong lease") },
        )
        listener.start()
        assertTrue(listener.failure.get(5, TimeUnit.SECONDS) is WindowsPacketListenerStartFailure)
        listener.close()
        assertTrue(rejected.released)
        assertEquals(1, released)
    }

    private fun device() = WindowsOwnedPacketDevice(
        object : PacketTunnelDevice {
            override val name = "fixture"
            override fun readPacket(): ByteArray? = null
            override fun writePacket(packet: ByteArray) = error("unexpected packet")
            override fun close() = Unit
        },
        1,
    ) { timeout -> Thread.sleep(timeout) }

    private class Session(
        private val actualCaller: WindowsPipeCaller,
        private val actualLease: UUID,
        private val awaitConnection: () -> Boolean = { true },
        private val onAbort: () -> Unit = {},
    ) : WindowsPacketPipeSession {
        var authenticated = false
        var released = false
        val outputBytes = ByteArrayOutputStream()
        override val channel = object : WindowsPacketChannel {
            override val input = DataInputStream(ByteArrayInputStream(byteArrayOf()))
            override val output = DataOutputStream(outputBytes)
            override fun close() = abort()
        }
        override fun accept(cancelled: () -> Boolean): Boolean = awaitConnection()
        override fun readLeaseId(cancelled: () -> Boolean): UUID = actualLease
        override fun authenticate(): WindowsPipeCaller {
            authenticated = true
            return actualCaller
        }
        override fun abort() = onAbort()
        override fun close() {
            released = true
        }
    }
}
