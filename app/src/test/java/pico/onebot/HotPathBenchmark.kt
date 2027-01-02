package pico.onebot

import org.junit.Assume.assumeTrue
import org.junit.Test
import pico.onebot.msg.MsgCodec
import pico.onebot.msg.MsgIdStore
import pico.onebot.net.EmbeddedWebui
import pico.onebot.net.WsFrame
import java.io.OutputStream
import java.util.zip.CRC32

/** Opt-in HotSpot benchmark. Use the same test class on both revisions. */
class HotPathBenchmark {
    @Volatile private var result: Any? = null

    private val sink = object : OutputStream() {
        val crc = CRC32()
        override fun write(b: Int) = crc.update(b)
        override fun write(b: ByteArray, off: Int, len: Int) = crc.update(b, off, len)
    }

    @Test fun measure() {
        assumeTrue(System.getenv("PICO_BENCH") == "1")
        val entries = List(10_000) {
            MsgIdStore.Entry(it + 1, Long.MAX_VALUE - it, it.toLong(), 2,
                "u_group_" + it % 50, 100000L + it, 1797900000L, it % 8 != 0)
        }
        sample("snapshot10k", 1) { MsgIdStore.writePayload(sink, entries, 10001) }
        val asset = ByteArray(428058) { it.toByte() }
        val web = EmbeddedWebui(16L * 1024 * 1024)
        sample("webui", 16) {
            val bytes = checkNotNull(web.read { asset.inputStream() })
            sink.write(bytes)
        }
        val plain = "你好 OneBot 消息内容 sample 123 ".repeat(12)
        val mixed = "你好&amp;[CQ:at,qq=12345] [CQ:image,file=a&#44;b,url=https://example.org/a?x=y&amp;z=b]".repeat(8)
        val encoded = MsgCodec.parseCq(mixed)
        sample("textRoundTrip", 3000) { result = MsgCodec.toCq(MsgCodec.parseCq(plain)) }
        sample("cqParse", 500) { result = MsgCodec.parseCq(mixed) }
        sample("cqFormat", 1000) { result = MsgCodec.toCq(encoded) }
        val nested = "[CQ:".repeat(2048) + "face,id=1]"
        sample("nested", 20) { result = MsgCodec.parseCq(nested) }
        val frame = ByteArray(4 * 1024 * 1024) { it.toByte() }
        sample("masked4M", 3) { WsFrame.write(sink, WsFrame.OP_TEXT, frame, true) }
        result = sink.crc.value
    }

    private fun sample(name: String, n: Int, op: () -> Unit) {
        // The Android compile classpath omits the JDK management interfaces.
        val bean = Class.forName("java.lang.management.ManagementFactory")
            .getMethod("getThreadMXBean").invoke(null)
        val type = Class.forName("com.sun.management.ThreadMXBean")
        val allocated = type.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        val cpuTime = type.getMethod("getCurrentThreadCpuTime")
        val id = Thread.currentThread().id
        val wall = LongArray(41)
        val cpu = LongArray(wall.size)
        val alloc = LongArray(wall.size)
        repeat(if (n >= 20) 65 else 15) { repeat(n) { op() } }
        for (i in wall.indices) {
            val bytes = (allocated.invoke(bean, id) as Long)
            val startCpu = (cpuTime.invoke(bean) as Long)
            val start = System.nanoTime()
            repeat(n) { op() }
            wall[i] = (System.nanoTime() - start) / n
            cpu[i] = ((cpuTime.invoke(bean) as Long) - startCpu) / n
            alloc[i] = ((allocated.invoke(bean, id) as Long) - bytes) / n
        }
        wall.sort()
        println("PICO_BENCH $name ns=" + wall[20] + " p95=" + wall[38] +
            " cpu_ns=" + cpu.sorted()[20] + " bytes=" + alloc.sorted()[20])
    }
}
