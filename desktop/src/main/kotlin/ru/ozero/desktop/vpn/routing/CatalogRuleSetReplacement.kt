package ru.ozero.desktop.vpn.routing

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import org.json.JSONObject

internal class CatalogReplacementException(cause: Throwable) : IOException("Rule-set replacement failed", cause)

internal class CatalogRuleSetReplacement(private val move: (Path, Path) -> Unit) {
    private val pending = mutableListOf<Pair<Path, Path>>()

    fun replace(staged: Path, target: Path, previousIsValid: Boolean) {
        val backup = backupPath(target)
        check(Files.notExists(backup, LinkOption.NOFOLLOW_LINKS)) { "Pending rule-set recovery" }
        val temporary = Files.createTempFile(target.parent, ".rule-set-backup-", ".srs")
        try {
            if (previousIsValid) Files.copy(target, temporary, StandardCopyOption.REPLACE_EXISTING)
            moveRuleSetFile(temporary, backup)
        } finally {
            Files.deleteIfExists(temporary)
        }
        pending += target to backup
        try {
            move(staged, target)
        } catch (failure: Throwable) {
            throw CatalogReplacementException(failure)
        }
    }

    fun checkpoint(): Int = pending.size

    fun rollbackTo(checkpoint: Int, failure: Throwable) {
        for (index in pending.lastIndex downTo checkpoint) {
            val (target, backup) = pending[index]
            val error = runCatching { restore(target, backup) }.exceptionOrNull()
            if (error == null) pending.removeAt(index) else failure.addSuppressed(error)
        }
    }

    fun rollback(failure: Throwable) = rollbackTo(0, failure)

    fun commit() {
        pending.forEach { (_, backup) -> runCatching { Files.deleteIfExists(backup) } }
    }

    fun hasPending(target: Path): Boolean = !Files.notExists(backupPath(target), LinkOption.NOFOLLOW_LINKS)

    fun recover(target: Path, metadata: JSONObject?) {
        val backup = backupPath(target)
        if (Files.notExists(backup, LinkOption.NOFOLLOW_LINKS)) return
        if (!Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Rule-set recovery is unavailable")
        }
        val hash = metadata?.optString("sha256").orEmpty()
        if (hash.isNotEmpty() && matches(target, hash)) {
            Files.delete(backup)
        } else {
            restore(target, backup)
        }
    }

    private fun restore(target: Path, backup: Path) {
        if (Files.size(backup) == 0L) {
            Files.deleteIfExists(target)
        } else {
            val temporary = Files.createTempFile(target.parent, ".rule-set-restore-", ".srs")
            try {
                Files.copy(backup, temporary, StandardCopyOption.REPLACE_EXISTING)
                move(temporary, target)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
        Files.delete(backup)
    }

    private fun backupPath(target: Path): Path {
        val hash = MessageDigest.getInstance("SHA-256").digest(target.fileName.toString().toByteArray())
            .joinToString("") { "%02x".format(it) }
        return target.resolveSibling("rollback-$hash.srs")
    }

    private fun matches(target: Path, expected: String): Boolean {
        if (!expected.matches(Regex("[0-9a-f]{64}"))) return false
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) return false
        val size = Files.size(target)
        if (size !in 3..DesktopRuleSetStore.MAX_BYTES.toLong()) return false
        val bytes = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS).use {
            it.readNBytes(DesktopRuleSetStore.MAX_BYTES + 1)
        }
        return DesktopRuleSetStore.isRuleSet(bytes) &&
            bytes.size <= DesktopRuleSetStore.MAX_BYTES &&
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } == expected
    }
}

internal fun moveRuleSetFile(source: Path, target: Path) {
    try {
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
    }
}

internal class RemoteRuleSetPublication {
    private val changes = mutableListOf<Pair<Path, Path?>>()

    fun publish(staged: Path, target: Path) {
        if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createLink(target, staged)
                changes += target to null
            } catch (failure: FileAlreadyExistsException) {
                throw failure
            } catch (_: UnsupportedOperationException) {
                copyNew(staged, target)
            } catch (_: FileSystemException) {
                copyNew(staged, target)
            }
        } else {
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Invalid remote rule-set cache")
            }
            val backup = Files.createTempFile(target.parent, ".remote-backup-", ".srs")
            try {
                Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS)
            } catch (failure: Throwable) {
                Files.deleteIfExists(backup)
                throw failure
            }
            changes += target to backup
            moveRuleSetFile(staged, target)
        }
    }

    private fun copyNew(staged: Path, target: Path) {
        Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
            changes += target to null
            Files.newInputStream(staged, LinkOption.NOFOLLOW_LINKS).use { it.copyTo(output) }
        }
    }

    fun checkpoint(): Int = changes.size

    fun rollbackTo(checkpoint: Int, failure: Throwable) {
        for (index in changes.lastIndex downTo checkpoint) {
            val (target, backup) = changes[index]
            val error = runCatching {
                if (backup == null) Files.deleteIfExists(target) else moveRuleSetFile(backup, target)
            }.exceptionOrNull()
            if (error == null) changes.removeAt(index) else failure.addSuppressed(error)
        }
    }

    fun rollback(failure: Throwable) = rollbackTo(0, failure)

    fun commit() {
        changes.forEach { (_, backup) -> if (backup != null) runCatching { Files.deleteIfExists(backup) } }
    }
}

