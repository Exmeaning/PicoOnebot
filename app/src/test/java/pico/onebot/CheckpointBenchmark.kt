package pico.onebot

import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pico.onebot.msg.MsgIdStore
import java.io.File

class CheckpointBenchmark {
    @get:Rule val temp = TemporaryFolder()

    @Test fun phases() {
        assumeTrue(System.getenv("PICO_BENCH") == "1")
        val id = "12345678-1234-1234-1234-123456789abc"
        val all = (1..10020).associateWith {
            MsgIdStore.Entry(it, it.toLong(), it.toLong(), 2, "group", 123, 123)
        }
        val inputs = listOf(all.filterKeys { it > 20 }, all.filterKeys { it > 10000 })
        val data = List(2) { Array(6) { mutableListOf<Long>() } }
        val base = File(temp.root, "messages")
        base.outputStream().use { MsgIdStore.writePayload(it, all.values.take(10000), 10001, id) }
        repeat(26) { round ->
            for (mode in listOf(round % 2, 1 - round % 2)) {
                val dest = File(temp.root, if (mode == 0) "full" else "messages.delta")
                val start = System.nanoTime()
                val rows = ArrayList(inputs[mode].values)
                val copy = System.nanoTime() - start
                val tmp = File.createTempFile("save", ".tmp", temp.root)
                val stages = tmp.outputStream().use { stream ->
                    val timed = MsgIdStore.TimedOutput(stream)
                    val encodeAt = System.nanoTime()
                    MsgIdStore.writePayload(timed, rows, 10021, id)
                    val syncAt = System.nanoTime()
                    stream.fd.sync()
                    longArrayOf(copy, syncAt - encodeAt - timed.nanos, timed.nanos, System.nanoTime() - syncAt)
                }
                val renameAt = System.nanoTime()
                check(tmp.renameTo(dest))
                val end = System.nanoTime()
                if (round >= 5) (stages + (end - renameAt) + (end - start)).forEachIndexed { i, ns ->
                    data[mode][i].add(ns)
                }
            }
        }
        for (mode in 0..1) {
            val dest = File(temp.root, if (mode == 0) "full" else "messages.delta")
            val restored = MsgIdStore.readEntriesFromFile(if (mode == 0) dest else base, 77)!!
            check(restored.entries.map { it.messageId } == (21..10020).toList())
            println("PHASES mode=$mode bytes=${dest.length()} median_ns=" +
                data[mode].map { it.sorted()[10] } + " p95_ns=" + data[mode].last().sorted()[19])
        }
    }
}
