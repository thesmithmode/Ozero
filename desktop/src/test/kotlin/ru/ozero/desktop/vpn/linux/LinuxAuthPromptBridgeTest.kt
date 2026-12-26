package ru.ozero.desktop.vpn.linux

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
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
        prompt.submit(charArrayOf())
        assertEquals(0, calls)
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

    @Test
    fun replacementCancelsOnlyThePreviousRequestAndIgnoresLateDismiss() {
        val events = mutableListOf<String>()
        val old = LinuxAuthPrompt("old", false, null) { events += "old:${it == null}" }
        val current = LinuxAuthPrompt("current", false, null) { events += "current:${it == null}" }
        LinuxAuthPromptBridge.prompt = { events += it?.prompt ?: "hidden" }
        try {
            LinuxAuthPromptBridge.show(old)
            LinuxAuthPromptBridge.show(old)
            LinuxAuthPromptBridge.show(current)
            LinuxAuthPromptBridge.dismiss(old)
            assertEquals(listOf("old", "old:true", "current"), events)
            current.cancel()
            current.cancel()
            assertEquals(listOf("old", "old:true", "current", "current:true"), events)
        } finally {
            LinuxAuthPromptBridge.dismiss(current)
            LinuxAuthPromptBridge.prompt = null
        }
    }

    @Test
    fun replacingSubmittedRequestDoesNotSendCancellation() {
        val answers = mutableListOf<String>()
        val old = LinuxAuthPrompt("old", false, null) { answers += if (it == null) "cancel" else "submitted" }
        val current = LinuxAuthPrompt("current", false, null) { answers += "current" }
        LinuxAuthPromptBridge.prompt = {}
        try {
            LinuxAuthPromptBridge.show(old)
            old.submit(charArrayOf('x'))
            LinuxAuthPromptBridge.show(current)
            assertEquals(listOf("submitted"), answers)
        } finally {
            LinuxAuthPromptBridge.dismiss(current)
            LinuxAuthPromptBridge.prompt = null
        }
    }

    @Test
    fun reentrantReplacementPreservesDeliveryOrder() {
        val events = mutableListOf<String>()
        val first = LinuxAuthPrompt("first", false, null) { events += "cancel first" }
        val second = LinuxAuthPrompt("second", false, null) { events += "cancel second" }
        LinuxAuthPromptBridge.prompt = {
            events += it?.prompt ?: "hidden"
            if (it === first) LinuxAuthPromptBridge.show(second)
        }
        try {
            LinuxAuthPromptBridge.show(first)
            assertEquals(listOf("first", "cancel first", "second"), events)
        } finally {
            LinuxAuthPromptBridge.dismiss(second)
            LinuxAuthPromptBridge.prompt = null
        }
    }

    @Test
    fun blockedHandlerDoesNotHoldBridgeMonitor() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val first = LinuxAuthPrompt("first", false, null) { cancelled.countDown() }
        val second = LinuxAuthPrompt("second", false, null) {}
        LinuxAuthPromptBridge.prompt = {
            if (it === first) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            } else if (it === second) {
                delivered.countDown()
            }
        }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val firstShow = executor.submit { LinuxAuthPromptBridge.show(first) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val secondShow = executor.submit { LinuxAuthPromptBridge.show(second) }
            secondShow.get(5, TimeUnit.SECONDS)
            release.countDown()
            firstShow.get(5, TimeUnit.SECONDS)
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            assertTrue(delivered.await(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            executor.shutdownNow()
            LinuxAuthPromptBridge.dismiss(second)
            LinuxAuthPromptBridge.prompt = null
        }
    }

    @Test
    fun replacementHandlerFailureCancelsOnlyItsOwnRequest() {
        val answers = mutableListOf<String>()
        val first = LinuxAuthPrompt("first", false, null) { answers += "first:${it == null}" }
        val second = LinuxAuthPrompt("second", false, null) { answers += "second:${it == null}" }
        LinuxAuthPromptBridge.prompt = {
            if (it === first) LinuxAuthPromptBridge.show(second)
            if (it === second) error("handler failed")
        }
        try {
            LinuxAuthPromptBridge.show(first)
            LinuxAuthPromptBridge.dismiss(first)
            second.cancel()
            assertEquals(listOf("first:true", "second:true"), answers)
        } finally {
            LinuxAuthPromptBridge.dismiss(second)
            LinuxAuthPromptBridge.prompt = null
        }
    }
}
