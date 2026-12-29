package ru.ozero.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile

internal class DesktopSingboxProfileImportResponsivenessTest : MainDesktopActionFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["unchanged", "draft", "selection", "engine", "operation", "stale-error"])
    fun `slow JSON never blocks Swing or overwrites a newer choice`(change: String) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val picks = AtomicInteger()
        val (previous, selected) = cachedSource("Manual").profiles.map { SingboxDesktopProfile.parse(it.profileJson) }
        val draft = SingboxDesktopProfile.parse(selected.sourceJson)
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            try {
                SwingUtilities.invokeAndWait {
                    profile = previous
                    ui = DesktopAppUiOverrides(chooseSingboxProfileFile = {
                        picks.incrementAndGet()
                        home.resolve("profile.json").toFile()
                    })
                    startSingboxProfileImport {
                        assertFalse(SwingUtilities.isEventDispatchThread())
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        if (change == "stale-error") error("Discard this outdated result")
                        selected
                    }
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    importSingboxProfile()
                    assertEquals(1, picks.get())
                    importDesktopBackup()
                    assertEquals("Дождитесь завершения импорта sing-box перед восстановлением.", desktopBackupMessage)
                    when (change) {
                        "draft", "stale-error" -> profile = draft
                        "selection" -> userPreferences = userPreferences.copy(singboxSelectionId = "other")
                        "engine" -> userPreferences = userPreferences.copy(lastEngineId = "another-engine")
                        "operation" -> desktopBackupRestoring = true
                        else -> Unit
                    }
                }
            } finally {
                release.countDown()
            }
            runBlocking { withTimeout(10_000) { checkNotNull(singboxProfileImportJob).join() } }
            val expected = when (change) {
                "unchanged" -> selected
                "draft", "stale-error" -> draft
                else -> previous
            }
            assertSame(expected, profile)
            assertNull(singboxImportError)
        }
    }

    @Test
    fun `cancelling the import releases an ordinary slow reader without saving a profile`() {
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        with(desktop) {
            ui = DesktopAppUiOverrides(chooseSingboxProfileFile = { home.resolve("profile.json").toFile() })
            SwingUtilities.invokeAndWait {
                startSingboxProfileImport {
                    entered.countDown()
                    try {
                        check(CountDownLatch(1).await(15, TimeUnit.SECONDS))
                        error("Read unexpectedly finished")
                    } finally {
                        finished.countDown()
                    }
                }
            }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            runBlocking { withTimeout(10_000) { checkNotNull(singboxProfileImportJob).cancelAndJoin() } }
            assertEquals(0L, finished.count)
            assertNull(profile)
            assertNull(singboxProfileStore.load())
            assertNull(singboxImportError)
        }
    }
}