internal class RuleSetBatchPublication(private val catalog: CatalogRuleSetReplacement) {
    private val remote = RemoteRuleSetPublication()

    fun publish(
        staged: List<StagedRuleSet>,
        files: JSONObject,
        failed: MutableMap<String, String>,
        replace: (StagedRuleSet, JSONObject, CatalogRuleSetReplacement, RemoteRuleSetPublication) -> Unit,
        writeState: (JSONObject) -> Unit,
    ): List<String> {
        val updated = mutableListOf<String>()
        try {
            staged.forEach { item ->
                checkCancelled()
                publishItem(item, files, failed, updated, replace)
            }
            if (updated.isNotEmpty()) {
                checkCancelled()
                writeState(files)
            }
        } catch (failure: Throwable) {
            remote.rollback(failure)
            catalog.rollback(failure)
            throw failure
        }
        remote.commit()
        catalog.commit()
        return updated
    }

    private fun publishItem(
        item: StagedRuleSet,
        files: JSONObject,
        failed: MutableMap<String, String>,
        updated: MutableList<String>,
        replace: (StagedRuleSet, JSONObject, CatalogRuleSetReplacement, RemoteRuleSetPublication) -> Unit,
    ) {
        val catalogCheckpoint = catalog.checkpoint()
        val remoteCheckpoint = remote.checkpoint()
        try {
            replace(item, files, catalog, remote)
            updated += item.fileName
        } catch (failure: IOException) {
            val suppressedBeforeRollback = failure.suppressed.size
            remote.rollbackTo(remoteCheckpoint, failure)
            catalog.rollbackTo(catalogCheckpoint, failure)
            if (failure.suppressed.size != suppressedBeforeRollback) throw failure
            failed[item.fileName] = failure.message ?: failure.javaClass.simpleName
        }
    }

    private fun checkCancelled() {
        if (Thread.currentThread().isInterrupted) throw IOException("Rule-set preparation was cancelled.")
    }
}

internal data class StagedRuleSet(
    val fileName: String,
    val url: String,
    val hash: String,
    val size: Int,
    val path: Path,
)

internal class CatalogRuleSetLoader(
    private val cacheDirectory: Path,
    private val fetcher: RuleSetFetcher,
    private val monotonicNanos: () -> Long,
) {
    fun stageAll(
        wanted: List<Pair<String, String>>,
        deadlineNanos: Long?,
        validatorFactory: () -> RuleSetValidator,
        staged: MutableList<StagedRuleSet>,
        failed: MutableMap<String, String>,
        alreadyValidated: (String, String, ByteArray) -> Boolean,
    ) {
        validatorFactory().use { validator ->
            wanted.forEach { (fileName, url) ->
                try {
                    staged += stage(fileName, url, validator, deadlineNanos, alreadyValidated)
                } catch (failure: IOException) {
                    failed[fileName] = failure.message ?: failure.javaClass.simpleName
                } catch (failure: IllegalArgumentException) {
                    failed[fileName] = failure.message ?: failure.javaClass.simpleName
                }
            }
        }
    }

    fun stage(
        fileName: String,
        url: String,
        validator: RuleSetValidator,
        deadlineNanos: Long?,
        alreadyValidated: (String, String, ByteArray) -> Boolean,
    ): StagedRuleSet {
        if (Thread.currentThread().isInterrupted) throw IOException("Rule-set preparation was cancelled.")
        val remaining = deadlineNanos?.let { TimeUnit.NANOSECONDS.toMillis(it - monotonicNanos()) }
            ?: MAX_RULE_SET_REQUEST_MILLIS
        if (remaining <= 0) ruleSetDeadlineExpired()
        val bytes = fetcher.fetchWithTimeout(
            url, DesktopRuleSetStore.MAX_BYTES, remaining.coerceAtMost(MAX_RULE_SET_REQUEST_MILLIS),
        )
        validateRuleSetBytes(bytes)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val unchanged = alreadyValidated(fileName, hash, bytes)
        val path = Files.createTempFile(cacheDirectory, ".rule-set-", ".srs")
        try {
            Files.write(path, bytes)
            val budget = deadlineNanos?.let { TimeUnit.NANOSECONDS.toMillis(it - monotonicNanos()) }
                ?: DesktopRuleSetStore.MAX_RULE_SET_VALIDATION_MILLIS
            if (budget <= 0) ruleSetDeadlineExpired()
            if (!unchanged) {
                validator.validateWithTimeout(
                    path, budget.coerceAtMost(DesktopRuleSetStore.MAX_RULE_SET_VALIDATION_MILLIS),
                )
            }
            if (deadlineNanos != null && monotonicNanos() >= deadlineNanos) {
                ruleSetDeadlineExpired()
            }
            return StagedRuleSet(fileName, url, hash, bytes.size, path)
        } catch (failure: Throwable) {
            Files.deleteIfExists(path)
            throw failure
        }
    }
}

private fun validateRuleSetBytes(bytes: ByteArray) {
    if (bytes.size > DesktopRuleSetStore.MAX_BYTES) {
        throw IOException("список больше ${DesktopRuleSetStore.MAX_BYTES / 1024 / 1024} МБ")
    }
    if (!DesktopRuleSetStore.isRuleSet(bytes)) throw IOException("файл не является списком правил sing-box")
}

private fun ruleSetDeadlineExpired(): Nothing = throw IOException("Rule-set preparation deadline expired.")
