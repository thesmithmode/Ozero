package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Memory
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class UrnetworkNativeLibraryTest {
    @Test
    fun `takeString returns null without calling native free for null pointer`() {
        val freeCalls = AtomicInteger()
        val api = api { method, _ ->
            if (method == "urnet_free_string") freeCalls.incrementAndGet()
            null
        }

        assertNull(UrnetworkNativeLibrary.takeString(api, null))
        assertEquals(0, freeCalls.get())
    }

    @Test
    fun `takeString reads utf8 and always frees the native pointer once`() {
        val freeCalls = AtomicInteger()
        val api = api { method, _ ->
            if (method == "urnet_free_string") freeCalls.incrementAndGet()
            null
        }
        val memory = Memory(32)
        memory.setString(0, "native error: café", "UTF-8")

        try {
            assertEquals("native error: café", UrnetworkNativeLibrary.takeString(api, memory))
            assertEquals(1, freeCalls.get())
        } finally {
            memory.close()
        }
    }

    private fun api(onCall: (String, Array<out Any?>?) -> Any?): UrnetworkNativeApi =
        Proxy.newProxyInstance(
            UrnetworkNativeApi::class.java.classLoader,
            arrayOf(UrnetworkNativeApi::class.java),
        ) { _, method, args -> onCall(method.name, args) } as UrnetworkNativeApi
}
