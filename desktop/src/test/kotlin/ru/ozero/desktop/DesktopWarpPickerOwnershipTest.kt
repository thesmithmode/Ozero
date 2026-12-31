package ru.ozero.desktop

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult

internal class DesktopWarpPickerOwnershipTest : MainDesktopActionFixture() {
    @Test
    fun `returning an earlier file picker cannot replace a newer active import`() {
        val original = localWarpSlot("Original")
        val firstFile = home.resolve("Earlier.conf").toFile()
        val secondFile = home.resolve("Later.conf").toFile()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        with(desktop) {
            warpProfiles = listOf(original)
            warpProfileStore.save(warpProfiles)
            saveWarpProfileSelection(original.id)
            val before = checkNotNull(warpProfileStore.snapshot())
            val earlierReads = AtomicInteger()
            val laterReads = AtomicInteger()
            ui = DesktopAppUiOverrides(chooseWarpProfileFile = {
                ui = ui.copy(chooseWarpProfileFile = { secondFile })
                startWarpProfileImport {
                    laterReads.incrementAndGet()
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    DesktopWarpProfileResult.Parsed(original.profile)
                }
                firstFile
            })
            try {
                SwingUtilities.invokeAndWait {
                    startWarpProfileImport {
                        earlierReads.incrementAndGet()
                        DesktopWarpProfileResult.Parsed(original.profile)
                    }
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                assertEquals(0, earlierReads.get())
                assertEquals(1, laterReads.get())
                assertArrayEquals(before, warpProfileStore.snapshot())
            } finally {
                release.countDown()
            }
            runBlocking { withTimeout(10_000) { checkNotNull(warpProfileImportJob).join() } }
            val saved = warpProfileStore.load()
            assertEquals(listOf("Original", "Later"), saved.map { it.name })
            assertEquals(saved.last().id, selectedWarpProfileId)
            assertEquals(0, earlierReads.get())
            assertNull(warpProfileError)
        }
    }
}
