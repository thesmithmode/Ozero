package ru.ozero.desktop.vpn.windows

import com.sun.jna.ptr.IntByReference
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

/** A read-only RAS probe. Any possible connection still requires full VPN discovery. */
internal object WindowsRasConnections {
    private const val ERROR_SUCCESS = 0
    private const val ERROR_BUFFER_TOO_SMALL = 603

    fun hasConnections(): Boolean {
        val library = loadLibrary()
        return try {
            hasConnections { size, count -> library.int("RasEnumConnectionsW", null, size, count) }
        } catch (failure: LinkageError) {
            throw RouteConfigurationException("Cannot query Windows RAS", failure)
        } catch (failure: RouteConfigurationException) {
            throw failure
        } catch (failure: Exception) {
            throw RouteConfigurationException("Cannot query Windows RAS", failure)
        }
    }

    private fun loadLibrary(): JnaWindowsLibrary = try {
        JnaWindowsLibrary(WindowsSystemLibraries.rasapi32)
    } catch (failure: LinkageError) {
        throw RouteConfigurationException("Cannot load Windows RAS", failure)
    } catch (failure: Exception) {
        throw RouteConfigurationException("Cannot load Windows RAS", failure)
    }

    internal fun hasConnections(query: (IntByReference, IntByReference) -> Int): Boolean {
        val size = IntByReference(0)
        val count = IntByReference(0)
        return when (val status = query(size, count)) {
            ERROR_SUCCESS -> {
                if (count.value < 0 || size.value < 0) {
                    throw RouteConfigurationException("Invalid Windows RAS enumeration result")
                }
                count.value != 0
            }
            // The documented null-buffer sizing call found connections. Let the existing
            // profile discovery determine ownership and whether handover is permitted.
            ERROR_BUFFER_TOO_SMALL -> true
            else -> throw RouteConfigurationException("Windows RAS enumeration failed with status $status")
        }
    }
}
