package ru.ozero.desktop.settings

import java.io.IOException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopSubscriptionPresetMarkersTest {
    @Test
    fun `legacy hashes and scoped identities survive decoding while malformed markers fail`() {
        val hash = "a".repeat(64)
        val root = JSONObject().put("presetKeys", org.json.JSONArray(listOf(hash, "builtin:singbox:one")))
        assertEquals(setOf(hash, "builtin:singbox:one"), decodePresetKeys(root))
        val invalid = JSONObject().put("presetKeys", org.json.JSONArray(listOf("builtin:singbox:../one")))
        assertThrows(IOException::class.java) { decodePresetKeys(invalid) }
    }
}
