package pico.onebot.kernel

import com.tencent.qqnt.kernel.nativeinterface.GroupBulletin
import pico.onebot.core.CoalescingWaiters
import pico.onebot.core.Config

/**
 * 群公告接口把变更送到 kernel listener，而不是 getGroupBulletin 自己的回调里。
 *
 * 同一账号代际 + 同一个群的并发请求合并为一次内核请求；多个 action 共用一个
 * 结果 Promise，较早的 action 超时也不会清掉其他等待者。切号时 [reset] 会以
 * Cancelled 唤醒所有旧代际的等待者并清空映射。
 */
object ExtraKernelStore {

    private data class BulletinKey(val epoch: Long, val groupCode: Long)

    private val bulletinWaiters = CoalescingWaiters<BulletinKey, GroupBulletin>()

    /**
     * @param start 仅在合并组里第一个调用者上执行；回调非 0 时调用 fail 立即唤醒所有等待者。
     */
    fun awaitBulletin(
        groupCode: Long,
        epoch: Long,
        start: (fail: (Int, String) -> Unit) -> Unit
    ): CoalescingWaiters.Outcome<GroupBulletin>? {
        if (!KernelGate.isEpochCurrent(epoch)) return CoalescingWaiters.Outcome.Cancelled
        return bulletinWaiters.await(
            BulletinKey(epoch, groupCode),
            Config.kernelTimeoutMs
        ) { fail ->
            // reset 可能恰好发生在入口校验之后、等待项登记之前。
            if (KernelGate.isEpochCurrent(epoch)) start(fail) else fail(-1, "会话已切换")
        }
    }

    fun onGroupBulletinChange(epoch: Long, groupCode: Long, result: GroupBulletin?) {
        if (result == null) return
        val key = BulletinKey(epoch, if (result.groupCode > 0L) result.groupCode else groupCode)
        if (key.groupCode <= 0L) return
        bulletinWaiters.complete(key, CoalescingWaiters.Outcome.Success(result))
    }

    fun reset() {
        bulletinWaiters.reset()
    }
}
