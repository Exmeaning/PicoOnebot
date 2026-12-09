package pico.onebot.msg

import java.util.Locale

/**
 * [MsgCodec] 里不依赖内核类、也不依赖 org.json 的纯字符串规则。
 *
 * 单独拎出来是为了能在 JVM 单测里直接跑:MsgCodec 本身引用了一堆只在宿主进程里才有的内核类。
 */
internal object CodecRules {

    /**
     * 允许从**收到的消息内容**里透出 / 拿去抓取的图片直链主机(按后缀匹配,含子域)。
     *
     * 为什么要白名单:`PicElement.originImageUrl`(尤其是合并转发内层记录里的)是发送方能伪造的,
     * 而 `get_image` 的直链分支和原样回发都会拿它去下载;[pico.onebot.media.MediaFiles] 的地址黑名单
     * 为了兼容内网部署有意放行了 RFC1918/ULA/100.64,不拦的话一张假图就能让我们去请求宿主机或别的容器。
     *
     * 只收实际见过的媒体主机:`gchat.qpic.cn` / `c2cpicdw.qpic.cn` 这类(qpic.cn 是纯图片 CDN 根域),
     * 以及 NT 新图的 `multimedia.nt.qq.com.cn`。**不放开整个 qq.com**:那下面业务子域太多,
     * 有一个开放跳转就能绕过(跳转链本身另由 MediaFiles 的严格模式逐跳复核)。
     *
     * 只约束"从收到的消息里来的 url";上游在发送请求里主动给的 http 媒体地址不经过这里。
     */
    private val TRUSTED_MEDIA_HOST_SUFFIXES = listOf(
        "qpic.cn",
        "multimedia.nt.qq.com.cn"
    )

    /** 老式群图直链所在的主机;`originImageUrl` 只给路径时也拼在它上面。 */
    private const val GROUP_PIC_HOST = "https://gchat.qpic.cn"

    /** @return 直链主机在腾讯媒体 CDN 白名单里,且没有 userinfo / 非常规端口等可疑写法。 */
    fun isTrustedMediaUrl(url: String): Boolean {
        val s = url.trim()
        val rest = when {
            s.startsWith("https://", ignoreCase = true) -> s.substring(8)
            s.startsWith("http://", ignoreCase = true) -> s.substring(7)
            else -> return false
        }
        // 主机段到第一个 / ? # 为止;反斜杠也当分隔符 —— 有的 URL 解析器把它当 `/`,宁可误判成不可信
        var end = rest.length
        for ((i, c) in rest.withIndex()) {
            if (c == '/' || c == '?' || c == '#' || c == '\\') {
                end = i
                break
            }
        }
        val authority = rest.substring(0, end)
        // `https://qq.com@evil/` 这类写法真正连的是 @ 后面的主机,直接拒绝
        if (authority.isEmpty() || authority.contains('@') || authority.startsWith("[")) return false
        val colon = authority.lastIndexOf(':')
        val host = if (colon >= 0) authority.substring(0, colon) else authority
        if (colon >= 0) {
            val port = authority.substring(colon + 1)
            if (port != "80" && port != "443") return false
        }
        val h = host.lowercase(Locale.ROOT)
        if (h.isEmpty() || h.endsWith(".")) return false
        for (c in h) {
            if (!((c in 'a'..'z') || (c in '0'..'9') || c == '.' || c == '-')) return false
        }
        return TRUSTED_MEDIA_HOST_SUFFIXES.any { h == it || h.endsWith(".$it") }
    }

    /**
     * `PicElement.originImageUrl` → 可以对外给出、也可以拿去抓取的直链;不认识或主机不可信时返回空串。
     */
    fun picUrl(raw: String?): String {
        val s = raw?.trim() ?: return ""
        if (s.isEmpty()) return ""
        val url = when {
            s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true) -> s
            s.startsWith("/") && !s.startsWith("//") -> GROUP_PIC_HOST + s
            else -> return ""
        }
        return if (isTrustedMediaUrl(url)) url else ""
    }

    /** 接收侧:内核 at 元素的 content 自带 "@",上报的 `name` 去掉它,和 NapCat 等实现保持一致。 */
    fun atName(content: String?): String = (content ?: "").removePrefix("@")

    /** 发送侧:at 元素的显示文本。旧版本上报的 name 带 "@",原样回传时不能再叠一个。 */
    fun atContent(qq: String, name: String): String = when {
        name.isEmpty() -> "@$qq"
        name.startsWith("@") -> name
        else -> "@$name"
    }

    /**
     * 地址字节(4 或 16 字节)是不是私网 / CGNAT / ULA 一类"不该出现在腾讯 CDN 解析结果里"的地址。
     * 回环、链路本地、云元数据等 MediaFiles 本来就拦,这里只补它为兼容内网部署而放行的那部分,
     * 给"来自消息内容的直链"用。IPv6 内嵌 IPv4(映射 / 兼容 / NAT64)按内嵌的 IPv4 判断。
     */
    fun isPrivateNetworkAddress(b: ByteArray): Boolean {
        fun v4(a: Int, c: Int): Boolean =
            a == 10 || // 10.0.0.0/8
                (a == 172 && (c and 0xF0) == 16) || // 172.16.0.0/12
                (a == 192 && c == 168) || // 192.168.0.0/16
                (a == 100 && (c and 0xC0) == 64) || // 100.64.0.0/10 CGNAT(Tailscale 也在这里)
                (a == 198 && (c and 0xFE) == 18) // 198.18.0.0/15 基准测试网段,常被代理/容器网络借用
        fun u(i: Int) = b[i].toInt() and 0xFF
        if (b.size == 4) return v4(u(0), u(1))
        if (b.size != 16) return false
        if ((u(0) and 0xFE) == 0xFC) return true // fc00::/7 ULA
        val first10Zero = (0 until 10).all { b[it].toInt() == 0 }
        if (first10Zero && ((u(10) == 0xFF && u(11) == 0xFF) || (u(10) == 0 && u(11) == 0))) {
            return v4(u(12), u(13)) // ::ffff:a.b.c.d / ::a.b.c.d
        }
        if ((0 until 8).all { b[it].toInt() == 0 } && u(8) == 0xFF && u(9) == 0xFF && u(10) == 0 && u(11) == 0) {
            return v4(u(12), u(13)) // ::ffff:0:a.b.c.d
        }
        if (u(0) == 0x00 && u(1) == 0x64 && u(2) == 0xFF && u(3) == 0x9B && (4 until 12).all { b[it].toInt() == 0 }) {
            return v4(u(12), u(13)) // 64:ff9b::/96 NAT64
        }
        return false
    }

    /** 媒体段的取值是不是可以直接交给 [pico.onebot.media.MediaFiles.resolve] 的定位符(而非收到时的裸文件名)。 */
    fun isMediaLocator(spec: String): Boolean =
        spec.startsWith("base64://", ignoreCase = true) ||
            spec.startsWith("http://", ignoreCase = true) ||
            spec.startsWith("https://", ignoreCase = true) ||
            spec.startsWith("file://", ignoreCase = true) ||
            spec.startsWith("/")
}
