package ru.ozero.enginesingbox

import android.net.Credentials
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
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
    private val protectedDescriptors = mutableListOf<Int>()
    private val protector = VpnSocketProtector {
        protectedDescriptors += it
        true
    }
    private val accepted = CountDownLatch(1)
    private val server = mockk<LocalServerSocket>()

    @Before
    fun setUp() {
        every { server.accept() } answers {
            accepted.countDown()
            throw IOException("closed")
        }
        every { server.close() } returns Unit
        every { server.fileDescriptor } returns FileDescriptor()
        mockkStatic(Os::class)
        every { Os.shutdown(any(), any()) } returns Unit
        every { Os.close(any()) } returns Unit
    }

    @After
    fun tearDown() {
        VpnSocketProtectorHolder.unbind(protector)
        unmockkStatic(Os::class)
    }

    @Test
    fun refusesToOpenWhenNoVpnProtectorIsBound() {
        assertFailsWith<IllegalStateException> { AndroidEndpointProtection { server } }
        verify(exactly = 0) { server.accept() }
    }

    @Test
    fun continuesAcceptingPeersAfterHandlerThrows() {
        VpnSocketProtectorHolder.bind(protector)
        val broken = mockk<LocalSocket>(relaxed = true)
        val next = mockk<LocalSocket>(relaxed = true)
        val credentials = mockk<Credentials>()
        every { broken.peerCredentials } throws IOException("peer disconnected")
        every { next.peerCredentials } returns credentials
        every { credentials.uid } returns Process.myUid() + 1
        var calls = 0
        every { server.accept() } answers {
            when (calls++) {
                0 -> broken
                1 -> next
                else -> {
                    accepted.countDown()
                    throw IOException("closed")
                }
            }
        }
        val endpoint = AndroidEndpointProtection { server }
        try {
            assertTrue(accepted.await(3, TimeUnit.SECONDS))
            verify(exactly = 1) { broken.close() }
            verify(exactly = 1) { next.close() }
            verify(exactly = 1) { next.peerCredentials }
            assertTrue(protectedDescriptors.isEmpty())
        } finally {
            endpoint.close()
        }
    }

    @Test
    fun rejectsForeignPeersWithoutReadingTheirDescriptors() {
        VpnSocketProtectorHolder.bind(protector)
        val endpoint = AndroidEndpointProtection { server }
        try {
            assertTrue(accepted.await(3, TimeUnit.SECONDS))
            val peer = mockk<LocalSocket>()
            val credentials = mockk<Credentials>()
            every { peer.peerCredentials } returns credentials
            every { credentials.uid } returns Process.myUid() + 1
            handle(endpoint, peer)
            verify(exactly = 0) { peer.inputStream }
            assertTrue(protectedDescriptors.isEmpty())
        } finally {
            endpoint.close()
            endpoint.close()
        }
        verify(exactly = 1) { server.close() }
    }

    @Test
    fun protectsSingleDescriptorBeforeAcknowledgingAndClosesBothCopies() {
        VpnSocketProtectorHolder.bind(protector)
        val endpoint = AndroidEndpointProtection { server }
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
            assertTrue(protectedDescriptors == listOf(42))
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
        val endpoint = AndroidEndpointProtection { server }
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
        val endpoint = AndroidEndpointProtection { server }
        try {
            assertTrue(accepted.await(3, TimeUnit.SECONDS))
            val first = FileDescriptor()
            val second = FileDescriptor()
            val output = ByteArrayOutputStream()
            val peer = peer(first, output)
            every { peer.ancillaryFileDescriptors } returns arrayOf(first, second)
            handle(endpoint, peer)
            assertTrue(output.toByteArray().isEmpty())
            assertTrue(protectedDescriptors.isEmpty())
            verify(exactly = 1) { Os.close(first) }
            verify(exactly = 1) { Os.close(second) }
        } finally {
            endpoint.close()
        }
    }

    @Test
    fun duplicationFailureStillClosesReceivedDescriptor() {
        VpnSocketProtectorHolder.bind(protector)
        val endpoint = AndroidEndpointProtection { server }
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
            assertTrue(protectedDescriptors.isEmpty())
            verify(exactly = 1) { Os.close(descriptor) }
        } finally {
            endpoint.close()
            unmockkStatic(ParcelFileDescriptor::class)
        }
    }

    @Test
    fun closedEndpointRejectsPeersAndStillClosesServerWhenShutdownFails() {
        VpnSocketProtectorHolder.bind(protector)
        val endpoint = AndroidEndpointProtection { server }
        assertTrue(accepted.await(3, TimeUnit.SECONDS))
        every { Os.shutdown(any(), any()) } throws IOException("shutdown failed")
        endpoint.close()
        val peer = mockk<LocalSocket>()
        handle(endpoint, peer)
        verify(exactly = 0) { peer.peerCredentials }
        verify(exactly = 1) { server.close() }
    }

    @Test
    fun invalidRequestAndMissingDescriptorsReceiveNoAcknowledgement() {
        VpnSocketProtectorHolder.bind(protector)
        val endpoint = AndroidEndpointProtection { server }
        try {
            assertTrue(accepted.await(3, TimeUnit.SECONDS))
            val descriptor = FileDescriptor()
            val output = ByteArrayOutputStream()
            val peer = peer(descriptor, output)
            every { peer.inputStream } returns ByteArrayInputStream(byteArrayOf(0))
            handle(endpoint, peer)
            verify(exactly = 1) { Os.close(descriptor) }
            every { peer.inputStream } returns ByteArrayInputStream(byteArrayOf(1))
            every { peer.ancillaryFileDescriptors } returns null
            handle(endpoint, peer)
            assertTrue(output.toByteArray().isEmpty())
            assertTrue(protectedDescriptors.isEmpty())
        } finally {
            endpoint.close()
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
