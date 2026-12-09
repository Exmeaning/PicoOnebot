package pico.onebot.kernel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MsgPipelineReplayTest {

    private val now = 1_765_000_000L

    @Test
    fun recentUpdateIsReplayed() {
        assertTrue(MsgPipeline.isFreshForReplay(now - 30, now, 600))
        assertTrue(MsgPipeline.isFreshForReplay(now - 600, now, 600))
    }

    @Test
    fun oldUpdateIsNotReplayed() {
        // 表情回应等落到很早旧消息上的更新,不能再当新 message 投一次
        assertFalse(MsgPipeline.isFreshForReplay(now - 601, now, 600))
        assertFalse(MsgPipeline.isFreshForReplay(now - 86_400, now, 600))
    }

    @Test
    fun unknownOrFutureTimeKeepsOldBehavior() {
        assertTrue(MsgPipeline.isFreshForReplay(0, now, 600))
        assertTrue(MsgPipeline.isFreshForReplay(now + 120, now, 600))
    }
}
