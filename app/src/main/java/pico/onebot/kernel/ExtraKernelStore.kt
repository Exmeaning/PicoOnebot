package pico.onebot.kernel

import com.tencent.qqnt.kernel.nativeinterface.GroupBulletin
import pico.onebot.core.Promise
import java.util.concurrent.ConcurrentHashMap

/**
 * 群公告接口把变更送到 kernel listener，而不是 getGroupBulletin 自己的回调里。
 * 这里按群号把等待方和 listener 回调配对，避免 action 忙等或阻塞回调线程。
 */
object ExtraKernelStore {

    private val bulletinChangeWaiters = ConcurrentHashMap<Long, Promise<GroupBulletin>>()

    fun expectBulletinChange(groupCode: Long): Promise<GroupBulletin> {
        val promise = Promise<GroupBulletin>()
        bulletinChangeWaiters[groupCode] = promise
        return promise
    }

    fun cancelBulletinChange(groupCode: Long, promise: Promise<GroupBulletin>) {
        bulletinChangeWaiters.remove(groupCode, promise)
    }

    fun onGroupBulletinChange(groupCode: Long, result: GroupBulletin?) {
        if (result == null) return
        val key = if (result.groupCode > 0L) result.groupCode else groupCode
        if (key <= 0L) return
        bulletinChangeWaiters.remove(key)?.resolve(result)
    }
}
