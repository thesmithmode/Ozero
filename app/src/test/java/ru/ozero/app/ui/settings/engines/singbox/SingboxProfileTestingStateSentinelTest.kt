package ru.ozero.app.ui.settings.engines.singbox

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

class SingboxProfileTestingStateSentinelTest {

    private val root = generateSequence(File(System.getProperty("user.dir") ?: ".")) { it.parentFile }
        .first { File(it, "settings.gradle.kts").exists() }
    private val viewModelSource = File(
        root,
        "app/src/main/java/ru/ozero/app/ui/settings/engines/singbox/SingboxEngineSettingsViewModel.kt",
    ).readText(Charsets.UTF_8)
    private val probesSource = File(
        root,
        "app/src/main/java/ru/ozero/app/ui/settings/engines/singbox/SingboxSettingsProbes.kt",
    ).readText(Charsets.UTF_8)
    private val screenSource = File(
        root,
        "app/src/main/java/ru/ozero/app/ui/settings/engines/singbox/SingboxEngineSettingsScreen.kt",
    ).readText(Charsets.UTF_8)

    private val sharedSource = File(
        root,
        "shared-ui/src/main/kotlin/ru/ozero/app/ui/settings/engines/SingboxSelectionRows.kt",
    ).readText(Charsets.UTF_8)
    private val mainSource = File(
        root,
        "shared-ui/src/main/kotlin/ru/ozero/app/ui/settings/engines/SingboxMainScreen.kt",
    ).readText(Charsets.UTF_8)
    private val profileRow = mainSource.substringAfter("private fun SingboxMainProfileItem(")
    private val sharedRow = sharedSource.substringAfter("internal fun SingboxProfileSelectionRow(")

    @Test
    fun `view model exposes per profile testing state`() {
        assertTrue(
            viewModelSource.contains("testingProfileIds") &&
                viewModelSource.contains("probes.onPing(groupId)") &&
                probesSource.contains("onProfileTestingChanged(generation, profileId, isTesting)"),
            "ViewModel must expose per-profile testing state, not only group-level ping state",
        )
    }

    @Test
    fun `profile row displays testing indicator`() {
        assertTrue(
            screenSource.contains("testing = profile.id in state.testingProfileIds") &&
                profileRow.contains("CircularProgressIndicator"),
            "Each profile row must show that the specific server is being tested",
        )
    }

    @Test
    fun `profile row keeps stable layout and explicit probe state`() {
        assertTrue(
            profileRow.contains("SingboxProfileSelectionRow(") &&
                screenSource.contains("display.title, display.subtitle") &&
                profileRow.contains("status = {") &&
                profileRow.contains("profile.testing -> CircularProgressIndicator") &&
                profileRow.contains("profile.pending -> Unit") &&
                screenSource.contains("profile.latencyMs >= 0") &&
                screenSource.contains("profile.latencyMs == SingboxProbeService.LATENCY_FAILED") &&
                screenSource.contains("singboxProbeErrorText(profile.probeError)") &&
                screenSource.contains("singbox_latency_untested") &&
                sharedRow.contains("heightIn(min = 56.dp)") &&
                sharedRow.contains("subtitle.ifEmpty") &&
                sharedRow.contains("Modifier.width(76.dp)") &&
                sharedRow.contains("{ status() }"),
            "Profile rows must keep a stable layout and always show an explicit probe state",
        )
    }

    @Test
    fun `subscription row displays persistent refresh state`() {
        assertTrue(
            screenSource.contains("subscriptionGroupStatusText(group)") &&
                screenSource.contains("lastRefreshErrorCode"),
            "Subscription rows must show persistent refresh state after the screen is reopened",
        )
    }
}
