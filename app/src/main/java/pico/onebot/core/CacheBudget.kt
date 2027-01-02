package pico.onebot.core

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import org.json.JSONObject
import pico.onebot.kernel.GroupMemberStore
import pico.onebot.kernel.NickStore
import pico.onebot.net.EmbeddedWebui
import java.util.concurrent.atomic.AtomicLong

/** Caller owns synchronization. Charge estimated UTF-16 bytes and per-entry overhead. */
internal class TextCache(private val capacity: Int, private val limit: Long) {
    private val data = LinkedHashMap<String, String>(256, 0.75f, true)
    var bytes = 0L
        private set
    val size get() = data.size
    private fun cost(k: String, v: String) = 96L + 2L * (k.length + v.length)
    operator fun get(key: String): String? = data[key]
    fun containsKey(key: String) = data.containsKey(key)
    operator fun set(key: String, value: String) {
        data.remove(key)?.let { bytes -= cost(key, it) }
        val weight = cost(key, value)
        if (weight > limit) return
        data[key] = value
        bytes += weight
        trim(limit)
    }
    fun trim(target: Long) {
        if (bytes <= target && size <= capacity) return
        val it = data.entries.iterator()
        while ((bytes > target || size > capacity) && it.hasNext()) {
            val e = it.next()
            bytes -= cost(e.key, e.value)
            it.remove()
        }
    }
    fun clear() {
        data.clear()
        bytes = 0
    }
}

internal object CacheBudget : ComponentCallbacks2 {
    const val NICKS = 512L * 1024
    const val GROUP_NICKS = 3L * 1024 * 1024
    const val LOGS = 2L * 1024 * 1024
    private val trims = AtomicLong()
    fun install(context: Context) = context.registerComponentCallbacks(this)
    override fun onConfigurationChanged(newConfig: Configuration) = Unit
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onLowMemory() = trim()
    override fun onTrimMemory(level: Int) {
        // UI_HIDDEN alone often just means the user switched apps.
        if (level in 10..15 || level >= 40) trim()
    }
    private fun trim() {
        NickStore.trimMemory()
        GroupMemberStore.trimMemory()
        PicoLog.trimMemory()
        EmbeddedWebui.shared.trim()
        trims.incrementAndGet()
    }
    fun stats(): JSONObject = JSONObject()
        .put("trims", trims.get())
        .put("webui_bytes", EmbeddedWebui.shared.cachedBytes())
        .put("nick_bytes", NickStore.cacheBytes())
        .put("group_nick_bytes", GroupMemberStore.cacheBytes())
        .put("log_bytes", PicoLog.cacheBytes())
}
