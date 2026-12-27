package ru.ozero.desktop.engines.singbox

import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

class DesktopPsiphonResourceTest {
    @Test
    fun extractsOnlyNonemptyResourcesWithinTheSizeLimit() {
        val output = ByteArrayOutputStream()
        copyPsiphonExecutable(ByteArrayInputStream(byteArrayOf(1, 2, 3)), output, 3)
        assertContentEquals(byteArrayOf(1, 2, 3), output.toByteArray())
        assertFailsWith<IllegalStateException> {
            copyPsiphonExecutable(ByteArrayInputStream(byteArrayOf()), ByteArrayOutputStream(), 3)
        }
        val oversized = ByteArrayOutputStream()
        assertFailsWith<IllegalStateException> {
            copyPsiphonExecutable(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)), oversized, 3)
        }
        check(oversized.size() <= 3)
    }
}
