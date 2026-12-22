package pico.onebot

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import pico.onebot.core.Config
import pico.onebot.core.PicoLog
import pico.onebot.media.MediaBase64
import pico.onebot.msg.MsgIdStore
import pico.onebot.net.ActionDispatch
import pico.onebot.net.OutboundText
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.Base64

class SecondPassTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun restartWithDeltaEvictionSequenceUpdateAndStaleGeneration() {
        val base = temp.newFile("msgid-1.json")
        val delta = File(base.path + ".delta")
        val original = List(10000) {
            MsgIdStore.Entry(it + 1, it + 10L, 0L, 2, "g", 123L, 123L, false)
        }
        val updated = MsgIdStore.Entry(2, 11L, 99L, 2, "g", 123L, 123L, true)
        val next = MsgIdStore.Entry(10001, 99999L, 123L, 2, "g", 123L, 123L, true)
        base.outputStream().use { MsgIdStore.writePayload(it, original, 10001, "new") }
        fun patch(checkpoint: String) {
            delta.outputStream().use { MsgIdStore.writePayload(it, listOf(next, updated), 10002, checkpoint) }
        }
        patch("old")
        assertEquals(1, MsgIdStore.readEntriesFromFile(base, 1)!!.entries.first().messageId)
        patch("new")
        val restored = MsgIdStore.readEntriesFromFile(base, 1)!!
        assertEquals(11002, restored.counter)
        assertEquals(10000, restored.entries.size)
        assertEquals(2, restored.entries.first().messageId)
        assertTrue(restored.entries.first().seqConfirmed)
        assertEquals(99L, restored.entries.first().msgSeq)
        assertEquals(10001, restored.entries.last().messageId)
        base.outputStream().use { MsgIdStore.writePayload(it, original, 10001) }
        assertEquals(11001, MsgIdStore.readEntriesFromFile(base, 1)!!.counter)
    }

    @Test fun incrementalFlushCompactsAndSeparatesAccounts() {
        val dir = Config::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val oldDir = dir.get(null)
        val level = PicoLog::class.java.getDeclaredField("minLevel").apply { isAccessible = true }
        val oldLevel = level.get(null)
        val timer = MsgIdStore::class.java.getDeclaredMethod("onFlushTimer").apply { isAccessible = true }
        val base = File(temp.root, "msgid-41.json")
        val delta = File(base.path + ".delta")
        try {
            level.set(null, 5)
            dir.set(null, temp.root)
            MsgIdStore.onSessionLost()
            MsgIdStore.switchAccount(41)
            fun add(id: Long) = MsgIdStore.assign(id, id, 2, "room", 100L, 10L)
            add(1)
            MsgIdStore.save()
            add(2)
            timer.invoke(MsgIdStore)
            assertTrue(delta.isFile)
            assertEquals(2, MsgIdStore.readEntriesFromFile(base, 41)!!.entries.size)
            for (i in 3L..130L) {
                add(i)
                if (i % 40L == 0L) timer.invoke(MsgIdStore)
            }
            timer.invoke(MsgIdStore)
            assertFalse(delta.exists())
            assertEquals(130, MsgIdStore.readEntriesFromFile(base, 41)!!.entries.size)
            add(131)
            timer.invoke(MsgIdStore)
            MsgIdStore.switchAccount(42)
            assertNull(MsgIdStore.byMsgId(131))
            assertFalse(delta.exists())
            MsgIdStore.switchAccount(41)
            assertNotNull(MsgIdStore.byMsgId(131))
            assertTrue(add(132).messageId > 1131)
        } finally {
            MsgIdStore.onSessionLost()
            dir.set(null, oldDir)
            level.set(null, oldLevel)
        }
    }

    @Test fun saturatedWorkersCannotBlockLocalQueries() {
        val pool = ActionDispatch()
        val release = CountDownLatch(1)
        try {
            val started = CountDownLatch(16)
            repeat(16) { pool.regular.execute { started.countDown(); release.await() } }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            val query = pool.parseSmall("""{"params":{"action":"get_file"},"action":"/get_status_async"}""")
            val read = pool.executor(query).submit<Int> { 42 }
            assertEquals(42, read.get(2, TimeUnit.SECONDS))
            val slow = pool.parseSmall("""{"action":"send_msg","params":{"action":"get_status"}}""")
            assertSame(pool.regular, pool.executor(slow))
            assertSame(pool.regular, pool.executor(pool.parseSmall("x".repeat(1025))))
        } finally {
            release.countDown()
            pool.local.shutdown()
            pool.regular.shutdown()
        }
    }

    @Test fun sharedPayloadAndBoundedMediaReads() {
        val msg = OutboundText("消息😄")
        assertSame(msg.bytes(), msg.bytes())
        assertEquals("消息😄", String(msg.bytes(), Charsets.UTF_8))
        val encoder = Base64.getEncoder()
        for (n in listOf(0, 1, 2, 3, 49151, 49152, 49153, 100000)) {
            val bytes = ByteArray(n) { it.toByte() }
            fun read(length: Int) = MediaBase64.encode(bytes.inputStream(), length.toLong(), 100001L) { block, count ->
                encoder.encode(block.copyOf(count))
            }
            assertEquals(encoder.encodeToString(bytes), read(n))
            assertTrue(runCatching { read(n + 1) }.isFailure)
            if (n > 0) assertTrue(runCatching { read(n - 1) }.isFailure)
        }
    }

    @Test fun newAndUpdatedMappingsDuringFullWriteSurviveAsDelta() {
        val dir = Config::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val oldDir = dir.get(null)
        val level = PicoLog::class.java.getDeclaredField("minLevel").apply { isAccessible = true }
        val oldLevel = level.get(null)
        val store = MsgIdStore::class.java
        val base = File(temp.root, "msgid-43.json")
        try {
            level.set(null, 5)
            dir.set(null, temp.root)
            MsgIdStore.onSessionLost()
            MsgIdStore.switchAccount(43)
            MsgIdStore.assign(1, 1, 2, "room", 100, 10)
            val capture = store.getDeclaredMethod("nextSave", File::class.java).apply { isAccessible = true }
            val snapshot = capture.invoke(MsgIdStore, base)
            MsgIdStore.assign(2, 2, 2, "room", 100, 11)
            MsgIdStore.updateSeq(1, 42)
            val persist = store.getDeclaredMethod("writeSnapshot", snapshot.javaClass).apply { isAccessible = true }
            assertEquals(true, persist.invoke(MsgIdStore, snapshot))
            store.getDeclaredMethod("onFlushTimer").apply { isAccessible = true }.invoke(MsgIdStore)
            assertTrue(File(base.path + ".delta").isFile)
            val entries = MsgIdStore.readEntriesFromFile(base, 43)!!.entries
            assertEquals(listOf(1L, 2L), entries.map { it.msgId })
            assertEquals(listOf(42L, 2L), entries.map { it.msgSeq })
        } finally {
            MsgIdStore.onSessionLost()
            dir.set(null, oldDir)
            level.set(null, oldLevel)
        }
    }

    @Test fun failedCheckpointIsRetriedBeforeWritingAnyDelta() {
        val dir = Config::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val oldDir = dir.get(null)
        val level = PicoLog::class.java.getDeclaredField("minLevel").apply { isAccessible = true }
        val oldLevel = level.get(null)
        val timer = MsgIdStore::class.java.getDeclaredMethod("onFlushTimer").apply { isAccessible = true }
        val base = File(temp.root, "msgid-44.json")
        try {
            level.set(null, 5)
            dir.set(null, temp.root)
            MsgIdStore.onSessionLost()
            MsgIdStore.switchAccount(44)
            MsgIdStore.assign(1, 1, 2, "room", 100, 10)
            assertTrue(base.mkdir())
            val errors = MsgIdStore.stats().getLong("write_errors")
            timer.invoke(MsgIdStore)
            assertEquals(errors + 1, MsgIdStore.stats().getLong("write_errors"))
            assertTrue(base.delete())
            MsgIdStore.assign(2, 2, 2, "room", 100, 11)
            timer.invoke(MsgIdStore)
            assertFalse(File(base.path + ".delta").exists())
            assertEquals(listOf(1L, 2L), MsgIdStore.readEntriesFromFile(base, 44)!!.entries.map { it.msgId })
        } finally {
            MsgIdStore.onSessionLost()
            dir.set(null, oldDir)
            level.set(null, oldLevel)
        }
    }
}
