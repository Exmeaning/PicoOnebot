package pico.onebot.action

import org.json.JSONObject
import pico.onebot.core.Config
import pico.onebot.core.PicoLog
import pico.onebot.kernel.KernelGate
import pico.onebot.media.MediaDownloader
import pico.onebot.media.MediaBase64
import pico.onebot.media.MediaFiles
import pico.onebot.media.MediaRefStore
import pico.onebot.msg.MsgCodec
import pico.onebot.proto.Ob
import java.io.File
import java.net.NetworkInterface

/**
 * 取回收到的媒体。
 *
 * 这里有个容易被忽略的要害:内核把文件下到**安卓容器内部的路径**,而上游框架通常跑在
 * 另一台机器上 —— 直接把 `/data/user/0/…/xxx.jpg` 返回去,对方根本打不开。所以每个
 * 落地文件都经内置 HTTP 服务发布成 `/media/<token>`,返回里同时给 `file`(本地路径)
 * 和 `url`(真能下载的地址),上游用哪个都行。
 *
 * 另一个要害是图片直链的 rkey 会过期,所以"能下载"必须以**本地落地**为准,
 * 而不是依赖消息里带的那个 `url`。
 */
object MediaActions {

    private const val MAX_BASE64_RESPONSE_BYTES = 16L * 1024 * 1024

    fun register() {
        ActionRouter.register("get_image") { p -> fetch(p, "image") }
        ActionRouter.register("get_record") { p -> fetch(p, "record") }
        ActionRouter.register("get_file") { p -> fetch(p, "file") }
        ActionRouter.register("get_media") { p -> fetch(p, "media") }
    }

    private data class DownloadKey(val epoch: Long, val url: String, val name: String)
    private val downloads = pico.onebot.media.InFlight<DownloadKey, File>()

    private fun viaUrl(ref: MediaRefStore.Ref, kind: String, why: String, timeoutMs: Long, epoch: Long): File? {
        // 直链来自收到的消息内容,登记时已按腾讯媒体 CDN 白名单过滤;这里再挡一次,
        // 防止以后别的登记路径漏了过滤,让伪造的直链经 get_image 去请求内网地址
        if (!pico.onebot.msg.CodecRules.isTrustedMediaUrl(ref.url)) {
            PicoLog.w("get_$kind 跳过不可信直链: " + ref.fileName)
            return null
        }
        val f = try {
            // 严格模式:跳转后的每一跳也得是腾讯媒体 CDN,且不许解析到内网
            downloads.run(DownloadKey(epoch, ref.url, ref.fileName), timeoutMs) {
                MediaFiles.resolve(ref.url, ref.fileName, trustedMediaOnly = true, timeoutMs = timeoutMs)
            }
        } catch (t: Throwable) {
            PicoLog.w("url download failed for " + ref.fileName, t)
            null
        }
        if (f != null) PicoLog.i("get_$kind 走$why: " + ref.fileName)
        return f
    }

