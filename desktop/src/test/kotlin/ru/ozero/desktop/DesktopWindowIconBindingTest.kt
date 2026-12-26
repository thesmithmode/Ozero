package ru.ozero.desktop

import java.awt.Frame
import java.awt.image.BufferedImage
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class DesktopWindowIconBindingTest {
    @Test
    fun `window icon family survives painter replacement and detaches on disposal`() {
        SwingUtilities.invokeAndWait {
            val frame = Frame()
            val originalListeners = frame.getPropertyChangeListeners("iconImage").size
            val painterImage = BufferedImage(96, 96, BufferedImage.TYPE_INT_ARGB)
            val binding = applyDesktopWindowIcons(frame)
            try {
                assertEquals(desktopWindowIcons, frame.iconImages)
                frame.iconImage = painterImage
                assertEquals(desktopWindowIcons, frame.iconImages)
                frame.iconImage = null
                assertEquals(desktopWindowIcons, frame.iconImages)
            } finally {
                binding.close()
                binding.close()
                frame.dispose()
            }
            assertEquals(originalListeners, frame.getPropertyChangeListeners("iconImage").size)
            frame.iconImage = painterImage
            assertEquals(listOf(painterImage), frame.iconImages)
        }
    }
}
