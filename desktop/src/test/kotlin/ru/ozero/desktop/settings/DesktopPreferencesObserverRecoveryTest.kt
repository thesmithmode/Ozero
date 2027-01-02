package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopPreferencesObserverRecoveryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `an unavailable observer cannot strand the revision or suppress another observer`() {
        val file = directory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(file)
        val baseline = DesktopPreferencesStore.revision()
        val revisions = mutableListOf<Long>()
        val registeringThread = Thread.currentThread()
        DesktopPreferencesStore.observeChanges {
            if (Thread.currentThread() === registeringThread) error("observer unavailable")
        }.use {
            DesktopPreferencesStore.observeChanges {
                if (Thread.currentThread() === registeringThread) revisions += DesktopPreferencesStore.revision()
            }.use {
                val first = DesktopUserPreferences(languageTag = "de")
                store.save(first)
                val written = DesktopPreferencesStore.revision()
                assertNotEquals(baseline, written)
                assertNotEquals(Long.MIN_VALUE, written)
                assertEquals(first, DesktopPreferencesStore(file).load())
                store.restoreSnapshot(null)
                val removed = DesktopPreferencesStore.revision()
                assertNotEquals(Long.MIN_VALUE, removed)
                assertNotEquals(written, removed)
                assertFalse(Files.exists(file))
                assertEquals(listOf(Long.MIN_VALUE, written, Long.MIN_VALUE, removed), revisions)
            }
        }
        val second = DesktopUserPreferences(languageTag = "en")
        store.save(second)
        assertEquals(second, store.load())
        assertNotEquals(Long.MIN_VALUE, DesktopPreferencesStore.revision())
        assertEquals(4, revisions.size)
    }

    @Test
    fun `an observer failure does not hide a real storage failure`() {
        val parent = Files.writeString(directory.resolve("not-a-directory"), "unchanged")
        val store = DesktopPreferencesStore(parent.resolve("settings.properties"))
        val registeringThread = Thread.currentThread()
        DesktopPreferencesStore.observeChanges {
            if (Thread.currentThread() === registeringThread) error("observer unavailable")
        }.use {
            assertThrows(IOException::class.java) {
                store.save(DesktopUserPreferences(), onboardingPending = false, pendingDisable = null)
            }
        }
        assertEquals("unchanged", Files.readString(parent))
        assertNotEquals(Long.MIN_VALUE, DesktopPreferencesStore.revision())
    }

    @Test
    fun `recovery preserves an independent change made when its write starts`() {
        val path = directory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(path)
        Files.createDirectory(path)
        assertThrows(IOException::class.java) { store.loadForStartup() }
        Files.delete(path)
        Files.writeString(path, "languageTag=en\n")
        val otherStore = DesktopPreferencesStore(path)
        val registeringThread = Thread.currentThread()
        var attempted = false
        var completed = false
        DesktopPreferencesStore.observeChanges {
            if (Thread.currentThread() === registeringThread && !attempted) {
                attempted = true
                otherStore.save(otherStore.load().copy(ipv6Enabled = true))
                completed = true
            }
        }.use {
            val previous = DesktopUserPreferences()
            store.saveChange(previous) { it.copy(languageTag = "fr") }
        }
        assertTrue(attempted)
        assertTrue(completed)
        val saved = DesktopPreferencesStore(path).load()
        assertEquals("fr", saved.languageTag)
        assertTrue(saved.ipv6Enabled)
    }
}
