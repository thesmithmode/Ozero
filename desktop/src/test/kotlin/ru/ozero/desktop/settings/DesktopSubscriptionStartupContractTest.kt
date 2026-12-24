package ru.ozero.desktop.settings

import java.io.File
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopSubscriptionStartupContractTest {
    @Test
    fun `initial composition stays read only and installed startup seeds after onboarding`() {
        val mainSourceFile = locateMainSource()
        val mainSource = mainSourceFile.readText()
        val loadStart = mainSource.indexOf("val loadedSubscriptionGroups = run {")
        assertTrue(loadStart >= 0)
        val stateStart = mainSource.indexOf("var subscriptionGroups", loadStart)
        assertTrue(stateStart > loadStart)
        val startupLoad = mainSource.substring(loadStart, stateStart)

        assertTrue("subscriptionStore.load()" in startupLoad)
        assertFalse("addMissingPresets" in startupLoad)
        assertFalse("loadDesktopSubscriptionPresets" in startupLoad)
        assertFalse("subscriptionStore.save" in startupLoad)
        val launch = mainSourceFile.resolveSibling("Main.kt").readText()
        assertTrue("seedBundledSubscriptions = true" in launch)
        val background = launch.substringAfter(
            "LaunchedEffect(subscriptionStore, onboarding, ui.seedBundledSubscriptions)",
        )
        assertTrue(background.contains("if (!onboarding)"))
        val seed = background.indexOf("seedBundledSingboxSubscriptions()")
        val refresh = background.indexOf("currentRefreshDueSubscriptions.value()")
        assertTrue(seed >= 0 && refresh > seed)
    }

    private fun locateMainSource(): File {
        var directory = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(5) {
            val candidate = File(directory, "src/main/kotlin/ru/ozero/desktop/DesktopAppState.kt")
            if (candidate.isFile) return candidate
            directory = directory.parentFile ?: return@repeat
        }
        error("Desktop main source not found from ${System.getProperty("user.dir")}")
    }
}
