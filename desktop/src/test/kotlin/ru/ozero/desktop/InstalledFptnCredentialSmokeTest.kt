package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.fptn.FptnCredentialRejected
import ru.ozero.desktop.engines.fptn.FptnRetryableEndpointFailure

class InstalledFptnCredentialSmokeTest {
    @Test
    fun `wrong credentials require the native credential rejection rather than other failures`() {
        assertDoesNotThrow { InstalledLinuxFptnPolicySmoke.requireCredentialRejection(FptnCredentialRejected()) }
        listOf(
            null,
            FptnRetryableEndpointFailure("FPTN authentication failed"),
            IllegalStateException("FPTN credentials rejected"),
        ).forEach { failure ->
            assertThrows(IllegalStateException::class.java) {
                InstalledLinuxFptnPolicySmoke.requireCredentialRejection(failure)
            }
        }
    }
}
