package ru.ozero.desktop.engines.masque

import java.util.concurrent.TimeUnit
import org.json.JSONObject

internal data class MasqueAttempt(val transport: MasqueTransport, val timeoutMs: Long)

/** A short-lived startup hint. It never persists credentials or changes the user's transport. */
internal class MasqueTransportHistory {
    private class RecentH2(val endpoints: List<String>, val ipv6: Boolean, val since: Long)

    @Volatile
    private var recent: RecentH2? = null

    fun plan(profile: MasqueProfile, selection: MasqueTransport, ipv6: Boolean, now: Long): List<MasqueAttempt> =
        when (selection) {
            MasqueTransport.H2 -> listOf(H2)
            MasqueTransport.H3 -> listOf(H3)
            MasqueTransport.AUTO -> if (matches(profile, ipv6, now)) listOf(H2, H3) else listOf(FAST_H3, H2)
        }

    fun verified(profile: MasqueProfile, transport: MasqueTransport, ipv6: Boolean, now: Long) {
        if (transport == MasqueTransport.H3) {
            recent = null
        } else if (transport == MasqueTransport.H2 && !matches(profile, ipv6, now)) {
            // Repeated reconnects must not extend this preference indefinitely.
            recent = RecentH2(endpoints(profile), ipv6, now)
        }
    }

    private fun matches(profile: MasqueProfile, ipv6: Boolean, now: Long): Boolean {
        val hint = recent ?: return false
        return hint.ipv6 == ipv6 && now - hint.since in 0 until RETRY_H3_NANOS && hint.endpoints == endpoints(profile)
    }

    private fun endpoints(profile: MasqueProfile): List<String> {
        val config = JSONObject(profile.json)
        return listOf("endpoint_v4", "endpoint_h2_v4", "endpoint_v6", "endpoint_h2_v6").map { config.optString(it) }
    }

    private companion object {
        val H2 = MasqueAttempt(MasqueTransport.H2, 20_000)
        val H3 = MasqueAttempt(MasqueTransport.H3, 6_000)
        val FAST_H3 = MasqueAttempt(MasqueTransport.H3, 3_000)
        val RETRY_H3_NANOS = TimeUnit.MINUTES.toNanos(5)
    }
}
