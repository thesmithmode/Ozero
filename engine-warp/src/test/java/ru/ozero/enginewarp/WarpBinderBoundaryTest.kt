package ru.ozero.enginewarp

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class WarpBinderBoundaryTest {
    @get:Rule val folder = TemporaryFolder()

    private val endpoint = EngineEndpoint()
    private val flagsReceived = mutableListOf<Int>()

    // Keep the stub behind a separate Binder so asInterface must use the generated parcel protocol.
    private val transport = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            flagsReceived += flags
            return endpoint.onTransact(code, data, reply, flags)
        }
    }
    private val remote = IWarpEngineProcess.Stub.asInterface(transport)

    private fun descriptor(size: Int): ParcelFileDescriptor {
        val file = folder.newFile().apply { writeBytes(ByteArray(size)) }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    @Test
    fun localAndRemoteBindingPreserveInterfaceIdentityAndRejectUnknownTransactions() {
        assertNull(IWarpEngineProcess.Stub.asInterface(null))
        assertSame(endpoint, IWarpEngineProcess.Stub.asInterface(endpoint.asBinder()))
        assertNotSame(endpoint, remote)
        assertSame(transport, remote.asBinder())
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            assertTrue(transport.transact(IBinder.INTERFACE_TRANSACTION, data, reply, 0))
            assertEquals(IWarpEngineProcess.DESCRIPTOR, reply.readString())
            assertFalse(transport.transact(0, data, reply, 0))
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    @Test
    fun proxySessionPreservesArgumentsResetOrderAndOneWayTermination() {
        assertEquals("test-version", remote.version())
        assertEquals(0, remote.startProxy("proxy", "ini", "path", 65535))
        remote.resetProxyGlobals()
        remote.stopProxy()
        remote.forceTerminate()

        assertEquals(listOf("proxy:proxy:ini:path:65535", "reset", "stop", "terminate"), endpoint.events)
        assertEquals(listOf(0, 0, 0, 0, IBinder.FLAG_ONEWAY), flagsReceived)
    }

    @Test
    fun tunnelStartAndStopRoundTripInputDescriptorAndZeroHandle() {
        descriptor(13).use { input ->
            assertEquals(0, remote.turnOn(input, "tun", "settings", "dir"))
        }
        assertNotNull(endpoint.received).use { assertEquals(13L, it.statSize) }
        remote.turnOff(0)
        assertEquals(listOf("tun:tun:settings:dir", "off:0"), endpoint.events)
        assertEquals(-1, remote.turnOn(null, "missing", "empty", "dir"))
        assertNull(endpoint.received)
    }

    @Test
    fun separateSocketLookupsPreserveFamilyAndMissingDescriptors() {
        endpoint.v4 = descriptor(4)
        endpoint.v6 = descriptor(6)
        assertNotNull(remote.socketV4Fd(0)).use { assertEquals(4L, it.statSize) }
        assertNotNull(remote.socketV6Fd(0)).use { assertEquals(6L, it.statSize) }
        assertNull(remote.socketV4Fd(-1))
        assertNull(remote.socketV6Fd(-1))
    }

    @Test
    fun combinedResponseRetainsEachSocketIndependentlyAndDistinguishesMissingResult() {
        for (mask in 0..3) {
            val v4 = mask and 1 != 0
            val v6 = mask and 2 != 0
            endpoint.v4 = if (v4) descriptor(4) else null
            endpoint.v6 = if (v6) descriptor(6) else null
            descriptor(17).use { input ->
                val result = assertNotNull(remote.turnOnAndGetSockets(input, "wg", "ini", "dir"))
                assertCombinedSockets(result, v4, v6, mask)
            }
            assertNotNull(endpoint.received).use { assertEquals(17L, it.statSize) }
            assertEquals("combined:wg:ini:dir", endpoint.events.last())
        }
        assertNull(remote.turnOnAndGetSockets(null, "missing", "", ""))
    }

    private fun assertCombinedSockets(result: WarpTurnOnResult, v4: Boolean, v6: Boolean, mask: Int) {
        result.socketV4.use { four ->
            result.socketV6.use { six ->
                assertEquals(0, result.handle)
                assertEquals(if (v4) 4L else null, four?.statSize)
                assertEquals(if (v6) 6L else null, six?.statSize)
                val expectedContents = if (mask == 0) 0 else Parcelable.CONTENTS_FILE_DESCRIPTOR
                assertEquals(expectedContents, result.describeContents())
            }
        }
    }

    @Test
    fun unrelatedLocalInterfaceFallsBackToParcelTransport() {
        transport.attachInterface(android.os.IInterface { endpoint }, IWarpEngineProcess.DESCRIPTOR)
        val client = IWarpEngineProcess.Stub.asInterface(transport)
        assertEquals("test-version", client.version())
        assertEquals(listOf(0), flagsReceived)
    }

    @Test
    fun defaultInterfaceHasNoRemoteIdentityOrUsableSockets() {
        val fallback = IWarpEngineProcess.Default()
        assertNull(fallback.asBinder())
        assertNull(fallback.version())
        assertNull(fallback.socketV4Fd(0))
        assertNull(fallback.socketV6Fd(0))
        assertNull(fallback.turnOnAndGetSockets(null, "test", "", ""))
        assertNull(IWarpEngineProcess.Stub.asInterface(fallback.asBinder()))
    }

    private class EngineEndpoint : IWarpEngineProcess.Stub() {
        val events = mutableListOf<String>()
        var received: ParcelFileDescriptor? = null
        var v4: ParcelFileDescriptor? = null
        var v6: ParcelFileDescriptor? = null

        override fun turnOn(tunFd: ParcelFileDescriptor?, name: String, iniConfig: String, uapiPath: String): Int {
            events += "tun:$name:$iniConfig:$uapiPath"
            received = tunFd
            return if (tunFd == null) -1 else 0
        }

        override fun turnOnAndGetSockets(
            tunFd: ParcelFileDescriptor?,
            name: String,
            iniConfig: String,
            uapiPath: String,
        ): WarpTurnOnResult? {
            events += "combined:$name:$iniConfig:$uapiPath"
            received = tunFd
            return if (tunFd == null) null else WarpTurnOnResult(0, v4, v6)
        }

        override fun socketV4Fd(handle: Int) = if (handle == 0) v4 else null
        override fun socketV6Fd(handle: Int) = if (handle == 0) v6 else null
        override fun version() = "test-version"
        override fun turnOff(handle: Int) {
            events += "off:$handle"
        }
        override fun startProxy(name: String, iniConfig: String, uapiPath: String, port: Int): Int {
            events += "proxy:$name:$iniConfig:$uapiPath:$port"
            return 0
        }
        override fun resetProxyGlobals() {
            events += "reset"
        }
        override fun stopProxy() {
            events += "stop"
        }
        override fun forceTerminate() {
            events += "terminate"
        }
    }
}
