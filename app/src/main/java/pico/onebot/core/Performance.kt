package pico.onebot.core

import org.json.JSONObject

/** 固定窗口，只在主动查询诊断时复制和排序，不保留账号、消息或动作参数。 */
internal class LatencyWindow(capacity: Int = 512) {
    private val samples = LongArray(capacity)
    private var count = 0L

    @Synchronized
    fun record(nanos: Long) {
        samples[(count % samples.size).toInt()] = nanos.coerceAtLeast(0)
        count++
    }

    inline fun <T> measure(block: () -> T): T {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            record(System.nanoTime() - start)
        }
    }

    fun stats(): JSONObject {
        val total: Long
        val values: LongArray
        synchronized(this) {
            total = count
            values = samples.copyOf(minOf(total, samples.size.toLong()).toInt())
        }
        val result = JSONObject().put("count", total).put("samples", values.size)
        if (values.isEmpty()) return result
        values.sort()
        fun percentile(p: Int) = values[(p * values.size - 1) / 100] / 1000
        return result.put("p50_us", percentile(50)).put("p95_us", percentile(95))
            .put("p99_us", percentile(99)).put("max_us", values.last() / 1000)
    }
}

internal object Performance {
    // Writers are serialized by MsgIdStore.saveLock. Include messages queued across a completed write.
    @Volatile var saving = false
    @Volatile var lastSaveEnd: Long? = null

    fun recordQueue(queuedAt: Long) {
        val delay = System.nanoTime() - queuedAt
        messageQueue.record(delay)
        val overlaps = saving || lastSaveEnd?.let { it - queuedAt >= 0 } == true
        (if (overlaps) queueDuringSave else queueOutsideSave).record(delay)
    }

    val messageQueue = LatencyWindow()
    val inbound = LatencyWindow()
    val decode = LatencyWindow()
    val mapping = LatencyWindow()
    val sender = LatencyWindow()
    val cq = LatencyWindow()
    val media = LatencyWindow()
    val serialize = LatencyWindow()
    val broadcast = LatencyWindow()
    val capture = LatencyWindow()
    val encode = LatencyWindow()
    val write = LatencyWindow()
    val replace = LatencyWindow()
    val full = LatencyWindow()
    val delta = LatencyWindow()
    val queueDuringSave = LatencyWindow()
    val queueOutsideSave = LatencyWindow()
    val transportLock = LatencyWindow()
    val enqueue = LatencyWindow()
    val sync = LatencyWindow()
    val lookup = LatencyWindow()
    val uidSave = LatencyWindow()
    val eventQueue = LatencyWindow()
    val dispatch = LatencyWindow()
    val actionQueue = LatencyWindow()
    val action = LatencyWindow()
    val rateLimit = LatencyWindow()
    val kernelSend = LatencyWindow()
    val recordWait = LatencyWindow()
    val confirmWait = LatencyWindow()
    val snapshot = LatencyWindow()
    val sendPrepare = LatencyWindow()
    val sendInvoke = LatencyWindow()
    val sendCallbackWait = LatencyWindow()
    val kernelByType = listOf("text", "image", "voice", "video", "file", "mixed", "other")
        .associateWith { LatencyWindow(128) }

    // Only ActionRouter's registered names reach here. No user-provided keys.
    private val byAction = LinkedHashMap<String, LatencyWindow>()

    inline fun measureAction(name: String, block: () -> JSONObject): JSONObject {
        val window = synchronized(byAction) { byAction.getOrPut(name) { LatencyWindow(128) } }
        return window.measure(block)
    }

    private fun grouped(windows: Map<String, LatencyWindow>): JSONObject {
        val data = JSONObject()
        for ((name, window) in windows) data.put(name, window.stats())
        return data
    }


    fun stats(): JSONObject = JSONObject()
        .put("message_queue", messageQueue.stats())
        .put("inbound", inbound.stats())
        .put("inbound_segments", decode.stats())
        .put("inbound_mapping", mapping.stats())
        .put("inbound_member", sender.stats())
        .put("inbound_cq", cq.stats())
        .put("inbound_media", media.stats())
        .put("event_serialize", serialize.stats())
        .put("event_broadcast", broadcast.stats())
        .put("snapshot_capture", capture.stats())
        .put("snapshot_encode", encode.stats())
        .put("snapshot_file_write", write.stats())
        .put("snapshot_rename", replace.stats())
        .put("snapshot_full", full.stats())
        .put("snapshot_delta", delta.stats())
        .put("message_queue_during_save", queueDuringSave.stats())
        .put("message_queue_outside_save", queueOutsideSave.stats())
        .put("broadcast_lock", transportLock.stats())
        .put("broadcast_enqueue", enqueue.stats())
        .put("snapshot_sync", sync.stats())
        .put("member_callback", lookup.stats())
        .put("uid_save", uidSave.stats())
        .put("event_queue", eventQueue.stats())
        .put("dispatch", dispatch.stats())
        .put("ws_action_queue", actionQueue.stats())
        .put("ws_action", action.stats())
        .put("send_rate_limit", rateLimit.stats())
        .put("send_kernel", kernelSend.stats())
        .put("send_record_wait", recordWait.stats())
        .put("send_confirm_wait", confirmWait.stats())
        .put("snapshot_write", snapshot.stats())
        .put("send_prepare", sendPrepare.stats())
        .put("send_invoke", sendInvoke.stats())
        .put("send_callback_wait", sendCallbackWait.stats())
        .put("send_kernel_by_type", grouped(kernelByType))
        .put("by_action", grouped(synchronized(byAction) { LinkedHashMap(byAction) }))
}
