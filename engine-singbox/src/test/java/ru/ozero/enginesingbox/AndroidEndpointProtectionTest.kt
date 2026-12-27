package ru.ozero.enginesingbox

import android.net.Credentials
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.enginescore.VpnSocketProtector
import ru.ozero.enginescore.VpnSocketProtectorHolder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AndroidEndpointProtectionTest {
    private val protected = mutableListOf<Int>()
    private val protector = VpnSocketProtector {
        protected += it
        true
    }
    private val accepted = CountDownLatch(1)

    @Before
    fun setUp() {
        mockkConstructor(LocalServerSocket::class)
        every { anyConstructed<LocalServerSocket>().accept() } answers {
            accepted.countDown()
            throw IOException("closed")
        }
        every { anyConstructed<LocalServerSocket>().close() } returns Unit
        every { anyConstructed<LocalServerSocket>().fileDescriptor } returns FileDescriptor()
        mockkStatic(Os::class)
        every { Os.shutdown(any(), any()) } returns Unit
        every { Os.close(any()) } returns Unit
    }

    @After
    fun tearDown() {
        VpnSocketProtectorHolder.unbind(protector)
        unmockkStatic(Os::class)
        unmockkConstructor(LocalServerSocket::class)
    }

    @Test
    fun refusesToOpenWhenNoVpnProtectorIsBound() {
        assertFailsWith<IllegalStateException> { AndroidEndpointProtection() }
    }

    @Test
    fun rejectsForeignPeersWithoutReadingTheirDescriptors() {
        VpnSocketProtectorHolder.bind(protector)
        val endpoint = AndroidEndpointProtection()
        try {
            assertTrue(accepted.await(3, TimeUnit.SECONDS))
            val peer = mockk<LocalSocket>()
            val credentials = mockk<Credentials>()
            every { peer.peerCredentials } returns credentials
            every { credentials.uid } returns Process.myUid() + 1
            handle(endpoint, peer)
            verify(exactly = 0) { peer.inputStream }
            assertTrue(protected.isEmpty())
        } finally {
            endpoint.close()
            endpoint.close()
        }
        verify(exactly = 1) { anyConstructed<LocalServerSocket>().close() }
    }

    @Test
    fun protectsSingleDescriptorBeforeAcknowledgingAndClosesBothCopies() {
        VpnSocketProtectorHolder.bind(protector)
        val endpoint = AndroidEndpointProtection()
        mockkStatic(ParcelFileDescriptor::class)
        try {
            assertTrue(accepted.await(3, TimeUnit.SECONDS))
            val descriptor = FileDescriptor()
            val duplicate = mockk<ParcelFileDescriptor>()
            every { ParcelFileDescriptor.dup(descriptor) } returns duplicate
            every { duplicate.fd } returns 42
            every { duplicate.close() } returns Unit
            val output = ByteArrayOutputStream()
            val peer = peer(descriptor, output)
            handle(endpoint, peer)
            assertContentEquals(byteArrayOf(1), output.toByteArray())
            assertTrue(protected == listOf(42))
            verify(exactly = 1) { duplicate.close() }
            verify(exactly = 1) { Os.close(descriptor) }
        } finally {
            endpoint.close()
            unmockkStatic(ParcelFileDescriptor::class)
        }
    }

    @Test
    fun failedProtectionSendsNoAcknowledgementButStillClosesDescriptors() {
        val refusing = VpnSocketProtector { false }
        VpnSocketProtectorHolder.bind(refusing)
        val endpoint = AndroidEndpointProtection()
        mockkStatic(ParcelFileDescriptor::class)
        try {
            assertTrue(accepted.await(3, TimeUnit.SECONDS))
            val descriptor = FileDescriptor()
            val duplicate = mockk<ParcelFileDescriptor>()
            every { ParcelFileDescriptor.dup(descriptor) } returns duplicate
            every { duplicate.fd } returns 42
            every { duplicate.close() } returns Unit
            val output = ByteArrayOutputStream()
            handle(endpoint, peer(descriptor, output))
            assertTrue(output.toByteArray().isEmpty())
            verify(exactly = 1) { duplicate.close() }
            verify(exactly = 1) { Os.close(descriptor) }
        } finally {
            endpoint.close()
            VpnSocketProtectorHolder.unbind(refusing)
            unmockkStatic(ParcelFileDescriptor::class)
        }
    }

    @Test
    fun malformedDescriptorSetIsRejectedAndEveryReceivedDescriptorIsClosed() {
        VpnSocketProtectorHolder.bind(protector)
        val endpoint = AndroidEndpointProtection()
        try {
            assertTrue(accepted.await(3, TimeUnit.SECONDS))
            val first = FileDescriptor()
            val second = FileDescriptor()
            val output = ByteArrayOutputStream()
            val peer = peer(first, output)
            every { peer.ancillaryFileDescriptors } returns arrayOf(first, second)
            handle(endpoint, peer)
            assertTrue(output.toByteArray().isEmpty())
            assertTrue(protected.isEmpty())
            verify(exactly = 1) { Os.close(first) }
            verify(exactly = 1) { Os.close(second) }
        } finally {
            endpoint.close()
        }
    }

    @Test
    fun duplicationFailureStillClosesReceivedDescriptor() {
        VpnSocketProtectorHolder.bind(protector)
        val endpoint = AndroidEndpointProtection()
        mockkStatic(ParcelFileDescriptor::class)
        try {
            assertTrue(accepted.await(3, TimeUnit.SECONDS))
            val descriptor = FileDescriptor()
            every { ParcelFileDescriptor.dup(descriptor) } throws IOException("dup failed")
            val output = ByteArrayOutputStream()
            assertFailsWith<java.lang.reflect.InvocationTargetException> {
                handle(endpoint, peer(descriptor, output))
            }
            assertTrue(output.toByteArray().isEmpty())
            assertTrue(protected.isEmpty())
            verify(exactly = 1) { Os.close(descriptor) }
        } finally {
            endpoint.close()
            unmockkStatic(ParcelFileDescriptor::class)
        }
    }

    private fun peer(descriptor: FileDescriptor, output: ByteArrayOutputStream): LocalSocket {
        val peer = mockk<LocalSocket>(relaxed = true)
        val credentials = mockk<Credentials>()
        every { peer.peerCredentials } returns credentials
        every { credentials.uid } returns Process.myUid()
        every { peer.inputStream } returns ByteArrayInputStream(byteArrayOf(1))
        every { peer.ancillaryFileDescriptors } returns arrayOf(descriptor)
        every { peer.outputStream } returns output
        return peer
    }

    private fun handle(endpoint: AndroidEndpointProtection, peer: LocalSocket) {
        val method = AndroidEndpointProtection::class.java.getDeclaredMethod("handle", LocalSocket::class.java)
        method.isAccessible = true
        method.invoke(endpoint, peer)
    }
}
