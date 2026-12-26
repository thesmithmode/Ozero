package ru.ozero.desktop.vpn.linux

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Read-only inspection must not interrupt a broker frame if its caller is cancelled. */
internal class LinuxHelperDnsInspection(private val ownedClient: () -> LinuxHelperSessionBrokerClient?) {
    private val executor = ThreadPoolExecutor(
        1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1),
        { task -> Thread(task, "ozero-linux-dns-inspection").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )

    fun inspect(leaseId: String, timeoutMillis: Long): JSONObject {
        val active = checkNotNull(ownedClient()) { "The owned Linux helper is unavailable" }
        val future = executor.submit<JSONObject> { active.inspectPolicyDns(leaseId, timeoutMillis) }
        try {
            return future.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } catch (failed: ExecutionException) {
            throw failed.cause ?: failed
        } finally {
            future.cancel(false)
        }
    }
}
