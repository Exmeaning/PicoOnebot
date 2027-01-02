package pico.onebot.net

import java.io.ByteArrayOutputStream
import java.io.InputStream

internal class EmbeddedWebui(private val limit: Long) {
    companion object { val shared by lazy { EmbeddedWebui(16L * 1024 * 1024) } }

    // 只有随进程固定的 APK 资源走缓存，开发目录仍由 HttpServer 每次优先检查。
    // 调用者只读，加载失败留给下个请求重试。限制常驻空间，避免持有超大的定制页面。
    @Volatile private var cached: ByteArray? = null

    @Synchronized fun trim() { cached = null }
    fun cachedBytes() = cached?.size ?: 0

    fun read(open: () -> InputStream?): ByteArray? {
        cached?.let { return it }
        return synchronized(this) {
            cached ?: load(open)?.also { if (it.size <= 1024 * 1024) cached = it }
        }
    }

    private fun load(open: () -> InputStream?): ByteArray? {
        return try {
            val stream: InputStream = open() ?: return null
            stream.use { ins ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(32 * 1024)
                var total = 0L
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > limit) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (_: Throwable) {
            null
        }
    }
}
