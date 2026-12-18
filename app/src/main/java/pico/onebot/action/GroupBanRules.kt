package pico.onebot.action

/**
 * OneBot 11 `set_group_ban.duration` 的参数校验。
 *
 * - 字段缺省 = 1800 秒（OneBot 默认值）；
 * - 显式 0 = 解除禁言；
 * - 缺失以外的非法值（负数、小数、溢出 Int、非数字/null）一律拒绝，不能静默变成 0。
 *
 * QQNT `GroupMemberShutUpInfo.timeStamp` 接收的也是**秒数时长**，不是绝对截止时间；
 * 参考 QQNT 的 setMemberShutUp 调用方（如 LiteLoaderQQNT-Euphony / Napuketto）直接传
 * `timeStamp: duration`。
 */
internal object GroupBanRules {
    const val DEFAULT_DURATION_SECONDS: Int = 1800
    private const val MAX_DURATION_SECONDS: Long = Int.MAX_VALUE.toLong()

    /**
     * @param present 请求 JSON 中是否存在 duration 字段（显式 null 也算存在）。
     * @param raw JSONObject.opt 得到的值。
     * @return 0..Int.MAX_VALUE；缺省返回 1800；非法返回 null。
     */
    fun resolve(present: Boolean, raw: Any?): Int? {
        if (!present) return DEFAULT_DURATION_SECONDS
        val seconds: Long = when (raw) {
            is Byte, is Short, is Int, is Long -> (raw as Number).toLong()
            is Float, is Double -> {
                val d = (raw as Number).toDouble()
                if (!d.isFinite() || d % 1.0 != 0.0) return null
                if (d < 0.0 || d > MAX_DURATION_SECONDS.toDouble()) return null
                d.toLong()
            }
            is String -> raw.trim().toLongOrNull() ?: return null
            else -> return null
        }
        if (seconds < 0L || seconds > MAX_DURATION_SECONDS) return null
        return seconds.toInt()
    }
}
