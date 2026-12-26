package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxAuthPrompt

class DesktopAuthPromptDeliveryTest {
    @Test
    fun disposalBeforeDeliveryCancelsOnlyOldRequest() {
        val queue = mutableListOf<() -> Unit>()
        val oldDisplays = mutableListOf<LinuxAuthPrompt?>()
        val newDisplays = mutableListOf<LinuxAuthPrompt?>()
        val answers = mutableListOf<ByteArray?>()
        val old = LinuxAuthPrompt("old", false, null) { answers.add(it) }
        val current = LinuxAuthPrompt("current", false, null) { answers.add(it) }
        val oldDelivery = DesktopAuthPromptDelivery({ queue.add(it) }, { oldDisplays.add(it) })
        val newDelivery = DesktopAuthPromptDelivery({ queue.add(it) }, { newDisplays.add(it) })

        oldDelivery.deliver(old)
        oldDelivery.deliver(null)
        oldDelivery.dispose()
        newDelivery.deliver(current)
        while (queue.isNotEmpty()) queue.removeAt(0)()

        assertEquals(listOf(null), oldDisplays)
        assertEquals(listOf(current), newDisplays)
        assertEquals(1, answers.size)
        assertNull(answers.single())
        current.cancel()
        assertEquals(2, answers.size)
        assertNull(answers.last())
    }

    @Test
    fun disposalAfterDeliveryCancelsDisplayedRequestOnlyOnce() {
        val queue = mutableListOf<() -> Unit>()
        val displays = mutableListOf<LinuxAuthPrompt?>()
        val answers = mutableListOf<ByteArray?>()
        val request = LinuxAuthPrompt("prompt", false, null) { answers.add(it) }
        val delivery = DesktopAuthPromptDelivery({ queue.add(it) }, { displays.add(it) })

        delivery.deliver(request)
        queue.removeAt(0)()
        delivery.dispose()
        request.cancel()

        assertEquals(listOf(request, null), displays)
        assertEquals(1, answers.size)
        assertNull(answers.single())
    }
}
