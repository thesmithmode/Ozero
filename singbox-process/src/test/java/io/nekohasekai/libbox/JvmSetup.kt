package io.nekohasekai.libbox

// The gomobile setup entry point initializes a native Go runtime on class load.
class SetupOptions {
    var basePath = ""
    var workingPath = ""
    var tempPath = ""
}

object Libbox {
    const val InterfaceTypeWIFI = 0
    const val InterfaceTypeCellular = 1
    const val InterfaceTypeEthernet = 2
    const val InterfaceTypeOther = 3

    val setups = mutableListOf<SetupOptions>()

    @JvmStatic
    fun setup(options: SetupOptions) {
        setups.add(options)
    }
}
