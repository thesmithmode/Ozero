package ru.ozero.desktop

import java.nio.file.Files
import javax.swing.SwingUtilities
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopStrings

internal class DesktopSingboxFileGroupImportTest : MainOrchestrationFixture() {
    @Test
    fun `manual import prepares off Main and leaves catalog unchanged after concurrent edit`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                SwingUtilities.invokeAndWait {
                    state.startDesktopManualGroupImport(
                        "Manual",
                        "hy2://secret@hy.example:443#HY",
                        prepare = { groups, name, links ->
                            assertFalse(SwingUtilities.isEventDispatchThread())
                            entered.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                            ru.ozero.desktop.settings.prepareDesktopManualSingboxGroup(groups, name, links)
                        },
                    )
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                val newer = DesktopSubscriptionGroup(id = "new", name = "New", url = "", autoUpdate = false)
                SwingUtilities.invokeAndWait {
                    state.subscriptionStore.save(listOf(newer))
                    state.subscriptionGroups = listOf(newer)
                }
            } finally {
                release.countDown()
            }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            assertEquals(listOf("New"), state.subscriptionStore.load().map { it.name })
            assertNull(state.singboxManualImportSuccess)
            assertEquals("singbox_manual_links_error_storage", state.manualImportErrorKey)
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `manual import retains input error when selection changes during preparation`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                SwingUtilities.invokeAndWait {
                    state.startDesktopManualGroupImport(
                        "Manual",
                        "hy2://secret@hy.example:443#HY",
                        prepare = { groups, name, links ->
                            entered.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                            ru.ozero.desktop.settings.prepareDesktopManualSingboxGroup(groups, name, links)
                        },
                    )
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    state.userPreferences = state.userPreferences.copy(singboxSelectionId = "new-selection")
                }
            } finally {
                release.countDown()
            }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            assertTrue(state.subscriptionStore.load().isEmpty())
            assertNull(state.singboxManualImportSuccess)
            assertEquals("singbox_manual_links_error_storage", state.manualImportErrorKey)
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `manual action during file reading reports failure and does not cancel the file`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            fixture.singboxProfileFile = home.resolve("Servers.txt").toFile()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                SwingUtilities.invokeAndWait {
                    state.startSingboxProfileImport(readGroupFile = {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        "hy2://secret@hy.example:443?sni=cert.example#HY".toByteArray()
                    })
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    assertTrue(state.singboxSubscriptionState(null).manualImportInProgress)
                    assertFalse(state.importManualSingboxLinks("Manual", "not a link"))
                    assertEquals("singbox_manual_links_error_storage", state.manualImportErrorKey)
                    assertTrue(state.cancelDesktopManualGroupImport())
                    assertTrue(checkNotNull(state.singboxProfileImportJob).isActive)
                }
            } finally {
                release.countDown()
            }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            assertEquals(listOf("Servers"), state.subscriptionStore.load().map { it.name })
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `file import preserves editable input after catalog changes during reading`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            fixture.singboxProfileFile = home.resolve("Servers.txt").toFile()
            val links = "hy2://secret@hy.example:443?sni=cert.example#HY"
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                SwingUtilities.invokeAndWait {
                    state.startSingboxProfileImport(readGroupFile = {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        links.toByteArray()
                    })
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                val newer = DesktopSubscriptionGroup(id = "new", name = "New", url = "", autoUpdate = false)
                SwingUtilities.invokeAndWait {
                    state.subscriptionStore.save(listOf(newer))
                    state.subscriptionGroups = listOf(newer)
                }
            } finally {
                release.countDown()
            }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            assertEquals(listOf("New"), state.subscriptionStore.load().map { it.name })
            assertEquals("Servers" to links, state.singboxManualFileImport)
            assertEquals("singbox_manual_links_error_storage", state.singboxManualFileImportErrorKey)
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `real manual action reports success only after the group is saved`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val links = "hy2://secret@hy.example:443?sni=cert.example#HY"
            SwingUtilities.invokeAndWait {
                assertFalse(state.importManualSingboxLinks("Manual", links))
                assertNull(state.singboxManualImportSuccess)
            }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            assertEquals("Manual" to links, state.singboxManualImportSuccess)
            assertEquals(listOf("Manual"), state.subscriptionStore.load().map { it.name })
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `invalid file arriving during manual input does not reopen it after cancellation`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val file = home.resolve("Bad.txt")
            Files.writeString(file, "not a link")
            fixture.singboxProfileFile = file.toFile()
            SwingUtilities.invokeAndWait {
                state.singboxManualDialogOpen = true
                assertFalse(state.importSingboxProfile())
            }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            SwingUtilities.invokeAndWait { state.singboxManualDialogOpen = false }
            assertNull(state.singboxManualFileImport)
            assertNull(state.singboxManualFileImportErrorKey)
            assertEquals(
                DesktopStrings.get(
                    "singbox_manual_links_error_parse", DesktopStrings.resolveTag(state.userPreferences.languageTag),
                ),
                state.subscriptionErrorMessage.value,
            )
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `file failure after opening and cancelling manual input does not reopen it`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            fixture.singboxProfileFile = home.resolve("Bad.txt").toFile()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                SwingUtilities.invokeAndWait {
                    state.startSingboxProfileImport(readGroupFile = {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        "not a link".toByteArray()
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
            assertNull(state.singboxManualFileImport)
            assertEquals(
                DesktopStrings.get(
                    "singbox_manual_links_error_parse", DesktopStrings.resolveTag(state.userPreferences.languageTag),
                ),
                state.subscriptionErrorMessage.value,
            )
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `cancelled preparation preserves the local catalog and a retry saves exactly once`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val existing = DesktopSubscriptionGroup(id = "existing", name = "Existing", url = "", autoUpdate = false)
            state.subscriptionStore.save(listOf(existing))
            state.subscriptionGroups = state.subscriptionStore.load()
            val originals = state.subscriptionGroups
            val before = checkNotNull(state.subscriptionStore.snapshot())
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val saves = AtomicInteger()
            val links = "hy2://fixture@offline.invalid:443#Local"
            val save: (List<DesktopSubscriptionGroup>) -> Unit = { groups ->
                saves.incrementAndGet()
                state.subscriptionStore.save(groups)
            }
            try {
                SwingUtilities.invokeAndWait {
                    state.onSingboxManualDialogChanged(true)
                    state.startDesktopManualGroupImport("Manual", links, prepare = { groups, name, input ->
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        ru.ozero.desktop.settings.prepareDesktopManualSingboxGroup(groups, name, input)
                    }, save = save)
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    assertTrue(state.singboxManualImportInProgress)
                    assertFalse(state.subscriptionCatalogCommitting)
                    assertTrue(state.cancelDesktopManualGroupImport())
                    state.onSingboxManualDialogChanged(false)
                }
                release.countDown()
                runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
                assertFalse(state.singboxManualImportInProgress)
                assertFalse(state.subscriptionCatalogCommitting)
                assertEquals(0, saves.get())
                assertTrue(before.contentEquals(checkNotNull(state.subscriptionStore.snapshot())))
                assertEquals(originals, state.subscriptionGroups)
                assertNull(state.singboxManualImportSuccess)
                assertNull(state.manualImportErrorKey)

                SwingUtilities.invokeAndWait {
                    state.onSingboxManualDialogChanged(true)
                    state.startDesktopManualGroupImport("Manual", links, save = save)
                }
                runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
                assertEquals(1, saves.get())
                assertEquals(listOf("Existing", "Manual"), state.subscriptionStore.load().map { it.name })
                assertEquals(state.subscriptionStore.load(), state.subscriptionGroups)
                assertEquals("Manual" to links, state.singboxManualImportSuccess)
                assertNull(state.manualImportErrorKey)
            } finally {
                release.countDown()
                state.coroutineScope.cancel()
            }
        }
    }

    @Test
    fun `manual action marks atomic persistence until the real store write completes`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            try {
                SwingUtilities.invokeAndWait {
                    state.startDesktopManualGroupImport(
                        "Manual", "hy2://secret@hy.example:443?sni=cert.example#HY", save = { groups ->
                            assertFalse(SwingUtilities.isEventDispatchThread())
                            entered.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                            state.subscriptionStore.save(groups)
                        },
                    )
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    assertTrue(state.subscriptionCatalogCommitting)
                    assertTrue(state.singboxManualImportInProgress)
                    assertNull(state.singboxManualImportSuccess)
                    assertFalse(state.cancelDesktopManualGroupImport())
                    assertTrue(checkNotNull(state.singboxProfileImportJob).isActive)
                }
            } finally {
                release.countDown()
            }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            assertFalse(state.subscriptionCatalogCommitting)
            assertEquals(listOf("Manual"), state.subscriptionStore.load().map { it.name })
            state.coroutineScope.cancel()
        }
    }

    @Test
    fun `slow file read leaves Main responsive and preserves input after groups change`() {
        DesktopAppTestFixture(home).use { fixture ->
            val state = fixture.contentState()
            state.coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            fixture.singboxProfileFile = home.resolve("Servers.txt").toFile()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val picks = AtomicInteger()
            state.ui = state.ui.copy(chooseSingboxProfileFile = {
                picks.incrementAndGet()
                fixture.singboxProfileFile
            })
            try {
                SwingUtilities.invokeAndWait {
                    state.startSingboxProfileImport(readGroupFile = {
                        assertFalse(SwingUtilities.isEventDispatchThread())
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        "hy2://secret@hy.example:443?sni=cert.example#HY".toByteArray()
                    })
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                val newer = DesktopSubscriptionGroup(id = "new", name = "New", url = "", autoUpdate = false)
                SwingUtilities.invokeAndWait {
                    state.importSingboxProfile()
                    assertEquals(1, picks.get())
                    state.subscriptionStore.save(listOf(newer))
                    state.subscriptionGroups = listOf(newer)
                }
            } finally {
                release.countDown()
            }
            runBlocking { withTimeout(10_000) { checkNotNull(state.singboxProfileImportJob).join() } }
            assertEquals(listOf("New"), state.subscriptionStore.load().map { it.name })
            assertEquals(listOf("New"), state.subscriptionGroups.map { it.name })
            assertEquals("Servers" to "hy2://secret@hy.example:443?sni=cert.example#HY", state.singboxManualFileImport)
            assertEquals("singbox_manual_links_error_storage", state.singboxManualFileImportErrorKey)
            state.coroutineScope.cancel()
        }
    }
}
