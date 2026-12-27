package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.Memory
import com.sun.jna.ptr.PointerByReference
import java.nio.file.attribute.PosixFilePermissions
import java.io.ByteArrayInputStream
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources

class UrnetworkNativeLibraryTest {
    @Test
    fun `missing provide ABI rejects both platforms before creating storage`(@TempDir temp: Path) {
        for (os in listOf("Linux", "Windows")) {
            val storage = temp.resolve(os)
            val sdk = api { method, _ ->
                when (method) {
                    "urnet_abi_version" -> 2
                    "urnet_ozero_set_providing" -> throw UnsatisfiedLinkError("missing native symbol")
                    else -> error(method)
                }
            }
            val failure = assertThrows(IllegalStateException::class.java) {
                UrnetworkNativeLibrary.loadOnce(
                    storage.toString(),
                    target = UrnetworkNativeLibrary.target(os, "amd64"),
                    openResource = { "fixture".byteInputStream() }, bind = { sdk },
                )
            }
            assertEquals("URnetwork SDK provide ABI is incompatible", failure.message)
            assertFalse(Files.exists(storage))
        }
    }

    @Test
    fun `isolated SDK initialization stages its resource and owns the returned version string`(@TempDir temp: Path) {
        for (version in listOf(null, "2.1")) {
            val storage = temp.resolve("storage")
            val frees = AtomicInteger()
            Memory(16).use { memory ->
                if (version != null) memory.setString(0, version)
                val sdk = api { method, args ->
                    when (method) {
                        "urnet_abi_version" -> 2
                        "urnet_ozero_set_providing" -> 0.toByte()
                        "urnet_set_log_dir" -> {
                            assertEquals(storage.toString(), args!![0])
                            assertTrue(Files.isDirectory(storage))
                            if (Files.getFileStore(storage).supportsFileAttributeView("posix")) {
                                val permissions = Files.getPosixFilePermissions(storage)
                                assertEquals("rwx------", PosixFilePermissions.toString(permissions))
                            }
                            1.toByte()
                        }
                        "urnet_version" -> if (version != null) memory else null
                        "urnet_free_string" -> {
                            assertEquals(memory, args!![0])
                            frees.incrementAndGet()
                            null
                        }
                        else -> error(method)
                    }
                }
                lateinit var staged: Path
                val loaded = UrnetworkNativeLibrary.loadOnce(
                    storage.toString(),
                    target = UrnetworkNativeLibrary.target("Windows", "amd64"),
                    openResource = { path ->
                        assertEquals("/native/urnetwork-sdk/windows-x86_64/URnetworkSdk.dll", path)
                        "fixture".byteInputStream()
                    },
                    bind = {
                        staged = it
                        sdk
                    },
                )
                try {
                    assertEquals("URnetworkSdk.dll", staged.fileName.toString())
                    assertEquals("fixture", Files.readString(staged))
                    assertEquals(version.orEmpty(), loaded.version)
                    assertEquals(if (version == null) 0 else 1, frees.get())
                } finally {
                    Files.deleteIfExists(staged)
                    Files.deleteIfExists(staged.parent)
                }
            }
        }
    }

    @Test
    fun `ABI and log failures delete the extracted library and free only returned diagnostics`(@TempDir temp: Path) {
        for (mode in listOf("abi", "log", "detail")) {
            val storage = temp.resolve(mode)
            val frees = AtomicInteger()
            lateinit var staged: Path
            Memory(16).use { memory ->
                memory.setString(0, "denied")
                val sdk = api { method, args ->
                    when (method) {
                        "urnet_abi_version" -> if (mode == "abi") 3 else 2
                        "urnet_ozero_set_providing" -> 0.toByte()
                        "urnet_ozero_provider_ready" -> 0.toByte()
                        "urnet_set_log_dir" -> {
                            if (mode == "detail") (args!![1] as PointerByReference).value = memory
                            0.toByte()
                        }
                        "urnet_free_string" -> {
                            assertEquals(memory, args!![0])
                            frees.incrementAndGet()
                            null
                        }
                        else -> error(method)
                    }
                }
                val failure = assertThrows(IllegalStateException::class.java) {
                    UrnetworkNativeLibrary.loadOnce(
                        storage.toString(),
                        target = UrnetworkNativeLibrary.target("Linux", "amd64"),
                        openResource = { "fixture".byteInputStream() },
                        bind = {
                            staged = it
                            sdk
                        },
                    )
                }
                val reason = when (mode) {
                    "abi" -> "ABI is incompatible"
                    "log" -> "log initialization failed"
                    else -> "log initialization failed: denied"
                }
                assertEquals("URnetwork SDK $reason", failure.message)
                assertEquals(mode != "abi", Files.exists(storage))
                assertEquals(if (mode == "detail") 1 else 0, frees.get())
                assertFalse(Files.exists(staged.parent))
            }
        }
    }

