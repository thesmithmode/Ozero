package ru.ozero.desktop.settings

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSettingsPathBoundaryTest {
    @Test
    fun `stores reject a filesystem root as a data file at construction`(@TempDir temp: Path) {
        val root = requireNotNull(temp.toAbsolutePath().root)
        val cases = listOf<Pair<String, () -> Any>>(
            "Profile file must have a parent directory" to { DesktopWarpProfileStore(root) },
            "Log file must have a parent directory" to { DesktopLogStore(root) },
            "Settings file must have a parent directory" to { DesktopPreferencesStore(root) },
            "Settings file needs a parent" to { DesktopByeDpiSettingsStore(root) },
            "MASQUE profile file must have a parent directory" to { DesktopMasqueProfileStore(root) },
            "MasterDNS config file must have a parent directory" to { DesktopMasterDnsConfigStore(root) },
            "FPTN token file must have a parent directory" to { DesktopFptnTokenStore(root) },
            "Routing policy file must have a parent directory" to { DesktopRoutingPolicyStore(root) },
            "Subscription file requires a parent" to { DesktopSubscriptionStore(root) },
        )
        cases.forEach { (reason, construct) ->
            val failure = assertThrows(IllegalArgumentException::class.java) { construct() }
            assertEquals(reason, failure.message)
        }
    }
}
