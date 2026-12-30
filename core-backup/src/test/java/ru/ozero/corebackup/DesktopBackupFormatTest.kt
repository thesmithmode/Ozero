package ru.ozero.corebackup

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopBackupFormatTest {
    @Test
    fun `version one root and envelope version must agree`() {
        val root = JSONObject().put("version", 1).put("appMode", "SIMPLE")
            .put("preferences", JSONObject()).put("warpProfiles", JSONArray())
            .put("singboxProfile", JSONObject.NULL)
        assertTrue(DesktopBackupFormat.supportsVersion(1))
        assertFalse(DesktopBackupFormat.supportsVersion(23))
        assertEquals(1, DesktopBackupFormat.validateRoot(root, 1))
        assertThrows(IOException::class.java) { DesktopBackupFormat.validateRoot(root, 2) }
        for (invalidVersion in listOf("1", 2, 1.5, -1, 256, Long.MAX_VALUE)) {
            root.put("version", invalidVersion)
            assertThrows(IOException::class.java) { DesktopBackupFormat.validateRoot(root, 1) }
        }
        root.put("version", 1)
        root.put("appMode", "UNKNOWN")
        assertThrows(IOException::class.java) { DesktopBackupFormat.validateRoot(root, 1) }
        root.put("appMode", "SIMPLE").put("unexpected", true)
        assertThrows(IOException::class.java) { DesktopBackupFormat.validateRoot(root, 1) }
    }

    @Test
    fun `category validation preserves legacy inference and rejects malformed selections`() {
        val root = JSONObject().put("masqueProfile", JSONObject.NULL).put("byeDpiSettings", JSONObject())
        assertEquals(setOf("CORE", "MASQUE", "BYEDPI"), DesktopBackupFormat.categories(root, false, false))
        assertEquals(setOf("CORE"), DesktopBackupFormat.categories(JSONObject(), false, false))
        root.put("categories", JSONArray().put("BYEDPI").put("MASTER_DNS"))
        assertEquals(setOf("BYEDPI"), DesktopBackupFormat.categories(root, true, false))
        for (invalid in listOf(
            JSONArray(), JSONArray().put("BYEDPI").put("BYEDPI"), JSONArray().put(1),
            JSONArray().put("UNKNOWN"), JSONArray().put("MASTER_DNS"), JSONArray().put("GFVPN"),
            JSONArray().put("CORE").put("MASQUE").put("BYEDPI").put("GFVPN").put("MASTER_DNS").put("extra"),
        )) {
            root.put("categories", invalid)
            assertThrows(IOException::class.java) { DesktopBackupFormat.categories(root, true, false) }
        }
        root.put("categories", JSONArray().put("GFVPN"))
        assertEquals(setOf("GFVPN"), DesktopBackupFormat.categories(root, true, true))
        root.remove("categories")
        assertThrows(IOException::class.java) { DesktopBackupFormat.categories(root, true, false) }
    }
}
