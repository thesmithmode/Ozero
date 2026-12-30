package ru.ozero.engineurnetwork

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

class UrnetworkJwtRefreshContractTest {
    private val source by lazy {
        File(
            File(System.getProperty("user.dir") ?: "."),
            "src/main/java/ru/ozero/engineurnetwork/RealUrnetworkSdkBridge.kt",
        ).readText()
    }

    @Test
    fun `runStartOnMain attaches owned JWT refresh subscription`() {
        val startBlock = source.substringAfter("private suspend fun runStartOnMain")
            .substringBefore("override suspend fun stop")
        assertTrue(
            startBlock.contains("jwtRefresh.attachJwtRefreshListener(d, byClientJwt, \"node\")"),
            "runStartOnMain must use the lifecycle-owned JWT subscription.",
        )
    }

    @Test
    fun `ensureDeviceOnMain reuses lifecycle owned JWT subscription`() {
        val ensureBlock = source.substringAfter("private suspend fun ensureDeviceOnMain")
            .substringBefore("override fun applyPerformanceProfile")
        assertTrue(
            ensureBlock.contains("jwtRefresh.attachJwtRefreshListener(device, byClientJwt, \"ensureDevice\")"),
            "Location bootstrap must replace rather than accumulate the JWT subscription.",
        )
    }

    @Test
    fun `JWT refresh listener is deduplicated and closed on teardown`() {
        val refreshSource = File(
            File(System.getProperty("user.dir") ?: "."),
            "src/main/java/ru/ozero/engineurnetwork/UrnetworkJwtRefresh.kt",
        ).readText()
        val listenerBlock = refreshSource.substringAfter("fun attachJwtRefreshListener")
            .substringBefore("fun invalidateJwtRefreshListener")
        val stopBlock = source.substringAfter("private suspend fun closeSessionUnderLock(")
            .substringBefore("private fun closeDevice")

        assertTrue(refreshSource.contains("private val jwtRefreshSubRef = AtomicReference<Sub?>(null)"))
        assertTrue(refreshSource.contains("private val jwtRefreshGeneration = AtomicLong(0L)"))
        assertTrue(refreshSource.contains("private val jwtRefreshValueRef = AtomicReference<String?>(null)"))
        assertTrue(refreshSource.contains("private val jwtRefreshPersistMutex = Mutex()"))
        assertTrue(listenerBlock.contains("jwtRefreshGeneration.get() != generation"))
        assertTrue(listenerBlock.contains("configStore?.setByClientJwt(newJwt)"))
        assertTrue(!listenerBlock.contains("localState.byClientJwt = newJwt"))
        assertTrue(listenerBlock.contains("jwtRefreshSubRef.getAndSet(sub)"))
        assertTrue(stopBlock.contains("val jwtRefreshSub = jwtRefresh.invalidateJwtRefreshListener()"))
        val mainBlock = stopBlock.substringAfter("withContext(Dispatchers.Main.immediate)")
        assertTrue(mainBlock.contains("contractStatusListener.detach()"))
        assertTrue(mainBlock.contains("detachConnectionStatusListener()"))
        assertTrue(mainBlock.contains("detachSelectedLocationListener()"))
        assertTrue(mainBlock.contains("jwtRefresh.closeJwtRefreshListener(jwtRefreshSub)"))
    }
}
