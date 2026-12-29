package ru.ozero.enginesingbox

import android.os.Build
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.json.JSONObject
import ru.ozero.enginescore.EngineConfig
import ru.ozero.singboxconfig.PersistedProtocol
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EnterpriseVpnLifecycleEdgesTest {
    private val config = EngineConfig.Singbox(
        byteArrayOf(), PersistedProtocol.ENTERPRISE_VPN.id, profileId = 12L, proxyMode = true,
    )

    private fun Socket.readGreeting(): DataInputStream {
        soTimeout = 2000
        val reader = DataInputStream(getInputStream())
        check(reader.readUnsignedByte() == 5)
        check(reader.readUnsignedByte() == 1)
        check(reader.readUnsignedByte() == 2)
        return reader
    }

    @Test
    fun `default listener rejects a process that has already exited`() = runTest {
        val process = mockk<Process>()
        every { process.outputStream } returns ByteArrayOutputStream()
        every { process.inputStream } returns byteArrayOf().inputStream()
        every { process.exitValue() } returns 1
        val session = EnterpriseVpnSession(testEnterpriseBean(), config, File("unused"), launch = { process })

        assertFailsWith<IllegalStateException> { session.start(14000) }
        assertFalse(session.isReady())
        session.stop()
        verify(exactly = 0) { process.destroy() }
    }

    @Test
    fun `default listener retries an interrupted handshake and requires the credentials sent to the child`() = runTest {
        var alive = true
        var server: ServerSocket? = null
        val exchange = CompletableFuture<Pair<String, String>>()
        val input = object : ByteArrayOutputStream() {
            override fun close() {
                val listener = JSONObject(toString("UTF-8")).getJSONArray("inbounds").getJSONObject(0)
                val expected = listener.getJSONArray("users").getJSONObject(0)
                val socket = ServerSocket(listener.getInt("listen_port"), 1, InetAddress.getByName("127.0.0.1"))
                server = socket
                thread(isDaemon = true) {
                    try {
                        socket.accept().use { interrupted ->
                            interrupted.readGreeting()
                            interrupted.setSoLinger(true, 0)
                        }
                        socket.accept().use { downgrade ->
                            downgrade.readGreeting()
                            downgrade.getOutputStream().write(byteArrayOf(5, 0))
                        }
                        socket.accept().use { client ->
                            val reader = client.readGreeting()
                            val writer = client.getOutputStream()
                            writer.write(byteArrayOf(5, 2))
                            writer.flush()
                            check(reader.readUnsignedByte() == 1)
                            val user = ByteArray(reader.readUnsignedByte()).also(reader::readFully)
                                .toString(Charsets.UTF_8)
                            val password = ByteArray(reader.readUnsignedByte()).also(reader::readFully)
                                .toString(Charsets.UTF_8)
                            check(user == expected.getString("username") && password == expected.getString("password"))
                            writer.write(byteArrayOf(1, 0))
                            writer.flush()
                            exchange.complete(user to password)
                        }
                    } catch (error: Exception) {
                        exchange.completeExceptionally(error)
                    }
                }
                super.close()
            }
        }
        val process = mockk<Process>()
        every { process.outputStream } returns input
        every { process.inputStream } returns byteArrayOf().inputStream()
        every { process.exitValue() } answers { if (alive) throw IllegalThreadStateException() else 0 }
        every { process.destroy() } answers { alive = false }
        val session = EnterpriseVpnSession(testEnterpriseBean(), config, File("unused"), launch = { process })
        try {
            val bridge = JSONObject(session.start(14000)).getJSONArray("outbounds").getJSONObject(0)
            val (user, password) = exchange.get(2, TimeUnit.SECONDS)
            assertEquals(bridge.getString("username"), user)
            assertEquals(bridge.getString("password"), password)
            assertTrue(session.isReady())
        } finally {
            session.stop()
            server?.close()
        }
        assertFalse(session.isReady())
    }

    @Test
    fun `a stubborn child is forced to stop and repeated stop is harmless`() = runTest {
        var alive = true
        var destroys = 0
        val process = mockk<Process>()
        every { process.outputStream } returns ByteArrayOutputStream()
        every { process.inputStream } returns byteArrayOf().inputStream()
        every { process.exitValue() } answers { if (alive) throw IllegalThreadStateException() else 0 }
        every { process.destroy() } answers {
            destroys++
            if (destroys == 2) alive = false
        }
        every { process.destroyForcibly() } answers {
            alive = false
            process
        }
        val session = EnterpriseVpnSession(
            testEnterpriseBean(), config, File("unused"),
            launch = { process }, awaitListener = { _, _, _ -> true },
        )
        session.start(14000)
        assertTrue(session.isReady())
        session.stop()
        session.stop()
        assertFalse(session.isReady())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            verify(exactly = 1) { process.destroyForcibly() }
            verify(exactly = 1) { process.destroy() }
        } else {
            verify(exactly = 0) { process.destroyForcibly() }
            verify(exactly = 2) { process.destroy() }
        }
    }
}
