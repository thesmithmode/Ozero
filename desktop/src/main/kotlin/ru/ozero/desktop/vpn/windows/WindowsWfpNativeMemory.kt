package ru.ozero.desktop.vpn.windows

import com.sun.jna.Memory
import ru.ozero.desktop.vpn.windows.WindowsWfpNative.DisplayData

internal object WindowsWfpNativeMemory {
    internal fun wideString(value: String): Memory {
        val encoded = value.toByteArray(Charsets.UTF_16LE)
        return Memory(encoded.size + 2L).also { memory ->
            memory.write(0L, encoded, 0, encoded.size)
            memory.setByte(encoded.size.toLong(), 0)
            memory.setByte(encoded.size + 1L, 0)
        }
    }

    internal data class DisplayDataMemory(val value: DisplayData, val memory: List<Memory>)

    internal fun displayData(name: String, description: String): DisplayDataMemory {
        val nameMemory = wideString(name)
        val descriptionMemory = wideString(description)
        return DisplayData().also {
            it.name = nameMemory
            it.description = descriptionMemory
            it.write()
        }.let { DisplayDataMemory(it, listOf(nameMemory, descriptionMemory)) }
    }
}
