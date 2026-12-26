package ru.ozero.desktop.vpn.linux

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class LinuxAuthPromptBridgeTest {
    @Test
    fun submitConsumesAndClearsBuffersOnlyOnce() {
        var calls = 0
        var captured: ByteArray? = null
        var cleared: ByteArray? = null
        val prompt = LinuxAuthPrompt("Password:", false, null) {
            calls++
            captured = it?.copyOf()
            cleared = it
        }
        val password = charArrayOf('t', 'e', 's', 't')
        prompt.submit(password)
        prompt.cancel()
        assertEquals(1, calls)
        assertArrayEquals("test".toByteArray(), captured)
        assertArrayEquals(CharArray(4), password)
        assertArrayEquals(ByteArray(4), cleared)
    }

    @Test
    fun cancellationPreventsLaterSubmission() {
        var calls = 0
        var answer: ByteArray? = byteArrayOf(1)
        val prompt = LinuxAuthPrompt("Password:", false, null) {
            calls++
            answer = it
        }
        prompt.cancel()
        val password = charArrayOf('x')
        prompt.submit(password)
        assertEquals(1, calls)
        assertNull(answer)
        assertArrayEquals(CharArray(1), password)
    }

    @Test
    fun oldSessionCannotDismissNewPrompt() {
        val events = mutableListOf<LinuxAuthPrompt?>()
        LinuxAuthPromptBridge.prompt = { events.add(it) }
        val old = LinuxAuthPrompt("old", false, null) {}
        val current = LinuxAuthPrompt("current", false, null) {}
        try {
            LinuxAuthPromptBridge.show(old)
            LinuxAuthPromptBridge.show(current)
            LinuxAuthPromptBridge.dismiss(old)
            assertEquals(listOf(old, current), events)
            LinuxAuthPromptBridge.dismiss(current)
            assertEquals(listOf(old, current, null), events)
        } finally {
            LinuxAuthPromptBridge.dismiss(current)
            LinuxAuthPromptBridge.prompt = null
        }
    }
}
