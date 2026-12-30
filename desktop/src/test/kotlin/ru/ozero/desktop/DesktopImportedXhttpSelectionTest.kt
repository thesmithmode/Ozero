package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.singboxfmt.V2RayFmt

class DesktopImportedXhttpSelectionTest {
    private val bean = V2RayFmt.parseVLESS(
        "vless://b831381d-6324-4d53-ad4f-8cda48b30811@node.example:443?type=xhttp&security=tls",
    )
    private val first = DesktopSubscriptionProfile.importedXhttp("group", "First", bean)
    private val second = DesktopSubscriptionProfile.importedXhttp(
        "group", "Second", bean.apply { path = "/next" },
    )
    private val group = DesktopSubscriptionGroup("group", "Group", "", profiles = listOf(first, second))

    @Test
    fun `manual selection resolves exact id from refreshed catalogue`() {
        val refreshed = group.copy(profiles = listOf(second, first.copy(name = "Renamed")))
        val selected = selectedImportedXhttp(listOf(refreshed), first.id, null, false, true, false, emptyList())
        assertEquals(first.importedXhttpBean()?.path, selected?.path)
        assertNull(selectedImportedXhttp(listOf(refreshed), "missing", null, false, true, false, emptyList()))
    }

    @Test
    fun `automatic selection and chains cannot launch imported profile`() {
        assertThrows(IllegalArgumentException::class.java) {
            selectedImportedXhttp(listOf(group), first.id, null, true, true, false, emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            selectedImportedXhttp(listOf(group), first.id, null, false, false, false, emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            selectedImportedXhttp(listOf(group), first.id, null, false, true, true, emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            selectedImportedXhttp(listOf(group), first.id, null, false, true, false, listOf(second.id))
        }
        assertThrows(IllegalArgumentException::class.java) {
            selectedImportedXhttp(listOf(group), first.id, second.id, false, true, false, emptyList())
        }
    }

    @Test
    fun `unsupported selection has a translated startup reason`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            selectedImportedXhttp(listOf(group), first.id, null, false, true, true, emptyList())
        }
        val reason = checkNotNull(failure.message)
        assertEquals(DesktopStrings.getExact("desktop_start_chain_invalid", "ru"), reason)
        assertEquals(
            DesktopStrings.getExact("desktop_start_chain_invalid", "en"),
            DesktopStartupNotice.reason(reason).render("en"),
        )
    }

    @Test
    fun `invalid stored xhttp cannot fall through as singbox`() {
        val broken = first.copy(importedXhttpJson = "invalid")
        assertThrows(Exception::class.java) {
            selectedImportedXhttp(
                listOf(group.copy(profiles = listOf(broken))), first.id, null, false, true, false, emptyList(),
            )
        }
    }
}
