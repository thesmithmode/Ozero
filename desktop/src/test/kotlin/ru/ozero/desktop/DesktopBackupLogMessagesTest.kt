package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopBackupRollbackException
import ru.ozero.desktop.settings.DesktopStrings

internal class DesktopBackupLogMessagesTest : MainDesktopActionFixture() {
    private val languages = DesktopStrings.SUPPORTED_TAGS.filter(String::isNotBlank)

    @Test
    fun `blocked export follows the language without a second attempt`() {
        with(desktop) {
            subscriptionStoreAvailable = false
            exportDesktopBackup(BackupCategory.standard)
            val results = languages.map { tag ->
                userPreferences = userPreferences.copy(languageTag = tag)
                requireNotNull(desktopBackupMessage)
            }
            assertEquals(languages.size, results.distinct().size)
            assertEquals("Could not read subscriptions. No backup was created.", results[languages.indexOf("en")])
        }
    }

    @Test
    fun `log and restore failures stay distinct and never expose exception details`() {
        val cause = IOException("/private/folder/token=private-detail")
        val reasons = listOf(
            "desktop_logs_copy_failed", "desktop_logs_export_failed", "desktop_logs_write_failed",
            "desktop_logs_read_failed", "desktop_logs_clear_failed",
            desktopRestoreErrorKey(cause),
            desktopRestoreErrorKey(DesktopBackupStoreWriteException(cause)),
            desktopRestoreErrorKey(DesktopBackupRollbackException(cause, 1)),
        )
        val translations = languages.map { tag ->
            val texts = reasons.map { DesktopStrings.get(it, tag) }
            assertEquals(reasons.size, texts.distinct().size, tag)
            texts.forEach {
                assertTrue(it.isNotBlank())
                assertFalse("private" in it || "IOException" in it)
                if (tag != "ru") assertFalse(it.any { char -> char in 'А'..'я' })
            }
            texts
        }
        reasons.indices.forEach { index ->
            assertEquals(languages.size, translations.map { it[index] }.distinct().size, reasons[index])
        }
    }

    @Test
    fun `all backup and log actions have bundled translations with matching placeholders`() {
        fun entries(tag: String): Map<String, String> {
            val qualifier = when (tag) {
                "ru" -> "values"
                "zh-CN" -> "values-zh-rCN"
                else -> "values-$tag"
            }
            val resource = "ozero-android-strings/$qualifier/strings_desktop_backup.xml"
            return requireNotNull(javaClass.classLoader.getResourceAsStream(resource)).use {
                DesktopStrings.parse(it.readBytes().decodeToString())
            }
        }
        val source = entries("ru")
        languages.forEach { tag ->
            val translated = entries(tag)
            assertEquals(source.keys, translated.keys, tag)
            translated.forEach { (key, value) ->
                assertTrue(value.isNotBlank(), "$tag $key")
                assertEquals(source.getValue(key).count { it == '%' }, value.count { it == '%' }, "$tag $key")
                if ('%' in value) assertTrue("sample" in DesktopStrings.get(key, tag, "sample"), "$tag $key")
                assertEquals(value, DesktopStrings.get(key, tag))
            }
        }
    }
}
