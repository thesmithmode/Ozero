package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.singboxfmt.V2RayFmt

class DesktopImportedXhttpStorageTest {
    @TempDir lateinit var temp: Path

    @Test
    fun `xhttp profiles retain their type and identity across store and backup`() {
        val bean = V2RayFmt.parseVLESS(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443" +
                "?type=xhttp&security=tls&mode=packet-up&path=%2Fa#Example",
        )
        val profile = DesktopSubscriptionProfile.importedXhttp("group", "Example", bean)
        val originalJson = requireNotNull(profile.importedXhttpJson)
        val values = JSONObject(originalJson).getJSONObject("values")
        val reversed = values.keys().asSequence().toList().sortedDescending().joinToString(",") { key ->
            "${JSONObject.quote(key)}:${JSONObject.valueToString(values.get(key))}"
        }
        val reordered = "{\"values\":{$reversed},\"kind\":\"vless\"}"
        assertEquals(profile.id, DesktopSubscriptionStore.xhttpProfileId("group", reordered))
        bean.name = "Changed source name"
        val renamed = DesktopSubscriptionProfile.importedXhttp("group", "Renamed", bean)
        assertEquals(profile.id, renamed.id)
        assertEquals("Changed source name", renamed.importedXhttpBean()?.name)
        bean.splithttpExtra = "{\"noSSEHeader\":true,\"noGRPCHeader\":false}"
        val withExtra = DesktopSubscriptionProfile.importedXhttp("group", "Example", bean)
        bean.splithttpExtra = "{ \"noGRPCHeader\" : false, \"noSSEHeader\" : true }"
        assertEquals(withExtra.id, DesktopSubscriptionProfile.importedXhttp("group", "Example", bean).id)
        bean.splithttpExtra = "{\"noGRPCHeader\":true,\"noSSEHeader\":true}"
        assertNotEquals(withExtra.id, DesktopSubscriptionProfile.importedXhttp("group", "Example", bean).id)
        bean.splithttpExtra = "null"
        assertEquals(profile.id, DesktopSubscriptionProfile.importedXhttp("group", "Example", bean).id)
        bean.splithttpExtra = "{}"
        assertEquals(profile.id, DesktopSubscriptionProfile.importedXhttp("group", "Example", bean).id)
        bean.splithttpExtra = ""
        val group = DesktopSubscriptionGroup(
            id = "group", name = "Group", url = "https://example.test/sub", profiles = listOf(profile),
        )
        val store = DesktopSubscriptionStore(temp.resolve("subscriptions.json"), DesktopProtectedStoreCodec(null))
        store.save(listOf(group))
        assertEquals(group, store.load().single())
        store.save(store.load())
        val restored =
            DesktopBackupSubscriptionSections.decode(DesktopBackupSubscriptionSections.encode(store.load())).single()
        assertEquals(group, restored)
        assertEquals("packet-up", restored.profiles.single().importedXhttpBean()?.splithttpMode)
        assertEquals(profile.id, DesktopSubscriptionProfile.importedXhttp("group", "Renamed", bean).id)
        assertNotEquals(profile.id, DesktopSubscriptionProfile.importedXhttp("other", "Example", bean).id)
        assertNotEquals(
            profile.id,
            DesktopSubscriptionProfile.importedXhttp("group", "Example", bean.apply { path = "/b" }).id,
        )
        val legacyJson = """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":10818}],""" +
            """"outbounds":[{"type":"socks","server":"node.example","server_port":443}]}"""
        val legacy = DesktopSubscriptionProfile(
            DesktopSubscriptionStore.profileId("group", legacyJson), "Legacy", legacyJson,
        )
        assertNull(legacy.importedXhttpBean())
        store.save(listOf(group.copy(profiles = listOf(legacy, profile))))
        assertEquals(listOf(legacy, profile), store.load().single().profiles)
        assertThrows(IllegalArgumentException::class.java) {
            store.save(listOf(group.copy(profiles = listOf(profile.copy(profileJson = legacyJson)))))
        }
        val malformed = "{\"kind\":\"vless\",\"values\":{\"type\":\"splithttp\"}}"
        val invalid = profile.copy(importedXhttpJson = malformed)
        assertThrows(IllegalArgumentException::class.java) {
            store.save(listOf(group.copy(profiles = listOf(invalid))))
        }
        assertEquals(listOf(legacy, profile), store.load().single().profiles)
        val backup = DesktopBackupSubscriptionSections.encode(listOf(group))
        backup.getJSONObject(0).getJSONArray("profiles").getJSONObject(0).put("importedXhttpJson", JSONObject.NULL)
        assertThrows(IOException::class.java) { DesktopBackupSubscriptionSections.decode(backup) }
    }
}
