package pico.onebot.core

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.*

class RateQueueBenchmark {
    @Test fun queueBehindLimitedSends() {
        assumeTrue(System.getenv("PICO_BENCH") == "1")
        val pool = Executors.newFixedThreadPool(16)
        val samples = List(2) { mutableListOf<Long>() }
        try {
            repeat(23) { round ->
                for (mode in listOf(round % 2, 1 - round % 2)) {
                    val limiter = RateLimiter(1)
                    check(limiter.acquire(0))
                    val done = CountDownLatch(16)
                    val start = System.nanoTime()
                    repeat(16) {
                        pool.execute {
                            if (mode == 0) {
                                if (!limiter.acquire(80)) done.countDown()
                            } else {
                                ActionSuspension.start({ limiter.acquireSuspending(80) }) {
                                    if (!it.getOrThrow()) done.countDown()
                                }
                            }
                        }
                    }
                    val delay = pool.submit<Long> { System.nanoTime() - start }.get(2, TimeUnit.SECONDS)
                    check(done.await(2, TimeUnit.SECONDS))
                    if (round >= 2) samples[mode].add(delay / 1000)
                }
            }
            for ((i, values) in samples.withIndex()) {
                values.sort()
                println("RATE_QUEUE async=${i == 1} p50_us=${values[10]} p95_us=${values[19]}")
            }
        } finally { pool.shutdownNow() }
    }
}
