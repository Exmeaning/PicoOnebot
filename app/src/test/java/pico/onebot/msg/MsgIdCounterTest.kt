package pico.onebot.msg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MsgIdCounterTest {

    @Test
    fun nextWrapsToOneAndNeverYieldsNonPositive() {
        assertEquals(2, MsgIdCounter.next(1))
        assertEquals(1, MsgIdCounter.next(Int.MAX_VALUE))
        assertEquals(1, MsgIdCounter.next(0))
        assertEquals(1, MsgIdCounter.next(-5))
    }

    @Test
    fun advanceSkipsReserveWithoutWrap() {
        // 生产样本:磁盘 counter=102851,实际已发到 102875。预留段必须盖过这段差额
        val restored = MsgIdCounter.advance(102851, MsgIdCounter.RESERVE)
        assertEquals(102851 + MsgIdCounter.RESERVE, restored)
        assertTrue(restored > 102875)
    }

    @Test
    fun advanceWrapsPastMaxIntoPositiveRange() {
        assertEquals(1, MsgIdCounter.advance(Int.MAX_VALUE, 1))
        assertEquals(10, MsgIdCounter.advance(Int.MAX_VALUE - 9, 19))
        val v = MsgIdCounter.advance(Int.MAX_VALUE - 3, MsgIdCounter.RESERVE)
        assertEquals(MsgIdCounter.RESERVE - 3, v)
        assertTrue(v > 0)
    }

    @Test
    fun advanceIsConsistentWithRepeatedNext() {
        var c = Int.MAX_VALUE - 5
        repeat(12) { c = MsgIdCounter.next(c) }
        assertEquals(c, MsgIdCounter.advance(Int.MAX_VALUE - 5, 12))
    }

    @Test
    fun advanceTreatsBadInputAsStart() {
        assertEquals(1, MsgIdCounter.advance(0, 0))
        assertEquals(1 + MsgIdCounter.RESERVE, MsgIdCounter.advance(-1, MsgIdCounter.RESERVE))
        assertEquals(5, MsgIdCounter.advance(5, -3))
    }
}
