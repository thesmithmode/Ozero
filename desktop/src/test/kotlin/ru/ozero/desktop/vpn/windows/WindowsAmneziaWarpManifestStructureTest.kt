package ru.ozero.desktop.vpn.windows

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsAmneziaWarpManifestStructureTest {
    private val manifest: JSONObject by lazy {
        javaClass.getResourceAsStream("/warp/windows-source-manifest.json")!!
            .use { JSONObject(it.readBytes().toString(Charsets.UTF_8)) }
    }

    @Test
    fun `runtime manifest parser accepts only a JSON object document`() {
        listOf("", "{", "[]", "null", "\"manifest\"", "true").forEach { source ->
            assertThrows(IOException::class.java) {
                WindowsAmneziaWarpManifest.parse(source.toByteArray(Charsets.UTF_8))
            }
        }
    }

    @Test
    fun `every packaged manifest field must have a string value`() {
        val nonStringValues = listOf(7, false, JSONArray(), JSONObject(), JSONObject.NULL)

        manifest.keys().forEach { field ->
            nonStringValues.forEach { value ->
                val typedManifest = JSONObject(manifest.toString()).put(field, value)

                assertThrows(IOException::class.java) {
                    WindowsAmneziaWarpManifest.parse(typedManifest.toString().toByteArray(Charsets.UTF_8))
                }
            }
        }
    }
}
