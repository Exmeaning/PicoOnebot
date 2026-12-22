package pico.onebot

import org.junit.Assume.assumeTrue
import org.junit.Test
import pico.onebot.core.ActionSuspension
import pico.onebot.core.Promise
import java.util.concurrent.*

/** Measures a regular queue probe behind delayed callbacks, excluding the fast query pool. */
class ThirdPassBenchmark {
    @Test fun queueDelay() {
        assumeTrue(System.getenv("PICO_BENCH") == "1")
        val workers = Executors.newFixedThreadPool(16)
        val timer = Executors.newSingleThreadScheduledExecutor()
        fun run(async: Boolean): Long {
            val done = CountDownLatch(16)
            val start = System.nanoTime()
            repeat(16) {
                workers.execute {
                    val p = Promise<Int>()
                    timer.schedule({ p.resolve(1) }, 50, TimeUnit.MILLISECONDS)
                    if (async) {
                        ActionSuspension.start({ ActionSuspension.waitFor(p, 2000) }) {
                            if (it.getOrThrow() == 1) done.countDown()
                        }
                    } else if (p.await(2000) == 1) done.countDown()
                }
            }
            val elapsed = workers.submit<Long> { System.nanoTime() - start }.get(3, TimeUnit.SECONDS)
            check(done.await(3, TimeUnit.SECONDS))
            return elapsed
        }
        try {
            val samples = listOf(mutableListOf<Long>(), mutableListOf<Long>())
            repeat(23) { i ->
                for (mode in listOf(i % 2, 1 - i % 2)) {
                    val elapsed = run(mode == 1)
                    if (i >= 2) samples[mode].add(elapsed)
                }
            }
            for ((i, values) in samples.withIndex()) {
                values.sort()
                println("PICO_QUEUE async=${i == 1} p50_us=${values[10]/1000} p95_us=${values[19]/1000}")
            }
        } finally {
            workers.shutdownNow()
            timer.shutdownNow()
        }
    }
}
