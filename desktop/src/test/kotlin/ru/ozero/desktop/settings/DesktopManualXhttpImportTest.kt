package ru.ozero.desktop.settings

import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopManualXhttpImportTest {
    @Test
    fun `manual XHTTP link persists as an imported profile`() {
        val store = DesktopSubscriptionStore(
            Files.createTempDirectory("manual-xhttp-only").resolve("subscriptions.json"),
        )
        val link = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443" +
            "?type=splithttp&security=tls&path=%2Fsingle#Single"
        val groups = importDesktopManualSingboxGroup(store, emptyList(), "Local", link)
        assertEquals(groups, store.load())
        val profile = store.load().single().profiles.single()
        assertEquals("Single", profile.name)
        assertEquals("/single", profile.importedXhttpBean()?.path)
        assertNotNull(profile.importedXhttpJson)
    }

    @Test
    fun `manual mixed group persists XHTTP and rejects insecure replacement`() {
        val store = DesktopSubscriptionStore(Files.createTempDirectory("manual-xhttp").resolve("subscriptions.json"))
        val base = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443"
        val xhttp = "$base?type=xhttp&security=tls&path=%2Fa#XHTTP"
        val normal = "$base?type=tcp&security=tls#Normal"
        val groups = importDesktopManualSingboxGroup(store, emptyList(), "Local", "$xhttp\n$normal")
        assertEquals(groups, store.load())
        val profiles = store.load().single().profiles
        assertEquals(listOf("XHTTP", "Normal"), profiles.map { it.name })
        assertEquals("/a", profiles[0].importedXhttpBean()?.path)
        assertNotNull(profiles[0].importedXhttpJson)
        assertNull(profiles[1].importedXhttpJson)
        assertThrows(DesktopSingboxShareImportException::class.java) {
            importDesktopManualSingboxGroup(
                store, groups, "Unsafe", "$normal\n${xhttp.replace("#XHTTP", "&allowInsecure=1#XHTTP")}",
            )
        }
        assertEquals(groups, store.load())
    }
}
