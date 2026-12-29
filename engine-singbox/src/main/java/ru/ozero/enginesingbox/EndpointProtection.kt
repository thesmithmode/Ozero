package ru.ozero.enginesingbox

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import ru.ozero.enginescore.VpnSocketProtectorHolder
import java.io.Closeable
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal interface EndpointProtection : Closeable {
    val path: String
}

/** Matches sing/common/control/protect_unix.go. Any reply byte means success. */
internal fun <T> acknowledgeProtectedSocket(
    request: Int,
    descriptors: List<T>,
    output: OutputStream,
    protect: (T) -> Boolean,
) {
    val descriptor = descriptors.singleOrNull() ?: return
    if (request == 1 && protect(descriptor)) {
        output.write(1)
        output.flush()
    }
}

internal class AndroidEndpointProtection(
    serverFactory: (String) -> LocalServerSocket = ::LocalServerSocket,
) : EndpointProtection {
    private val name = "ozero-${UUID.randomUUID()}"
    override val path = "@$name"
    private val closed = AtomicBoolean()
    private val server: LocalServerSocket

    init {
        check(VpnSocketProtectorHolder.isBound())
        server = serverFactory(name)
        thread(name = "endpoint-protect", isDaemon = true) {
            while (!closed.get()) {
                val peer = runCatching { server.accept() }.getOrNull() ?: break
                runCatching { peer.use(::handle) }
            }
        }
    }

    private fun handle(peer: LocalSocket) {
        if (closed.get() || peer.peerCredentials.uid != Process.myUid()) return
        peer.soTimeout = 1_000
        val request = peer.inputStream.read()
        val descriptors = peer.ancillaryFileDescriptors.orEmpty().toList()
        try {
            acknowledgeProtectedSocket(request, descriptors, peer.outputStream) { descriptor ->
                ParcelFileDescriptor.dup(descriptor).use { fd ->
                    !closed.get() && VpnSocketProtectorHolder.protect(fd.fd)
                }
            }
        } finally {
            descriptors.forEach { descriptor -> runCatching { Os.close(descriptor) } }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { Os.shutdown(server.fileDescriptor, OsConstants.SHUT_RDWR) }
            server.close()
        }
    }
}
