package ru.ozero.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.geometry.Rect
import java.io.File
import org.junit.Assert.assertTrue

/** Capture only the tested Compose viewport, without Android system bars or surrounding test UI. */
internal fun saveComparisonScreenshot(view: View, bounds: Rect, fileName: String) {
    val bitmap = Bitmap.createBitmap(bounds.width.toInt(), bounds.height.toInt(), Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(bitmap)
        canvas.translate(-bounds.left, -bounds.top)
        view.draw(canvas)
        val first = bitmap.getPixel(0, 0)
        assertTrue((0 until bitmap.height step 10).any { bitmap.getPixel(bitmap.width / 2, it) != first })
        val directory = File("build/reports/ui-screens")
        directory.mkdirs()
        directory.resolve(fileName).outputStream().use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    } finally {
        bitmap.recycle()
    }
}
