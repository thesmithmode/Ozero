package ru.ozero.singboxfmt

import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * Portable backup values, never executable class names or serialized objects from a file.
 * The app already keeps these scalar field names for its persisted profiles (R8).
 */
object PortableProfileJson {
    private val fieldCache = ConcurrentHashMap<Class<*>, Map<String, Field>>()

    fun encode(bean: AbstractBean): JSONObject {
        require(bean !is LocalProxyBean || bean.isValid()) { "Invalid local proxy" }
        require(bean !is EnterpriseVpnBean || bean.isValid()) { "Invalid VPN endpoint" }
        require(bean.serverPort in 1..65535 && bean.serverAddress.isNotBlank()) { "Invalid profile endpoint" }
        val kind = when (bean) {
            is VLESSBean -> "vless"
            is VMessBean -> "vmess"
            is TrojanBean -> "trojan"
            is ShadowsocksBean -> "shadowsocks"
            is Hysteria2Bean -> "hysteria2"
            is TuicBean -> "tuic"
            is AnyTlsBean -> "anytls"
            is EnterpriseVpnBean -> "enterprise-vpn"
            is LocalProxyBean -> "local-proxy"
            else -> throw IllegalArgumentException("Unsupported local profile type")
        }
        val defaults = newBean(kind)
        val values = JSONObject()
        for ((name, field) in fields(bean)) {
            val value = field.get(bean)
            if (value != field.get(defaults)) values.put(name, value)
        }
        return JSONObject().put("kind", kind).put("values", values)
    }

    fun decode(json: JSONObject): AbstractBean {
        val bean = newBean(json.getString("kind"))
        val values = json.getJSONObject("values")
        val known = fields(bean)
        for (name in values.keys()) {
            val field = requireNotNull(known[name]) { "Unsupported profile field" }
            val value = values.get(name)
            val parsed: Any = when (field.type) {
                String::class.java -> requireNotNull(value as? String) { "Invalid text field" }
                Boolean::class.javaPrimitiveType -> requireNotNull(value as? Boolean) { "Invalid boolean field" }
                Int::class.javaPrimitiveType -> {
                    val number = integer(value)
                    require(number in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "Invalid integer field" }
                    number.toInt()
                }
                Long::class.javaPrimitiveType -> integer(value)
                else -> throw IllegalArgumentException("Unsupported profile field type")
            }
            field.set(bean, parsed)
        }
        require(bean !is LocalProxyBean || bean.isValid()) { "Invalid local proxy" }
        require(bean !is EnterpriseVpnBean || bean.isValid()) { "Invalid VPN endpoint" }
        require(bean.serverPort in 1..65535 && bean.serverAddress.isNotBlank()) { "Invalid profile endpoint" }
        return bean
    }

    private fun integer(value: Any): Long = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> throw IllegalArgumentException("Invalid integer field")
    }

    private fun newBean(kind: String): AbstractBean = when (kind) {
        "vless" -> VLESSBean()
        "vmess" -> VMessBean()
        "trojan" -> TrojanBean()
        "shadowsocks" -> ShadowsocksBean()
        "hysteria2" -> Hysteria2Bean()
        "tuic" -> TuicBean()
        "anytls" -> AnyTlsBean()
        "enterprise-vpn" -> EnterpriseVpnBean()
        "local-proxy" -> LocalProxyBean()
        else -> throw IllegalArgumentException("Unsupported local profile type")
    }

    private fun fields(bean: AbstractBean): Map<String, Field> = fieldCache.getOrPut(bean.javaClass) {
        generateSequence<Class<*>>(bean.javaClass) { it.superclass }
            .takeWhile { AbstractBean::class.java.isAssignableFrom(it) }
            .flatMap { it.declaredFields.asSequence() }
            .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }
            .onEach { it.isAccessible = true }
            .associateBy { it.name }
    }
}
