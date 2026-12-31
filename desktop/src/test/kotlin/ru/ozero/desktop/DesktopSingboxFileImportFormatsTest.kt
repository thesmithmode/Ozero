package ru.ozero.desktop

import java.nio.file.Files
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopSubscriptionStore

internal class DesktopSingboxFileImportFormatsTest : MainOrchestrationFixture() {
    @Test
    fun `selected text file imports all links as one named local group and invalid text preserves it`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val file = home.resolve("Servers.txt")
            Files.writeString(
                file,
                listOf(
                    "hy2://secret@hy.example:443?sni=cert.example#HY",
                    "tuic://12345678-1234-1234-1234-123456789abc:secret@tuic.example:443?congestion_control=bbr#TUIC",
                    "anytls://secret@any.example:443?sni=cert.example#AnyTLS",
                ).joinToString("\n"),
            )
            fixture.singboxProfileFile = file.toFile()
            SwingUtilities.invokeAndWait { assertFalse(state.importSingboxProfile()) }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            val group = state.subscriptionStore.load().single()
            assertEquals("Servers", group.name)
            assertEquals(setOf("HY", "TUIC", "AnyTLS"), group.profiles.map { it.name }.toSet())
            assertEquals(3, group.serverCount)
            assertTrue(group.profiles.all { it.id == DesktopSubscriptionStore.profileId(group.id, it.profileJson) })
            assertEquals(state.subscriptionGroups, listOf(group))
            assertNull(state.profile)
            Files.writeString(file, "not a link")
            SwingUtilities.invokeAndWait { assertFalse(state.importSingboxProfile()) }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            assertEquals(listOf(group), state.subscriptionStore.load())
            assertNotNull(state.singboxManualFileImport)
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `selected encoded mixed file keeps supported order and duplicates without changing settings`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val file = home.resolve("Mixed.txt")
            val first = "hy2://secret@hy.example:443?sni=cert.example#HY"
            val links = listOf(
                first,
                "vless://12345678-1234-1234-1234-123456789abc@bad.example:443?type=kcp#Unsupported",
                "anytls://secret@any.example:443?sni=cert.example#AnyTLS",
                first,
            ).joinToString("\n")
            Files.write(file, java.util.Base64.getEncoder().encode(links.toByteArray()))
            fixture.singboxProfileFile = file.toFile()
            val preferences = state.userPreferences
            SwingUtilities.invokeAndWait { assertFalse(state.importSingboxProfile()) }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            val group = state.subscriptionStore.load().single()
            assertEquals("Mixed", group.name)
            assertEquals(listOf("HY", "AnyTLS", "HY"), group.profiles.map { it.name })
            assertEquals(3, group.profiles.map { it.id }.distinct().size)
            assertEquals(preferences, state.userPreferences)
            assertNull(state.profile)
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `file import preserves links after initial UTF-8 BOM`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val file = home.resolve("Servers.txt")
            Files.writeString(file, "\uFEFFhy2://secret@hy.example:443#A\nhy2://secret@hy.example:443#B")
            fixture.singboxProfileFile = file.toFile()
            SwingUtilities.invokeAndWait { assertFalse(state.importSingboxProfile()) }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            assertEquals(listOf("A", "B"), state.subscriptionStore.load().single().profiles.map { it.name })
            state.coroutineScope.cancel()
        }
    }
}
