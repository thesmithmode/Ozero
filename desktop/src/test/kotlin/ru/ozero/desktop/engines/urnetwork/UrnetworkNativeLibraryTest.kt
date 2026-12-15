package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Memory
import java.io.ByteArrayInputStream
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UrnetworkNativeLibraryTest {
    @Test
    fun `native target selection matrix accepts supported x64 aliases and rejects other platforms`() {
        val supported = listOf("amd64", "AMD64", "x86_64", "X86_64", "x64", "X64")
            .flatMap { arch ->
                listOf("Linux", "LINUX 6.8", "Windows 11").map { os ->
                    os to arch
                }
            }

        supported.forEach { (os, arch) ->
            val target = UrnetworkNativeLibrary.target(os, arch)
            if (os.startsWith("linux", ignoreCase = true)) {
                assertEquals("/native/urnetwork-sdk/linux-x86_64/libURnetworkSdk.so", target.resource)
                assertEquals("libURnetworkSdk.so", target.fileName)
            } else {
                assertEquals("/native/urnetwork-sdk/windows-x86_64/URnetworkSdk.dll", target.resource)
                assertEquals("URnetworkSdk.dll", target.fileName)
            }
        }

        listOf("", "arm64", "aarch64", "x86", "i386").forEach { arch ->
            assertThrows(IllegalArgumentException::class.java) {
                UrnetworkNativeLibrary.target("Linux", arch)
            }
        }
        listOf("", "Mac OS X", "FreeBSD", "Darwin").forEach { os ->
            val failure = assertThrows(UnsupportedOperationException::class.java) {
                UrnetworkNativeLibrary.target(os, "x86_64")
            }
            assertTrue(failure.message.orEmpty().contains("Windows and Linux"))
        }
    }

    @Test
    fun `runtime resource copy matrix validates presence size and successful content`() {
        val root = Files.createTempDirectory("ozero-urnetwork-copy-matrix")
        try {
            val cases = listOf(
                CopyCase("missing", null, 8, "missing"),
                CopyCase("empty", byteArrayOf(), 8, "empty"),
                CopyCase("at-limit", "12345678".toByteArray(), 8, null),
                CopyCase("over-limit", "123456789".toByteArray(), 8, "size"),
            )
            cases.forEach { case ->
                val destination = root.resolve("${case.name}.bin")
                val closeCalls = AtomicInteger()
                val openResource: (String) -> ByteArrayInputStream? = { requested ->
                    assertEquals("/fixture/${case.name}", requested)
                    case.bytes?.let { bytes ->
                        object : ByteArrayInputStream(bytes) {
                            override fun close() {
                                closeCalls.incrementAndGet()
                                super.close()
                            }
                        }
                    }
                }

                if (case.failure != null) {
                    val failure = assertThrows(IOException::class.java) {
                        UrnetworkNativeLibrary.copyResource(
                            "/fixture/${case.name}", destination, case.maxBytes, openResource,
                        )
                    }
                    assertTrue(failure.message.orEmpty().contains(case.failure))
                } else {
                    UrnetworkNativeLibrary.copyResource(
                        "/fixture/${case.name}", destination, case.maxBytes, openResource,
                    )
                }

                when (case.name) {
                    "missing" -> {
                        assertEquals(0, closeCalls.get())
                        assertFalse(Files.exists(destination))
                    }
                    "empty" -> {
                        assertEquals(1, closeCalls.get())
                        assertTrue(Files.exists(destination))
                        assertEquals(0, Files.size(destination))
                    }
                    "at-limit" -> {
                        assertEquals(1, closeCalls.get())
                        assertEquals("12345678", Files.readString(destination))
                    }
                    "over-limit" -> {
                        assertEquals(1, closeCalls.get())
                        assertTrue(Files.exists(destination))
                        assertEquals(0, Files.size(destination))
                    }
                }
            }
        } finally {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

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

    private data class CopyCase(val name: String, val bytes: ByteArray?, val maxBytes: Long, val failure: String?)
}
