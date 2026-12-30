package ru.ozero.app.ui.servers

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

internal fun logRobolectricRobotoFonts() {
    val directory = System.getProperty("robolectric.nativeruntime.fontdir")?.let(::File)
    val fonts = directory?.listFiles()?.filter {
        it.isFile && it.name.matches(Regex("Roboto[-A-Za-z0-9]*\\.ttf"))
    }?.sortedBy { it.name }.orEmpty()
    if (fonts.isEmpty()) println("Roboto diagnostic: unavailable")
    fonts.forEach { file ->
        runCatching {
            val bytes = file.readBytes()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val version = robotoVersion(bytes) ?: "unavailable"
            println(
                "Roboto diagnostic: face=${file.nameWithoutExtension} bytes=${bytes.size} sha256=$hash " +
                    "version=$version",
            )
        }.onFailure { println("Roboto diagnostic: font metadata unavailable") }
    }
}

private fun robotoVersion(bytes: ByteArray): String? = runCatching {
    val data = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
    val count = data.getShort(4).toInt() and 0xffff
    val nameEntry = (0 until count).map { 12 + it * 16 }
        .firstOrNull { data.getInt(it) == 0x6e616d65 } ?: return@runCatching null
    val table = data.getInt(nameEntry + 8)
    val records = data.getShort(table + 2).toInt() and 0xffff
    val strings = table + (data.getShort(table + 4).toInt() and 0xffff)
    (0 until records).firstNotNullOfOrNull { index ->
        val record = table + 6 + index * 12
        val platform = data.getShort(record).toInt() and 0xffff
        val name = data.getShort(record + 6).toInt() and 0xffff
        if (name != 5 || platform !in listOf(0, 3)) return@firstNotNullOfOrNull null
        val length = data.getShort(record + 8).toInt() and 0xffff
        val offset = strings + (data.getShort(record + 10).toInt() and 0xffff)
        val value = String(bytes, offset, length, Charsets.UTF_16BE)
        Regex("[0-9]+\\.[0-9]+(?:\\.[0-9]+)?").find(value)?.value
    }
}.getOrNull()
