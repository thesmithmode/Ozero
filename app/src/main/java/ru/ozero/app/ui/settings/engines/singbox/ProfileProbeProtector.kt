package ru.ozero.app.ui.settings.engines.singbox

import android.os.ParcelFileDescriptor
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.VpnSocketProtectorHolder
import ru.ozero.enginesingbox.ISingboxProtector
import java.util.concurrent.atomic.AtomicBoolean

internal class ProfileProbeProtector : ISingboxProtector.Stub() {
    private val modeLogged = AtomicBoolean(false)
    private val failureLogged = AtomicBoolean(false)
    val failed: Boolean get() = failureLogged.get()

    override fun protect(socket: ParcelFileDescriptor): Boolean = socket.use {
        val result = when (VpnSocketProtectorHolder.protectIfBound(it.fd)) {
            null -> {
                logModeOnce("no Ozero VPN, protection not required")
                true
            }
            true -> {
                logModeOnce("active VPN protector")
                true
            }
            false -> {
                logModeOnce("active VPN protector")
                if (failureLogged.compareAndSet(false, true)) {
                    PersistentLoggers.warn("SingboxProbeService", "active VPN protect failed")
                }
                false
            }
        }
        result
    }

    private fun logModeOnce(mode: String) {
        if (modeLogged.compareAndSet(false, true)) {
            PersistentLoggers.info("SingboxProbeService", "profile probe protector: $mode")
        }
    }
}
