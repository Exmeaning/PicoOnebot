package pico.onebot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 群公告等同群并发请求的底层合并器：只启动一次内核请求、共享结果，
 * 并在 reset/错误回调时立即唤醒所有等待者。
 */
class CoalescingWaitersTest {

    @Test
    fun concurrentCallersShareSingleStartAndResult() {
        val coalescer = CoalescingWaiters<Int, String>()
        val pool = Executors.newFixedThreadPool(2)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val starts = AtomicInteger()
        val start: ((Int, String) -> Unit) -> Unit = {
            starts.incrementAndGet()
            started.countDown()
            release.await(2, TimeUnit.SECONDS)
        }
        try {
            val first = pool.submit<CoalescingWaiters.Outcome<String>?> {
                coalescer.await(1, 2_000L, start)
            }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            val second = pool.submit<CoalescingWaiters.Outcome<String>?> {
                coalescer.await(1, 2_000L, start)
            }
            // 给第二个调用者进入 await 并挂到同一个 waiter 上留出时间。
            Thread.sleep(100)
            release.countDown()
            coalescer.complete(1, CoalescingWaiters.Outcome.Success("ok"))
            val a = first.get(2, TimeUnit.SECONDS) as CoalescingWaiters.Outcome.Success<String>
            val b = second.get(2, TimeUnit.SECONDS) as CoalescingWaiters.Outcome.Success<String>
            assertEquals("ok", a.value)
            assertEquals("ok", b.value)
            assertEquals(1, starts.get())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun kernelFailureWakesAllWaitersImmediately() {
        val coalescer = CoalescingWaiters<Int, String>()
        val pool = Executors.newSingleThreadExecutor()
        val failRef = AtomicReference<(Int, String) -> Unit>()
        val started = CountDownLatch(1)
        try {
            val future = pool.submit<CoalescingWaiters.Outcome<String>?> {
                coalescer.await(7, 5_000L) { fail ->
                    failRef.set(fail)
                    started.countDown()
                }
            }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            failRef.get().invoke(42, "kernel rejected")
            val outcome = future.get(1, TimeUnit.SECONDS) as CoalescingWaiters.Outcome.Failed
            assertEquals(42, outcome.code)
            assertEquals("kernel rejected", outcome.message)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun resetCancelsWaiter() {
        val coalescer = CoalescingWaiters<Int, String>()
        val pool = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        try {
            val future = pool.submit<CoalescingWaiters.Outcome<String>?> {
                coalescer.await(3, 5_000L) { _ -> started.countDown() }
            }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            coalescer.reset()
            val outcome = future.get(1, TimeUnit.SECONDS)
            assertTrue(outcome is CoalescingWaiters.Outcome.Cancelled)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun timedOutCallersLateFailureDoesNotCancelRetry() {
        val coalescer = CoalescingWaiters<Int, String>()
        val failedStart = AtomicReference<(Int, String) -> Unit>()
        // A 在 30ms 内没有结果/失败，超时离开并移除自己的 waiter。
        assertNull(coalescer.await(1, 30L) { fail -> failedStart.set(fail) })

        val pool = Executors.newSingleThreadExecutor()
        val retryStarted = CountDownLatch(1)
        try {
            // B 在同一 key 上发起新请求，捕获新的 waiter。
            val retry = pool.submit<CoalescingWaiters.Outcome<String>?> {
                coalescer.await(1, 2_000L) { _ -> retryStarted.countDown() }
            }
            assertTrue(retryStarted.await(1, TimeUnit.SECONDS))

            // A 的内核失败回调迟到：不能删 B 的等待项，也不能把 A 的错误塞给 B。
            failedStart.get().invoke(42, "stale kernel error")
            coalescer.complete(1, CoalescingWaiters.Outcome.Success("retry ok"))
            val outcome = retry.get(1, TimeUnit.SECONDS) as CoalescingWaiters.Outcome.Success<String>
            assertEquals("retry ok", outcome.value)
        } finally {
            pool.shutdownNow()
        }
    }
}
