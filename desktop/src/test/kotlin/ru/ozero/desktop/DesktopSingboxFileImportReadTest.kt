package ru.ozero.desktop

import java.nio.file.Files
import javax.swing.SwingUtilities
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.settings.DesktopSingboxShareLinkImporter
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopStrings

internal class DesktopSingboxFileImportReadTest : MainOrchestrationFixture() {
    @Test
    fun `unavailable catalog reports an error for text file without blocking JSON`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            state.subscriptionStoreAvailable = false
            fixture.singboxProfileFile = home.resolve("Servers.txt").toFile()
            SwingUtilities.invokeAndWait { assertFalse(state.importSingboxProfile()) }
            assertEquals(
                DesktopStrings.get(
                    "singbox_manual_links_error_storage", DesktopStrings.resolveTag(state.userPreferences.languageTag),
                ),
                state.subscriptionErrorMessage.value,
            )
            fixture.singboxProfileFile = home.resolve("profile.json").toFile()
            SwingUtilities.invokeAndWait { assertTrue(state.importSingboxProfile()) }
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `busy picker and cancellation do not import a group`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val file = home.resolve("Servers.txt")
            Files.writeString(file, "hy2://secret@hy.example:443?sni=cert.example#HY")
            val idle = state.proxyConnectionSnapshot
            var picks = 0
            state.ui = state.ui.copy(chooseSingboxProfileFile = {
                picks++
                state.proxyConnectionSnapshot = idle.copy(state = State.STARTING, operationPending = true)
                file.toFile()
            })
            SwingUtilities.invokeAndWait {
                assertFalse(state.importSingboxProfile())
                assertFalse(state.importSingboxProfile())
            }
            assertEquals(1, picks)
            assertNull(state.singboxProfileImportJob)
            state.proxyConnectionSnapshot = idle
            fixture.singboxProfileFile = file.toFile()
            state.ui = state.ui.copy(chooseSingboxProfileFile = { fixture.singboxProfileFile })
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                SwingUtilities.invokeAndWait {
                    val imported = state.startSingboxProfileImport(readGroupFile = {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        readDesktopSingboxGroupFile(it)
                    })
                    assertFalse(imported)
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait { checkNotNull(state.singboxProfileImportJob).cancel() }
            } finally {
                release.countDown()
            }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            assertEquals(emptyList<Any>(), state.subscriptionStore.load())
            assertNull(state.singboxManualFileImport)
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `empty and invalid files use manual errors and preserve editable input`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val file = home.resolve("Bad.txt")
            fixture.singboxProfileFile = file.toFile()
            val cases = listOf(
                "" to "singbox_manual_links_error_empty",
                "not a link" to "singbox_manual_links_error_parse",
                " \t\uFEFFnot a link" to "singbox_manual_links_error_parse",
            )
            for ((input, expectedError) in cases) {
                Files.writeString(file, input)
                SwingUtilities.invokeAndWait { assertFalse(state.importSingboxProfile()) }
                runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
                assertEquals(expectedError, state.singboxManualFileImportErrorKey)
                val (name, editable) = checkNotNull(state.singboxManualFileImport)
                assertEquals("Bad", name)
                assertEquals(input.take(DesktopSingboxShareLinkImporter.MAX_MANUAL_INPUT_BYTES), editable)
                assertTrue(state.subscriptionStore.load().isEmpty())
            }
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `oversized file reports Android file error without exposing or importing a prefix`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val existing = DesktopSubscriptionGroup(id = "existing", name = "Existing", url = "", autoUpdate = false)
            state.subscriptionStore.save(listOf(existing))
            state.subscriptionGroups = listOf(existing)
            val file = home.resolve("Oversized.txt")
            Files.writeString(file, "x".repeat(DesktopSingboxShareLinkImporter.MAX_MANUAL_INPUT_BYTES + 1))
            fixture.singboxProfileFile = file.toFile()
            SwingUtilities.invokeAndWait { assertFalse(state.importSingboxProfile()) }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            assertNull(state.singboxManualFileImport)
            assertNull(state.singboxManualFileImportErrorKey)
            assertEquals(
                DesktopStrings.get(
                    "singbox_file_import_too_large", DesktopStrings.resolveTag(state.userPreferences.languageTag),
                ),
                state.subscriptionErrorMessage.value,
            )
            assertEquals(listOf(existing), state.subscriptionStore.load())
            assertEquals(listOf(existing), state.subscriptionGroups)
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `malformed UTF-8 file never imports a partially decoded profile`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val existing = DesktopSubscriptionGroup(id = "existing", name = "Existing", url = "", autoUpdate = false)
            state.subscriptionStore.save(listOf(existing))
            state.subscriptionGroups = listOf(existing)
            val file = home.resolve("Bad.txt")
            Files.write(file, "hy2://secret@hy.example:443#".toByteArray() + byteArrayOf(0xc3.toByte(), 0x28))
            fixture.singboxProfileFile = file.toFile()
            SwingUtilities.invokeAndWait { assertFalse(state.importSingboxProfile()) }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            assertEquals(listOf(existing), state.subscriptionStore.load())
            assertEquals(listOf(existing), state.subscriptionGroups)
            assertNull(state.singboxManualFileImport)
            assertNull(state.singboxManualFileImportErrorKey)
            assertEquals(
                DesktopStrings.get(
                    "singbox_file_import_failed", DesktopStrings.resolveTag(state.userPreferences.languageTag),
                ),
                state.subscriptionErrorMessage.value,
            )
            assertNull(state.profile)
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `late file read failure reports file error without opening editor`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val existing = DesktopSubscriptionGroup(id = "existing", name = "Existing", url = "", autoUpdate = false)
            state.subscriptionStore.save(listOf(existing))
            state.subscriptionGroups = listOf(existing)
            fixture.singboxProfileFile = home.resolve("Bad.txt").toFile()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                SwingUtilities.invokeAndWait {
                    state.startSingboxProfileImport(readGroupFile = {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        throw java.io.IOException("read failed")
                    })
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    state.onSingboxManualDialogChanged(true)
                    state.onSingboxManualDialogChanged(false)
                }
            } finally {
                release.countDown()
            }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            assertEquals(listOf(existing), state.subscriptionStore.load())
            assertEquals(listOf(existing), state.subscriptionGroups)
            assertNull(state.singboxManualFileImport)
            assertNull(state.singboxManualFileImportErrorKey)
            assertNull(state.profile)
            assertEquals(
                DesktopStrings.get(
                    "singbox_file_import_failed", DesktopStrings.resolveTag(state.userPreferences.languageTag),
                ),
                state.subscriptionErrorMessage.value,
            )
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `cancelled file read does not report a file failure`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            fixture.singboxProfileFile = home.resolve("Servers.txt").toFile()
            val previousError = state.subscriptionErrorMessage.value
            SwingUtilities.invokeAndWait {
                state.startSingboxProfileImport(readGroupFile = {
                    throw kotlinx.coroutines.CancellationException("cancelled")
                })
            }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            assertEquals(previousError, state.subscriptionErrorMessage.value)
            assertNull(state.singboxManualFileImport)
            assertEquals(emptyList<Any>(), state.subscriptionStore.load())
            state.coroutineScope.cancel()
        }
    }
}
