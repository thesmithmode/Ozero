package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.corebackup.DesktopBackupEnvelope

class DesktopBackupEnvelopeTest {
    private val password = "synthetic-password".toCharArray()

    @Test
    fun `existing desktop fixture opens with shared envelope`() {
        val json = versionSixDocument().toString()
        val archive = legacyArchive(json, 6, password)
        val provider = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").provider
        val opened = DesktopBackupEnvelope.decrypt(archive, password, provider) { it == 6 }
        try {
            assertEquals(6, opened.version)
            assertArrayEquals(json.toByteArray(Charsets.UTF_8), opened.plaintext)
        } finally {
            opened.plaintext.fill(0)
        }
    }

    @Test
    fun `desktop reads archive written by shared envelope`() {
        val json = versionSixDocument().toString().toByteArray(Charsets.UTF_8)
        val archive = DesktopBackupEnvelope.encrypt(json, 6, password)
        assertEquals(BackupCategory.standard, DesktopBackupArchive.decrypt(archive, password).categories)
    }

    @Test
    fun `shared output is readable by independent desktop envelope logic`() {
        val json = versionSixDocument().toString().toByteArray(Charsets.UTF_8)
        val provider = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").provider
        val archive = DesktopBackupEnvelope.encrypt(json, 6, password, provider)
        val header = archive.copyOfRange(0, 33)
        val buffer = ByteBuffer.wrap(header)
        buffer.position(5)
        val salt = ByteArray(16).also(buffer::get)
        val nonce = ByteArray(12).also(buffer::get)
        val spec = PBEKeySpec(password, salt, 310_000, 256)
        val key = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(header)
            assertArrayEquals(json, cipher.doFinal(archive.copyOfRange(33, archive.size)))
        } finally {
            key.fill(0)
        }
    }

    @Test
    fun `wrong password and tampering reject without exposing private data`() {
        val marker = "synthetic-private-marker"
        val archive = DesktopBackupEnvelope.encrypt(marker.toByteArray(), 6, password)
        val tampered = archive.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        for ((bytes, pass) in listOf(archive to "wrong-password".toCharArray(), tampered to password)) {
            val error = assertThrows(IOException::class.java) {
                DesktopBackupEnvelope.decrypt(bytes, pass) { it == 6 }
            }
            assertFalse(error.toString().contains(marker))
            assertFalse(error.toString().contains(String(pass)))
        }
    }

    @Test
    fun `unsupported version and truncated archive are rejected`() {
        val archive = legacyArchive(versionSixDocument().toString(), 6, password)
        assertThrows(IOException::class.java) { DesktopBackupEnvelope.decrypt(archive, password) { it == 7 } }
        assertThrows(IOException::class.java) { DesktopBackupEnvelope.decrypt(archive.copyOf(20), password) { true } }
    }
}
