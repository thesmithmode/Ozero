package ru.ozero.singboxsubscription.parser

import ru.ozero.singboxfmt.AbstractBean

internal fun parseSubscriptionBody(body: String, onRejectedModern: () -> Unit): List<AbstractBean> =
    Base64BundleParser.parse(body, onRejectedModern)
        .ifEmpty { RawShareLinksParser.parseSubscription(body, onRejectedModern) }
