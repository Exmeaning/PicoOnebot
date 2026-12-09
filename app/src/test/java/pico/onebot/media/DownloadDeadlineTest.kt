package pico.onebot.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class DownloadDeadlineTest {

    private class FakeClock(start: Long = 1_000_000_000L) {
        val now = AtomicLong(start)
        fun advanceMs(ms: Long) { now.addAndGet(ms * 1_000_000L) }
    }

    @Test
    fun remainingAndExpiry() {
        val clock = FakeClock()
        val d = DownloadDeadline(120_000L) { clock.now.get() }
        assertEquals(120_000L, d.remainingMs())
        assertFalse(d.isExpired())
        clock.advanceMs(119_999L)
        assertEquals(1L, d.remainingMs())
        assertFalse(d.isExpired())
        clock.advanceMs(1L)
        assertEquals(0L, d.remainingMs())
        assertTrue(d.isExpired())
    }

    @Test
    fun checkThrowsRecognizableErrorAfterDeadline() {
        val clock = FakeClock()
        val d = DownloadDeadline(10_000L) { clock.now.get() }
        d.check()
        clock.advanceMs(10_001L)
        try {
            d.check()
            fail("应当抛出超时")
        } catch (e: MediaFiles.ResolveError) {
            assertTrue(e.message!!.startsWith("下载超时"))
        }
    }

    @Test
    fun clampTimeoutNeverReturnsZero() {
        val clock = FakeClock()
        val d = DownloadDeadline(20_000L) { clock.now.get() }
        assertEquals(15_000, d.clampTimeout(15_000))
        clock.advanceMs(10_000L)
        assertEquals(10_000, d.clampTimeout(15_000))
        clock.advanceMs(20_000L)
        // HttpURLConnection 里 0 表示无限等待,过期后也必须是正数
        assertEquals(1, d.clampTimeout(15_000))
    }

    @Test
    fun attachAfterExpiryClosesImmediately() {
        val clock = FakeClock()
        val d = DownloadDeadline(1_000L) { clock.now.get() }
        clock.advanceMs(2_000L)
        var closed = false
        d.attach { closed = true }
        assertTrue(closed)
    }

    @Test
    fun watchdogClosesAttachedConnection() {
        val d = DownloadDeadline(50L)
        val latch = CountDownLatch(1)
        d.start()
        try {
            d.attach { latch.countDown() }
            assertTrue("看门狗应在截止时间到达后关闭连接", latch.await(5, TimeUnit.SECONDS))
            assertTrue(d.isExpired())
        } finally {
            d.cancel()
        }
    }

    @Test
    fun cancelledWatchdogDoesNotClose() {
        val d = DownloadDeadline(100L)
        val latch = CountDownLatch(1)
        d.start()
        d.attach { latch.countDown() }
        d.cancel()
        assertFalse(latch.await(300, TimeUnit.MILLISECONDS))
    }
}
