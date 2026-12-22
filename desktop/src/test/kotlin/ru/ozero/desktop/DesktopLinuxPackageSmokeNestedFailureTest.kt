package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopLinuxPackageSmokeNestedFailureTest {
    @Test
    fun `failure diagnostic retains cleanup context while redacting nested credentials`() {
        val failure = IllegalStateException("DNS restoration failed token=outer-private")
        failure.initCause(IOException("resolver rejected authorization=Bearer cause-private"))
        failure.addSuppressed(IOException("route cleanup failed password=suppressed-private"))
        failure.stackTrace = Array(200) { StackTraceElement("SmokeFixture", "start", "SmokeFixture.kt", it) }

        val diagnostic = DesktopLinuxPackageSmoke.failureDiagnostic(failure, listOf("ERROR [Helper] cleanup started"))

        assertTrue(diagnostic.contains("DNS restoration failed"))
        assertTrue(diagnostic.contains("resolver rejected"))
        assertTrue(diagnostic.contains("route cleanup failed"))
        assertTrue(diagnostic.contains("cleanup started"))
        for (secret in listOf("outer-private", "cause-private", "suppressed-private")) {
            assertFalse(diagnostic.contains(secret))
        }
        assertTrue(diagnostic.length <= 6_000)
    }
}
