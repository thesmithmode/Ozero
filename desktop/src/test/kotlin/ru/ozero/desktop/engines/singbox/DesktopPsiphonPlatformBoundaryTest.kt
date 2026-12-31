package ru.ozero.desktop.engines.singbox

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.singboxfmt.LocalProxyBean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DesktopPsiphonPlatformBoundaryTest {
    @Test
    fun unsupportedPlatformsFailWithoutPublishingAndAllowRetry() = runBlocking {
        val os = System.getProperty("os.name")
        val arch = System.getProperty("os.arch")
        val bean = LocalProxyBean().apply {
            protocol = "psiphon"
            propagationChannelId = "channel"
            sponsorId = "sponsor"
            targetServerEntry = "ab".repeat(16)
        }
        val session = DesktopPsiphonSession()
        try {
            for ((name, architecture) in listOf(
                "Linux" to "aarch64",
                "Windows 11" to "aarch64",
                "Mac OS X" to "amd64",
            )) {
                System.setProperty("os.name", name)
                System.setProperty("os.arch", architecture)
                repeat(2) {
                    val failure = assertFailsWith<IllegalArgumentException> { session.start(bean) }
                    assertEquals("Psiphon is unsupported on this platform", failure.message)
                    assertEquals(0, session.port)
                    assertFalse(session.isReady())
                    assertFalse(session.verifyRoute(1080))
                }
                session.stop()
            }
        } finally {
            if (os == null) System.clearProperty("os.name") else System.setProperty("os.name", os)
            if (arch == null) System.clearProperty("os.arch") else System.setProperty("os.arch", arch)
            session.stop()
        }
    }
}
