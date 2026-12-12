package ru.ozero.enginefptn

import org.junit.jupiter.api.Test
import java.net.URLClassLoader
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class FptnLoaderLifecycleEdgesTest {
    @Test
    fun nativeLoadFailuresAreCachedEvenWithoutExceptionMessages() {
        val target = FptnNativeWebSocket::class.java
        val failures = listOf(
            UnsatisfiedLinkError() to "UnsatisfiedLinkError",
            SecurityException() to "SecurityException",
            SecurityException("restricted") to "restricted",
        )
        for ((failure, expected) in failures) {
            val attempts = mutableListOf<String>()
            val location = target.protectionDomain.codeSource.location
            val loader = object : URLClassLoader(arrayOf(location), target.classLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (name != target.name && !name.startsWith(target.name + "$")) {
                        return super.loadClass(name, resolve)
                    }
                    return findLoadedClass(name) ?: findClass(name)
                }

                override fun findLibrary(libname: String): String {
                    attempts.add(libname)
                    throw failure
                }
            }
            try {
                val socket = loader.loadClass(target.name).getConstructor().newInstance() as FptnWebSocketClient
                repeat(2) {
                    socket.loadOnce()
                    assertFalse(socket.libraryLoaded)
                    assertEquals(expected, socket.loadError)
                }
                assertEquals(listOf("fptn_native_lib"), attempts)
            } finally {
                (loader as AutoCloseable).close()
            }
        }
    }
}
