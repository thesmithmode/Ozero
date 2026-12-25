package ru.ozero.desktop

import java.io.File
import java.util.Base64
import javax.swing.SwingUtilities
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.engines.masque.MasqueProfile
import ru.ozero.desktop.engines.masque.MasqueTransport
import ru.ozero.desktop.settings.BackupCategory
import ru.ozero.desktop.settings.DesktopMasqueSettings
import ru.ozero.desktop.settings.FptnDesktopServerSelection

internal class MainEngineLocalSettingsGenerationTest : MainDesktopActionFixture() {
    @ParameterizedTest
    @ValueSource(strings = ["MASQUE", "GFVPN"])
    fun `queued engine priority preserves a busy generation and saves when idle`(engine: String) {
        with(desktop) {
            SwingUtilities.invokeAndWait {
                val queuedToggle = if (engine == "MASQUE") setMasqueAutoEnabled else setGfVpnAutoEnabled
                for (enable in listOf(true, false)) {
                    val originalOrder = if (enable) listOf("FPTN", "OPERA") else listOf("FPTN", engine, "OPERA")
                    val original = userPreferences.copy(engineAutoPriority = originalOrder)
                    preferencesStore.save(original)
                    userPreferences = original
                    val originalBytes = checkNotNull(preferencesStore.snapshot())
                    for (owner in settingsGenerationOwners()) {
                        owner(true)
                        try {
                            queuedToggle(enable)
                            assertArrayEquals(originalBytes, preferencesStore.snapshot())
                            assertEquals(original, userPreferences)
                        } finally {
                            owner(false)
                        }
                    }
                    queuedToggle(enable)
                    val expectedOrder = if (enable) originalOrder + engine else originalOrder.filterNot { it == engine }
                    assertEquals(original.copy(engineAutoPriority = expectedOrder), userPreferences)
                    assertEquals(userPreferences, preferencesStore.load())
                }
            }
        }
    }

    @Test
    fun `queued MASQUE transport changes cannot replace the local profile snapshot during backup`() {
        with(desktop) {
            SwingUtilities.invokeAndWait {
                val original = DesktopMasqueSettings(transport = MasqueTransport.AUTO)
                masqueProfileStore.save(original)
                masqueSettings = original
                val bytes = checkNotNull(masqueProfileStore.snapshot())
                val different = MasqueTransport.entries.first { it != original.transport }
                val queued = saveMasqueTransport
                for (owner in settingsGenerationOwners()) {
                    owner(true)
                    try {
                        queued(different)
                        assertArrayEquals(bytes, masqueProfileStore.snapshot())
                        assertEquals(original, masqueSettings)
                    } finally {
                        owner(false)
                    }
                }
                queued(different)
                val expected = original.copy(transport = different)
                assertEquals(expected, masqueSettings)
                assertEquals(expected, masqueProfileStore.load())
            }
        }
    }

