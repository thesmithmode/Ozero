package ru.ozero.desktop.engines.singbox

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import ru.ozero.desktop.InstalledDnsProbe

/** Handles concurrent connections from sing-box's TCP resolver, including abandoned speculative dials. */
internal class LoopbackDnsResponder : AutoCloseable {
    private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val port = listener.localPort
    private val answers = AtomicInteger()
    val answerCount get() = answers.get()
    private val workers = Executors.newFixedThreadPool(4)
    private val acceptor = Executors.newSingleThreadExecutor()
    private val serving = acceptor.submit {
        while (!listener.isClosed) {
            val client = try {
                listener.accept()
            } catch (closed: SocketException) {
                if (!listener.isClosed) throw closed
                break
            }
            workers.execute { answer(client) }
        }
    }

    private fun answer(client: Socket) {
        try {
            client.use {
                it.soTimeout = 2_000
                val input = DataInputStream(it.getInputStream())
                val query = input.readNBytes(input.readUnsignedShort())
                // The resolver assigns its own transaction ID. Match the question (ozero.test IN A).
                val question = InstalledDnsProbe.query.drop(14)
                if (query.drop(12).take(question.size) != question) return
                val response = InstalledDnsProbe.response.copyOf()
                query.copyInto(response, destinationOffset = 2, endIndex = 2)
                answers.incrementAndGet()
                it.getOutputStream().write(response)
            }
        } catch (_: IOException) {
            // The resolver closes unused TCP connections. The caller verifies the actual answer over SOCKS.
        }
    }

    override fun close() {
        listener.close()
        acceptor.shutdown()
        try {
            serving.get(5, TimeUnit.SECONDS)
        } finally {
            workers.shutdown()
            check(workers.awaitTermination(6, TimeUnit.SECONDS)) { "DNS responders did not stop" }
        }
    }
}
