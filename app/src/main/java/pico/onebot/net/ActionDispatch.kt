package pico.onebot.net

import org.json.JSONObject
import pico.onebot.action.ActionRouter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Only route small, fully parsed, local queries to the reserved workers. */
internal class ActionDispatch {
    private val nextId = AtomicInteger()
    private fun pool(n: Int, capacity: Int) = ThreadPoolExecutor(
        n, n, 60L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(capacity),
        java.util.concurrent.ThreadFactory { task ->
            Thread(task, "pico-ws-act-" + nextId.incrementAndGet()).apply { isDaemon = true }
        }
    ).apply { allowCoreThreadTimeOut(true) }

    val regular = pool(16, 256)
    val local = pool(2, 32)

    // 超出探测上限的请求留在工作线程解析，避免大媒体占用读循环。
    fun parseSmall(text: String): JSONObject? {
        if (text.length > 1024) return null
        return try { JSONObject(text) } catch (_: Exception) { null }
    }

    fun executor(req: JSONObject?) = when (ActionRouter.canonical(req?.optString("action", "") ?: "")) {
        "get_status", "get_version_info", "can_send_image", "can_send_record" -> local
        else -> regular
    }
}
