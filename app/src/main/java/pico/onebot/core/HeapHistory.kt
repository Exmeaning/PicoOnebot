package pico.onebot.core

import org.json.JSONObject

/** Sample on an existing heartbeat or diagnostics request. No added polling thread. */
internal object HeapHistory {
    private val history = ArrayDeque<JSONObject>()
    private var lastNs: Long? = null
    private var peakNative = 0L

    @Synchronized fun sample() {
        val now = System.nanoTime()
        if (lastNs?.let { now - it < 30_000_000_000L } == true) return
        lastNs = now
        val bytes = runCatching { android.os.Debug.getNativeHeapAllocatedSize() }.getOrNull() ?: return
        val runtime = Runtime.getRuntime()
        peakNative = maxOf(peakNative, bytes)
        if (history.size >= 20) history.removeFirst()
        history.addLast(JSONObject().put("at_ms", System.currentTimeMillis())
            .put("native_allocated", bytes)
            .put("java_used", runtime.totalMemory() - runtime.freeMemory()))
    }

    @Synchronized fun stats(): JSONObject {
        sample()
        return JSONObject().put("peak_native_allocated", peakNative)
            .put("samples", org.json.JSONArray(history.toList()))
    }
}
