package pico.onebot

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pico.onebot.core.Config
import pico.onebot.core.PicoLog
import pico.onebot.msg.MsgIdStore
import java.io.File
import java.util.UUID

class CheckpointResumeTest {
    @get:Rule val temp = TemporaryFolder()

    private val id = UUID.randomUUID().toString()
    private fun entry(i: Int, seq: Long = i.toLong()) =
        MsgIdStore.Entry(i, i.toLong(), seq, 2, "room", 123L, 123L)

    private fun write(file: File, rows: List<MsgIdStore.Entry>, counter: Int, key: String = id) {
        file.outputStream().use { MsgIdStore.writePayload(it, rows, counter, key) }
    }

    @Test fun stalePatchOrIncompleteBaseCannotBeExtended() {
        val base = temp.newFile("base.json")
        val patch = File(base.path + ".delta")
        write(base, listOf(entry(1)), 2)
        assertEquals(id, MsgIdStore.readEntriesFromFile(base, 1)!!.checkpoint)
        write(patch, listOf(entry(2)), 3, UUID.randomUUID().toString())
        assertNull(MsgIdStore.readEntriesFromFile(base, 1)!!.checkpoint)
        patch.delete()
        write(base, listOf(entry(1), entry(1)), 2)
        assertNull(MsgIdStore.readEntriesFromFile(base, 1)!!.checkpoint)
    }

    @Test fun restartKeepsOldPatchAndNewRowsIncludingEvictionAndAccountSwitch() {
        val dir = Config::class.java.getDeclaredField("dataDir").apply { isAccessible = true }
        val oldDir = dir.get(null)
        val level = PicoLog::class.java.getDeclaredField("minLevel").apply { isAccessible = true }
        val oldLevel = level.get(null)
        val base = File(temp.root, "msgid-77.json")
        val delta = File(base.path + ".delta")
        write(base, (1..10000).map { entry(it) }, 10001)
        write(delta, listOf(entry(7, 20007), entry(10001)), 10002)
        val original = base.readBytes()
        val timer = MsgIdStore::class.java.getDeclaredMethod("onFlushTimer").apply { isAccessible = true }
        try {
            level.set(null, 5)
            dir.set(null, temp.root)
            MsgIdStore.onSessionLost()
            MsgIdStore.switchAccount(77)
            assertEquals(20007L, MsgIdStore.byMsgId(7)!!.msgSeq)
            val next = MsgIdStore.assign(10002, 10002, 2, "room", 123, 123)
            assertEquals(11002, next.messageId)
            timer.invoke(MsgIdStore)
            assertArrayEquals(original, base.readBytes())
            // Reload committed files without a graceful save, as after a process kill.
            val recovered = MsgIdStore.readEntriesFromFile(base, 77)!!
            assertEquals(12003, recovered.counter)
            assertEquals(3, recovered.entries.first().messageId)
            assertEquals(listOf(7, 10001, 11002), recovered.pending.map { it.messageId })
            assertEquals(20007L, recovered.entries.first { it.messageId == 7 }.msgSeq)
            MsgIdStore.switchAccount(78)
            assertNull(MsgIdStore.byMsgId(10002))
            assertFalse(delta.exists())
            MsgIdStore.switchAccount(77)
            assertEquals(11002, MsgIdStore.byMsgId(10002)!!.messageId)
        } finally {
            MsgIdStore.onSessionLost()
            dir.set(null, oldDir)
            level.set(null, oldLevel)
        }
    }
}
