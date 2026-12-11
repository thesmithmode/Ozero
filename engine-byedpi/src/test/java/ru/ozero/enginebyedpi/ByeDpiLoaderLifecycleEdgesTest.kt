package ru.ozero.enginebyedpi

import org.junit.jupiter.api.Test
import java.net.URLClassLoader
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ByeDpiLoaderLifecycleEdgesTest {
    @Test
    fun nativeLoadFailuresAreCachedEvenWithoutExceptionMessages() {
        val target = ByeDpiProxy::class.java
        val failures = listOf(
            UnsatisfiedLinkError() to "UnsatisfiedLinkError",
            SecurityException() to "SecurityException",
            SecurityException("restricted") to "restricted",
            IllegalStateException() to "IllegalStateException: no message",
            IllegalStateException("failed") to "IllegalStateException: failed",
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
                val proxy = loader.loadClass(target.name)
                repeat(2) {
                    proxy.getMethod("loadOnce").invoke(null)
                    assertFalse(proxy.getMethod("getLibraryLoaded").invoke(null) as Boolean)
                    assertEquals(expected, proxy.getMethod("getLoadError").invoke(null))
                }
                assertEquals(listOf("byedpi"), attempts)
            } finally {
                (loader as AutoCloseable).close()
            }
        }
    }
}
