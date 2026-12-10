package ru.ozero.desktop.vpn.linux

import java.io.IOException
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class LinuxProcessIdentityTest {
    @Test
    fun `reads the first numeric uid from proc status`() {
        val path = Files.createTempFile("ozero-proc-status", ".txt")
        try {
            Files.writeString(path, "Name:\tprocess\nUid:\t1001\t1002\t1003\t1004\n")

            assertEquals(1001L, currentLinuxUid(path))
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun `accepts zero and maximum unsigned uid values`() {
        val path = Files.createTempFile("ozero-proc-status", ".txt")
        try {
            Files.writeString(path, "Uid:\t0\t0\t0\t0\n")
            assertEquals(0L, currentLinuxUid(path))

            Files.writeString(path, "Uid:\t4294967295\t0\t0\t0\n")
            assertEquals(4_294_967_295L, currentLinuxUid(path))
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun `rejects missing uid entries`() {
        val path = Files.createTempFile("ozero-proc-status", ".txt")
        try {
            Files.writeString(path, "Name:\tprocess\nGid:\t1001\n")

            assertThrows(IOException::class.java) { currentLinuxUid(path) }
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun `rejects uid entries without a numeric first field`() {
        val path = Files.createTempFile("ozero-proc-status", ".txt")
        try {
            Files.writeString(path, "Uid:\tunknown\t1002\n")

            assertThrows(IOException::class.java) { currentLinuxUid(path) }
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun `rejects malformed numeric uid fields`() {
        val path = Files.createTempFile("ozero-proc-status", ".txt")
        try {
            Files.writeString(path, "Uid:\t1001unexpected\t1002\n")

            assertThrows(IOException::class.java) { currentLinuxUid(path) }
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun `rejects uid values outside unsigned linux uid range`() {
        val path = Files.createTempFile("ozero-proc-status", ".txt")
        try {
            Files.writeString(path, "Uid:\t4294967296\t0\n")

            assertThrows(IOException::class.java) { currentLinuxUid(path) }
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun `rejects status files that cannot be opened`() {
        val directory = Files.createTempDirectory("ozero-proc-status")
        val missing = directory.resolve("missing")
        try {
            assertThrows(IOException::class.java) { currentLinuxUid(missing) }
        } finally {
            Files.deleteIfExists(directory)
        }
    }
}
