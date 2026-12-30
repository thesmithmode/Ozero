package ru.ozero.engineurnetwork

import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

class RealUrnetworkSdkBridgeStopContractTest {
    private val source by lazy { readUrnetworkBridgeSource() }

    @Test
    fun `stop() не закрывает device пока IoLoop активен — SIGABRT guard`() {
        val stopBlock = source.substringAfter("private suspend fun closeSessionUnderLock(")
            .substringBefore("private fun closeDevice")
        assertTrue(
            stopBlock.contains("hadLoop") || stopBlock.contains("IoLoop still running"),
            "device.close() в stop() при активном IoLoop = use-after-free → SIGABRT на Nubia/RedMagic",
        )
    }

    @Test
    fun `stop() освобождает connectVcRef с disconnect и close`() {
        val stopBlock = source.substringAfter("private suspend fun closeSessionUnderLock(")
            .substringBefore("private fun closeDevice")
        assertTrue(stopBlock.contains("connectVcRef.getAndSet(null)"))
        assertTrue(stopBlock.contains("vc.disconnect()"))
        assertTrue(stopBlock.contains("vc.close()"))
    }

    @Test
    fun `stop() закрывает walletVcRef — SDK освобождает Sub listeners при close VC`() {
        val stopBlock = source.substringAfter("private suspend fun closeSessionUnderLock(")
            .substringBefore("private fun closeDevice")
        assertTrue(
            stopBlock.contains("walletVcRef.getAndSet(null)"),
            "stopUnderLock обязан забирать walletVcRef.getAndSet(null) — иначе sticky ref + " +
                "addUnpaidByteCountListener Sub утекает до конца процесса. " +
                "Pattern: walletVc.close() освобождает Sub'ы (upstream WalletViewModel.kt:522-526).",
        )
    }

    @Test
    fun `stop() очищает ioLoop через runCatching`() {
        val stopBlock = source.substringAfter("private suspend fun closeSessionUnderLock(")
            .substringBefore("private fun closeDevice")
        assertTrue(
            source.substringAfter("override suspend fun stop()")
                .substringBefore("private suspend fun stopUnderLock").contains("running.set(false)"),
        )
        assertTrue(stopBlock.contains("ioLoopRef.getAndSet(null)"))
        val runCatchingCount = stopBlock.split("runCatching").size - 1
        assertTrue(runCatchingCount >= 2, "Каждый close() в runCatching, found=$runCatchingCount")
    }

    @Test
    fun `stop сохраняет владение SDK при отмене вызывающей корутины`() {
        val stopBlock = source.substringAfter("override suspend fun stop()")
            .substringBefore("private suspend fun stopUnderLock")
        val nonCancellable = stopBlock.indexOf("withContext(NonCancellable)")
        val mutex = stopBlock.indexOf("lifecycleMutex.withLock")
        val cleanup = stopBlock.indexOf("stopUnderLock()")
        assertTrue(nonCancellable >= 0 && mutex > nonCancellable && cleanup > mutex)
    }

    @Test
    fun `stopUnderLock финально сбрасывает running после cleanup`() {
        assertTrue(
            source.substringAfter("private suspend fun stopUnderLock()")
                .substringBefore("private suspend fun closeSessionUnderLock")
                .contains("closeSessionUnderLock(releaseRuntime = true)"),
        )
        val stopUnderLockBlock = source.substringAfter("private suspend fun closeSessionUnderLock(")
            .substringBefore("private fun closeDevice")
        val cleanupIdx = stopUnderLockBlock.indexOf("withTimeoutOrNull(STOP_TIMEOUT_MS)")
        val finallyIdx = stopUnderLockBlock.indexOf("finally")
        val runningSetFalseIdx = stopUnderLockBlock.lastIndexOf("running.set(false)")
        assertTrue(
            cleanupIdx >= 0 && finallyIdx > cleanupIdx && runningSetFalseIdx > finallyIdx,
            "stopUnderLock обязан финально сбрасывать running=false после cleanup под lifecycleMutex — " +
                "иначе late running=true из non-cancellable start переживает очистку refs.",
        )
    }
}
