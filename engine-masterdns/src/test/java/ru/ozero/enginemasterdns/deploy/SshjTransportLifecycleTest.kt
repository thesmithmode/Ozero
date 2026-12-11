package ru.ozero.enginemasterdns.deploy

import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import io.mockk.verify
import java.io.File
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.Security
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SshjTransportLifecycleTest {
    @TempDir
    lateinit var temp: File

    @Test
    fun `closed transport rejects operations and repeated close is safe`() {
        val transport = SshjTransport(File(temp, "known_hosts"))
        transport.close()
        assertFailsWith<IllegalStateException> { transport.auth("user", charArrayOf()) }
        assertFailsWith<IllegalStateException> { transport.exec("status", 10L) }
        transport.close()
    }

    @Test
    fun `reconnect retains host pin and releases sessions for every exit state`() {
        val providers = Security.getProviders()
        val previous = providers.firstOrNull { it.name == "BC" }
        val registered = SshjTransport::class.java.getDeclaredField("bcRegistered").apply { isAccessible = true }
        val wasRegistered = registered.getBoolean(null)
        try {
            mockkConstructor(SSHClient::class) {
                val verifier = slot<HostKeyVerifier>()
                every { anyConstructed<SSHClient>().addHostKeyVerifier(capture(verifier)) } just Runs
                every { anyConstructed<SSHClient>().connect("test.invalid", 22) } just Runs
                every { anyConstructed<SSHClient>().disconnect() } just Runs
                every { anyConstructed<SSHClient>().authPassword("user", "fixture") } just Runs
                val session = mockk<Session>(relaxUnitFun = true)
                every { anyConstructed<SSHClient>().startSession() } returns session
                val hosts = File(temp, "state/known_hosts")
                val transport = SshjTransport(hosts)
                val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
                val key = generator.generateKeyPair().public
                try {
                    transport.connect("test.invalid", 22)
                    val unsupported = mockk<PublicKey>()
                    every { unsupported.algorithm } returns "unsupported"
                    assertFalse(verifier.captured.verify("unknown.invalid", 22, unsupported))
                    assertTrue(verifier.captured.verify("test.invalid", 22, key))
                    val saved = hosts.readText()
                    assertTrue(saved.contains("test.invalid"))
                    transport.close()
                    transport.connect("test.invalid", 22)
                    assertTrue(verifier.captured.verify("test.invalid", 22, key))
                    assertFalse(verifier.captured.verify("test.invalid", 22, generator.generateKeyPair().public))
                    assertEquals(saved, hosts.readText())
                    transport.auth("user", "fixture".toCharArray())
                    verifyExitHandling(transport, session)
                } finally {
                    transport.close()
                }
                verify(exactly = 2) { anyConstructed<SSHClient>().disconnect() }
            }
        } finally {
            if (Security.getProvider("BC") !== previous) {
                Security.removeProvider("BC")
                if (previous != null) Security.insertProviderAt(previous, providers.indexOf(previous) + 1)
            }
            registered.setBoolean(null, wasRegistered)
        }
    }

    private fun verifyExitHandling(transport: SshjTransport, session: Session) {
        val command = mockk<Session.Command>(relaxUnitFun = true)
        every { session.exec("status") } returns command
        every { command.inputStream } answers { "report".byteInputStream() }
        every { command.errorStream } answers { "warning".byteInputStream() }
        every { command.exitStatus } returns 0
        assertEquals("report", transport.exec("status", 25L))
        every { command.exitStatus } returns 1
        every { command.errorStream } throws IOException("broken stderr")
        assertEquals("report", transport.exec("status", 25L))
        every { command.inputStream } throws IOException("broken stdout")
        assertEquals("", transport.exec("status", 25L))
        every { command.exitStatus } returns null
        assertEquals("ERR_TIMEOUT|timeoutMs=25", transport.exec("status", 25L))
        verify(exactly = 4) { command.join(25L, TimeUnit.MILLISECONDS) }
        verify(exactly = 1) { command.close() }
        verify(exactly = 4) { session.close() }
    }
}
