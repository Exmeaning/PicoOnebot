package pico.onebot.net

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class WsBatchTest {
    private class Capture : OutputStream() {
        val stream = ByteArrayOutputStream()
        val writes = LinkedBlockingQueue<ByteArray>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        override fun write(b: Int) = stream.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = stream.write(b, off, len)
        override fun flush() {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            writes.add(stream.toByteArray())
            stream.reset()
        }
    }

    @Test fun burstAndLargeFrameKeepOrderAndIndividualMasking() {
        for (mask in listOf(true, false)) {
            val capture = Capture()
            val conn = WsConn(Socket(), byteArrayOf().inputStream(), capture, "test", WsConn.Role.BOTH, mask)
            try {
                val values = List(129) { if (it == 65) "大".repeat(70000) else "hello-$it" }
                assertTrue(conn.sendText(values.first()))
                assertTrue(capture.started.await(2, TimeUnit.SECONDS))
                for (i in 1 until values.size) assertTrue(conn.sendText(values[i]))
                capture.release.countDown()
                val result = mutableListOf<String>()
                var flushes = 0
                while (result.size < values.size) {
                    val stream = checkNotNull(capture.writes.poll(3, TimeUnit.SECONDS)).inputStream()
                    flushes++
                    while (stream.available() > 0) {
                        val frame = WsFrame.read(stream, requireMask = mask)
                        assertEquals(WsFrame.OP_TEXT, frame.opcode)
                        result.add(String(frame.payload, Charsets.UTF_8))
                    }
                }
                assertEquals(values, result)
                assertEquals(10, flushes)
                assertEquals(128, conn.stats().getInt("queue_high"))
                repeat(100) {
                    assertTrue(conn.sendText("single-$it"))
                    val wire = checkNotNull(capture.writes.poll(1, TimeUnit.SECONDS))
                    assertEquals("single-$it", String(WsFrame.read(wire.inputStream(), mask).payload, Charsets.UTF_8))
                }
            } finally {
                capture.release.countDown()
                conn.close()
            }
            assertFalse(conn.sendText("late"))
        }
    }

    @Test fun delayedWakeKeepsBothPeersOrderedAndSeparatesDirectTraffic() {
        val streams = List(2) { Capture().apply { release.countDown() } }
        val peers = streams.map { WsConn(Socket(), byteArrayOf().inputStream(), it, "test", WsConn.Role.BOTH, true) }
        try {
            val writer = WsConn::class.java.getDeclaredField("writer").apply { isAccessible = true }
            val warm = WsConn::class.java.getDeclaredField("steadyAt").apply { isAccessible = true }
            for (peer in peers) {
                val thread = writer.get(peer) as Thread
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (thread.state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) Thread.sleep(1)
                assertEquals(Thread.State.TIMED_WAITING, thread.state)
                warm.setLong(peer, System.nanoTime() - 1)
            }
            val pending = mutableListOf<WsConn.Queued>()
            val shared = OutboundText("event")
            for (peer in peers) {
                assertTrue(peer.enqueue(shared, pending))
                assertTrue(peer.sendText("reply"))
            }
            assertEquals(2, pending.size)
            // 前一个对端延迟唤醒，后一个仍可独立完成。
            for (i in 1 downTo 0) {
                pending[i].wake()
                val input = checkNotNull(streams[i].writes.poll(2, TimeUnit.SECONDS)).inputStream()
                for (value in listOf("event", "reply")) {
                    assertEquals(value, String(WsFrame.read(input, true).payload, Charsets.UTF_8))
                }
                assertEquals(0, input.available())
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (peers[i].stats().getLong("frames") < 2 && System.nanoTime() < deadline) Thread.sleep(1)
                val steady = peers[i].stats().getJSONObject("steady")
                for (key in listOf("queue", "direct_queue", "wake_to_dequeue", "io", "total")) {
                    assertEquals(key, 1L, steady.getJSONObject(key).getLong("count"))
                }
            }
        } finally {
            peers.forEach { it.close() }
        }
    }

    @Test fun blockedWriterClosesOnOverflowAndRejectsSubsequentFrames() {
        val capture = Capture()
        val conn = WsConn(Socket(), byteArrayOf().inputStream(), capture, "slow", WsConn.Role.BOTH, false)
        val level = pico.onebot.core.PicoLog::class.java.getDeclaredField("minLevel").apply { isAccessible = true }
        val previous = level.get(null)
        try {
            level.set(null, 5)
            assertTrue(conn.sendText("start"))
            assertTrue(capture.started.await(2, TimeUnit.SECONDS))
            repeat(1024) { assertTrue(conn.sendText("queued")) }
            assertFalse(conn.sendText("overflow"))
            assertTrue(conn.closed)
            assertEquals(1L, conn.overflowCount())
            assertFalse(conn.sendText("late"))
        } finally {
            capture.release.countDown()
            conn.close()
            level.set(null, previous)
        }
    }

    @Test fun trimmedPageIsReloadedWhileExistingReadersKeepTheirData() {
        val cache = EmbeddedWebui(1000)
        val original = cache.read { "page".byteInputStream() }!!
        assertSame(original, cache.read { error("cache miss") })
        cache.trim()
        assertEquals(0, cache.cachedBytes())
        assertArrayEquals(original, cache.read { "page".byteInputStream() })
    }
}
