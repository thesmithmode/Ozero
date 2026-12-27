package ru.ozero.app.ui.strategy

private val DOMAIN_REGEX = Regex(
    "^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?" +
        "(\\.[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*$",
)

internal fun parseDomainListDraft(text: String): List<String> =
    text.lines().map(String::trim).filter(String::isNotEmpty)

internal fun isValidDomainListEntry(domain: String): Boolean =
    domain.length in 1..253 && DOMAIN_REGEX.matches(domain)
