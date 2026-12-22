package pico.onebot

import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import org.junit.Assume.assumeTrue
import org.junit.Test
import pico.onebot.kernel.*
import pico.onebot.msg.MsgCodec
import pico.onebot.msg.MsgIdStore

/** Use this same source on perf4 and perf5. No network, no account file, no event consumers. */
class InboundReplayBenchmark {
    @Test fun replay() {
        assumeTrue(System.getenv("PICO_BENCH") == "1")
        val epoch = KernelGate.currentEpoch()
        val handler = MsgPipeline::class.java.getDeclaredMethod("handleIncoming",
            MsgRecord::class.java, Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType
        ).apply { isAccessible = true }
        val records = List(256) { i ->
            MsgRecord().apply {
                chatType = if (i % 4 == 0) 1 else 2
                peerUid = if (chatType == 1) "u_test" else "333"
                peerUin = if (chatType == 1) 123456 else 333
                senderUin = 123456
                senderUid = "u_test"
                sendNickName = "Replay"
                msgTime = 1797900000L
                elements = arrayListOf(MsgCodec.text("你好 #$i [sample] & text".repeat(4)))
            }
        }
        val bean = Class.forName("java.lang.management.ManagementFactory")
            .getMethod("getThreadMXBean").invoke(null)
        val type = Class.forName("com.sun.management.ThreadMXBean")
        val allocated = type.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        val cpuTime = type.getMethod("getCurrentThreadCpuTime")
        val id = Thread.currentThread().id
        val cpu = mutableListOf<Long>()
        val alloc = mutableListOf<Long>()
        val wall = mutableListOf<Long>()
        var seq = 100000L
        val logLevel = pico.onebot.core.PicoLog::class.java.getDeclaredField("minLevel").apply { isAccessible = true }
        val originalLevel = logLevel.get(null)
        pico.onebot.core.PicoLog.setMinLevel("error")
        val identity = listOf("selfUidCache", "selfUinCache").map {
            KernelGate::class.java.getDeclaredField(it).apply { isAccessible = true }
        }
        val original = identity.map { it.get(null) }
        identity[0].set(null, "u_bot")
        identity[1].set(null, 12345L)
        MsgIdStore.onSessionLost()
        MsgPipeline.reset()
        val before = MsgPipeline.stats().getLong("converted")
        try {
            repeat(161) { round ->
                val bytes = allocated.invoke(bean, id) as Long
                val startCpu = cpuTime.invoke(bean) as Long
                val start = System.nanoTime()
                for (rec in records) {
                    rec.msgId = ++seq
                    rec.msgSeq = seq
                    handler.invoke(MsgPipeline, rec, epoch, false)
                }
                if (round >= 80) {
                    wall.add((System.nanoTime() - start) / records.size)
                    cpu.add(((cpuTime.invoke(bean) as Long) - startCpu) / records.size)
                    alloc.add(((allocated.invoke(bean, id) as Long) - bytes) / records.size)
                }
            }
            check(MsgPipeline.stats().getLong("converted") - before == 161L * records.size)
            println("INBOUND cpu_ns=${cpu.sorted()[40]} bytes=${alloc.sorted()[40]} wall_ns=${wall.sorted()[40]} p95_batch_ns_per_record=${wall.sorted()[76]}")
        } finally {
            MsgPipeline.reset()
            MsgIdStore.onSessionLost()
            GroupMemberStore.reset()
            ReadReporter.reset()
            MsgWatchdog.reset()
            NickStore.reset()
            identity.forEachIndexed { i, field -> field.set(null, original[i]) }
            logLevel.set(null, originalLevel)
        }
    }
}
