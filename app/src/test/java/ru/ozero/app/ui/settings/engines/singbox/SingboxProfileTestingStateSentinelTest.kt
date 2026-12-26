package ru.ozero.app.ui.settings.engines.singbox

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

class SingboxProfileTestingStateSentinelTest {

    @Test
    fun `settings screen renders per profile testing state`() {
        val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .first { File(it, "settings.gradle.kts").exists() }
        val viewModelSource = File(
            root,
            "app/src/main/java/ru/ozero/app/ui/settings/engines/singbox/SingboxEngineSettingsViewModel.kt",
        ).readText(Charsets.UTF_8)
        val screenSource = File(
            root,
            "app/src/main/java/ru/ozero/app/ui/settings/engines/singbox/SingboxEngineSettingsScreen.kt",
        ).readText(Charsets.UTF_8)

        val sharedSource = File(
            root,
            "shared-ui/src/main/kotlin/ru/ozero/app/ui/settings/engines/SingboxSelectionRows.kt",
        ).readText(Charsets.UTF_8)
        val profileRow = screenSource.substringAfter("private fun ProfileItem(")
            .substringBefore("private fun subscriptionGroupStatusText(")
        val sharedRow = sharedSource.substringAfter("internal fun SingboxProfileSelectionRow(")
        assertTrue(
            viewModelSource.contains("testingProfileIds") &&
                viewModelSource.contains("onProfileTestingChanged"),
            "ViewModel must expose per-profile testing state, not only group-level ping state",
        )
        assertTrue(
            screenSource.contains("isTesting = profile.id in state.testingProfileIds") &&
                screenSource.contains("CircularProgressIndicator"),
            "Each profile row must show that the specific server is being tested",
        )
        assertTrue(
            profileRow.contains("SingboxProfileSelectionRow(") &&
                profileRow.contains("subtitle = display.subtitle") &&
                profileRow.contains("status = {") &&
                profileRow.contains("isTesting -> CircularProgressIndicator") &&
                profileRow.contains("isPending -> Unit") &&
                profileRow.contains("profile.latencyMs >= 0") &&
                profileRow.contains("profile.latencyMs == SingboxProbeService.LATENCY_FAILED") &&
                profileRow.contains("singboxProbeErrorText(profile.probeError)") &&
                profileRow.contains("singbox_latency_untested") &&
                sharedRow.contains("heightIn(min = 56.dp)") &&
                sharedRow.contains("subtitle.ifEmpty") &&
                sharedRow.contains("Modifier.width(76.dp)") &&
                sharedRow.contains("{ status() }"),
            "Profile rows must keep a stable layout and always show an explicit probe state",
        )
        assertTrue(
            screenSource.contains("subscriptionGroupStatusText(group)") &&
                screenSource.contains("lastRefreshErrorCode"),
            "Subscription rows must show persistent refresh state after the screen is reopened",
        )
    }
}
