package ru.ozero.desktop.vpn.linux

import java.lang.reflect.Constructor
import java.lang.reflect.Method
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class LinuxTunNativeCallsTest {
    @Test
    fun `native attach bounds an unterminated interface name to its fixed width field`() {
        val library = TestNativeLibrary { name, arguments ->
            assertEquals("ioctl", name)
            val memory = arguments[2] as TestMemory
            val response = "0123456789abcdefextra".toByteArray()
            memory.write(0L, response, 0, response.size)
            0
        }
        val attached = invoke(
            nativeCalls(library),
            "attach",
            Int::class.javaPrimitiveType,
            ByteArray::class.java,
            9,
            ByteArray(40),
        )
        assertEquals("0123456789abcdef", attached)
    }

    @Test
    fun `native adapter forwards open attach read write and close calls`() {
        val library = TestNativeLibrary { name, arguments ->
            when (name) {
                "open" -> {
                    assertEquals("/dev/net/tun", arguments[0])
                    assertEquals(0x0002 or 0x0800 or 0x80000, arguments[1])
                    9
                }
                "ioctl" -> {
                    val memory = arguments[2] as TestMemory
                    assertEquals(9, arguments[0])
                    assertEquals(0x400454CA, arguments[1])
                    assertArrayEquals("ozero0".toByteArray() + byteArrayOf(0), memory.getByteArray(0, 7))
                    memory.write(0L, "tun42".toByteArray() + byteArrayOf(0), 0, 6)
                    0
                }
                "read" -> {
                    val packet = arguments[1] as ByteArray
                    packet[0] = 4
                    packet[1] = 5
                    assertEquals(2L, arguments[2])
                    2
                }
                "write" -> {
                    assertArrayEquals(byteArrayOf(6, 7), arguments[1] as ByteArray)
                    assertEquals(2L, arguments[2])
                    2
                }
                "close" -> 0
                else -> error("Unexpected native function: $name")
            }
        }
        val calls = nativeCalls(library)
        val request = ByteArray(40).also { "ozero0".toByteArray().copyInto(it) }

        assertEquals(
            9,
            invoke(calls, "open", String::class.java, Int::class.javaPrimitiveType, "/dev/net/tun", 0x80802),
        )
        assertEquals(
            "tun42",
            invoke(calls, "attach", Int::class.javaPrimitiveType, ByteArray::class.java, 9, request),
        )
        val packet = ByteArray(2)
        assertEquals(
            2,
            invoke(
                calls,
                "read",
                Int::class.javaPrimitiveType,
                ByteArray::class.java,
                Int::class.javaPrimitiveType,
                9,
                packet,
                2,
            ),
        )
        assertArrayEquals(byteArrayOf(4, 5), packet)
        assertEquals(
            2,
            invoke(
                calls,
                "write",
                Int::class.javaPrimitiveType,
                ByteArray::class.java,
                Int::class.javaPrimitiveType,
                9,
                byteArrayOf(6, 7),
                2,
            ),
        )
        assertEquals(0, invoke(calls, "close", Int::class.javaPrimitiveType, 9))
        assertEquals(listOf("open", "ioctl", "read", "write", "close"), library.functionNames)
        assertTrue(library.lastErrorFlags.all { it == 0x40 })
    }

    @Test
    fun `native adapter translates errno-bearing invocation exceptions`() {
        val calls = nativeCalls(TestNativeLibrary { _, _ -> throw TestNativeError(13) })

        val failure = assertThrows(RuntimeException::class.java) {
            invoke(
                calls,
                "read",
                Int::class.javaPrimitiveType,
                ByteArray::class.java,
                Int::class.javaPrimitiveType,
                9,
                ByteArray(1),
                1,
            )
        }

        assertEquals("NativeCallFailure", failure.javaClass.simpleName)
        val functionNameField = failure.javaClass.getDeclaredField("functionName")
        functionNameField.isAccessible = true
        val functionName = functionNameField.get(failure)
        assertEquals("read", functionName)
        assertEquals(13, failure.javaClass.getDeclaredField("errorCode").also { it.isAccessible = true }.get(failure))
        assertEquals("native failure", failure.cause?.message)
    }

    @Test
    fun `native adapter uses unknown errno and records lookup failure when exception lacks errno`() {
        val calls = nativeCalls(TestNativeLibrary { _, _ -> throw IllegalStateException("native failure") })

        val failure = assertThrows(RuntimeException::class.java) {
            invoke(
                calls,
                "read",
                Int::class.javaPrimitiveType,
                ByteArray::class.java,
                Int::class.javaPrimitiveType,
                9,
                ByteArray(1),
                1,
            )
        }

        assertEquals(-1, failure.javaClass.getDeclaredField("errorCode").also { it.isAccessible = true }.get(failure))
        assertTrue(failure.cause!!.suppressed.isNotEmpty())
    }

    @Test
    fun `native adapter wraps reflective access failures`() {
        val library = InaccessibleNativeLibrary()
        val calls = nativeCalls(library)
        val getFunction = library.javaClass.getDeclaredMethod(
            "getFunction",
            String::class.java,
            Int::class.javaPrimitiveType,
        )

        getFunction.isAccessible = false
        val callsClass = calls.javaClass
        val field = callsClass.getDeclaredField("getFunction")
        field.isAccessible = true
        field.set(calls, getFunction)

        val failure = assertThrows(IllegalStateException::class.java) {
            invoke(
                calls,
                "read",
                Int::class.javaPrimitiveType,
                ByteArray::class.java,
                Int::class.javaPrimitiveType,
                9,
                ByteArray(1),
                1,
            )
        }

        assertEquals("Could not call Linux system function read", failure.message)
        assertTrue(failure.cause is IllegalAccessException)
    }

    @Test
    fun `native calls loader resolves the required JNA methods on the runtime classpath`() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true))

        val type = Class.forName("ru.ozero.desktop.vpn.linux.NativeCalls")
        val companion = Class.forName("ru.ozero.desktop.vpn.linux.NativeCalls\$Companion")
        val method = companion.getDeclaredMethod("load")
        method.isAccessible = true

        val calls = method.invoke(type.getField("Companion").get(null))

        assertEquals("NativeCalls", calls.javaClass.simpleName)
    }

    private fun nativeCalls(library: TestNativeLibrary): Any {
        val type = Class.forName("ru.ozero.desktop.vpn.linux.NativeCalls")
        val constructor: Constructor<*> = type.getDeclaredConstructor(
            Any::class.java,
            Method::class.java,
            Method::class.java,
            Constructor::class.java,
            Method::class.java,
            Int::class.javaPrimitiveType,
        )
        constructor.isAccessible = true
        return constructor.newInstance(
            library,
            TestNativeLibrary::class.java.getMethod("getFunction", String::class.java, Int::class.javaPrimitiveType),
            TestNativeFunction::class.java.getMethod("invokeInt", Array<Any>::class.java),
            TestMemory::class.java.getConstructor(Long::class.javaPrimitiveType),
            TestMemory::class.java.getMethod(
                "write",
                Long::class.javaPrimitiveType,
                ByteArray::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ),
            0x40,
        )
    }

    private fun nativeCalls(library: InaccessibleNativeLibrary): Any {
        val type = Class.forName("ru.ozero.desktop.vpn.linux.NativeCalls")
        val constructor: Constructor<*> = type.getDeclaredConstructor(
            Any::class.java,
            Method::class.java,
            Method::class.java,
            Constructor::class.java,
            Method::class.java,
            Int::class.javaPrimitiveType,
        )
        constructor.isAccessible = true
        return constructor.newInstance(
            library,
            library.javaClass.getDeclaredMethod("getFunction", String::class.java, Int::class.javaPrimitiveType),
            TestNativeFunction::class.java.getMethod("invokeInt", Array<Any>::class.java),
            TestMemory::class.java.getConstructor(Long::class.javaPrimitiveType),
            TestMemory::class.java.getMethod(
                "write",
                Long::class.javaPrimitiveType,
                ByteArray::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ),
            0x40,
        )
    }

    private fun invoke(instance: Any, name: String, vararg signatureAndArguments: Any?): Any? {
        val signature = signatureAndArguments.takeWhile { it is Class<*> }.map { it as Class<*> }.toTypedArray()
        val arguments = signatureAndArguments.drop(signature.size).toTypedArray()
        val method = instance.javaClass.getDeclaredMethod(name, *signature)
        method.isAccessible = true
        return try {
            method.invoke(instance, *arguments)
        } catch (failure: java.lang.reflect.InvocationTargetException) {
            throw failure.targetException
        }
    }

    class TestNativeLibrary(private val action: (String, Array<Any>) -> Int) {
        val functionNames = mutableListOf<String>()
        val lastErrorFlags = mutableListOf<Int>()

        fun getFunction(name: String, lastErrorEnabled: Int): TestNativeFunction {
            functionNames += name
            lastErrorFlags += lastErrorEnabled
            return TestNativeFunction(name, action)
        }
    }

    class TestNativeFunction(
        private val name: String,
        private val action: (String, Array<Any>) -> Int,
    ) {
        fun invokeInt(arguments: Array<Any>): Int = action(name, arguments)
    }

    class TestMemory(size: Long) {
        private val bytes = ByteArray(size.toInt())

        fun write(offset: Long, source: ByteArray, sourceOffset: Int, length: Int) {
            System.arraycopy(source, sourceOffset, bytes, offset.toInt(), length)
        }

        fun getByteArray(offset: Long, length: Int): ByteArray =
            bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
    }

    class TestNativeError(val errorCode: Int) : RuntimeException("native failure")

    private class InaccessibleNativeLibrary {
        @Suppress("UnusedParameter")
        private fun getFunction(name: String, lastErrorEnabled: Int): TestNativeFunction =
            TestNativeFunction(name) { _, _ -> 0 }
    }
}
