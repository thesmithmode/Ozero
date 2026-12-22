package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

class DesktopWarpSmokeFailureKindTest {
    @Test
    fun `failure reports contain only stable categories for every supported exception type`() {
        val cases = listOf(
            null to "NONE",
            RouteConfigurationException("private route") to "ROUTE_CONFIGURATION",
            SecurityException("private credential") to "SECURITY",
            IllegalArgumentException("private argument") to "ILLEGAL_ARGUMENT",
            IllegalStateException("private state") to "ILLEGAL_STATE",
            IOException("private path") to "IO",
            UnsupportedOperationException("private operation") to "UNSUPPORTED",
            UnsatisfiedLinkError("private library") to "NATIVE_LINKAGE",
            Exception("private detail") to "OTHER",
        )
        cases.forEach { (failure, expected) ->
            assertEquals(expected, DesktopWarpPackageSmoke.safeFailureKind(failure))
        }
    }
}
