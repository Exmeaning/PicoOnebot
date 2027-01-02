package pico.onebot.media

import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** No URL cache after completion. Followers have their own deadline and cannot cancel the owner. */
internal class InFlight<K : Any, V : Any> {
    private val active = ConcurrentHashMap<K, FutureTask<V>>()

    fun run(key: K, timeoutMs: Long, block: () -> V): V {
        val task = FutureTask<V> { block() }
        val existing = active.putIfAbsent(key, task)
        try {
            if (existing != null) return existing.get(timeoutMs, TimeUnit.MILLISECONDS)
            task.run()
            return task.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } finally {
            if (existing == null) active.remove(key, task)
        }
    }
}

/** ASCII view for Android Base64InputStream. Avoid copying the entire encoded string. */
internal class EncodedInput(private val source: String, private var start: Int) : InputStream() {
    override fun read(): Int {
        if (start == source.length) return -1
        val ch = source[start++]
        return if (ch.code < 128) ch.code else 32
    }

    override fun read(buffer: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || off > buffer.size - len) throw IndexOutOfBoundsException()
        if (len == 0) return 0
        val count = minOf(source.length - start, len)
        if (count == 0) return -1
        for (i in 0 until count) buffer[off + i] = read().toByte()
        return count
    }
}
