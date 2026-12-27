package ru.ozero.app.ui

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.ui.stats.TrafficStatsTestTags
import ru.ozero.app.ui.stats.TrafficStatsViewModel
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.corestorage.dao.SessionStatsDao
import ru.ozero.corestorage.entity.SessionStatsEntity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrafficRouteComparisonScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val owner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    @After
    fun release() = rule.runOnUiThread { owner.viewModelStore.clear() }

    @Test
    fun emptyHistoryAt360Dp() {
        val stream = MutableStateFlow<List<SessionStatsEntity>>(emptyList())
        val dao = mockk<SessionStatsDao>(relaxed = true)
        every { dao.observeFrom(any()) } returns stream
        every { dao.observeAll() } returns stream
        val model = rule.runOnUiThread { TrafficStatsViewModel(dao) }
        val factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T = requireNotNull(modelClass.cast(model))
        }
        rule.runOnUiThread { ViewModelProvider(owner, factory)[TrafficStatsViewModel::class.java] }
        val destination = RootNavigationDestination(
            screen = TopScreen.StatsHistory,
            onBack = {},
            onConnectClick = {},
            onOpenEngineParams = {},
            destinations = emptyMap(),
        )
        val main = mockk<MainViewModel>()
        lateinit var view: View
        rule.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                OzeroTheme { RootNavigationScreens(destination, main) }
            }
        }
        val viewport = rule.onNodeWithTag(TrafficStatsTestTags.ROOT).assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "traffic-route-empty-360.png") }
    }
}
