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
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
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
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "ru-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AndroidRoutingPolicyLayoutComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var view: View

    @Test
    @Config(qualifiers = "ru-w360dp-h800dp-mdpi")
    fun narrowPolicyShowsPrioritiesAndEditsDnsWithoutSavingTheDraft() {
        val groups = (1..8).map {
            RoutingGroup(
                "group$it", "Длинное название группы $it", true, RoutingGroupAction.Direct,
                RoutingGroupSources(domains = listOf("example.org")),
            )
        }
        val initial = RoutingConfig(groups = groups)
        val config = mutableStateOf(initial)
        compose.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 700.dp).testTag("routing_360_capture")) {
                    AndroidRoutingPolicyScreen(
                        AndroidRoutingPolicyState(config = config.value, loaded = true),
                        apps = emptyList(),
                        editable = true,
                        onBack = {},
                        onChange = { config.value = it },
                        onReset = {},
                    )
                }
            }
        }
        val viewport = compose.onNodeWithTag("routing_360_capture").assertIsDisplayed()
        val viewportBounds = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, viewportBounds.right - viewportBounds.left)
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
                directory.resolve("routing-360.png").outputStream().use {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                bitmap.recycle()
            }
        }
        val group = compose.onNodeWithTag("android_routing_group_group1")
        group.performScrollTo()
        compose.onNode(hasText("Редактировать") and hasAnyAncestor(hasTestTag("android_routing_group_group1")))
            .performScrollTo().performClick()
        compose.onNodeWithTag("routing_dns_mode_auto").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("routing_dns_mode_direct").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("routing_dns_mode_tunnel").performScrollTo().performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(initial, config.value) }
    }
}
