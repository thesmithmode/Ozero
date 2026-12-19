package ru.ozero.desktop.vpn.routing

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UpstreamDnsReconnectBoundaryTest {
    private val host = "edge.test"
    private val ipv4 = byteArrayOf(10, 20, 30, 40)

    @Test
    fun `only reachable internet class answers survive alias expansion`() {
        val records = listOf(
            alias(host, "first.test"), alias(host, "FIRST.test"),
            alias("first.test", "origin.test"), alias("other.test", "untrusted.test"),
            record("origin.test", 1, ipv4), record("origin.test", 1, byteArrayOf(1, 1, 1, 1), 3),
            record("untrusted.test", 1, byteArrayOf(2, 2, 2, 2)),
            record("origin.test", 28, ByteArray(16)), record("origin.test", 16, byteArrayOf(0)),
        )
        assertEquals(listOf("10.20.30.40"), addresses(packet(records)))
        assertTrue(addresses(packet(listOf(record(host, 1, ipv4, 3)))).isEmpty())
    }

    @Test
    fun `cyclic ambiguous and excessive aliases fail without poisoning a later clean answer`() {
        val eight = (1..8).map { alias(if (it == 1) host else "a${it - 1}.test", "a$it.test") }
        val clean = packet(eight + record("a8.test", 1, ipv4))
        for (invalid in listOf(
            listOf(alias(host, "one.test"), alias(host, "two.test")),
            listOf(alias(host, "one.test"), alias("one.test", host)),
            listOf(alias(host, "one.test"), record(host, 1, ipv4)),
            listOf(alias(host, "one.test"), alias("one.test", "two.test"), record("one.test", 28, ByteArray(16))),
            listOf(record(host, 5, byteArrayOf(0))),
            eight + alias("a8.test", "a9.test"),
            listOf(record(host, 5, name("origin.test") + byteArrayOf(0))),
            listOf(record(host, 28, ByteArray(15))),
            listOf(
                record("a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(63) + "." + "d".repeat(63), 1, ipv4),
            ),
        )) {
            assertThrows(IllegalArgumentException::class.java) { addresses(packet(invalid)) }
            assertEquals(listOf("10.20.30.40"), addresses(clean))
        }
    }

    @Test
    fun `rejects response truncation and a question from the wrong class`() {
        val empty = packet(emptyList())
        val valid = packet(listOf(record(host, 1, ipv4)))
        for (length in 0 until valid.size) {
            assertThrows(IllegalArgumentException::class.java) { addresses(valid.copyOf(length)) }
        }
        assertThrows(IllegalArgumentException::class.java) { addresses(empty.clone().also { it[it.lastIndex] = 3 }) }
        assertThrows(IllegalArgumentException::class.java) {
            addresses(valid.copyOf(DnsOverHttpsUpstreamResolver.MAX_RESPONSE_BYTES + 1))
        }
    }

    @Test
    fun `interrupt cancels only the active lookup and a new connection starts with fresh callbacks`() {
        val started = CountDownLatch(1)
        val released = CountDownLatch(1)
        val cancellations = AtomicInteger()
        val firstScope = AtomicReference<UpstreamDnsCancellation>()
        val interruption = AtomicReference<Throwable>()
        val interrupted = AtomicBoolean()
        val resolver = UpstreamBypassResolver(scopedLookup = { name, scope ->
            if (name == host) {
                firstScope.set(scope)
                scope.register { cancellations.incrementAndGet() }
                started.countDown()
                check(released.await(10, TimeUnit.SECONDS))
            }
            arrayOf(InetAddress.getByAddress(ipv4))
        })
        val caller = thread(isDaemon = true) {
            interruption.set(runCatching { resolver.resolve(listOf(host)) }.exceptionOrNull())
            interrupted.set(Thread.currentThread().isInterrupted)
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            caller.interrupt()
            caller.join(5_000)
            assertFalse(caller.isAlive)
            assertTrue(interruption.get() is RouteConfigurationException)
            assertTrue(interruption.get().cause is InterruptedException)
            assertTrue(interrupted.get())
            assertEquals(1, cancellations.get())
            firstScope.get().cancel()
            firstScope.get().register { cancellations.incrementAndGet() }
            assertEquals(2, cancellations.get())
            assertEquals(listOf("10.20.30.40/32"), resolver.resolve(listOf("new.test")))
            assertEquals(2, cancellations.get())
        } finally {
            released.countDown()
            caller.interrupt()
            caller.join(5_000)
        }
    }

    @Test
    fun `lookup failures are isolated from optional host batches and invalid time budgets`() {
        val unavailable = AssertionError("resolver worker failed")
        val resolver = UpstreamBypassResolver(lookup = { name ->
            if (name == host) throw unavailable
            arrayOf(InetAddress.getByAddress(ipv4))
        })
        val required = assertThrows(RouteConfigurationException::class.java) { resolver.resolve(listOf(host)) }
        assertSame(unavailable, required.cause)
        assertEquals(listOf("10.20.30.40/32"), resolver.resolve(listOf("good.test"), listOf(host, "bad host")))
        assertThrows(IllegalArgumentException::class.java) { resolver.resolveWithTimeout(listOf(host), 0) }
        assertThrows(IllegalArgumentException::class.java) {
            resolver.resolve(listOf(List(4) { "a".repeat(63) }.joinToString(".")))
        }
    }

    private fun addresses(packet: ByteArray) = DnsMessage.addresses(packet, host, 1, 7).map { it.hostAddress }

    private fun name(value: String) = bytes {
        value.split('.').forEach {
            writeByte(it.length)
            writeBytes(it)
        }
        writeByte(0)
    }

    private fun alias(from: String, to: String) = record(from, 5, name(to))

    private fun record(owner: String, type: Int, data: ByteArray, recordClass: Int = 1) = bytes {
        write(name(owner))
        writeShort(type)
        writeShort(recordClass)
        writeInt(60)
        writeShort(data.size)
        write(data)
    }

    private fun packet(answers: List<ByteArray>) = bytes {
        val query = DnsMessage.query(host, 1, 7)
        query[2] = 0x81.toByte()
        query[7] = answers.size.toByte()
        write(query)
        answers.forEach { write(it) }
    }

    private fun bytes(write: DataOutputStream.() -> Unit): ByteArray {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use(write)
        return output.toByteArray()
    }
}
