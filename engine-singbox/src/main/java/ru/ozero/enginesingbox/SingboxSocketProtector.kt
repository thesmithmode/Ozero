package ru.ozero.enginesingbox

import android.os.ParcelFileDescriptor
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.VpnSocketProtectorHolder

internal class SingboxSocketProtector : ISingboxProtector.Stub() {
    override fun protect(socket: ParcelFileDescriptor): Boolean = socket.use {
        val result = VpnSocketProtectorHolder.protect(it.fd)
        if (!result) PersistentLoggers.warn("SingboxEngine", "operation=protect stableCategory=SOCKET_PROTECT_FAILED")
        result
    }
}
