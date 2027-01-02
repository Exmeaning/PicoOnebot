package pico.onebot.net

import org.json.JSONObject
import pico.onebot.core.LatencyWindow
import java.io.OutputStream

/** 只统计建连 30 秒后的广播。单独记录直发排队，写入按含广播的批次计。 */
internal class WsSendMetrics {
    val beforeQueue = LatencyWindow(128)
    val queue = LatencyWindow(128)
    val beforeWake = LatencyWindow(128)
    val unpark = LatencyWindow(128)
    val resume = LatencyWindow(128)
    val directQueue = LatencyWindow(128)
    val prepare = LatencyWindow(128)
    val io = LatencyWindow(128)
    val total = LatencyWindow(128)

    fun stats() = JSONObject()
        .put("before_queue", beforeQueue.stats())
        .put("queue", queue.stats())
        .put("before_wake", beforeWake.stats())
        .put("unpark", unpark.stats())
        .put("wake_to_dequeue", resume.stats())
        .put("direct_queue", directQueue.stats())
        .put("prepare", prepare.stats())
        .put("io", io.stats())
        .put("total", total.stats())
}

/** 仅文本写线程使用。按调用累计，避免把大帧两次 write 之间的掩码计算计入输出耗时。 */
internal class TimedTextOutput(private val out: OutputStream) : OutputStream() {
    var ioNanos = 0L

    private inline fun timed(block: () -> Unit) {
        val start = System.nanoTime()
        block()
        ioNanos += System.nanoTime() - start
    }

    override fun write(b: Int) = timed { out.write(b) }
    override fun write(b: ByteArray, off: Int, len: Int) = timed { out.write(b, off, len) }
    override fun flush() = timed { out.flush() }
}
