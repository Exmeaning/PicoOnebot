package pico.onebot.media

import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * URL 媒体下载的总截止时间(含所有重定向跳)。
 *
 * 为什么需要:HttpURLConnection 的 readTimeout 只管"两次读之间"的空闲,慢速源每 50 秒吐 1 字节
 * 就能让一次下载永远不超时;而下载跑在全局共享的动作线程池里,几条这样的请求就能把池占满,
 * 其它动作全部跟着排队卡死。所以这里给整次下载一个绝对截止时间:
 * - 到点由看门狗线程调用 [attach] 登记的关闭动作(disconnect),把阻塞在 read / 等响应头 /
 *   TLS 握手上的线程打断 —— 单靠读循环里检查是不够的,一次 read 本身就可能阻塞到 readTimeout;
 * - 读循环每轮也调 [check],不依赖看门狗一定准时。
 *
 * 不依赖 Android 类,便于单测。
 */
internal class DownloadDeadline(
    totalMs: Long,
    private val nowNs: () -> Long = System::nanoTime
) {
    val totalMs: Long = totalMs.coerceAtLeast(1L)
    private val deadlineNs: Long = nowNs() + this.totalMs * 1_000_000L

    @Volatile
    private var expiredFlag = false

    @Volatile
    private var closer: (() -> Unit)? = null

    private var watchdog: ScheduledFuture<*>? = null

    /** 剩余毫秒数,已过期返回 0。 */
    fun remainingMs(): Long {
        val r = deadlineNs - nowNs()
        return if (r <= 0L) 0L else (r + 999_999L) / 1_000_000L
    }

    fun isExpired(): Boolean {
        if (!expiredFlag && deadlineNs - nowNs() <= 0L) expiredFlag = true
        return expiredFlag
    }

    /** 已超时就抛出可识别的 [MediaFiles.ResolveError]。 */
    fun check() {
        if (isExpired()) throw timeoutError()
    }

    fun timeoutError(): MediaFiles.ResolveError =
        MediaFiles.ResolveError("下载超时: 超过总时长上限 " + (totalMs / 1000L) + " 秒(general.media_download_timeout_ms)")

    /**
     * 把单次超时(connect/read)收紧到不超过剩余时间。
     * 注意 HttpURLConnection 里 0 表示"无限等待",所以下限是 1 而不是 0。
     */
    fun clampTimeout(defMs: Int): Int {
        val rem = remainingMs()
        return if (rem >= defMs.toLong()) defMs else rem.coerceAtLeast(1L).toInt()
    }

    /**
     * 登记当前连接的关闭动作;到点时由看门狗调用。登记时若已过期立即执行,
     * 避免看门狗恰好在登记之前触发而漏关。
     */
    fun attach(close: (() -> Unit)?) {
        closer = close
        if (close != null && isExpired()) runCloser(close)
    }

    /** 启动看门狗;必须与 [cancel] 成对调用(放 finally)。 */
    fun start() {
        val delay = remainingMs()
        watchdog = WATCHDOG.schedule({
            expiredFlag = true
            closer?.let { runCloser(it) }
        }, delay, TimeUnit.MILLISECONDS)
    }

    fun cancel() {
        watchdog?.cancel(false)
        watchdog = null
        closer = null
    }

    private fun runCloser(close: () -> Unit) {
        try {
            close()
        } catch (_: Throwable) {
            // disconnect 失败无所谓:下载线程随后会在 check()/IO 异常处收尾
        }
    }

    companion object {
        /** 只做"到点 disconnect"这种瞬时动作,一个守护线程足够,不占动作池。 */
        private val WATCHDOG = ScheduledThreadPoolExecutor(1) { r ->
            Thread(r, "pico-dl-deadline").apply { isDaemon = true }
        }.apply {
            removeOnCancelPolicy = true
        }
    }
}
