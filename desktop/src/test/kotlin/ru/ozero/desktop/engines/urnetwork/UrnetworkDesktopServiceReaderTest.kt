package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Memory
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy

internal class UrnetworkDesktopServiceReaderTest {
    private val germany =
        UrnetworkDesktopLocationChoice("11111111-1111-4111-8111-111111111111", "Germany", "country", "DE")
    private val paris = UrnetworkDesktopLocationChoice("22222222-2222-4222-8222-222222222222", "Paris", "city", "FR")

    @Test
    fun `pinned catalog accepts exact geographic SDK identities and never peer or group credentials`() {
        val geo = JSONObject(germany.nativeJson()).put("provider_count", 15)
        val peer = JSONObject(paris.nativeJson()).put(
            "connect_location_id",
            JSONObject().put("client_id", paris.id)
        )
        val networkPeer = JSONObject(paris.nativeJson()).put("network_peer", true)
        val group = JSONObject(paris.nativeJson()).put(
            "connect_location_id",
            JSONObject().put("location_group_id", paris.id)
        )
        val payload = JSONObject()
            .put("BestMatches", JSONArray().put(geo).put(peer).put(networkPeer).put(group))
            .put("Countries", JSONArray().put(geo))
            .put("Cities", JSONArray().put(JSONObject(paris.nativeJson()).put("provider_count", 0)))
        val choices = parseUrnetworkDesktopLocations(payload.toString())
        assertEquals(
            listOf(UrnetworkDesktopLocationItem(germany, 15, bestMatch = true), UrnetworkDesktopLocationItem(paris, 0)),
            choices,
        )
        assertEquals(germany, UrnetworkDesktopLocationChoice.decode(germany.encode()))
        assertThrows(IllegalArgumentException::class.java) { UrnetworkDesktopLocationChoice.decode(peer.toString()) }
        assertThrows(IllegalArgumentException::class.java) {
            UrnetworkDesktopLocationChoice.decode(
                JSONObject(germany.encode()).put("extender_ip", "198.51.100.9").toString(),
            )
        }
        assertThrows(IllegalArgumentException::class.java) { parseUrnetworkDesktopLocations("{}") }
    }

    @Test
    fun `region startup invokes the selected SDK location rather than silently using best available`() {
        val fake = FakeServiceApi()
        connectUrnetworkLocation(fake.api, 4, germany)
        assertEquals(germany.nativeJson(), fake.requested)
        assertEquals(0, fake.autoCalls)
        fake.selected = paris.nativeJson()
        assertThrows(IllegalStateException::class.java) { requireUrnetworkSelectedLocation(fake.api, 4, germany) }
        assertEquals(0, fake.autoCalls)
        fake.selected = germany.nativeJson()
        requireUrnetworkSelectedLocation(fake.api, 4, germany)
        connectUrnetworkLocation(fake.api, 4, null)
        requireUrnetworkSelectedLocation(fake.api, 4, null)
        assertEquals(1, fake.autoCalls)
    }

    @Test
    fun `balance is unknown before load search requests are bounded and controller cleanup is retryable`() {
        val fake = FakeServiceApi()
        fake.selected = germany.nativeJson()
        fake.catalog = JSONObject().put("Countries", JSONArray().put(JSONObject(germany.nativeJson()))).toString()
        val closed = mutableListOf<Long>()
        var failBalanceClose = true
        val reader = UrnetworkDesktopServiceReader(fake.api, 3, 4) { handle, close ->
            runCatching {
                if (handle == 32L && failBalanceClose) error("release blocked")
                close(handle)
                closed += handle
            }
        }
        val before = reader.read("Germany")
        assertEquals(UrnetworkServiceLoad.LOADING, before.locationLoad)
        assertEquals(UrnetworkServiceLoad.LOADING, before.balanceLoad)
        assertNull(before.balance)
        assertEquals(0, fake.balanceReads)
        fake.loaded = true
        val loaded = reader.read("Germany")
        assertEquals(listOf(UrnetworkDesktopLocationItem(germany, null)), loaded.locations)
        assertEquals(UrnetworkDesktopBalance(0L, 20L, 5L, 25L, false), loaded.balance)
        assertEquals(germany, loaded.selectedLocation)
        fake.balanceError = "private diagnostic"
        assertTrue(reader.read("Germany").balance!!.stale)
        val change = reader.read("France")
        assertEquals(UrnetworkServiceLoad.LOADING, change.locationLoad)
        assertEquals(listOf("Germany", "France"), fake.queries)
        assertEquals(1, fake.openLocationsCalls)
        assertEquals(1, fake.openBalanceCalls)
        assertEquals(1, fake.balanceStartCalls)
        assertThrows(IllegalStateException::class.java) { reader.close() }
        assertEquals(listOf(31L), closed)
        failBalanceClose = false
        reader.close()
        reader.close()
        assertEquals(listOf(31L, 32L), closed)
        assertEquals(fake.allocatedStrings, fake.releasedStrings)
    }

    @Test
    fun `balance snapshot is atomic bounded and never converts invalid or overflowing values to zero`() {
        val max = Long.MAX_VALUE
        val result = parseUrnetworkDesktopBalance(
            """{"start_balance_byte_count":$max,"balance_byte_count":$max,"open_transfer_byte_count":$max}""", false,
        )
        assertEquals(UrnetworkDesktopBalance(max, 0, max, max, false), result)
        for (invalid in listOf(
            """{"start_balance_byte_count":3,"balance_byte_count":-1,"open_transfer_byte_count":0}""",
            """{"start_balance_byte_count":3,"balance_byte_count":"0","open_transfer_byte_count":0}""",
            """{"start_balance_byte_count":3,"balance_byte_count":0}""",
        )) {
            assertThrows(IllegalArgumentException::class.java) { parseUrnetworkDesktopBalance(invalid, false) }
        }
    }

