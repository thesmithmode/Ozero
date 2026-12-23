package ru.ozero.commonvpn

import android.content.Context
import android.os.ParcelFileDescriptor
import ru.ozero.enginescore.PersistentLoggers
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

interface HevTunnelGateway {
    fun start(config: HevTunnelConfig): Int
    fun stop()
}

class NativeHevTunnelGateway(
    private val cacheDir: File,
    private val loader: TProxyLoader = DefaultTProxyLoader,
    private val nativeStart: (configPath: String, fd: Int) -> Int = { path, fd ->
        hev.TProxyService.TProxyStartService(path, fd)
        0
    },
    private val nativeStop: () -> Unit = { hev.TProxyService.TProxyStopService() },
    private val nativeStats: () -> LongArray? = {
        runCatching { hev.TProxyService.TProxyGetStats() }.getOrNull()
    },
    private val pollIntervalMs: Long = STATS_POLL_INTERVAL_MS,
    private val statsPollerEnabled: Boolean = false,
) : HevTunnelGateway {

    constructor(context: Context) : this(cacheDir = context.cacheDir, statsPollerEnabled = true)

    private val nativeLock = ReentrantLock()
    private val stopEpoch = AtomicLong()
    private var activeEpoch = 0L // Guarded by nativeLock.
    private var nativeTun: ParcelFileDescriptor? = null // Guarded by nativeLock.
    private val started = AtomicBoolean(false)
    private val statsPoller = AtomicReference<Thread?>(null)

    override fun start(config: HevTunnelConfig): Int = startExclusively { generation ->
        val fd = config.tunPfd.fd
        PersistentLoggers.info(
            TAG,
            "start entry thread=${Thread.currentThread().name} fd=$fd",
        )

        val tLoad0 = System.nanoTime()
        loader.loadOnce()
        val tLoadMs = (System.nanoTime() - tLoad0) / 1_000_000
        PersistentLoggers.info(
            TAG,
            "checkpoint loadOnce returned dt=${tLoadMs}ms libraryLoaded=${loader.libraryLoaded}",
        )
        if (!loader.libraryLoaded) {
            PersistentLoggers.error(
                TAG,
                "libhev-ozero-socks5-tunnel не загружена: ${loader.loadError}",
            )
            return@startExclusively -1
        }

        PersistentLoggers.info(TAG, "checkpoint pre-writeConfig")
        val configFile = writeConfig(config)
        PersistentLoggers.info(
            TAG,
            "checkpoint post-writeConfig path=${configFile.absolutePath} bytes=${configFile.length()}",
        )

        if (generation != stopEpoch.get()) return@startExclusively -1
        // HEV borrows the raw descriptor until nativeStop returns. Keep its own
        // duplicate alive even if the service closes the original during shutdown.
        val ownedTun = runCatching { config.tunPfd.dup() }
            .getOrElse {
                PersistentLoggers.error(TAG, "TUN dup failed", it)
                return@startExclusively -1
            }
        var retained = false
        try {
            if (generation != stopEpoch.get()) return@startExclusively -1
            val nativeFd = ownedTun.fd
            PersistentLoggers.info(TAG, "checkpoint pre-nativeStart fd=$nativeFd")
            val tNative0 = System.nanoTime()
            val code = runCatching { nativeStart(configFile.absolutePath, nativeFd) }
                .onFailure { PersistentLoggers.error(TAG, "TProxyStartService threw", it) }
                .getOrElse { -1 }
            if (code == 0) {
                nativeTun = ownedTun
                retained = true
                activeEpoch = generation
                started.set(true)
            }
            val tNativeMs = (System.nanoTime() - tNative0) / 1_000_000
            PersistentLoggers.info(TAG, "checkpoint post-nativeStart code=$code dt=${tNativeMs}ms")
            if (code == 0) {
                if (generation != stopEpoch.get()) {
                    stopActive()
                    return@startExclusively -1
                }
                if (statsPollerEnabled) startStatsPoller()
            }
            code
        } finally {
            if (!retained) closeTun(ownedTun)
        }
    }

    private inline fun startExclusively(start: (Long) -> Int): Int {
        val generation = stopEpoch.get()
        if (!nativeLock.tryLock()) return -1
        return try {
            if (generation != stopEpoch.get() || (started.get() && !stopActive())) -1 else start(generation)
        } finally {
            nativeLock.unlock()
        }
    }

    private fun startStatsPoller() {
        val poller = Thread({
            var prev = longArrayOf(0L, 0L, 0L, 0L)
            var idleTicks = 0
            try {
                while (started.get()) {
                    Thread.sleep(pollIntervalMs)
                    val s = nativeStats() ?: continue
                    if (s.size < 4) continue
                    val txPkts = s[STATS_IDX_TX_PKTS]
                    val txBytes = s[STATS_IDX_TX_BYTES]
                    val rxPkts = s[STATS_IDX_RX_PKTS]
                    val rxBytes = s[STATS_IDX_RX_BYTES]
                    val dTxB = txBytes - prev[STATS_IDX_TX_BYTES]
                    val dRxB = rxBytes - prev[STATS_IDX_RX_BYTES]
                    val dTxP = txPkts - prev[STATS_IDX_TX_PKTS]
                    val dRxP = rxPkts - prev[STATS_IDX_RX_PKTS]
                    val movement = dTxB != 0L || dRxB != 0L
                    if (movement) {
                        idleTicks = 0
                        PersistentLoggers.info(
                            TAG,
                            "hev stats tx=${txBytes}B/${txPkts}p rx=${rxBytes}B/${rxPkts}p " +
                                "Δtx=${dTxB}B/${dTxP}p Δrx=${dRxB}B/${dRxP}p",
                        )
                    } else {
                        idleTicks++
                        if (idleTicks % STATS_IDLE_REPORT_EVERY == 0) {
                            PersistentLoggers.warn(
                                TAG,
                                "hev stats IDLE ${idleTicks * pollIntervalMs / 1000}s " +
                                    "tx=${txBytes}B/${txPkts}p rx=${rxBytes}B/${rxPkts}p — " +
                                    "TUN→hev pipeline пуст: либо нет default route, либо app не генерит трафик",
                            )
                        }
                    }
                    prev = s
                }
            } catch (_: InterruptedException) {
                /* stop signal */
            } catch (t: Throwable) {
                PersistentLoggers.warn(TAG, "stats poller stopped: ${t.message}")
            }
        }, "hev-stats-poller").apply { isDaemon = true }
        statsPoller.getAndSet(poller)?.interrupt()
        poller.start()
    }

    // libhev internal mutex deadlock: TProxyStopService без предшествующего TProxyStartService
    // блокирует следующий start (waits forever на handshake mutex). Поэтому stop() — no-op
    // если start не был успешен: воспроизводилось когда URnetwork падал на step 0
    // → performShutdown вызывал tunnelGateway.stop() → следующий BYEDPI start висел.
    override fun stop() {
        val retiredEpoch = stopEpoch.getAndIncrement()
        nativeLock.withLock {
            if (started.get() && activeEpoch <= retiredEpoch) {
                stopActive()
            } else {
                PersistentLoggers.info(TAG, "stop skipped — gateway not started")
            }
        }
    }

    private fun stopActive(): Boolean {
        statsPoller.getAndSet(null)?.interrupt()
        return runCatching { nativeStop() }
            .onSuccess { started.set(false) }
            .onSuccess {
                val ownedTun = nativeTun
                nativeTun = null
                if (ownedTun != null) closeTun(ownedTun)
            }
            .onFailure { PersistentLoggers.warn(TAG, "TProxyStopService threw", it) }
            .isSuccess
    }

    private fun closeTun(tun: ParcelFileDescriptor) {
        runCatching { tun.close() }
            .onFailure { PersistentLoggers.warn(TAG, "TUN duplicate close failed", it) }
    }

    private fun writeConfig(config: HevTunnelConfig): File {
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val file = File(cacheDir, CONFIG_FILE)
        file.writeText(config.toYaml())
        return file
    }

    private companion object {
        const val TAG = "NativeHevTunnel"
        const val CONFIG_FILE = "hev-socks5-tunnel.yaml"

        const val STATS_IDX_TX_PKTS = 0
        const val STATS_IDX_TX_BYTES = 1
        const val STATS_IDX_RX_PKTS = 2
        const val STATS_IDX_RX_BYTES = 3
        const val STATS_POLL_INTERVAL_MS = 5_000L
        const val STATS_IDLE_REPORT_EVERY = 6
    }
}

interface TProxyLoader {
    fun loadOnce()
    val libraryLoaded: Boolean
    val loadError: String?
}

internal object DefaultTProxyLoader : TProxyLoader {
    override fun loadOnce() = hev.TProxyService.loadOnce()
    override val libraryLoaded: Boolean get() = hev.TProxyService.libraryLoaded
    override val loadError: String? get() = hev.TProxyService.loadError
}
