package ru.ozero.app.ui.splittunnel

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.shared.routing.RoutingComparisonFixture
import ru.ozero.shared.routing.routingComparisonConfig
import ru.ozero.shared.routingui.DnsProvider

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RoutingComparisonScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var view: View

    @Test
    fun sharedControlsAt360Dp() {
        val initial = routingComparisonConfig()
        val config = mutableStateOf(initial)
        compose.setContent {
            view = LocalView.current
            Box(Modifier.size(360.dp, 700.dp).testTag("comparison_viewport")) {
                RoutingComparisonFixture(config.value) { config.value = it }
            }
        }
        val viewport = compose.onNodeWithTag("comparison_viewport").assertIsDisplayed()
        val size = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, size.right - size.left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(bounds.width.toInt(), bounds.height.toInt(), Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.translate(-bounds.left, -bounds.top)
                view.draw(canvas)
                val first = bitmap.getPixel(0, 0)
                assertTrue((0 until bitmap.height step 10).any { bitmap.getPixel(bitmap.width / 2, it) != first })
                val directory = File("build/reports/ui-screens")
                directory.mkdirs()
                directory.resolve("routing-controls-360.png").outputStream().use {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                bitmap.recycle()
            }
        }
        compose.onNodeWithTag("routing_dns_provider_engine").assertIsSelected()
        compose.onNodeWithTag("routing_dns_provider_google").performScrollTo().performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(initial.copy(dnsProvider = DnsProvider.GOOGLE), config.value) }
        compose.onNodeWithTag("comparison_group_group1").performScrollTo().assertIsDisplayed()
    }
}
