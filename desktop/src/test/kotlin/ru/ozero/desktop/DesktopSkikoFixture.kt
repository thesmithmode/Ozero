package ru.ozero.desktop

import java.nio.file.Path
import org.jetbrains.skiko.Library
import org.junit.jupiter.api.extension.AnnotatedElementContext
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.io.TempDirFactory

internal class DesktopSkikoFixture : TempDirFactory.Standard() {
    override fun createTempDirectory(element: AnnotatedElementContext, context: ExtensionContext): Path {
        val type = context.requiredTestClass
        val appTest = type.simpleName.startsWith("DesktopApp") || type.simpleName.startsWith("OzeroDesktopApp")
        if (type.packageName == javaClass.packageName &&
            (appTest || MainOrchestrationFixture::class.java.isAssignableFrom(type))
        ) {
            preload()
        }
        return super.createTempDirectory(element, context)
    }

    private companion object {
        @Synchronized
        fun preload() {
            // Windows locks the loaded DLL until JVM exit, beyond the lifetime of a test's temporary home.
            val cache = Path.of("build", "tmp", "skiko").toAbsolutePath()
            val previous = System.setProperty("skiko.data.path", cache.toString())
            try {
                Library.load()
            } finally {
                if (previous == null) {
                    System.clearProperty("skiko.data.path")
                } else {
                    System.setProperty("skiko.data.path", previous)
                }
            }
        }
    }
}
