package ru.ozero.desktop

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopStrings

@OptIn(ExperimentalCoroutinesApi::class)
internal class DesktopTrayTest {
    @Test
    fun `tray and home retain session ownership and cancellation priority`() {
        val calls = mutableListOf<String>()
        val actions = DesktopHomePageActions(
            {}, {}, { true }, { calls += "cancel" }, { calls += "connect" },
            { calls += "stop" }, { calls += "other" }, {},
        )
        for ((idle, other) in listOf(false to false, false to true, true to false, true to true)) {
            for (pending in listOf(false, true)) {
                val cancel = desktopPowerAction(idle, other, pending, true, false)
                assertTrue(cancel.enabled)
                cancel.perform(actions)
                assertEquals("cancel", calls.removeLast())
                val normal = desktopPowerAction(idle, other, pending, false, true)
                assertEquals(!pending, normal.enabled)
                normal.perform(actions)
                if (!pending) {
                    assertEquals(expectedAction(idle, other), calls.removeLast())
                }
                assertTrue(calls.isEmpty())
            }
        }
        assertFalse(desktopPowerAction(true, false, false, false, false).enabled)
    }

    @Test
    fun `tray power and status labels follow the chosen language without claiming a verified VPN`() {
        val keys = DesktopPowerAction.entries.flatMap { listOf(it.labelKey, it.statusKey) } +
            listOf("desktop_tray_show", "desktop_tray_quit", "desktop_removed_engine", "desktop_servers_heading")
        for (tag in DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty)) {
            for (key in keys) {
                val text = DesktopStrings.get(key, tag)
                assertTrue(text.isNotBlank(), "$key/$tag")
                if (tag != "ru") assertFalse(text.any { it in 'А'..'я' }, "$key/$tag")
            }
            assertFalse(DesktopStrings.get("desktop_removed_engine", tag).contains("WARP"), tag)
        }
    }

    @Test
    fun `Linux desktop tray registers when its manager appears and never duplicates registration`() = runTest {
        var managerAvailable = false
        var attempts = 0
        var registrations = 0
        var removals = 0
        val registration = LinuxAwtTrayRegistration()
        val owner = launch {
            registration.maintain {
                ++attempts
                if (!managerAvailable) {
                    null
                } else {
                    ++registrations
                    AutoCloseable { ++removals }
                }
            }
        }
        runCurrent()
        assertEquals(1, attempts)
        assertEquals(0, registrations)
        // A tray manager is not always ready before an application started at login.
        managerAvailable = true
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(1, registrations)
        val attemptsAtRegistration = attempts
        // A successful registration belongs to the JDK; do not add another icon on a restart.
        managerAvailable = false
        advanceTimeBy(10_000)
        managerAvailable = true
        advanceTimeBy(10_000)
        assertEquals(attemptsAtRegistration, attempts)
        assertEquals(1, registrations)
        assertEquals(0, removals)
        owner.cancelAndJoin()
        assertEquals(1, removals)
        advanceTimeBy(10_000)
        assertEquals(attemptsAtRegistration, attempts)
    }

    @Test
    fun `pending tray registration is cancelled when window is disposed`() = runTest {
        var attempts = 0
        val registration = LinuxAwtTrayRegistration()
        val owner = launch {
            registration.maintain {
                ++attempts
                null
            }
        }
        runCurrent()
        assertEquals(1, attempts)
        owner.cancelAndJoin()
        advanceTimeBy(10_000)
        assertEquals(1, attempts)
    }

    @Test
    fun `window replacement releases old icon before new owns one and old cancellation leaves new alone`() = runTest {
        val manager = mutableSetOf<String>()
        val old = LinuxAwtTrayRegistration()
        val new = LinuxAwtTrayRegistration()
        var oldRemovals = 0
        var newRemovals = 0
        val oldJob = launch {
            old.maintain {
                assertTrue(manager.add("old"))
                AutoCloseable {
                    assertTrue(manager.remove("old"))
                    ++oldRemovals
                }
            }
        }
        runCurrent()
        assertEquals(setOf("old"), manager)
        // Compose onDispose runs before launching the replacement window's effect.
        old.close()
        val newJob = launch {
            new.maintain {
                assertTrue(manager.isEmpty())
                assertTrue(manager.add("new"))
                AutoCloseable {
                    assertTrue(manager.remove("new"))
                    ++newRemovals
                }
            }
        }
        runCurrent()
        // Simulate the previous effect's queued cancellation/finally block.
        oldJob.cancelAndJoin()
        old.close()
        assertEquals(setOf("new"), manager)
        assertEquals(1, oldRemovals)
        assertEquals(0, newRemovals)
        new.close()
        newJob.cancelAndJoin()
        assertTrue(manager.isEmpty())
        assertEquals(1, newRemovals)
    }

    @Test
    fun `disposal during registration never retains a late icon`() = runTest {
        val owner = LinuxAwtTrayRegistration()
        var removals = 0
        val job = launch {
            owner.maintain {
                owner.close()
                AutoCloseable { ++removals }
            }
        }
        try {
            runCurrent()
            assertEquals(1, removals)
            assertTrue(job.isCompleted)
        } finally {
            job.cancelAndJoin()
        }
        owner.close()
        assertEquals(1, removals)
    }

    private fun expectedAction(idle: Boolean, other: Boolean) = when {
        !idle -> "stop"
        other -> "other"
        else -> "connect"
    }

    @Test
    fun `window icon family retains a centered visible mark at panel and high DPI sizes`() {
        assertEquals(listOf(16, 24, 32, 48, 64, 96, 128), desktopWindowIcons.map { it.width })
        for (image in desktopWindowIcons) {
            val size = image.width
            assertEquals(size, image.height)
            val brightColumns = (0 until size).filter { x ->
                (0 until size).any { y -> (image.getRGB(x, y) and 255) > 120 }
            }
            assertTrue(brightColumns.last() - brightColumns.first() + 1 >= size * 0.82 - 2, "Glyph too small at $size")
            assertTrue(brightColumns.first() > 0 && brightColumns.last() < size - 1)
        }
    }

    @Test
    fun `launcher and tray use a contrasting background behind the white logo`() {
        val image = desktopLauncherIcon()
        assertEquals(96, image.width)
        assertEquals(96, image.height)
        assertEquals(0, image.getRGB(0, 0) ushr 24)
        assertEquals(0xff102539.toInt(), image.getRGB(48, 4))
        assertTrue((8..87).any { x -> (8..87).any { y -> (image.getRGB(x, y) and 255) > 180 } })
    }
}
