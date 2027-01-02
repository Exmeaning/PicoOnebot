package pico.onebot.action

import org.json.JSONArray
import org.json.JSONObject
import pico.onebot.PicoBoot
import pico.onebot.core.PicoLog
import pico.onebot.kernel.KernelGate
import pico.onebot.media.MediaFiles
import pico.onebot.msg.MsgCodec

/**
 * 把消息段里的图片统一换成本实例 /media/<token> 地址。
 *
 * 这样做的原因是 QQ 历史图片的 rkey 会过期，而自己刚发送的图片，实时事件里
 * 携带的 url 也可能暂时不可用。实时消息只使用已经落地的本地文件，网络下载不
 * 进入消息消费线程；历史查询和 get_msg 才允许联网回填，并共用一个总截止时间。
 */
object MediaUrlResolver {

    private const val DEFAULT_TIMEOUT_MS = 5_000L

    /**
     * @param remaining 最多允许发起多少次网络 get_image 调用（本地已落地文件不占额度）。
     * @param timeoutMs 网络回填的总耗时上限；本地文件解析是纯本地操作。
     */
    class Budget(
        var remaining: Int,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        private val nowNs: () -> Long = System::nanoTime
    ) {
        private val deadlineNs = nowNs() + timeoutMs.coerceAtLeast(0L) * 1_000_000L

        fun remainingMs(): Long {
            val left = deadlineNs - nowNs()
            return if (left <= 0L) 0L else (left + 999_999L) / 1_000_000L
        }
    }

    private val keys = listOf("file_id", "element_id", "id", "md5", "file")

    /**
     * @param allowNetwork 实时消息传 false：只用本地已经落地的文件，绝不等待内核下载。
     * @param urlAvailable 没有可用的 /media 基地址时保留原始 url，不把它覆盖成不可访问的地址。
     * @param resolve 便于回归测试注入；生产路径沿用请求开始时的会话调用 get_image。
     */
    fun fillMessage(
        body: JSONObject,
        budget: Budget,
        onlyMissing: Boolean = false,
        allowNetwork: Boolean = true,
        urlAvailable: () -> Boolean = { PicoBoot.mediaUrlAvailable() },
        expectedEpoch: Long = KernelGate.currentEpoch(),
        stillValid: () -> Boolean = { KernelGate.isEpochCurrent(expectedEpoch) },
        resolve: (JSONObject) -> JSONObject = { MediaActions.fetch(it, "image", expectedEpoch) }
    ): Int {
        val raw = body.opt("message")
        if (raw is String && !raw.contains("[CQ:image")) return 0
        if (!urlAvailable() || !stillValid()) return 0
        val stringMode = raw is String
        val segments = when (raw) {
            is JSONArray -> raw
            is String -> try {
                MsgCodec.parseCq(raw)
            } catch (t: Throwable) {
                PicoLog.w("media url fill: CQ parse failed: " + t.message)
                return 0
            }
            else -> return 0
        }
        val resolved = fillSegments(
            segments, budget, onlyMissing, allowNetwork, urlAvailable, expectedEpoch, stillValid, resolve
        )
        if (resolved > 0) {
            // message_format=string 时 message 本身也是 CQ 码，必须一起刷新。
            val cq = MsgCodec.toCq(segments)
            if (stringMode) body.put("message", cq)
            body.put("raw_message", cq)
        }
        return resolved
    }

    fun fillSegments(
        segments: JSONArray,
        budget: Budget,
        onlyMissing: Boolean = false,
        allowNetwork: Boolean = true,
        urlAvailable: () -> Boolean = { PicoBoot.mediaUrlAvailable() },
        expectedEpoch: Long = KernelGate.currentEpoch(),
        stillValid: () -> Boolean = { KernelGate.isEpochCurrent(expectedEpoch) },
        resolve: (JSONObject) -> JSONObject = { MediaActions.fetch(it, "image", expectedEpoch) },
        resolveLocal: ((JSONObject) -> String)? = null
    ): Int {
        var resolved = 0
        for (i in 0 until segments.length()) {
            if (!stillValid()) break
            val seg = segments.optJSONObject(i) ?: continue
            if (seg.optString("type") != "image") continue
            val data = seg.optJSONObject("data") ?: continue
            val currentUrl = data.optString("url")
            if (currentUrl.contains("/media/")) continue
            if (onlyMissing && currentUrl.isNotEmpty()) continue

            // 优先用消息记录里已经存在的本地文件；只做文件存在性检查和内存登记，
            // 不触发 downloadRichMedia，也不等待任何内核回调。
            val local = resolveLocal?.invoke(data) ?: localUrl(data, urlAvailable, expectedEpoch)
            if (!stillValid()) break
            if (local.isNotEmpty()) {
                data.put("url", local)
                resolved++
                continue
            }

            if (!allowNetwork) continue
            val remainingMs = budget.remainingMs()
            // 只跳过当前段的网络请求；后面的已落地本地图片仍应能发布。
            if (budget.remaining <= 0 || remainingMs <= 0L) continue
            val params = JSONObject()
            for (key in keys) {
                val value = data.optString(key)
                if (value.isNotEmpty()) params.put(key, value)
            }
            if (params.length() == 0) continue
            params.put("base64", false)
            // get_image 只能用调用方给的剩余时间，不能让单张图拿到完整的 30s
            // 后再去试直链，否则多张图叠加起来会突破整个回填预算。
            params.put("_timeout_ms", remainingMs.coerceAtLeast(1L))
            budget.remaining--
            val reply = try {
                resolve(params)
            } catch (t: Throwable) {
                PicoLog.w("media url resolve failed: " + t.message)
                continue
            }
            // 内核等待期间可能切了账号；迟到回调的结果不能写回旧消息或新会话。
            if (!stillValid()) break
            if (reply.optInt("retcode", -1) != 0) {
                PicoLog.d("media url resolve rejected: " + reply.optString("message"))
                continue
            }
            val url = reply.optJSONObject("data")?.optString("url").orEmpty()
            if (url.isNotEmpty() && urlAvailable()) {
                data.put("url", url)
                resolved++
            }
        }
        return resolved
    }

    /**
     * 只发布已经在本地的文件。原消息的 path 来自内核的图片元素；这里不接受
     * http/base64 等会触发网络或解码的来源，避免在消息消费线程里做 IO。
     */
    private fun localUrl(data: JSONObject, urlAvailable: () -> Boolean, epoch: Long): String {
        if (!urlAvailable()) return ""
        val spec = data.optString("path").trim()
        if (spec.isEmpty()) return ""
        val lower = spec.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://") ||
            lower.startsWith("base64://")
        ) return ""
        return try {
            val f = MediaFiles.resolve(spec)
            if (f.isFile && f.length() > 0L) {
                MediaActions.baseUrl() + (MediaFiles.publish(f, epoch) ?: return "")
            } else {
                ""
            }
        } catch (_: Throwable) {
            ""
        }
    }
}
