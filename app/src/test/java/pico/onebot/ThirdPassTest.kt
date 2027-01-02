package pico.onebot

import org.junit.Assert.*
import org.junit.Test
import pico.onebot.core.ActionSuspension
import pico.onebot.core.Promise
import pico.onebot.core.TextCache
import pico.onebot.media.EncodedInput
import pico.onebot.media.InFlight
import pico.onebot.media.MediaFiles
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.*

class ThirdPassTest {
    @Test fun releaseWorkerWhileAwaitingAndResumeExactlyOnce() {
        val executor = Executors.newSingleThreadExecutor()
        val promises = List(32) { Promise<Int>() }
        val results = LinkedBlockingQueue<Int>()
        try {
            for (p in promises) executor.execute {
                ActionSuspension.start({ ActionSuspension.waitFor(p, 5000) }) {
                    results.add(it.getOrThrow() ?: -1)
                }
            }
            assertEquals(42, executor.submit<Int> { 42 }.get(1, TimeUnit.SECONDS))
            promises.forEachIndexed { i, p -> p.resolve(i); p.resolve(999) }
            assertEquals(promises.indices.toList(), List(32) { results.poll(2, TimeUnit.SECONDS) }.sorted())
            val late = Promise<Int>()
            ActionSuspension.start({ ActionSuspension.waitFor(late, 15) }) {
                results.add(it.getOrThrow() ?: -1)
            }
            assertEquals(-1, results.poll(2, TimeUnit.SECONDS))
            late.resolve(3)
            assertNull(results.poll(50, TimeUnit.MILLISECONDS))
            assertEquals(3, ActionSuspension.sync { ActionSuspension.waitFor(late, 1) })
        } finally { executor.shutdownNow() }
    }

    @Test fun trimAccountsForReplacementRecencyAndOversizedValues() {
        val c = TextCache(20, 215)
        c["a"] = "12"
        c["b"] = "12"
        assertEquals("12", c["a"])
        c["c"] = "12"
        assertNull(c["b"])
        c["a"] = "5"
        assertEquals(202L, c.bytes)
        c["big"] = "0".repeat(400)
        assertEquals(2, c.size)
        c.trim(101)
        assertEquals("5", c["a"])
        assertEquals(100L, c.bytes)
    }

    @Test fun followerDeadlineAndTransferIsolation() {
        val active = InFlight<String, Int>()
        val worker = Executors.newSingleThreadExecutor()
        val start = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val owner = worker.submit<Int> {
                active.run("a", 1000) { start.countDown(); release.await(); 7 }
            }
            assertTrue(start.await(1, TimeUnit.SECONDS))
            assertTrue(runCatching { active.run("a", 10) { error("duplicate") } }.exceptionOrNull() is TimeoutException)
            assertEquals(4, active.run("b", 500) { 4 })
            release.countDown()
            assertEquals(7, owner.get(2, TimeUnit.SECONDS))
            assertEquals(9, active.run("a", 500) { 9 })
        } finally { release.countDown(); worker.shutdownNow() }
    }

    @Test fun decodeAndDigestAcrossChunksAndEnforceCeiling() {
        val data = ByteArray(300001) { (it * 17).toByte() }
        val raw = "base64://" + java.util.Base64.getMimeEncoder().encodeToString(data)
        fun copy(limit: Long): ByteArray {
            val out = ByteArrayOutputStream()
            val md = MessageDigest.getInstance("MD5")
            val input = java.util.Base64.getMimeDecoder().wrap(EncodedInput(raw, 9))
            MediaFiles.copyLimited(input, out, null, md, limit)
            assertArrayEquals(MessageDigest.getInstance("MD5").digest(data), md.digest())
            return out.toByteArray()
        }
        assertArrayEquals(data, copy(data.size.toLong()))
        assertTrue(runCatching { copy(65537) }.exceptionOrNull() is MediaFiles.ResolveError)
    }
}
