package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Pointer
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

internal class UrnetworkDesktopSharedTrafficReaderTest {
    @Test
    fun `an authorized device request distinguishes unloaded actual zero stale and malformed counts`() {
        val fake = TrafficApi()
        var now = 0L
        val reader = UrnetworkDesktopSharedTrafficReader(fake.api, 19) { now }
        reader.use {
            assertEquals(UrnetworkServiceLoad.LOADING to null, reader.read())
            assertEquals(1, fake.requests.size)
            assertEquals(1, fake.getApiCalls)
            repeat(8) { reader.read() }
            assertEquals(1, fake.requests.size)
            fake.requests.last().success(0)
            assertEquals(UrnetworkServiceLoad.READY to UrnetworkDesktopSharedTraffic(0, false), reader.read())
            now = TimeUnit.SECONDS.toNanos(29)
            reader.read()
            assertEquals(1, fake.requests.size)
            now = TimeUnit.SECONDS.toNanos(30)
            reader.read()
            assertEquals(2, fake.requests.size)
            fake.requests.last().complete(null, "private provider error")
            assertEquals(UrnetworkServiceLoad.READY to UrnetworkDesktopSharedTraffic(0, true), reader.read())
            now = TimeUnit.SECONDS.toNanos(60)
            reader.read()
            fake.requests.last().complete("""{"unpaid_bytes_provided":-1}""", null)
            assertEquals(UrnetworkServiceLoad.READY to UrnetworkDesktopSharedTraffic(0, true), reader.read())
            now = TimeUnit.SECONDS.toNanos(90)
            reader.read()
            fake.requests.last().success(5_242_880)
            assertEquals(
                UrnetworkServiceLoad.READY to UrnetworkDesktopSharedTraffic(5_242_880, false),
                reader.read(),
            )
        }
        assertEquals(listOf(7L), fake.releases)
        assertEquals(4, fake.requests.size)
    }

    @Test
    fun `timeout retains only one pending request and stop discards late results without affecting another device`() {
        val fake = TrafficApi()
        var now = 0L
        val first = UrnetworkDesktopSharedTrafficReader(fake.api, 19) { now }
        first.read()
        val late = fake.requests.single()
        now = TimeUnit.SECONDS.toNanos(15)
        assertEquals(UrnetworkServiceLoad.ERROR to null, first.read())
        now = TimeUnit.MINUTES.toNanos(10)
        repeat(10) { assertNull(first.read().second) }
        assertEquals(1, fake.requests.size)
        first.close()
        fake.failRelease = false
        UrnetworkDesktopSharedTrafficReader(fake.api, 19) { now }.use { second ->
            assertEquals(UrnetworkServiceLoad.LOADING to null, second.read())
            assertEquals(2, fake.requests.size)
            late.success(999)
            assertEquals(UrnetworkServiceLoad.LOADING to null, second.read())
            fake.requests.last().success(15)
            assertEquals(UrnetworkServiceLoad.READY to UrnetworkDesktopSharedTraffic(15, false), second.read())
        }
        assertEquals(listOf(7L, 7L), fake.releases)
    }

    @Test
    fun `failed alias release remains owned for retry but can no longer request data`() {
        val fake = TrafficApi()
        val reader = UrnetworkDesktopSharedTrafficReader(fake.api, 19) { 0L }
        reader.read()
        fake.failRelease = true
        assertThrows(IllegalStateException::class.java) { reader.close() }
        fake.requests.single().success(100)
        assertEquals(UrnetworkServiceLoad.ERROR to null, reader.read())
        fake.failRelease = false
        reader.close()
        reader.close()
        assertEquals(listOf(7L, 7L), fake.releases)
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun `missing malformed oversize and invalid counts are not fabricated`() {
        assertEquals(0L, parseUrnetworkUnpaidBytes("""{"paid_bytes_provided":123,"unpaid_bytes_provided":0}"""))
        assertEquals(Long.MAX_VALUE, parseUrnetworkUnpaidBytes("""{"unpaid_bytes_provided":${Long.MAX_VALUE}}"""))
        for (
        raw in listOf(
            "{}", """{"unpaid_bytes_provided":"0"}""", """{"unpaid_bytes_provided":-1}""",
            """{"unpaid_bytes_provided":1.5}""", " ".repeat(16 * 1024 + 1)
        )
        ) {
            assertThrows(IllegalArgumentException::class.java) { parseUrnetworkUnpaidBytes(raw) }
        }
    }

    private class TrafficApi {
        data class Pending(val callback: UrnetworkNativeApi.TransferStatsCallback, val token: Pointer) {
            fun complete(json: String?, error: String?) = callback.invoke(token, json, error)
            fun success(bytes: Long) = complete("""{"paid_bytes_provided":0,"unpaid_bytes_provided":$bytes}""", null)
        }

        var getApiCalls = 0
        var failRelease = false
        val requests = mutableListOf<Pending>()
        val releases = mutableListOf<Long>()
        val api = Proxy.newProxyInstance(
            UrnetworkNativeApi::class.java.classLoader, arrayOf(UrnetworkNativeApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "urnet_device_get_api" -> {
                    assertEquals(19L, args[0])
                    getApiCalls++
                    7L
                }
                "urnet_api_get_transfer_stats" -> {
                    assertEquals(7L, args[0])
                    requests += Pending(args[1] as UrnetworkNativeApi.TransferStatsCallback, args[2] as Pointer)
                    null
                }
                "urnet_release" -> {
                    releases += args[0] as Long
                    if (failRelease) 0.toByte() else 1.toByte()
                }
                else -> error("Unexpected native call: ${method.name}")
            }
        } as UrnetworkNativeApi
    }
}
