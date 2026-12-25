package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Memory
import com.sun.jna.Pointer
import java.lang.reflect.Proxy
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class UrnetworkDesktopPerformanceSettingsTest {
    @Test
    fun `fixed exit mode requires a fixed window and all preferences round trip without credentials`() {
        val default = UrnetworkDesktopPerformanceSettings()
        assertFalse(default.allowDirect)
        val fixed = default.withFixedIp(true)
        assertEquals(UrnetworkDesktopWindow.QUALITY, fixed.window)
        assertTrue(fixed.fixedIpSize)
        assertFalse(fixed.withWindow(UrnetworkDesktopWindow.AUTO).fixedIpSize)
        val selected = fixed.withWindow(UrnetworkDesktopWindow.SPEED).copy(allowDirect = true)
        assertEquals(selected, UrnetworkDesktopPerformanceSettings.decode(selected.encode()))
        for (invalid in listOf(
            "{",
            """{"window":"AUTO","fixedIpSize":true,"allowDirect":false}""",
            """{"window":"QUALITY","fixedIpSize":"true","allowDirect":false}""",
            """{"window":"QUALITY","fixedIpSize":true,"allowDirect":false,"secret":"unexpected"}""",
        )) {
            assertThrows(IllegalArgumentException::class.java) { UrnetworkDesktopPerformanceSettings.decode(invalid) }
        }
    }

    @Test
    fun `native JSON changes intended controls while preserving PQ and SDK window fields`() {
        val current =
            JSONObject(
                """{"window_type":"speed","allow_direct":false,"post_quantum_encryption":true,
            "window_size":{"window_size_min_p2p_only":1,"window_size_reconnect_scale":0.25},
            "future_sdk_field":"preserve"}"""
            )
        val settings = UrnetworkDesktopPerformanceSettings(UrnetworkDesktopWindow.SPEED, true, true)
        val applied = buildUrnetworkPerformanceProfile(current, settings)
        assertTrue(applied.getBoolean("post_quantum_encryption"))
        assertTrue(applied.getBoolean("allow_direct"))
        assertEquals("speed", applied.getString("window_type"))
        val size = applied.getJSONObject("window_size")
        assertEquals(1, size.getInt("window_size_min"))
        assertEquals(1, size.getInt("window_size_max"))
        assertEquals(1, size.getInt("window_size_hard_max"))
        assertEquals(1, size.getInt("window_size_min_p2p_only"))
        assertEquals(0.25, size.getDouble("window_size_reconnect_scale"))
        assertEquals("preserve", applied.getString("future_sdk_field"))
        assertFalse(current.getBoolean("allow_direct"))
        val variable = buildUrnetworkPerformanceProfile(applied, settings.withFixedIp(false))
            .getJSONObject("window_size")
        assertEquals(2, variable.getInt("window_size_min"))
        assertEquals(6, variable.getInt("window_size_max"))
        assertEquals(0, variable.getInt("window_size_hard_max"))
        assertTrue(
            buildUrnetworkPerformanceProfile(JSONObject(), UrnetworkDesktopPerformanceSettings())
                .getBoolean("post_quantum_encryption")
        )
        val explicit = JSONObject(current.toString()).put("post_quantum_encryption", false)
        assertFalse(buildUrnetworkPerformanceProfile(explicit, settings).getBoolean("post_quantum_encryption"))
    }

    @Test
    fun `native adapter verifies profile readback and releases every SDK string`() {
        val successful = FakePerformanceApi()
        val requested = UrnetworkDesktopPerformanceSettings(UrnetworkDesktopWindow.QUALITY, true, false)
        applyUrnetworkDesktopPerformance(successful.api, 44L, requested)
        assertEquals("quality", JSONObject(successful.applied!!).getString("window_type"))
        assertEquals(2, successful.freed)
        assertEquals(1, successful.setCalls)

        val dropped = FakePerformanceApi(ignoreWrites = true)
        assertThrows(IllegalStateException::class.java) {
            applyUrnetworkDesktopPerformance(dropped.api, 44L, requested)
        }
        assertEquals(2, dropped.freed)
        assertEquals(1, dropped.setCalls)

        val noCurrent = FakePerformanceApi(hasCurrent = false)
        applyUrnetworkDesktopPerformance(noCurrent.api, 44L, requested)
        assertTrue(JSONObject(noCurrent.applied!!).getBoolean("post_quantum_encryption"))
        assertEquals(2, noCurrent.freed)
    }

    @Test
    fun `missing native post-set readback cannot confirm privacy using unrelated defaults`() {
        for (missing in listOf(null, "", "null")) {
            val native = FakePerformanceApi(ignoreWrites = true, afterSetMissing = true, missing = missing)
            assertThrows(IllegalStateException::class.java) {
                applyUrnetworkDesktopPerformance(native.api, 44L, UrnetworkDesktopPerformanceSettings())
            }
            assertEquals(1, native.setCalls)
            assertEquals(0, native.defaultCalls)
        }
    }

    private class FakePerformanceApi(
        private val ignoreWrites: Boolean = false,
        hasCurrent: Boolean = true,
        private val afterSetMissing: Boolean = false,
        private val missing: String? = null,
    ) {
        private var profile: String? = DEFAULT.takeIf { hasCurrent }?.let {
            if (afterSetMissing) JSONObject(it).put("allow_direct", true).toString() else it
        }
        var freed = 0
        var setCalls = 0
        var defaultCalls = 0
        var applied: String? = null
        val api = Proxy.newProxyInstance(
            UrnetworkNativeApi::class.java.classLoader,
            arrayOf(UrnetworkNativeApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "urnet_device_get_performance_profile" -> {
                    assertEquals(44L, args?.get(0))
                    (if (afterSetMissing && setCalls > 0) missing else profile)?.let(::pointer)
                }
                "urnet_default_performance_profile" -> {
                    defaultCalls++
                    pointer(DEFAULT)
                }
                "urnet_device_set_performance_profile" -> {
                    assertEquals(44L, args?.get(0))
                    setCalls++
                    applied = args?.get(1) as String
                    if (!ignoreWrites) profile = applied
                    null
                }
                "urnet_free_string" -> {
                    (args?.get(0) as Memory).close()
                    freed++
                    null
                }
                else -> error("Unexpected native call: ${method.name}")
            }
        } as UrnetworkNativeApi

        private fun pointer(value: String): Pointer {
            val bytes = value.toByteArray(Charsets.UTF_8).size.toLong() + 1
            return Memory(bytes).apply { setString(0, value, "UTF-8") }
        }

        companion object {
            private val DEFAULT = JSONObject()
                .put("window_type", "auto")
                .put("window_size", JSONObject.NULL)
                .put("allow_direct", false)
                .put("post_quantum_encryption", true)
                .toString()
        }
    }
}
