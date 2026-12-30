package ru.ozero.corebackup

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

class DesktopBackupEnvelopeTest {
    private val password = "synthetic-password".toCharArray()
    private val payload = "synthetic-payload".toByteArray()

    @Test
    fun `existing envelope opens with default and explicit provider`() {
        val archive = fixture()
        val provider = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").provider
        listOf(null, provider).forEach { selected ->
            val opened = DesktopBackupEnvelope.decrypt(archive, password, selected) { it == 6 }
            assertEquals(6, opened.version)
            assertArrayEquals(payload, opened.plaintext)
            opened.plaintext.fill(0)
        }
    }

    @Test
    fun `default and explicit providers produce readable archives at version boundaries`() {
        val provider = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").provider
        for (selected in listOf(null, provider)) {
            for (version in listOf(0, 255)) {
                val bytes = DesktopBackupEnvelope.encrypt(payload, version, password, selected)
                val opened = DesktopBackupEnvelope.decrypt(bytes, password, selected) { it == version }
                assertEquals(version, opened.version)
                assertArrayEquals(payload, opened.plaintext)
                opened.plaintext.fill(0)
            }
        }
        for (version in listOf(-1, 256, 262)) {
            assertThrows(IllegalArgumentException::class.java) {
                DesktopBackupEnvelope.encrypt(payload, version, password)
            }
        }
    }

    @Test
    fun `bad password and altered archive are rejected without leaking data`() {
        val archive = fixture()
        val changed = archive.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        for ((bytes, pass) in listOf(archive to "wrong-password".toCharArray(), changed to password)) {
            val failure = assertThrows(IOException::class.java) {
                DesktopBackupEnvelope.decrypt(bytes, pass) { it == 6 }
            }
            assertFalse(failure.toString().contains(String(payload)))
            assertFalse(failure.toString().contains(String(pass)))
        }
    }

    @Test
    fun `invalid size format and password are rejected`() {
        assertThrows(IllegalArgumentException::class.java) { DesktopBackupEnvelope.validatePassword(charArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopBackupEnvelope.encrypt(ByteArray(6_300_001), 6, password)
        }
        for (bytes in listOf(ByteArray(48), ByteArray(6_300_129))) {
            val failure = assertThrows(IOException::class.java) {
                DesktopBackupEnvelope.decrypt(bytes, password) { true }
            }
            assertEquals("Backup archive has an unsupported size", failure.message)
        }
        val badVersion = assertThrows(IOException::class.java) {
            DesktopBackupEnvelope.decrypt(fixture(), password) { false }
        }
        assertEquals("Backup archive format is not supported", badVersion.message)
        val badMagic = fixture().also { it[0] = 0 }
        val magicFailure = assertThrows(IOException::class.java) {
            DesktopBackupEnvelope.decrypt(badMagic, password) { true }
        }
        assertEquals("Backup archive format is not supported", magicFailure.message)
        val oversizedPlaintext = fixture(ByteArray(6_300_001))
        val plaintextFailure = assertThrows(IOException::class.java) {
            DesktopBackupEnvelope.decrypt(oversizedPlaintext, password) { true }
        }
        assertEquals("Backup data exceeds the size limit", plaintextFailure.message)
    }

    private fun fixture(contents: ByteArray = payload): ByteArray {
        val salt = ByteArray(16) { it.toByte() }
        val nonce = ByteArray(12) { (it + 16).toByte() }
        val header = ByteBuffer.allocate(33).put(byteArrayOf(79, 90, 66, 75)).put(6).put(salt).put(nonce).array()
        val spec = PBEKeySpec(password, salt, 310_000, 256)
        val key = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(header)
            header + cipher.doFinal(contents)
        } finally {
            key.fill(0)
        }
    }
}
