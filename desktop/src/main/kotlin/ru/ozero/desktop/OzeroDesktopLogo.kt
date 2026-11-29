package ru.ozero.desktop

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Image

internal object OzeroDesktopLogo {
    val bitmap: ImageBitmap by lazy {
        val bytes = checkNotNull(OzeroDesktopLogo::class.java.getResourceAsStream("/ozero_logo_white.png")) {
            "The packaged Ozero logo resource is missing."
        }.use { it.readBytes() }
        Image.makeFromEncoded(bytes).toComposeImageBitmap()
    }
}
