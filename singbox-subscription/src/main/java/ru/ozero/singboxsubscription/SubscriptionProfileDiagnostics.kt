package ru.ozero.singboxsubscription

import android.util.Log
import ru.ozero.singboxconfig.BeanSupportDecision
import ru.ozero.singboxconfig.BeanSupportError
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.StandardV2RayBean
import ru.ozero.singboxfmt.normalizeSingboxTransport
import ru.ozero.singboxfmt.protocolLabel

internal fun logSupportDiagnostics(groupId: Long, beans: List<AbstractBean>) {
    val decisions = beans.map { bean ->
        Triple(bean, 0L, ConfigBuilder.supportDecision(bean))
    }
    val supportedCount = decisions.count { it.third is BeanSupportDecision.Supported }
    val rejected = decisions.mapNotNull { (bean, profileId, decision) ->
        (decision as? BeanSupportDecision.Unsupported)?.let { RejectedBean(bean, profileId, it.error) }
    }
    Log.i(
        "RawUpdater",
        "subscription parsed groupId=$groupId parsed=${beans.size} supported=$supportedCount " +
            "rejected=${rejected.size} byProtocol=${rejected.groupByProtocol()} " +
            "byTransport=${rejected.groupByTransport()} byReason=${rejected.groupByReason()}",
    )
}

private data class RejectedBean(
    val bean: AbstractBean,
    val profileId: Long,
    val error: BeanSupportError,
)

private fun List<RejectedBean>.groupByProtocol(): String =
    groupingBy { it.bean.protocolLabel() }.eachCount().stableDiagnosticString()

private fun List<RejectedBean>.groupByTransport(): String =
    groupBy {
        val standardBean = it.bean as? StandardV2RayBean
        val raw = standardBean
            ?.rawTransportType
            ?.ifBlank { standardBean.type }
            .orEmpty()
            .let(::subscriptionTransportDiagnosticLabel)
        val canonical = subscriptionTransportDiagnosticLabel(normalizeSingboxTransport(raw))
        "protocol=${it.bean.protocolLabel()} raw=$raw canonical=$canonical reason=${it.error.name}"
    }
        .toSortedMap()
        .entries
        .joinToString(prefix = "{", postfix = "}") { (key, values) ->
            "$key count=${values.size} profileIds=${values.map { it.profileId }.filter { it != 0L }.take(3)}"
        }

private fun List<RejectedBean>.groupByReason(): String =
    groupingBy { it.error.name }.eachCount().stableDiagnosticString()

private fun Map<String, Int>.stableDiagnosticString(): String =
    entries.sortedBy { it.key }.joinToString(prefix = "{", postfix = "}") { "${it.key}=${it.value}" }

internal fun subscriptionTransportDiagnosticLabel(raw: String): String = when (val label = raw.trim().lowercase()) {
    "" -> "none"
    "tcp", "raw", "ws", "websocket", "http", "h2", "grpc", "httpupgrade",
    "splithttp", "xhttp", "quic", "kcp", "mkcp" -> label
    else -> "other"
}
