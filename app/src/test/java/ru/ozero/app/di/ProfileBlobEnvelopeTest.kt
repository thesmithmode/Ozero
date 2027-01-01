package ru.ozero.app.di

import org.junit.jupiter.api.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

class ProfileBlobEnvelopeTest {
    private val storage = ProfileBlobStorage(
        object : ProfileBlobCipher {
            override fun encrypt(bytes: ByteArray): ByteArray = bytes
            override fun decrypt(bytes: ByteArray): ByteArray = bytes
        },
    )

    @Test
    fun rejectsMissingOrUnsupportedVersionWithoutFallingBackToLegacy() {
        val emptyRecord = storage.seal(byteArrayOf())
        val header = emptyRecord.copyOf(emptyRecord.size - 1)
        assertContentEquals(byteArrayOf(), storage.open(emptyRecord))
        assertFailsWith<IllegalArgumentException> { storage.open(header) }
        for (version in listOf<Byte>(-1, 0, 2)) {
            assertFailsWith<IllegalArgumentException> { storage.open(header + byteArrayOf(version, 1)) }
        }
    }

    @Test
    fun partialMagicPrefixAloneDoesNotMakeLegacyDataProtected() {
        val record = storage.seal(byteArrayOf())
        val legacy = record.copyOf(record.size - 2)
        assertContentEquals(legacy, storage.open(legacy))
        assertContentEquals(legacy + byteArrayOf(9), storage.open(legacy + byteArrayOf(9)))
    }
}
