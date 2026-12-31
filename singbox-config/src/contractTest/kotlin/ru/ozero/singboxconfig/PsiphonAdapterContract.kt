package ru.ozero.singboxconfig

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ru.ozero.singboxfmt.LocalProxyBean

object PsiphonAdapterContract {
    suspend fun check(create: (Process) -> LocalProxySession) {
        val bean = LocalProxyBean().apply {
            protocol = "psiphon"
            propagationChannelId = "channel"
            sponsorId = "sponsor"
            targetServerEntry = "ab".repeat(16)
        }
        val ready = Child("PSIPHON 12345\n")
        val session = create(ready)
        try {
            assertFalse(session.isReady())
            assertEquals(12345, session.start(bean))
            val config = ready.output.toString("UTF-8")
            assertTrue(config.contains(bean.propagationChannelId))
            assertTrue(config.contains(bean.sponsorId))
            assertTrue(config.contains(bean.targetServerEntry))
            assertTrue(session.isReady())
            assertTrue(session.verifyRoute(1080))
            assertFalse(session.verifyRoute(1081))
            ready.destroy()
            assertFalse(session.isReady())
            assertFalse(session.verifyRoute(1080))
        } finally {
            session.stop()
        }
        assertEquals(0, session.port)
        val exited = Child("").apply { destroy() }
        val stopped = create(exited)
        val exitError = assertFailsWith<IllegalStateException> { stopped.start(bean) }
        assertEquals("Psiphon exited during startup", exitError.message)
        assertFalse(stopped.isReady())
        assertEquals(0, stopped.port)
        for (message in listOf("PSIPHON 0\n", "PSIPHON 65536\n", "private-error\n")) {
            val child = Child(message)
            val failed = create(child)
            val error = assertFailsWith<IllegalStateException> { failed.start(bean) }
            assertEquals("Psiphon startup failed", error.message)
            assertFalse(failed.isReady())
            assertFalse(child.running)
            assertEquals(0, failed.port)
        }
    }

    private class Child(message: String) : Process() {
        private val input = ByteArrayInputStream(message.toByteArray())
        val output = ByteArrayOutputStream()

        @Volatile var running = true
        override fun getOutputStream() = output
        override fun getInputStream() = input
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = exitValue()
        override fun exitValue(): Int = if (running) throw IllegalThreadStateException() else 0
        override fun destroy() {
            running = false
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
    }
}
