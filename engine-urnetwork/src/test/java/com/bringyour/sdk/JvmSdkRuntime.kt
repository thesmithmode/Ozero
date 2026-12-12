package com.bringyour.sdk

open class LocalState {
    var byJwt = ""
    var byClientJwt = ""
    val instanceId: Id? = null
    var provideSecretKeys: ProvideSecretKeyList? = null
    var provideMode = 0L
    var provideControlMode = ""
    var provideNetworkMode = ""
    var connectLocation: ConnectLocation? = null
    var defaultLocation: ConnectLocation? = null
    var routeLocal = false
    var canShowRatingDialog = false
    var vpnInterfaceWhileOffline = false
    var canRefer = false
    var allowForeground = false
    var canPromptIntroFunnel = false
    var performanceProfile: PerformanceProfile? = null
}

class AsyncLocalState(var localState: LocalState? = LocalState())
class NetworkSpace {
    val asyncLocalState = AsyncLocalState()
    var api: Api? = null
    var deviceFactory: () -> DeviceLocal = { DeviceLocal(networkSpace = this) }
    var device: DeviceLocal? = null
}

class LoginViewController

data class NetworkSpaceKey(val host: String, val env: String)
class NetworkSpaceValues {
    var envSecret: String? = null
    var bundled = false
    var netExposeServerIps = false
    var netExposeServerHostNames = false
    var linkHostName = ""
    var migrationHostName = ""
    var store: String? = null
    var wallet = ""
}

class NetworkSpaceManager {
    var activeNetworkSpace: NetworkSpace? = null
    val values = NetworkSpaceValues()
    private var activeKey: NetworkSpaceKey? = null

    fun getNetworkSpace(key: NetworkSpaceKey): NetworkSpace? =
        activeNetworkSpace?.takeIf { activeKey == null || activeKey == key }

    fun updateNetworkSpace(key: NetworkSpaceKey, update: NetworkSpaceUpdate): NetworkSpace {
        val space = getNetworkSpace(key) ?: NetworkSpace()
        update.update(values)
        activeKey = key
        return space
    }
}

class IoLoop(val fd: Int, private val done: IoLoopDoneCallback) : Sub {
    var closed = false
    override fun close() {
        if (!closed) {
            closed = true
            done.ioLoopDone()
        }
    }
}

@Suppress("UNUSED_PARAMETER")
object Sdk {
    @JvmStatic fun nanoPointsToPoints(value: Long) = kotlin.math.round(value / 1_000_000.0)

    @JvmStatic fun newNetworkSpaceManager(path: String) = NetworkSpaceManager()

    @JvmStatic fun newNetworkSpaceKey(host: String, env: String) = NetworkSpaceKey(host, env)

    @JvmStatic fun newLoginViewController(api: Api?): LoginViewController? = api?.let { LoginViewController() }

    @JvmStatic fun setLogDir(path: String) = Unit

    @JvmStatic fun setMemoryLimit(bytes: Long) = Unit

    @JvmStatic fun freeMemory() = Unit

    @JvmStatic
    fun newDeviceLocalWithDefaults(
        space: NetworkSpace,
        jwt: String,
        description: String,
        spec: String,
        version: String,
        instanceId: Id?,
        enabled: Boolean,
    ): DeviceLocal = space.deviceFactory().also { space.device = it }

    @JvmStatic
    fun newIoLoop(device: DeviceLocal, fd: Int, done: IoLoopDoneCallback): IoLoop {
        check(!device.failLoop) { "loop unavailable" }
        return IoLoop(fd, done).also { device.loop = it }
    }
}
