package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX)
class WindowsWarpRuntimeLinkRecoveryTest {
    @TempDir
    lateinit var root: Path

    private val tunnel = "ozero123456789"
    private val provider = WindowsAmneziaWarpSessionProvider()

    @Test
    fun `registered and orphaned runtimes reject a linked tunnel directory before preparation`() {
        val outside = Files.createDirectory(root.resolve("outside"))
        val runtime = Files.createSymbolicLink(root.resolve(tunnel), outside)
        val executable = runtime.resolve("amneziawg.exe")
        for (binary in listOf(null, "\"$executable\" /service")) {
            val failure = assertThrows(IOException::class.java) {
                provider.recoverRuntime(tunnel, root, operations(binary))
            }
            assertEquals("The Windows WARP runtime directory is unsafe.", failure.cause?.message)
            assertEquals(outside, Files.readSymbolicLink(runtime))
        }
    }

    @Test
    fun `linked executable blocks service removal and tree cleanup without touching its target`() {
        val runtime = Files.createDirectory(root.resolve(tunnel))
        val target = Files.writeString(root.resolve("outside"), "retained")
        val executable = Files.createSymbolicLink(runtime.resolve("amneziawg.exe"), target)
        val failure = assertThrows(IOException::class.java) {
            provider.recoverRuntime(
                tunnel, root,
                operations("\"$executable\" /service", prepare = {
                    assertEquals(runtime, it)
                })
            )
        }
        assertEquals("The Windows WARP runtime executable is unsafe.", failure.cause?.message)

        val cleaner = WindowsWarpRuntimeTreeCleaner(root, runtime, {}, {}, deleteOverride = { _, _ ->
            error("A link must not reach deletion")
        })
        val unsafe = assertThrows(IllegalArgumentException::class.java) { cleaner.delete() }
        assertEquals("The Windows WARP runtime contains an unsafe filesystem entry.", unsafe.message)
        assertEquals(target, Files.readSymbolicLink(executable))
        assertEquals("retained", Files.readString(target))
    }

    private fun operations(binary: String?, prepare: (Path) -> Unit = { error("Unexpected preparation") }) =
        WindowsWarpRecoveryOperations(
            query = { binary },
            prepareDirectory = prepare,
            capture = { _, _ -> error("Unexpected capture") },
            uninstall = { _, _ -> error("Unexpected uninstall") },
            deleteRuntime = { error("Unexpected deletion") },
        )
}