    internal fun fetch(p: JSONObject, kind: String, epoch: Long = KernelGate.currentEpoch()): JSONObject {
        // 唯一键在前、file 最后:file 可能是用户起的原名(弱键),弱键槽位被挤出或同名旧候选淘汰后
        // 只剩一个时它也会"唯一命中",排在前面就会盖过上游同时给的、指向另一条消息的 file_id。
        // 只给 file 的老调用方(绝大多数)不受影响。
        val keys = listOf("file_id", "element_id", "id", "md5", "file")
            .map { MsgCodec.optNonNullString(p, it).trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (keys.isEmpty()) return Ob.failed(Ob.RC_BAD_PARAM, "需要 file / file_id / element_id")

        if (!KernelGate.isEpochCurrent(epoch)) {
            return Ob.notReady("get_$kind")
        }

        // 逐个键试,第一个唯一命中的为准。以前只看第一个非空键:文件名一旦查不到或重名,
        // 唯一的 file_id 反而没机会用上。
        val ref = when (val r = MediaRefStore.lookupFirst(keys)) {
            is MediaRefStore.Lookup.Hit -> r.ref
            is MediaRefStore.Lookup.Ambiguous -> return Ob.failed(
                Ob.RC_BAD_PARAM,
                "文件名 " + r.key + " 对应 " + r.count + " 个不同的媒体(不同会话重名),请改用消息段里的 file_id"
            )
            MediaRefStore.Lookup.Miss -> return Ob.failed(
                Ob.RC_BAD_PARAM,
                "该媒体不在本实例的记录里(只有本次运行期间收到过的才查得到): " + keys.joinToString("/")
            )
        }
        if (!KernelGate.isEpochCurrent(epoch)) {
            return Ob.sessionChanged("get_$kind")
        }

        val thumb = p.optBoolean("thumb", false)
        var kernelErr = ""
        var f: File? = null
        // get_image 内部回填（历史/ get_msg）可以带 _timeout_ms 限制整次调用的总预算。
        // 普通客户端调用不带该参数，行为仍是原来的 30s 内核超时 + 300s 直链下载。
        val budgetMs = p.optLong("_timeout_ms", 0L).coerceAtLeast(0L)
        val deadlineNs = if (budgetMs > 0L) {
            System.nanoTime() + budgetMs.coerceAtMost(10L * 60L * 1000L) * 1_000_000L
        } else {
            null
        }
        fun remainingMs(defaultMs: Long): Long {
            val configured = defaultMs.coerceAtLeast(1L)
            val deadline = deadlineNs ?: return configured
            val leftNs = deadline - System.nanoTime()
            if (leftNs <= 0L) return 0L
            // 预算只能收紧配置上限，不能把较短的 kernelCallTimeoutMs 放宽到 5 秒。
            return minOf(configured, (leftNs + 999_999L) / 1_000_000L)
        }

        // 合并转发内部的媒体走不通内核下载(内层 msgId 不是会话里的真实消息,永不回调),
        // 但消息里带的那条 rkey 直链是能下到原文件的 —— 实测 md5 与原件一致。
        // 所以这类媒体有直链时**先**走直链:以前是先等内核下载超时再回退,每张图白等一整个超时。
        val urlFirst = ref.inForward && ref.url.isNotEmpty()
        if (urlFirst) {
            val timeout = remainingMs(Config.mediaDownloadTimeoutMs)
            if (timeout > 0L) f = viaUrl(ref, kind, "直链优先", timeout, epoch)
            if (!KernelGate.isEpochCurrent(epoch)) {
                return Ob.sessionChanged("get_$kind")
            }
        }

        if (f == null) {
            f = try {
                val timeout = remainingMs(Config.kernelTimeoutMs)
                if (timeout <= 0L) {
                    kernelErr = "媒体回填预算已用完"
                    null
                } else {
                    MediaDownloader.fetch(
                        ref.chatType, ref.peerUid, ref.msgId, ref.elementId, ref.localPath, thumb, timeout, epoch
                    )
                }
            } catch (t: Throwable) {
                kernelErr = t.message ?: t.javaClass.simpleName
                null
            }
            if (!KernelGate.isEpochCurrent(epoch)) {
                return Ob.sessionChanged("get_$kind")
            }
        }

        // 其余媒体保持原来的顺序:内核下载为主,失败了才用直链兜底。
        if (f == null && !urlFirst && ref.url.isNotEmpty()) {
            val timeout = remainingMs(Config.mediaDownloadTimeoutMs)
            if (timeout > 0L) f = viaUrl(ref, kind, "直链回退", timeout, epoch)
        }
        if (!KernelGate.isEpochCurrent(epoch)) {
            return Ob.sessionChanged("get_$kind")
        }
        if (f == null) {
            return Ob.failed(
                Ob.RC_KERNEL_ERROR,
                "落地失败: " + kernelErr + (if (ref.url.isEmpty()) "(且无可用直链)" else "(直链也失败)")
            )
        }

        val fileLen = f.length()
        val token = MediaFiles.publish(f, epoch) ?: return Ob.sessionChanged("get_$kind")
        val data = JSONObject()
            .put("file", f.absolutePath)
            .put("path", f.absolutePath)
            .put("file_name", ref.fileName)
            .put("file_size", fileLen)
            .put("url", mediaUrl(token))

        // 小文件默认顺手给 base64,省掉上游再发一次 HTTP;显式 base64=false 时一律不编码,
        // 显式 base64=true 也受硬上限约束,避免大文件整块读进宿主 QQ 堆内存导致 OOM。
        val defaultLimit = Config.long("media_base64_limit", 4L * 1024 * 1024)
            .coerceIn(0L, MAX_BASE64_RESPONSE_BYTES)
        val wantBase64 = if (!p.isNull("base64")) p.optBoolean("base64", false) else fileLen <= defaultLimit
        if (wantBase64) {
            if (fileLen > MAX_BASE64_RESPONSE_BYTES) {
                PicoLog.w(
                    "skip base64 for " + f.name + ": " + fileLen + "B exceeds hard ceiling " +
                        MAX_BASE64_RESPONSE_BYTES + "B"
                )
            } else {
                try {
                    data.put("base64", f.inputStream().use { MediaBase64.encode(it, fileLen, MAX_BASE64_RESPONSE_BYTES) })
                } catch (t: Throwable) {
                    PicoLog.w("base64 encode failed for " + f.name, t)
                }
            }
        }
        if (!KernelGate.isEpochCurrent(epoch)) {
            return Ob.sessionChanged("get_$kind")
        }
        PicoLog.i("get_$kind -> " + f.absolutePath + " " + fileLen + "B")
        return Ob.ok(data)
    }

    /**
     * 对外可达的基地址。
     *
     * 优先级:显式 `media_base_url` → 真实在听的 OneBot 监听 → 回环兜底。
     * 老实现固定用 `Config.port`(第一个正向 WS 配置项),纯反向 WS/纯 HTTP 部署下
     * 那个端口根本没人监听,返回的 URL 必然连不上。
     *
     * 监听项绑在通配地址上(`0.0.0.0` / `::`)时换成局域网 IP;绑在具体地址上时
     * 就用那个地址。
     */
    fun baseUrl(): String {
        val configured = Config.str("media_base_url", "")
        if (configured.isNotEmpty()) return configured.trimEnd('/')
        val endpoint = pico.onebot.PicoBoot.activeOnebotEndpoint()
        val port = endpoint?.second ?: Config.port
        val host = endpoint?.first?.let(::externallyReachableHost) ?: localAddress()
        val formattedHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        return "http://" + formattedHost + ":" + port
    }

    /** 监听地址本身能不能直接写进外链:通配地址 / 回环要替换成实际可达的 IP。 */
    private fun externallyReachableHost(bindHost: String): String {
        val h = bindHost.trim().removePrefix("[").removeSuffix("]")
        if (h.isEmpty() || h == "0.0.0.0" || h == "::" || h == "0:0:0:0:0:0:0:0") return localAddress()
        return h
    }

    /**
     * `/media/<token>` 的完整 URL。
     *
     * `/media/<token>` 由 128 位 `SecureRandom` 能力令牌直接鉴权，不再把监听器的主
     * `serverToken` 拼进 `?access_token=`，避免跨监听端越权或泄露到日志/Referer。
     */
    private fun mediaUrl(tokenPath: String): String = baseUrl() + tokenPath

    private fun localAddress(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    val host = a.hostAddress ?: continue
                    if (a.isLoopbackAddress || host.contains(':')) continue // 跳过回环与 IPv6
                    return host
                }
            }
        } catch (t: Throwable) {
            PicoLog.d("localAddress failed: " + t.message)
        }
        return "127.0.0.1"
    }
}
