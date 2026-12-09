package ru.ozero.desktop.settings

import java.io.File
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopSubscriptionStartupContractTest {
    @Test
    fun `desktop startup loads saved subscriptions without adding bundled sources`() {
        val mainSourceFile = locateMainSource()
        val mainSource = mainSourceFile.readText()
        val loadStart = mainSource.indexOf("val loadedSubscriptionGroups = remember(subscriptionStore)")
        assertTrue(loadStart >= 0)
        val stateStart = mainSource.indexOf("var subscriptionGroups", loadStart)
        assertTrue(stateStart > loadStart)
        val startupLoad = mainSource.substring(loadStart, stateStart)

        assertTrue("subscriptionStore.load()" in startupLoad)
        assertFalse("addMissingPresets" in startupLoad)
        assertFalse("loadDesktopSubscriptionPresets" in startupLoad)
    }

    private fun locateMainSource(): File {
        var directory = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(5) {
            val candidate = File(directory, "src/main/kotlin/ru/ozero/desktop/Main.kt")
            if (candidate.isFile) return candidate
            directory = directory.parentFile ?: return@repeat
        }
        error("Desktop main source not found from ${System.getProperty("user.dir")}")
    }
}
