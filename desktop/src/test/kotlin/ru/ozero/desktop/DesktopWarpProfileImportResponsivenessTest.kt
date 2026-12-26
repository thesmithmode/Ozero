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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.enginewarp.draftFromConfig

internal class DesktopWarpProfileImportResponsivenessTest : MainDesktopActionFixture() {
    @Test
    fun `discarding a pending import interrupts the reader without creating a profile`() {
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val file = home.resolve("Pending.conf").toFile()
        with(desktop) {
            ui = DesktopAppUiOverrides(chooseWarpProfileFile = { file })
            SwingUtilities.invokeAndWait {
                startWarpProfileImport {
                    entered.countDown()
                    try {
                        check(CountDownLatch(1).await(15, TimeUnit.SECONDS))
                        error("Read unexpectedly finished")
                    } finally {
                        released.countDown()
                    }
                }
            }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            runBlocking { withTimeout(10_000) { checkNotNull(warpProfileImportJob).cancelAndJoin() } }
            assertEquals(0L, released.count)
            assertTrue(warpProfileStore.load().isEmpty())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["registration", "restore", "catalog", "selection", "unchanged"])
    fun `slow file reads leave Swing interactive and never overwrite a newer decision`(change: String) {
        val before = localWarpSlot("Before")
        val next = localWarpSlot("Next")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val chosen = AtomicInteger()
        val file = home.resolve("Imported.conf").toFile()
        with(desktop) {
            try {
                SwingUtilities.invokeAndWait {
                    warpProfiles = listOf(before, next)
                    warpProfileStore.save(warpProfiles)
                    saveWarpProfileSelection(before.id)
                    ui = DesktopAppUiOverrides(chooseWarpProfileFile = {
                        chosen.incrementAndGet()
                        file
                    })
                    startWarpProfileImport {
                        assertFalse(SwingUtilities.isEventDispatchThread())
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                        DesktopWarpProfileResult.Parsed(before.profile)
                    }
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                SwingUtilities.invokeAndWait {
                    importWarpProfile()
                    assertEquals(1, chosen.get())
                    when (change) {
                        "registration" -> warpRegistrationInProgress = true
                        "restore" -> desktopBackupRestoring = true
                        "catalog" -> assertTrue(
                            editWarpProfile(draftFromConfig(next.profile.config, next.id, "Renamed")),
                        )
                        "selection" -> saveWarpProfileSelection(next.id)
                        else -> Unit
                    }
                }
            } finally {
                release.countDown()
            }
            runBlocking { withTimeout(10_000) { checkNotNull(warpProfileImportJob).join() } }
            val stored = warpProfileStore.load()
            if (change == "unchanged") {
                assertEquals(listOf("Before", "Next", "Imported"), stored.map { it.name })
                assertEquals(stored.last().id, selectedWarpProfileId)
            } else {
                assertEquals(listOf(before.id, next.id), stored.map { it.id })
                assertEquals(if (change == "selection") next.id else before.id, selectedWarpProfileId)
                if (change == "catalog") assertEquals("Renamed", stored.last().name)
            }
        }
    }
}
