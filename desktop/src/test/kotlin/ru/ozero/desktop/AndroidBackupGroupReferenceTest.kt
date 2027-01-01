package ru.ozero.desktop

import java.nio.file.Files
import javax.swing.SwingUtilities
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import ru.ozero.corebackup.BackupCipher
import ru.ozero.corebackup.BackupSingbox
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopStrings

internal class AndroidBackupGroupReferenceTest : MainDesktopActionFixture() {
    private fun transfer(name: String, groupId: Any? = null, autoGroup: Any? = null) {
        val group = BackupSingbox.group(1, name, "", false, false, 60, false, JSONArray())
        group.remove("id")
        if (groupId != null) group.put("id", groupId)
        val singbox = JSONObject().put("groups", JSONArray().put(group)).put("chain", JSONArray())
        if (autoGroup != null) singbox.put("autoGroup", autoGroup)
        val root = JSONObject().put("version", 1).put("singbox", singbox)
        val file = home.resolve("settings.ozrb")
        Files.write(file, BackupCipher.encrypt(root.toString().toByteArray()))
        SwingUtilities.invokeAndWait {
            desktop.ui = DesktopAppUiOverrides()
            desktop.backupDialogLauncher = MainBackupTestDialogs(file, providePassword = false)
            desktop.desktopBackupMessage = null
            desktop.importDesktopBackupCategories(setOf(BackupCategory.CORE))
        }
        awaitUi { !desktopBackupBusy && desktopBackupMessage != null }
    }

    @ParameterizedTest
    @MethodSource("invalidReferences")
    fun `malformed references do not overwrite the existing catalog or automatic selection`(group: Any, selected: Any) {
        val oldId = Int.MAX_VALUE.toLong() + 7
        transfer("Keep", oldId, oldId)
        val saved = desktop.subscriptionStore.load()
        val preferences = desktop.preferencesStore.load()
        assertEquals("Keep", saved.single().name)
        assertEquals(saved.single().id, preferences.singboxAutoGroupId)
        val tag = DesktopStrings.resolveTag(preferences.languageTag)
        val invalid = DesktopStrings.get("desktop_android_backup_invalid", tag)
        transfer("Changed", group, selected)
        assertEquals("Keep", desktop.subscriptionStore.load().single().name)
        assertEquals(saved, desktop.subscriptionStore.load())
        assertEquals(saved, desktop.subscriptionGroups)
        assertEquals(preferences, desktop.preferencesStore.load())
        assertEquals(preferences.singboxAutoGroupId, desktop.userPreferences.singboxAutoGroupId)
        assertEquals(invalid, desktop.desktopBackupMessage)
        assertFalse(desktop.desktopBackupRecoveryRequired)
    }

    @Test
    fun `legacy group without an id still imports without an automatic group`() {
        transfer("Legacy")
        val imported = desktop.subscriptionStore.load().single()
        assertEquals("Legacy", imported.name)
        assertTrue(imported.local)
        assertNull(desktop.preferencesStore.load().singboxAutoGroupId)
    }

    companion object {
        @JvmStatic
        fun invalidReferences() = listOf(
            Arguments.of(true, true),
            Arguments.of(0, 0),
            Arguments.of(-7, -7),
            Arguments.of("12", 12),
            Arguments.of(12, "12"),
        )
    }
}
