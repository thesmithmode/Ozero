package ru.ozero.desktop.live

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import ru.ozero.desktop.engines.warp.DesktopWarpAutoConfig

/**
 * Live WARP registration through the same mirrors the desktop app uses.
 * Runs only with OZERO_LIVE_ENGINE_TESTS=1. When OZERO_LIVE_WARP_CONFIG_OUT names a file, the runtime
 * WireGuard config is written there (owner-only) so the data plane can be checked in an isolated netns.
 */
@EnabledIfEnvironmentVariable(named = "OZERO_LIVE_ENGINE_TESTS", matches = "1")
class DesktopWarpRegistrationLiveTest {
    @Test
    @Timeout(150)
    fun `warp registers a Cloudflare profile through the desktop mirrors`() {
        val progress = mutableListOf<String>()
        val registered = runBlocking { DesktopWarpAutoConfig().register { progress += it } }.getOrThrow()
        val runtime = registered.profile.runtimeConfig()

        println("WARP registration progress: ${progress.takeLast(3)}")
        assertTrue("PrivateKey" in runtime && "PublicKey" in runtime, "WARP runtime config must carry keys")
        assertTrue(DesktopWarpAutoConfig.CLOUDFLARE_WARP_PEER_PUBKEY in runtime, "WARP peer must be Cloudflare")

        System.getenv("OZERO_LIVE_WARP_CONFIG_OUT")?.takeIf { it.isNotBlank() }?.let { out ->
            val path = Path.of(out)
            Files.deleteIfExists(path)
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            Files.writeString(path, runtime)
        }
    }
}
