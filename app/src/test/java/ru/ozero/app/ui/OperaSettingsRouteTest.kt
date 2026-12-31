package ru.ozero.app.ui

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.viewModelScope
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.settings.SettingsTestTags
import ru.ozero.app.ui.settings.engines.OperaEngineSettingsViewModel
import ru.ozero.engineopera.OperaProxyServer
import ru.ozero.engineopera.OperaRegion
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ar-w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OperaSettingsRouteTest {
    private val fixture = RootNavigationScreensFixture()

    @get:Rule val rule = fixture.rule

    private fun text(id: Int) = rule.onNodeWithText(rule.activity.getString(id))

    @Test
    fun returningDuringRetryKeepsOneRequestAndRestoresTheSavedServer() {
        val first = OperaProxyServer("JP", "Japan", "first.example", "192.0.2.1", 443, 12)
        val second = OperaProxyServer("JP", "Japan", "second.example", "192.0.2.2", 443, 36)
        val saved = SettingsModel.DEFAULT.copy(operaRegion = "AS", operaServerAddress = second.selection)
        val repository = mockk<SettingsRepository>()
        every { repository.settings } returns MutableStateFlow(saved)
        val requests = mutableListOf<OperaRegion>()
        val retry = CompletableDeferred<List<OperaProxyServer>>()
        val model = rule.runOnIdle {
            OperaEngineSettingsViewModel(repository) { region ->
                requests += region
                if (requests.size == 1) throw IOException("offline")
                retry.await()
            }
        }
        try {
            fixture.register(model)
            fixture.openExpertSettings()
            fixture.openSettingsRow("settings_opera_row")
            assertEquals("ar", rule.activity.resources.configuration.locales[0].language)
            text(R.string.opera_servers_load_error).performScrollTo().assertIsDisplayed()
            text(R.string.opera_test_servers).performScrollTo().assertIsDisplayed().performClick()
            text(R.string.opera_checking_servers).performScrollTo().assertIsDisplayed()
            text(R.string.opera_servers_load_error).assertDoesNotExist()
            fixture.back()
            fixture.openSettingsRow("settings_opera_row")
            text(R.string.opera_checking_servers).performScrollTo().assertIsDisplayed()
            text(R.string.opera_test_servers).assertDoesNotExist()
            rule.runOnIdle { retry.complete(listOf(first, second)) }
            text(R.string.opera_region_asia).performScrollTo().assertIsDisplayed().assertIsSelected()
            rule.onNodeWithText(first.host).performScrollTo().assertIsDisplayed().assertIsNotSelected()
            rule.onNodeWithText(second.host).performScrollTo().assertIsDisplayed().assertIsSelected()
            text(R.string.opera_checking_servers).assertDoesNotExist()
            text(R.string.opera_servers_load_error).assertDoesNotExist()
            assertEquals(listOf(OperaRegion.AS, OperaRegion.AS), requests)
            rule.onNodeWithContentDescription(rule.activity.getString(R.string.settings_back))
                .assertIsDisplayed().performClick()
            rule.onNodeWithTag(SettingsTestTags.BACK).assertIsDisplayed()
        } finally {
            rule.runOnUiThread { model.viewModelScope.cancel() }
        }
    }
}
