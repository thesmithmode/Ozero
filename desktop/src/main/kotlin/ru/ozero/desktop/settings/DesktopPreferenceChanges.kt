package ru.ozero.desktop.settings

import java.io.IOException
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal object DesktopPreferenceChanges {
    private val changeRevision = AtomicLong()
    private val activeWrites = AtomicInteger()
    private val changeListeners = CopyOnWriteArrayList<() -> Unit>()

    internal fun revision(): Long {
        val before = changeRevision.get()
        if (activeWrites.get() != 0) return Long.MIN_VALUE
        val after = changeRevision.get()
        return if (before == after && activeWrites.get() == 0) after else Long.MIN_VALUE
    }

    internal fun observeChanges(listener: () -> Unit): AutoCloseable {
        changeListeners.add(listener)
        return AutoCloseable { changeListeners.remove(listener) }
    }

    private val fileLock = Any()

    fun <T> write(action: () -> T): T {
        if (Thread.holdsLock(fileLock)) return action()
        activeWrites.incrementAndGet()
        changeRevision.incrementAndGet()
        try {
            notifyChangeListeners()
            return synchronized(fileLock) { action() }
        } finally {
            changeRevision.incrementAndGet()
            activeWrites.decrementAndGet()
            notifyChangeListeners()
        }
    }

    private fun notifyChangeListeners() {
        for (listener in changeListeners) {
            try {
                listener()
            } catch (_: Exception) {
                // A cache observer cannot veto a file transaction or prevent the remaining notifications.
            }
        }
    }
}

internal class DesktopLoginChange(
    val pendingDisable: DesktopAutoStartDisableReceipt?,
    private val registration: () -> Unit,
) {
    fun requireEffectiveAutoConnect(requested: Boolean, effective: Boolean) {
        if (requested != effective) {
            throw IOException("Recovered desktop preferences reject the requested login change")
        }
    }

    fun applyRegistration() = registration()
}

// A registration callback can itself save preferences. Keep all unrelated changes in that case.
internal fun DesktopPreferencesStore.rollbackLogin(before: ByteArray?, written: ByteArray?) {
    val current = snapshot()
    try {
        if (written == null || current.contentEquals(written)) {
            restoreSnapshot(before)
            return
        }
        val latest = requireNotNull(DesktopPreferencesFile.decode(requireNotNull(current)))
        val expected = requireNotNull(DesktopPreferencesFile.decode(written))
        val previous = before?.let { DesktopPreferencesFile.decode(it) }
        val keys = listOf(DesktopPreferencesStore.KEY_AUTO_CONNECT, DesktopAutoStartDisableReceiptStore.KEY)
        if (keys.any { latest[it] != expected[it] }) return
        for (key in keys) {
            val value = previous?.getProperty(key)
            if (value == null) latest.remove(key) else latest.setProperty(key, value)
        }
        restoreSnapshot(DesktopPreferencesFile.encode(latest))
    } finally {
        current?.fill(0)
    }
}

internal fun Properties.applyPreferenceChange(
    before: Properties,
    after: Properties,
    linkedKeys: Set<String>,
) {
    val keys = (before.stringPropertyNames() + after.stringPropertyNames())
        .filterTo(mutableSetOf()) { key -> before[key] != after[key] }
    if (keys.any { it in linkedKeys }) keys.addAll(linkedKeys)
    for (key in keys) {
        val value = after.getProperty(key)
        if (value == null) remove(key) else setProperty(key, value)
    }
}
