package pico.onebot.action

import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger

/**
 * 扩展 action 的严格 JSON 标量解析：不能让小数经由 optLong 被截断，也不能让
 * 字符串 "1" 在布尔参数上静默回落成 false 后执行破坏性操作。
 */
internal object JsonParamRules {

    // 只有缺省字段可以使用默认值。显式 null 和解析失败都留给调用者报参数错误。
    fun long(p: JSONObject, key: String, default: Long): Long? =
        if (p.has(key)) strictLong(p.opt(key)) else default

    fun bool(p: JSONObject, key: String, default: Boolean): Boolean? =
        if (p.has(key)) strictBool(p.opt(key)) else default

    fun strictLong(raw: Any?): Long? {
        return when (raw) {
            is Byte, is Short, is Int, is Long -> (raw as Number).toLong()
            is Float, is Double -> {
                val d = (raw as Number).toDouble()
                if (!d.isFinite() || d % 1.0 != 0.0) return null
                if (d < Long.MIN_VALUE.toDouble() || d >= 9223372036854775808.0) return null
                d.toLong()
            }
            is BigDecimal -> try {
                raw.longValueExact()
            } catch (_: ArithmeticException) {
                null
            }
            is BigInteger -> if (raw.bitLength() <= 63) raw.toLong() else null
            is String -> raw.trim().toLongOrNull()
            else -> null
        }
    }

    /** 只接受 JSON boolean 或字符串 "true" / "false"（忽略大小写）；"1" 等一律非法。 */
    fun strictBool(raw: Any?): Boolean? = when (raw) {
        is Boolean -> raw
        is String -> when (raw.trim().lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
        else -> null
    }
}