    @Test
    fun `a transient location failure retries on the same query and a loaded cache avoids constant parsing`() {
        val fake = FakeServiceApi()
        var now = 0L
        val reader = UrnetworkDesktopServiceReader(fake.api, 3, 4, clockNanos = { now }) { _, _ ->
            Result.success(Unit)
        }
        fake.locationState = "LOCATIONS_ERROR"
        assertEquals(UrnetworkServiceLoad.LOADING, reader.read("").locationLoad)
        assertEquals(UrnetworkServiceLoad.ERROR, reader.read("").locationLoad)
        reader.read("")
        assertEquals(1, fake.queries.size)
        now = java.util.concurrent.TimeUnit.SECONDS.toNanos(15)
        fake.locationState = "LOCATIONS_LOADED"
        assertEquals(UrnetworkServiceLoad.LOADING, reader.read("").locationLoad)
        assertEquals(UrnetworkServiceLoad.READY, reader.read("").locationLoad)
        repeat(5) { reader.read("") }
        assertEquals(1, fake.catalogReads)
        assertEquals(2, fake.queries.size)
        now += java.util.concurrent.TimeUnit.MINUTES.toNanos(2)
        assertEquals(UrnetworkServiceLoad.LOADING, reader.read("").locationLoad)
        assertEquals(3, fake.queries.size)
        reader.close()
    }

    @Test
    fun `a stalled location request ends loading and retries the same query after cooldown`() {
        val fake = FakeServiceApi().apply { locationState = "LOCATIONS_LOADING" }
        var now = 0L
        fun seconds(seconds: Long) = java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds)
        val reader = UrnetworkDesktopServiceReader(fake.api, 3, 4, clockNanos = { now }) { _, _ ->
            Result.success(Unit)
        }
        reader.use {
            assertEquals(UrnetworkServiceLoad.LOADING, reader.read("Germany").locationLoad)
            now = seconds(29)
            assertEquals(UrnetworkServiceLoad.LOADING, reader.read("Germany").locationLoad)
            now = seconds(30)
            assertEquals(UrnetworkServiceLoad.ERROR, reader.read("Germany").locationLoad)
            now = seconds(44)
            assertEquals(UrnetworkServiceLoad.ERROR, reader.read("Germany").locationLoad)
            assertEquals(listOf("Germany"), fake.queries)
            now = seconds(45)
            assertEquals(UrnetworkServiceLoad.LOADING, reader.read("Germany").locationLoad)
            fake.catalog = JSONObject().put("Countries", JSONArray().put(JSONObject(germany.nativeJson()))).toString()
            fake.locationState = "LOCATIONS_LOADED"
            val recovered = reader.read("Germany")
            assertEquals(UrnetworkServiceLoad.READY, recovered.locationLoad)
            assertEquals(listOf(UrnetworkDesktopLocationItem(germany, null)), recovered.locations)
            assertEquals(listOf("Germany", "Germany"), fake.queries)
            assertEquals(1, fake.openLocationsCalls)
        }
    }

    private class FakeServiceApi {
        var selected = "{}"
        var requested: String? = null
        var catalog = """{"Countries":[]}"""
        var locationState = "LOCATIONS_LOADED"
        var catalogReads = 0
        var autoCalls = 0
        var loaded = false
        var balanceError = ""
        var balanceReads = 0
        var openLocationsCalls = 0
        var openBalanceCalls = 0
        var balanceStartCalls = 0
        var allocatedStrings = 0
        var releasedStrings = 0
        val queries = mutableListOf<String>()

        private fun nativeString(value: String): Memory {
            allocatedStrings++
            return Memory(value.toByteArray(Charsets.UTF_8).size.toLong() + 1).apply { setString(0, value, "UTF-8") }
        }

        val api = Proxy.newProxyInstance(
            UrnetworkNativeApi::class.java.classLoader, arrayOf(UrnetworkNativeApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "urnet_connect_view_controller_connect_best_available" -> {
                    autoCalls++
                    null
                }
                "urnet_connect_view_controller_connect" -> {
                    requested = args[1] as String
                    null
                }
                "urnet_connect_view_controller_get_selected_location" -> nativeString(selected)
                "urnet_device_local_open_locations_view_controller" -> {
                    openLocationsCalls++
                    31L
                }
                "urnet_device_local_open_subscription_balance_view_controller" -> {
                    openBalanceCalls++
                    32L
                }
                "urnet_locations_view_controller_filter_locations" -> {
                    queries += args[1] as String
                    null
                }
                "urnet_locations_view_controller_get_filtered_location_state" -> nativeString(locationState)
                "urnet_locations_view_controller_get_filtered_locations" -> {
                    catalogReads++
                    nativeString(catalog)
                }
                "urnet_subscription_balance_view_controller_start" -> {
                    balanceStartCalls++
                    null
                }
                "urnet_subscription_balance_view_controller_get_is_loaded" -> if (loaded) 1.toByte() else 0.toByte()
                "urnet_subscription_balance_view_controller_get_last_fetch_error" -> nativeString(balanceError)
                "urnet_subscription_balance_view_controller_get_subscription_balance_result" -> {
                    balanceReads++
                    nativeString(
                        """{"start_balance_byte_count":25,"balance_byte_count":0,"open_transfer_byte_count":5}""",
                    )
                }
                "urnet_device_local_close_locations_view_controller",
                "urnet_subscription_balance_view_controller_close" -> null
                "urnet_free_string" -> {
                    releasedStrings++
                    (args[0] as Memory).close()
                    null
                }
                else -> error("Unexpected native call: ${method.name}")
            }
        } as UrnetworkNativeApi
    }
}