    @Test
    fun `queued MASQUE profile removal cannot replace a backup source during another generation`() {
        val fixture = """
            {"private_key":"private","endpoint_pub_key":"public","endpoint_v4":"192.0.2.1",
             "ipv4":"172.16.0.2","ipv6":"2001:db8::2","id":"fixture-account","access_token":"synthetic-token"}
        """.trimIndent()
        with(desktop) {
            val original = DesktopMasqueSettings(MasqueProfile.parse(fixture), MasqueTransport.H2)
            SwingUtilities.invokeAndWait {
                masqueProfileStore.save(original)
                masqueSettings = original
            }
            val originalBytes = checkNotNull(masqueProfileStore.snapshot())
            val queued = clearMasqueProfile
            for (owner in settingsGenerationOwners()) {
                try {
                    SwingUtilities.invokeAndWait {
                        owner(true)
                        queued()
                    }
                    awaitUi { !masqueBusy }
                    assertArrayEquals(originalBytes, masqueProfileStore.snapshot())
                    assertEquals(original.profile?.exportJson(), masqueSettings.profile?.exportJson())
                } finally {
                    SwingUtilities.invokeAndWait { owner(false) }
                }
            }
            SwingUtilities.invokeAndWait { queued() }
            awaitUi { !masqueBusy }
            assertNull(masqueSettings.profile)
            assertNull(masqueProfileStore.load().profile)
            assertEquals(original.transport, masqueProfileStore.load().transport)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["select", "replace"])
    fun `queued local FPTN settings preserve the current preference generation`(operation: String) {
        fun fixtureToken(first: String, second: String): String {
            val json = """
                {"version":1,"username":"fixture","password":"synthetic-password","servers":[
                  {"name":"First","host":"$first","port":443},
                  {"name":"Second","host":"$second","port":443}
                ]}
            """.trimIndent()
            return "fptn:" + Base64.getEncoder().encodeToString(json.toByteArray())
        }
        val original = fixtureToken("first.example", "second.example")
        val replacement = fixtureToken("replacement.example", "other.example")
        with(desktop) {
            SwingUtilities.invokeAndWait {
                assertTrue(saveFptnTokenText(original))
                preferencesStore.save(userPreferences)
                val preferences = userPreferences
                val previousSelection = selectedFptnServer
                val alternate = checkNotNull(fptnToken).servers.last()
                val prefsBytes = checkNotNull(preferencesStore.snapshot())
                val tokenBytes = checkNotNull(fptnTokenStore.snapshot())
                val queued = selectFptnServer
                for (owner in settingsGenerationOwners().reversed()) {
                    owner(true)
                    try {
                        val replaced = if (operation == "replace") saveFptnTokenText(replacement) else null
                        if (operation == "select") queued(alternate)
                        assertArrayEquals(prefsBytes, preferencesStore.snapshot())
                        assertArrayEquals(tokenBytes, fptnTokenStore.snapshot())
                        if (operation == "replace") assertEquals(false, replaced)
                        assertEquals(preferences, userPreferences)
                        assertEquals(previousSelection, selectedFptnServer)
                        assertEquals(original, fptnRawToken)
                    } finally {
                        owner(false)
                    }
                }
                if (operation == "select") {
                    queued(alternate)
                    assertEquals(alternate, selectedFptnServer)
                    assertEquals(FptnDesktopServerSelection.serverId(alternate), preferencesStore.load().fptnServerId)
                    assertArrayEquals(tokenBytes, fptnTokenStore.snapshot())
                } else {
                    assertTrue(saveFptnTokenText(replacement))
                    assertEquals(replacement, fptnRawToken)
                    assertFalse(tokenBytes.contentEquals(checkNotNull(fptnTokenStore.snapshot())))
                }
            }
        }
    }

    private fun DesktopAppState.settingsGenerationOwners(): List<(Boolean) -> Unit> = listOf(
        { desktopBackupBusy = it },
        { desktopBackupRestoring = it },
        { desktopBackupRecoveryRequired = it },
        { subscriptionCatalogCommitting = it },
    )

    @Test
    fun `Core export waits for an inert pending MASQUE profile operation without starting it`() {
        with(desktop) {
            var dialogs = 0
            backupDialogLauncher = object : DesktopBackupDialogLauncher {
                override fun chooseBackupFile(save: Boolean): File? {
                    assertTrue(save)
                    dialogs++
                    return null
                }

                override fun requestPassword(confirm: Boolean): CharArray? = error("Unexpected password request")
            }
            SwingUtilities.invokeAndWait {
                masqueBusy = true
                try {
                    exportDesktopBackup(setOf(BackupCategory.CORE))
                    assertEquals(0, dialogs)
                    assertTrue(masqueBusy)
                    exportDesktopBackup(setOf(BackupCategory.BYEDPI))
                    assertEquals(1, dialogs)
                } finally {
                    masqueBusy = false
                }
                exportDesktopBackup(setOf(BackupCategory.CORE))
                assertEquals(2, dialogs)
            }
        }
    }
}
