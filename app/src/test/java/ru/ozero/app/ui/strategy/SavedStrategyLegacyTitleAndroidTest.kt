package ru.ozero.app.ui.strategy

import android.app.Application
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SavedStrategyLegacyTitleAndroidTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun absentTitlesDoNotBecomeTheLiteralWordNullOnAndroid() {
        File(directory.root, "saved_strategies.json").writeText(
            """[{"id":"a","command":"one","name":null},{"id":"b","command":"two","name":"null"},
               {"id":"c","command":"three"},{"id":"d","command":"four","name":"My strategy"}]""",
        )
        val store = FileSavedStrategyStore(directory.root)
        val names = store.load().map { it.name }
        assertNull("Explicit JSON null is an absent title", names[0])
        assertEquals("null", names[1])
        assertNull(names[2])
        assertEquals("My strategy", names[3])
        assertEquals(names, store.loadForBackup().map { it.name })
    }
}
