package ru.ozero.desktop.engines.warp

import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpUdpMappingsTest {
    @Test
    fun `only the first delivered reply confirms each active destination`() {
        var now = 0L
        val mappings = WarpUdpMappings(2) { now }
        val target = InetSocketAddress("127.0.0.1", 1001)
        assertFalse(mappings.markDelivered(target))
        mappings.record(target, byteArrayOf(1))
        assertArrayEquals(byteArrayOf(1), mappings.replyAddress(target))
        assertTrue(mappings.markDelivered(target))
        mappings.record(target, byteArrayOf(1))
        assertArrayEquals(byteArrayOf(1), mappings.replyAddress(target))
        assertFalse(mappings.markDelivered(target))
        now += TimeUnit.MINUTES.toNanos(2)
        mappings.record(target, byteArrayOf(1))
        assertArrayEquals(byteArrayOf(1), mappings.replyAddress(target))
        assertTrue(mappings.markDelivered(target))
    }

    @Test
    fun `bounded destination history admits new peers and expires idle responses`() {
        var now = 0L
        val mappings = WarpUdpMappings(2) { now }
        val a = InetSocketAddress("127.0.0.1", 1001)
        val b = InetSocketAddress("127.0.0.1", 1002)
        val c = InetSocketAddress("127.0.0.1", 1003)
        mappings.record(a, byteArrayOf(1))
        mappings.record(b, byteArrayOf(2))
        mappings.record(a, byteArrayOf(3))
        mappings.record(c, byteArrayOf(4))
        assertNull(mappings.replyAddress(b))
        assertArrayEquals(byteArrayOf(3), mappings.replyAddress(a))
        assertArrayEquals(byteArrayOf(4), mappings.replyAddress(c))
        now += TimeUnit.MINUTES.toNanos(1)
        assertArrayEquals(byteArrayOf(3), mappings.replyAddress(a))
        now += TimeUnit.MINUTES.toNanos(1)
        assertArrayEquals(byteArrayOf(3), mappings.replyAddress(a))
        assertNull(mappings.replyAddress(c))
        now += TimeUnit.MINUTES.toNanos(2)
        assertNull(mappings.replyAddress(a))
        mappings.record(b, byteArrayOf(5))
        assertArrayEquals(byteArrayOf(5), mappings.replyAddress(b))
    }
}
