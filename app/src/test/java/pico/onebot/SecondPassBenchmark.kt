package pico.onebot

import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pico.onebot.msg.MsgIdStore
import pico.onebot.net.ActionDispatch
import pico.onebot.net.OutboundText
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

/** Perf1 full snapshots and two independent encoders versus perf2 on identical inputs. */
class SecondPassBenchmark {
    @get:Rule val dir = TemporaryFolder()

    @Test fun paired() {
        assumeTrue(System.getenv("PICO_BENCH") == "1")
        val events = "中英文 sample 👋".repeat(1024)
        val crc = CRC32()
        val dispatch = ActionDispatch()
        val timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
        try {
            for (run in 1..4) {
                for (second in if (run % 2 == 1) listOf(false, true) else listOf(true, false)) {
                    val label = if (second) "perf2" else "perf1"
                    val query = """{"action":"get_status","echo":1}"""
                    val queue = LongArray(5) {
                        val blocked = CountDownLatch(16)
                        val release = CountDownLatch(1)
                        repeat(16) {
                            dispatch.regular.execute {
                                blocked.countDown()
                                release.await(2, TimeUnit.SECONDS)
                            }
                        }
                        check(blocked.await(3, TimeUnit.SECONDS))
                        timer.schedule({ release.countDown() }, 100L, TimeUnit.MILLISECONDS)
                        val now = System.nanoTime()
                        val pool = if (second) dispatch.executor(dispatch.parseSmall(query)) else dispatch.regular
                        val elapsed = pool.submit<Long> { System.nanoTime() - now }.get(2, TimeUnit.SECONDS)
                        check(release.await(2, TimeUnit.SECONDS))
                        elapsed
                    }.sorted()
                    val encodeStart = System.nanoTime()
                    repeat(1000) {
                        if (second) {
                            val shared = OutboundText(events)
                            repeat(2) { crc.update(shared.bytes()) }
                        } else {
                            repeat(2) { crc.update(events.toByteArray(Charsets.UTF_8)) }
                        }
                    }
                    val encodeNs = (System.nanoTime() - encodeStart) / 1000
                    fun entry(i: Int) = MsgIdStore.Entry(i, i.toLong(), i.toLong(), 2, "group", 42, 123)
                    val entries = (1..10000).map(::entry).toMutableList()
                    val base = File(dir.root, "$label.json")
                    val patch = File(dir.root, "$label.json.delta")
                    val id = "11111111-1111-1111-1111-111111111111"
                    val changes = mutableListOf<MsgIdStore.Entry>()
                    val times = LongArray(131)
                    var bytes = 0L
                    for (index in times.indices) {
                        if (index > 0) {
                            entries.removeAt(0)
                            entries.add(entry(10000 + index))
                            changes.add(entries.last())
                        }
                        val full = !second || index == 0 || changes.size > 128
                        val target = if (full) base else patch
                        val start = System.nanoTime()
                        val tmp = File.createTempFile("msg", ".tmp", dir.root)
                        tmp.outputStream().use {
                            MsgIdStore.writePayload(it, if (full) entries else changes, 10001 + index,
                                if (second) id else null)
                            it.fd.sync()
                        }
                        check(tmp.renameTo(target))
                        if (full) {
                            changes.clear()
                            patch.delete()
                        }
                        times[index] = System.nanoTime() - start
                        bytes += target.length()
                    }
                    val recovered = MsgIdStore.readEntriesFromFile(base, 42)!!
                    check(recovered.entries.map { it.msgId } == entries.map { it.msgId })
                    times.sort()
                    println("P2 $run $label bytes=$bytes p50_ns=" + times[65] + " p95_ns=" + times[124] +
                        " blocked_ns=" + queue[2] + " encode_ns=$encodeNs crc=" + crc.value)
                }
            }
        } finally {
            timer.shutdownNow()
            dispatch.regular.shutdownNow()
            dispatch.local.shutdownNow()
        }
    }
}
