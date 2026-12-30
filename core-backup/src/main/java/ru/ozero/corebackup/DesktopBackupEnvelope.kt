package ru.ozero.corebackup

import java.io.IOException
import java.nio.ByteBuffer
import java.security.Provider
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** The existing password-protected OZBK envelope. Callers must clear returned plaintext. */
object DesktopBackupEnvelope {
    private val magic = byteArrayOf('O'.code.toByte(), 'Z'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte())
    private val random = SecureRandom()
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16
    private const val HEADER_BYTES = 4 + 1 + SALT_BYTES + NONCE_BYTES
    private const val MAX_PLAINTEXT_BYTES = 6_300_000
    private const val MAX_ARCHIVE_BYTES = 6_300_128

    class Opened(val version: Int, val plaintext: ByteArray)

    fun validatePassword(password: CharArray) {
        require(password.size in 12..1024) { "Backup password must contain 12 to 1024 characters" }
    }

    fun encrypt(plaintext: ByteArray, version: Int, password: CharArray, provider: Provider? = null): ByteArray {
        validatePassword(password)
        require(version in 0..255) { "Backup archive version is invalid" }
        require(plaintext.size <= MAX_PLAINTEXT_BYTES) { "Backup data exceeds the size limit" }
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val header = ByteBuffer.allocate(HEADER_BYTES).put(magic).put(version.toByte()).put(salt).put(nonce).array()
        val key = deriveKey(password, salt, provider)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
            cipher.updateAAD(header)
            val encrypted = cipher.doFinal(plaintext)
            require(header.size + encrypted.size <= MAX_ARCHIVE_BYTES) { "Backup archive exceeds the size limit" }
            header + encrypted
        } finally {
            Arrays.fill(key, 0)
        }
    }

    fun decrypt(
        archive: ByteArray,
        password: CharArray,
        provider: Provider? = null,
        supportsVersion: (Int) -> Boolean,
    ): Opened {
        validatePassword(password)
        if (archive.size !in (HEADER_BYTES + TAG_BYTES)..MAX_ARCHIVE_BYTES) {
            throw IOException("Backup archive has an unsupported size")
        }
        val buffer = ByteBuffer.wrap(archive)
        val foundMagic = ByteArray(magic.size).also(buffer::get)
        val version = buffer.get().toInt() and 0xff
        val salt = ByteArray(SALT_BYTES).also(buffer::get)
        val nonce = ByteArray(NONCE_BYTES).also(buffer::get)
        if (!foundMagic.contentEquals(magic) || !supportsVersion(version)) {
            throw IOException("Backup archive format is not supported")
        }
        val header = archive.copyOfRange(0, HEADER_BYTES)
        val encrypted = archive.copyOfRange(HEADER_BYTES, archive.size)
        val key = deriveKey(password, salt, provider)
        val plaintext = decryptPayload(encrypted, header, nonce, key)
        if (plaintext.size > MAX_PLAINTEXT_BYTES) {
            plaintext.fill(0)
            throw IOException("Backup data exceeds the size limit")
        }
        return Opened(version, plaintext)
    }

    private fun decryptPayload(encrypted: ByteArray, header: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray =
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
            cipher.updateAAD(header)
            cipher.doFinal(encrypted)
        } catch (_: AEADBadTagException) {
            throw IOException("Backup password is incorrect or the archive was changed")
        } finally {
            Arrays.fill(key, 0)
        }

    private fun deriveKey(password: CharArray, salt: ByteArray, provider: Provider?): ByteArray {
        val spec = PBEKeySpec(password, salt, 310_000, 256)
        return try {
            val factory = if (provider == null) {
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            } else {
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256", provider)
            }
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
