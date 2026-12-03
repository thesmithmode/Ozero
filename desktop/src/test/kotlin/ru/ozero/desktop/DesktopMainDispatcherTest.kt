package ru.ozero.desktop

import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopMainDispatcherTest {
    @Test
    fun mainDispatcherRunsOnSwingEventThread() = runBlocking {
        assertTrue(withContext(Dispatchers.Main) { SwingUtilities.isEventDispatchThread() })
    }
}
