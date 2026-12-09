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
     * 实际见过的形态只有 `gchat.qpic.cn` / `c2cpicdw.qpic.cn` / `multimedia.nt.qq.com.cn` 这几类,
     * 后缀放宽到腾讯的几个媒体 CDN 根域,换节点也不至于误伤。
     *
     * 只约束"从收到的消息里来的 url";上游在发送请求里主动给的 http 媒体地址不经过这里。
     */
    private val TRUSTED_MEDIA_HOST_SUFFIXES = listOf(
        "qpic.cn",
        "qq.com",
        "qq.com.cn",
        "gtimg.cn",
        "qlogo.cn"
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

    /**
     * 拿不到 `originImageUrl` 的群图,用 md5 拼 go-cqhttp / NapCat 一直在用的老式群图直链。
     * 这是**猜**出来的地址,不保证每张都能下(未实机验证),所以只放进上报的 `url` 字段,
     * 不登记进媒体表 —— `get_image` 和原样回发仍旧走内核下载,不会多一次白跑的请求。
     */
    fun legacyGroupPicUrl(md5Hex: String?): String {
        val m = md5Hex?.trim() ?: return ""
        if (m.length != 32 || !m.all { (it in '0'..'9') || (it in 'a'..'f') || (it in 'A'..'F') }) return ""
        return "$GROUP_PIC_HOST/gchatpic_new/0/0-0-" + m.uppercase(Locale.ROOT) + "/0"
    }

    /** 接收侧:内核 at 元素的 content 自带 "@",上报的 `name` 去掉它,和 NapCat 等实现保持一致。 */
    fun atName(content: String?): String = (content ?: "").removePrefix("@")

    /** 发送侧:at 元素的显示文本。旧版本上报的 name 带 "@",原样回传时不能再叠一个。 */
    fun atContent(qq: String, name: String): String = when {
        name.isEmpty() -> "@$qq"
        name.startsWith("@") -> name
        else -> "@$name"
    }

    /** 媒体段的取值是不是可以直接交给 [pico.onebot.media.MediaFiles.resolve] 的定位符(而非收到时的裸文件名)。 */
    fun isMediaLocator(spec: String): Boolean =
        spec.startsWith("base64://", ignoreCase = true) ||
            spec.startsWith("http://", ignoreCase = true) ||
            spec.startsWith("https://", ignoreCase = true) ||
            spec.startsWith("file://", ignoreCase = true) ||
            spec.startsWith("/")
}
