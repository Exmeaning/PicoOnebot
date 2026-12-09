package pico.onebot.core

/**
 * 决定提交里的 `"***"` 掩码能不能还原成旧真值。
 *
 * 为什么不能只按连接 id 还原:持有任意一个正向监听 token 的人就能读 `/api/pico/config`
 * 拿到连接 id,再把某条反向 WS / HTTP 上报连接的 url 改成自己的地址、token/secret 保持 `"***"`
 * 提交 —— 服务端按 id 还原后,真实 token(反向 WS 的 Authorization 头、HTTP 上报的
 * Authorization 头与 HMAC 签名密钥)就被发到了攻击者的地址上。
 *
 * 所以对**会把 token/secret 发出去**的连接(反向 WS、HTTP 上报),只有目标 url 与旧配置
 * 一致才还原;目标变了就要求重新填写。正向监听(wsServers/httpServers)的 token 只用来
 * 校验来访者,从不随请求外发,改 host/port 不会泄露它,照旧按 id 还原 —— 否则在文件管理器里
 * 改个端口也得重填 token,白白增加负担。
 *
 * 纯字符串逻辑,不依赖 org.json / Android,便于单测。
 */
internal object MaskedSecretGuard {

    /** token/secret 会随请求发往配置里 url 的连接数组。 */
    private val OUTBOUND_ARRAYS = setOf("wsClients", "httpClients")

    fun isOutbound(arrayKey: String): Boolean = arrayKey in OUTBOUND_ARRAYS

    /** 与 validateNetwork 一致按去首尾空白比较;空串视为"没有目标"。 */
    fun normalizeTarget(url: String?): String? = url?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * @param oldTarget 旧配置里该连接的 url;损坏恢复时取不到就传 null。
     * @param newTarget 提交里该连接的 url。
     */
    fun mayRestore(arrayKey: String, oldTarget: String?, newTarget: String?): Boolean {
        if (!isOutbound(arrayKey)) return true
        return normalizeTarget(oldTarget) == normalizeTarget(newTarget)
    }
}
