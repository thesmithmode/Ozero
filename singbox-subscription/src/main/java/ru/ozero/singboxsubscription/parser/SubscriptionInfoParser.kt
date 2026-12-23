package ru.ozero.singboxsubscription.parser

data class SubscriptionInfo(
    val uploadBytes: Long = 0,
    val downloadBytes: Long = 0,
    val totalBytes: Long = 0,
    val expiryTimestamp: Long = 0,
)

object SubscriptionInfoParser {
    private val fieldRegex = Regex("""(?:^|[;,\s])(\w+)=(\d+)(?=$|[;,\s])""")
    private val quotaFields = setOf("upload", "download", "total", "expire")

    fun parse(header: String?): SubscriptionInfo? = parseFields(header, requireQuota = false)

    fun parseQuota(header: String?): SubscriptionInfo? = parseFields(header, requireQuota = true)

    private fun parseFields(header: String?, requireQuota: Boolean): SubscriptionInfo? {
        if (header.isNullOrBlank()) return null
        val fields = fieldRegex.findAll(header)
            .associate { it.groupValues[1] to it.groupValues[2].toLongOrNull() }
        if (fields.isEmpty()) return null
        if (requireQuota && fields.none { (key, value) -> key in quotaFields && value != null }) return null
        return SubscriptionInfo(
            uploadBytes = fields["upload"] ?: 0L,
            downloadBytes = fields["download"] ?: 0L,
            totalBytes = fields["total"] ?: 0L,
            expiryTimestamp = fields["expire"] ?: 0L,
        )
    }
}