    @Test
    fun `Linux SDK without provider snapshot fails before creating storage`(@TempDir temp: Path) {
        val storage = temp.resolve("storage")
        lateinit var staged: Path
        val sdk = api { method, _ ->
            when (method) {
                "urnet_abi_version" -> 2
                "urnet_ozero_set_providing" -> 0.toByte()
                "urnet_ozero_provider_ready" -> throw UnsatisfiedLinkError("missing native symbol")
                else -> error("Unexpected call: $method")
            }
        }
        val error = assertThrows(IllegalStateException::class.java) {
            UrnetworkNativeLibrary.loadOnce(
                storage.toString(),
                target = UrnetworkNativeLibrary.target("Linux", "amd64"),
                openResource = { "fixture".byteInputStream() },
                bind = {
                    staged = it
                    sdk
                },
            )
        }
        assertEquals("URnetwork SDK provider readiness ABI is incompatible", error.message)
        assertFalse(Files.exists(storage))
        assertFalse(Files.exists(staged.parent))
    }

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

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `load fails before creating user storage on unsupported or unbundled targets`(@TempDir temp: Path) {
        val storage = temp.resolve("storage")
        val os = System.getProperty("os.name")
        val arch = System.getProperty("os.arch")
        try {
            System.setProperty("os.name", "FreeBSD")
            System.setProperty("os.arch", "amd64")
            assertThrows(UnsupportedOperationException::class.java) { UrnetworkNativeLibrary.load(storage.toString()) }
            System.setProperty("os.name", "Linux")
            System.setProperty("os.arch", "arm64")
            assertThrows(IllegalArgumentException::class.java) { UrnetworkNativeLibrary.load(storage.toString()) }
            System.setProperty("os.arch", "x86_64")
            for (host in listOf("Linux", "Windows 11")) {
                val target = UrnetworkNativeLibrary.target(host, "x86_64")
                if (javaClass.getResource(target.resource) != null) continue
                System.setProperty("os.name", host)
                val failure = assertThrows(IOException::class.java) { UrnetworkNativeLibrary.load(storage.toString()) }
                assertTrue(failure.message.orEmpty().contains("missing"))
            }
            assertFalse(Files.exists(storage))
        } finally {
            System.setProperty("os.name", os)
            System.setProperty("os.arch", arch)
        }
    }

    @Test
    fun `default resource loader rejects missing artifacts without touching the destination`(@TempDir temp: Path) {
        val destination = temp.resolve("sdk")
        Files.writeString(destination, "previous")
        val failure = assertThrows(IOException::class.java) {
            UrnetworkNativeLibrary.copyResource("/missing-sdk", destination)
        }
        assertTrue(failure.message.orEmpty().contains("missing"))
        assertEquals("previous", Files.readString(destination))
    }

    private fun api(onCall: (String, Array<out Any?>?) -> Any?): UrnetworkNativeApi =
        Proxy.newProxyInstance(
            UrnetworkNativeApi::class.java.classLoader,
            arrayOf(UrnetworkNativeApi::class.java),
        ) { _, method, args -> onCall(method.name, args) } as UrnetworkNativeApi

    private data class CopyCase(val name: String, val bytes: ByteArray?, val maxBytes: Long, val failure: String?)
}
