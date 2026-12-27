package ru.ozero.enginesingbox

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxroom.entity.ProxyProfile
import java.math.BigInteger
import java.security.MessageDigest

val SINGBOX_PIN_IDENTITY_KEY = stringPreferencesKey("singbox_pin_identity")

// Neither Room-generated row IDs nor the automatic selection sentinel can match this value.
const val SINGBOX_UNAVAILABLE_PIN = -2L

/** Private DataStore only. A display name, order or latency change does not change the pinned server. */
fun ProxyProfile.singboxPinIdentity(): String? {
    val bean = PersistedProfileRecovery.recoverIdentity(beanBlob, protocolType) ?: return null
    bean.name = ""
    bean.serverAddress = bean.serverAddress.trim().lowercase()
    val digest = MessageDigest.getInstance("SHA-256").digest(KryoSerializer.serialize(bean))
    return "$groupId:$protocolType:${BigInteger(1, digest).toString(16)}"
}

fun Preferences.matchesSingboxPin(profile: ProxyProfile?): Boolean {
    if (profile == null || profile.id != this[SINGBOX_PINNED_PROFILE_KEY]) return false
    val expected = this[SINGBOX_PIN_IDENTITY_KEY] ?: return true
    return profile.singboxPinIdentity() == expected
}
