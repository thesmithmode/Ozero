package ru.ozero.enginesingbox

import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SingboxBinderRoundTripTest {
    private val request = WireParcel()
    private val response = WireParcel()
    private val remote = mockk<IBinder>()
    private val endpoint = EngineEndpoint()
    private val protector = object : ISingboxProtector.Stub() {
        var allowed = false
        override fun protect(socket: ParcelFileDescriptor?): Boolean {
            assertNull(socket)
            return allowed
        }
    }

    @BeforeEach
    fun prepare() {
        mockkStatic(Parcel::class)
        var calls = 0
        every { Parcel.obtain() } answers { if (calls++ % 2 == 0) request.parcel else response.parcel }
        every { remote.queryLocalInterface(any()) } returns null
        every { remote.transact(any(), any(), any(), 0) } answers {
            endpoint.onTransact(firstArg(), secondArg(), thirdArg(), 0)
        }
    }

    @AfterEach
    fun cleanup() {
        unmockkStatic(Parcel::class)
    }

    @Test
    fun `real AIDL proxy round trips owner scoped commands and stats through the service stub`() {
        val client = ISingboxEngineProcess.Stub.asInterface(remote)
        val owner = Long.MAX_VALUE - 10
        assertSame(remote, client.asBinder())
        assertFalse(client.runtimeRunning())
        assertNull(client.stats)
        assertTrue(client.startProxyModeIfIdle(owner, "probe", protector))
        assertFalse(client.startProxyModeIfIdle(owner + 1, "busy", protector))
        assertFalse(client.stopAndWait(owner + 1, 1500))
        assertTrue(client.runtimeRunning())
        assertEquals(271, client.processId())
        assertTrue(client.stopAndWait(owner, 3000))
        assertFalse(client.runtimeRunning())

        client.startWithConfig(7, null, "inline", protector)
        client.startWithConfigFile(8, null, "config.json", protector)
        client.startProxyMode(9, "proxy", protector)
        assertEquals(listOf("probe", "inline", "config.json", "proxy"), endpoint.configs)
        assertEquals(9L, endpoint.owner)
        assertEquals(3000L, endpoint.timeout)
        assertEquals(SingboxStats(true, 11, 12, 13, 14, 15), client.stats)
        client.stop(9)
        client.clearRouteEventsBefore(42L)
        assertEquals(42L, endpoint.clearBefore)
        assertFalse(client.runtimeRunning())
        assertEquals(request.recycles, response.recycles)
        assertEquals(16, request.recycles)
        assertTrue(request.values.isEmpty())
        assertTrue(response.values.isEmpty())
    }

    @Test
    fun `protector interface lookup distinguishes a local implementation from a remote endpoint`() {
        assertNull(ISingboxProtector.Stub.asInterface(null))
        assertNull(ISingboxEngineProcess.Stub.asInterface(null))
        every { remote.queryLocalInterface(any()) } returns protector
        assertSame(protector, ISingboxProtector.Stub.asInterface(remote))
        assertSame(remote, ISingboxEngineProcess.Stub.asInterface(remote).asBinder())
        every { remote.queryLocalInterface(any()) } returns endpoint
        assertSame(endpoint, ISingboxEngineProcess.Stub.asInterface(remote))
        every { remote.transact(any(), any(), any(), 0) } answers {
            protector.onTransact(firstArg(), secondArg(), thirdArg(), 0)
        }

        val client = ISingboxProtector.Stub.asInterface(remote)
        assertSame(remote, client.asBinder())
        assertFalse(client.protect(null))
        protector.allowed = true
        assertTrue(client.protect(null))
        assertEquals(2, request.recycles)
        assertEquals(2, response.recycles)
    }

    @Test
    fun `both descriptors are discoverable before user transactions and unknown codes are declined`() {
        assertTrue(endpoint.onTransact(IBinder.INTERFACE_TRANSACTION, request.parcel, response.parcel, 0))
        assertEquals(ISingboxEngineProcess.DESCRIPTOR, response.parcel.readString())
        assertTrue(protector.onTransact(IBinder.INTERFACE_TRANSACTION, request.parcel, response.parcel, 0))
        assertEquals(ISingboxProtector.DESCRIPTOR, response.parcel.readString())
        assertFalse(endpoint.onTransact(0, request.parcel, response.parcel, 0))
        assertFalse(protector.onTransact(0, request.parcel, response.parcel, 0))
        request.parcel.writeInterfaceToken(ISingboxEngineProcess.DESCRIPTOR)
        assertFalse(endpoint.onTransact(IBinder.LAST_CALL_TRANSACTION, request.parcel, response.parcel, 0))
        request.parcel.writeInterfaceToken(ISingboxProtector.DESCRIPTOR)
        assertFalse(protector.onTransact(IBinder.LAST_CALL_TRANSACTION, request.parcel, response.parcel, 0))
    }

    @Test
    fun `remote failure recycles both parcels after serializing a nonnull file descriptor`() {
        val failure = IllegalStateException("disconnected")
        every { remote.transact(any(), any(), any(), 0) } throws failure
        val socket = mockk<ParcelFileDescriptor>(relaxed = true)
        val client = ISingboxEngineProcess.Stub.asInterface(remote)
        val guard = ISingboxProtector.Stub.asInterface(remote)

        assertSame(
            failure,
            assertFailsWith<IllegalStateException> {
                client.startWithConfig(7, socket, "config", protector)
            },
        )
        assertSame(failure, assertFailsWith<IllegalStateException> { guard.protect(socket) })

        verify(exactly = 2) { socket.writeToParcel(request.parcel, 0) }
        assertEquals(2, request.recycles)
        assertEquals(2, response.recycles)
    }

    private class WireParcel {
        val parcel = mockk<Parcel>()
        val values = ArrayDeque<Any>()
        var recycles = 0

        init {
            every { parcel.writeInterfaceToken(any()) } answers { values.addLast(firstArg<String>()) }
            every { parcel.enforceInterface(any()) } answers { assertEquals(firstArg<String>(), values.removeFirst()) }
            every { parcel.writeString(any()) } answers { values.addLast(firstArg<String>()) }
            every { parcel.readString() } answers { values.removeFirst() as String }
            every { parcel.writeInt(any()) } answers { values.addLast(firstArg<Int>()) }
            every { parcel.readInt() } answers { values.removeFirst() as Int }
            every { parcel.writeLong(any()) } answers { values.addLast(firstArg<Long>()) }
            every { parcel.readLong() } answers { values.removeFirst() as Long }
            every { parcel.writeStrongInterface(any()) } answers {
                val local = firstArg<IInterface>()
                val binder = mockk<IBinder>()
                every { binder.queryLocalInterface(any()) } returns local
                values.addLast(binder)
            }
            every { parcel.readStrongBinder() } answers { values.removeFirst() as IBinder }
            every { parcel.writeNoException() } answers { values.addLast(Unit) }
            every { parcel.readException() } answers { assertSame(Unit, values.removeFirst()) }
            every { parcel.recycle() } answers {
                recycles++
                values.clear()
            }
        }
    }

    private class EngineEndpoint : ISingboxEngineProcess.Stub() {
        var owner: Long? = null
        var timeout = 0L
        val configs = mutableListOf<String>()
        var clearBefore: Long? = null

        override fun startWithConfig(id: Long, fd: ParcelFileDescriptor?, config: String, guard: ISingboxProtector) {
            assertNull(fd)
            startProxyMode(id, config, guard)
        }

        override fun startWithConfigFile(id: Long, fd: ParcelFileDescriptor?, path: String, guard: ISingboxProtector) {
            assertNull(fd)
            startProxyMode(id, path, guard)
        }

        override fun startProxyMode(id: Long, config: String, guard: ISingboxProtector) {
            owner = id
            configs.add(config)
        }

        override fun startProxyModeIfIdle(id: Long, config: String, guard: ISingboxProtector): Boolean {
            if (owner != null) return false
            startProxyMode(id, config, guard)
            return true
        }

        override fun stop(id: Long) {
            if (owner == id) owner = null
        }

        override fun stopAndWait(id: Long, timeoutMs: Long): Boolean {
            timeout = timeoutMs
            stop(id)
            return owner == null
        }

        override fun runtimeRunning() = owner != null
        override fun processId() = 271
        override fun getRouteEvents(): Array<String> = emptyArray()
        override fun clearRouteEventsBefore(cutoffNanos: Long) {
            clearBefore = cutoffNanos
        }
        override fun getStats() = if (runtimeRunning()) SingboxStats(true, 11, 12, 13, 14, 15) else null
    }
}
