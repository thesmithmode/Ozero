package ru.ozero.desktop.settings

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxfmt.V2RayFmt

class ImportedXhttpProfileCodecTest {
    @Test
    fun `identity normalizes default xhttp mode without changing stored mode`() {
        val base = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443" +
            "?type=xhttp&security=tls"
        val absent = ImportedXhttpProfileCodec.encode(V2RayFmt.parseVLESS(base))
        val empty = ImportedXhttpProfileCodec.encode(V2RayFmt.parseVLESS("$base&mode="))
        val auto = ImportedXhttpProfileCodec.encode(V2RayFmt.parseVLESS("$base&mode=auto"))
        val packet = ImportedXhttpProfileCodec.encode(V2RayFmt.parseVLESS("$base&mode=packet-up"))

        assertEquals("auto", ImportedXhttpProfileCodec.decode(absent).splithttpMode)
        assertEquals("", ImportedXhttpProfileCodec.decode(empty).splithttpMode)
        assertEquals(ImportedXhttpProfileCodec.identity(absent), ImportedXhttpProfileCodec.identity(empty))
        assertEquals(ImportedXhttpProfileCodec.identity(absent), ImportedXhttpProfileCodec.identity(auto))
        org.junit.jupiter.api.Assertions.assertNotEquals(
            ImportedXhttpProfileCodec.identity(auto), ImportedXhttpProfileCodec.identity(packet),
        )
    }

    @Test
    fun `only validated xhttp profiles survive portable storage`() {
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443" +
                "?type=xhttp&security=tls&mode=packet-up&host=front.example&path=%2Ftest" +
                "&extra=%7B%22noSSEHeader%22%3Atrue%7D#Selected",
        )
        val encoded = ImportedXhttpProfileCodec.encode(bean)
        val restored = ImportedXhttpProfileCodec.decode(encoded)
        assertEquals(PortableProfileJson.encode(bean).toString(), PortableProfileJson.encode(restored).toString())
        val invalid = JSONObject(encoded).getJSONObject("values").put("allowInsecure", true)
        assertThrows(IllegalArgumentException::class.java) {
            ImportedXhttpProfileCodec.decode(JSONObject(encoded).put("values", invalid).toString())
        }
        val duplicateRoot = encoded.replaceFirst("\"kind\":", "\"kind\":\"vless\",\"kind\":")
        val duplicateValues = encoded.replaceFirst("\"values\":{", "\"values\":{\"type\":\"splithttp\",")
        assertThrows(IllegalArgumentException::class.java) { ImportedXhttpProfileCodec.decode(duplicateRoot) }
        assertThrows(IllegalArgumentException::class.java) { ImportedXhttpProfileCodec.decode(duplicateValues) }
        val values = JSONObject(encoded).getJSONObject("values")
        listOf(
            JSONObject(encoded).put("extra", true).toString(),
            JSONObject(encoded).put("values", JSONObject(values.toString()).put("unknown", 1)).toString(),
            JSONObject(encoded).put("values", JSONObject(values.toString()).put("serverPort", "443")).toString(),
            "{\"kind\":\"vless\"}",
        ).forEach { invalidJson ->
            assertThrows(IllegalArgumentException::class.java) { ImportedXhttpProfileCodec.decode(invalidJson) }
        }
        val unicode = JSONObject(encoded).put("values", JSONObject(values.toString()).put("name", "Узел")).toString()
        val max = DesktopSubscriptionStore.MAX_PROFILE_BYTES
        val atLimit = unicode + " ".repeat(max - unicode.toByteArray(Charsets.UTF_8).size)
        assertEquals("Узел", ImportedXhttpProfileCodec.decode(atLimit).name)
        assertThrows(IllegalArgumentException::class.java) { ImportedXhttpProfileCodec.decode(atLimit + " ") }
        assertThrows(IllegalArgumentException::class.java) {
            ImportedXhttpProfileCodec.encode(bean.apply { type = "ws" })
        }
    }
}
