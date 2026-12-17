package pico.onebot.action

import org.json.JSONArray
import org.json.JSONObject
import pico.onebot.core.PicoLog

/**
 * 把消息段里的图片统一经 get_image 落地，换成本实例 /media/<token> 地址。
 *
 * 这样做的原因是 QQ 历史图片的 rkey 会过期，而自己刚发送的图片，实时事件里
 * 携带的 url 也可能暂时不可用；只把 url 原样发给客户端会在某些图片上出现
 * “加载图片失败”，切走再切回（触发历史消息重新解码）才恢复。
 */
object MediaUrlResolver {

    class Budget(var remaining: Int)

    private val keys = listOf("file_id", "element_id", "id", "md5", "file")

    fun fillMessage(body: JSONObject, budget: Budget, onlyMissing: Boolean = false): Int {
        val segments = body.optJSONArray("message") ?: return 0
        return fillSegments(segments, budget, onlyMissing)
    }

    fun fillSegments(segments: JSONArray, budget: Budget, onlyMissing: Boolean = false): Int {
        var resolved = 0
        for (i in 0 until segments.length()) {
            if (budget.remaining <= 0) break
            val seg = segments.optJSONObject(i) ?: continue
            if (seg.optString("type") != "image") continue
            val data = seg.optJSONObject("data") ?: continue
            val currentUrl = data.optString("url")
            if (currentUrl.contains("/media/")) continue
            if (onlyMissing && currentUrl.isNotEmpty()) continue
            val params = JSONObject()
            for (key in keys) {
                val value = data.optString(key)
                if (value.isNotEmpty()) params.put(key, value)
            }
            if (params.length() == 0) continue
            params.put("base64", false)
            budget.remaining--
            val reply = try {
                ActionRouter.call("get_image", params)
            } catch (t: Throwable) {
                PicoLog.w("media url resolve failed: " + t.message)
                continue
            }
            if (reply.optInt("retcode", -1) != 0) {
                PicoLog.d("media url resolve rejected: " + reply.optString("message"))
                continue
            }
            val url = reply.optJSONObject("data")?.optString("url").orEmpty()
            if (url.isNotEmpty()) {
                data.put("url", url)
                resolved++
            }
        }
        return resolved
    }
}
