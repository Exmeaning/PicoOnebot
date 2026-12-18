package pico.onebot.msg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 发送时的占位 seq 不能抢走更早消息的 seq 反查。未绑定账号文件(file==null),不会落盘。
 * msgId 取大号段、peer 带时间戳,避免与同一 JVM 里其他测试的条目撞车。
 */
class MsgIdStoreSeqTest {

    @Test
    fun unconfirmedPlaceholderDoesNotStealExistingSeq() {
        val base = 9_100_000_000_000L
        val peer = "u_seqtest_" + System.nanoTime()
        // A 是已确认的消息,真 seq=500
        val a = MsgIdStore.assign(base + 1, 500L, 1, peer, 1L, 1L)
        // C 发送时拿到的占位值恰好也是 500
        val c = MsgIdStore.assign(base + 2, 500L, 1, peer, 1L, 1L, seqUnconfirmed = true)
        assertSame(a, MsgIdStore.bySeq(1, peer, 500L))
        // C 的真 seq 回来后,A 的反查仍然在,C 也能按真 seq 查到
        MsgIdStore.updateSeq(base + 2, 501L)
        assertEquals(a.messageId, MsgIdStore.bySeq(1, peer, 500L)?.messageId)
        assertEquals(c.messageId, MsgIdStore.bySeq(1, peer, 501L)?.messageId)
    }

    @Test
    fun unconfirmedPlaceholderIndexedWhenKeyFree() {
        val base = 9_200_000_000_000L
        val peer = "u_seqtest_" + System.nanoTime()
        val c = MsgIdStore.assign(base + 1, 700L, 1, peer, 1L, 1L, seqUnconfirmed = true)
        assertEquals(c.messageId, MsgIdStore.bySeq(1, peer, 700L)?.messageId)
        // 后一条共用同一占位值,不覆盖
        MsgIdStore.assign(base + 2, 700L, 1, peer, 1L, 1L, seqUnconfirmed = true)
        assertEquals(c.messageId, MsgIdStore.bySeq(1, peer, 700L)?.messageId)
    }

    /** 管线先建条目(seq=0 的超时路径之后再补占位值)也不能抢占已有映射。 */
    @Test
    fun placeholderFilledIntoZeroSeqEntryDoesNotSteal() {
        val base = 9_300_000_000_000L
        val peer = "u_seqtest_" + System.nanoTime()
        val a = MsgIdStore.assign(base + 1, 900L, 2, peer, 1L, 1L)
        // sendElements 等 record 超时,先以 seq=0 建条目
        val c0 = MsgIdStore.assign(base + 2, 0L, 2, peer, 1L, 1L, seqUnconfirmed = true)
        // 管线随后带着未确认的占位 seq 进来
        MsgIdStore.assign(base + 2, 900L, 2, peer, 1L, 1L, seqUnconfirmed = true)
        assertSame(a, MsgIdStore.bySeq(2, peer, 900L))
        MsgIdStore.updateSeq(base + 2, 901L)
        assertEquals(a.messageId, MsgIdStore.bySeq(2, peer, 900L)?.messageId)
        assertEquals(c0.messageId, MsgIdStore.bySeq(2, peer, 901L)?.messageId)
    }

    @Test
    fun placeholderSeqIsNotConfirmedUntilServerUpdate() {
        val base = 9_400_000_000_000L
        val peer = "u_seqtest_" + System.nanoTime()
        val pending = MsgIdStore.assign(base + 1, 123L, 2, peer, 1L, 1L, seqUnconfirmed = true)
        assertFalse(pending.seqConfirmed)
        assertTrue(MsgIdStore.updateSeq(base + 1, 124L))
        val confirmed = MsgIdStore.byMsgId(base + 1)!!
        assertTrue(confirmed.seqConfirmed)
        assertEquals(124L, confirmed.msgSeq)
        // 收到别人的消息直接带真 seq，应立即可用于按 seq 回应。
        val incoming = MsgIdStore.assign(base + 2, 125L, 2, peer, 2L, 1L)
        assertTrue(incoming.seqConfirmed)
    }

    @Test
    fun confirmingSameSeqStillMarksItConfirmed() {
        val base = 9_500_000_000_000L
        val peer = "u_seqtest_" + System.nanoTime()
        val pending = MsgIdStore.assign(base + 1, 456L, 2, peer, 1L, 1L, seqUnconfirmed = true)
        assertFalse(pending.seqConfirmed)
        assertTrue(MsgIdStore.updateSeq(base + 1, 456L))
        assertTrue(MsgIdStore.byMsgId(base + 1)!!.seqConfirmed)
        // 已确认且 seq 未变时无需再写盘。
        assertFalse(MsgIdStore.updateSeq(base + 1, 456L))
    }

    @Test
    fun confirmedRecordReplacesUnconfirmedPlaceholderSeqAndIndex() {
        val base = 9_600_000_000_000L
        val peer = "u_seqtest_" + System.nanoTime()
        // A: 已有真实 seq=12
        val a = MsgIdStore.assign(base + 1, 12L, 2, peer, 2L, 1L)
        // B: 发送时占位 seq 也恰好是 12，不能抢占 A 的 bySeq。
        val bPending = MsgIdStore.assign(base + 2, 12L, 2, peer, 1L, 1L, seqUnconfirmed = true)
        assertFalse(bPending.seqConfirmed)
        assertEquals(a.messageId, MsgIdStore.bySeq(2, peer, 12L)?.messageId)

        // 历史查询返回 B 的确认记录(sendStatus=OK, msgSeq=13)：必须一次性
        // 改 seq、确认状态和反向索引，不能保留旧占位 12 却标成已确认。
        val b = MsgIdStore.assign(base + 2, 13L, 2, peer, 1L, 1L, seqUnconfirmed = false)
        assertTrue(b.seqConfirmed)
        assertEquals(13L, b.msgSeq)
        assertEquals(a.messageId, MsgIdStore.bySeq(2, peer, 12L)?.messageId)
        assertEquals(b.messageId, MsgIdStore.bySeq(2, peer, 13L)?.messageId)
    }

    @Test
    fun staleEpochCannotWriteOrUpdateMsgIdStore() {
        val base = 9_700_000_000_000L
        val peer = "u_seqtest_" + System.nanoTime()
        val stale = MsgIdStore.assignForEpoch(
            base + 1, 12L, 2, peer, 2L, 1L, expectedEpoch = -1L
        )
        assertNull(stale)
        assertNull(MsgIdStore.byMsgId(base + 1))

        val live = MsgIdStore.assign(base + 2, 14L, 2, peer, 2L, 1L)
        assertFalse(MsgIdStore.updateSeq(base + 2, 99L, expectedEpoch = -1L))
        assertEquals(14L, MsgIdStore.byMsgId(base + 2)!!.msgSeq)
        assertEquals(live.messageId, MsgIdStore.bySeq(2, peer, 14L)?.messageId)
    }
}
