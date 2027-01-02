package pico.onebot.kernel

import com.tencent.qqnt.kernel.nativeinterface.IGroupMemberListCallback
import com.tencent.qqnt.kernel.nativeinterface.MemberInfo
import org.json.JSONObject
import pico.onebot.core.CacheBudget
import pico.onebot.core.TextCache
import pico.onebot.core.Config
import pico.onebot.core.PicoLog
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 群成员的角色 / 头衔 / 昵称缓存。
 *
 * 昵称是后加的:实时群消息记录里 `sendNickName` 为空,`sender.nickname` 只能靠这里的 `MemberInfo.nick` 补。
 *
 * 存在的理由:`MsgRecord` 里**没有**发送者在群里的角色,而 OneBot 群消息的 `sender.role` 是上游插件
 * 做权限判断的依据(只有管理员能用的指令之类)。以前这个字段写死成 `member`。
 *
 * 数据来源,按代价从低到高:
 *  1. 别的动作顺带拿到的 `MemberInfo`(`get_group_member_list` / `get_group_member_info`);
 *  2. 监听器 `onMemberInfoChange` 推回来的(手表上会不会自发触发尚无实机证据);
 *  3. 群列表里现成的"群主是谁";
 *  4. 以上都没有时,**后台**调 `getMemberInfoForMqq` 补 —— 消息管线绝不为它等待:
 *     这一条先按 `member` 发出去,查到之后同一个人的下一条消息就是对的。
 *
 * 第 4 条会向内核发请求,所以做了攒批(同群一次最多 [BATCH_MAX] 人)、限频(两次调用至少隔 [MIN_GAP_MS])
 * 和按人限次(见 [GroupMemberCache] 的 retryAfterNs),并且可以用 `general.sender_role_lookup=false` 整个关掉。
 */
object GroupMemberStore {

    private const val CAPACITY = 20_000
    private const val REFRESH_AFTER_NS = 30L * 60L * 1_000_000_000L
    private const val RETRY_AFTER_NS = 10L * 60L * 1_000_000_000L
    private const val PENDING_CAP = 2_000

    private const val BATCH_MAX = 30
    private const val DEBOUNCE_MS = 2_500L
    private const val MIN_GAP_MS = 1_500L

    const val ROLE_OWNER = "owner"
    const val ROLE_ADMIN = "admin"
    const val ROLE_MEMBER = "member"

    private val core = GroupMemberCache(CAPACITY, REFRESH_AFTER_NS, RETRY_AFTER_NS, PENDING_CAP)

    /**
     * uid → QQ 昵称(不是群名片)。角色缓存只存角色/头衔,而 get_stranger_info 查非好友时内核常回空壳,
     * 群成员资料里的昵称是手表上能拿到的唯一来源;名片只对某个群成立,不能冒充昵称,所以单独存。
     */
    private const val NICK_CAP = 20_000
    private val nicks = TextCache(NICK_CAP, CacheBudget.GROUP_NICKS)

    internal fun cacheBytes() = synchronized(nicks) { nicks.bytes }
    internal fun trimMemory() {
        core.trim()
        synchronized(nicks) {
            nicks.trim(nicks.bytes / 2)
        }
    }


    private val wake = Semaphore(0)
    private val workerStarted = AtomicBoolean(false)

    private val hits = AtomicLong()
    private val misses = AtomicLong()
    private val lookupCalls = AtomicLong()
    private val lookupUids = AtomicLong()
    private val lookupFed = AtomicLong()
    private val lookupFailed = AtomicLong()

    /** `MemberRole` 是枚举(UNSPECIFIED / STRANGER / MEMBER / ADMIN / OWNER),这里只认得出管理员和群主。 */
    fun roleName(role: Any?): String = when (role?.toString()?.uppercase(Locale.ROOT)) {
        "OWNER" -> ROLE_OWNER
        "ADMIN" -> ROLE_ADMIN
        else -> ROLE_MEMBER
    }

    /** 任何拿到 `MemberInfo` 的地方都可以顺手喂进来。 */
    fun feed(groupCode: Long, m: MemberInfo?, expectedEpoch: Long? = null) {
        val uid = m?.uid
        if (m == null || uid.isNullOrEmpty() || groupCode <= 0L) return
        synchronized(core) {
            if (expectedEpoch != null && !KernelGate.isEpochCurrent(expectedEpoch)) return
            if (m.isDelete) {
                core.remove(groupCode, uid)
                return
            }
            core.put(groupCode, uid, roleName(m.role), m.memberSpecialTitle ?: "", System.nanoTime(), m.nick ?: "")
            val nick = m.nick
            if (!nick.isNullOrEmpty()) synchronized(nicks) { nicks[uid] = nick }
        }
    }

    /** 群成员资料里见过的 QQ 昵称,只读缓存;没见过返回空串。 */
    fun nickOf(uid: String?): String {
        if (uid.isNullOrEmpty()) return ""
        return synchronized(nicks) { nicks[uid] } ?: ""
    }

    /**
     * 消息管线用:**只读缓存,立刻返回**。没命中时返回 null(调用方按 `member` 处理),并在后台安排一次查询。
     *
     * @param senderUin 只用于和群列表里的群主做比对;拿不到传 0。
     */
    fun resolve(groupCode: Long, senderUid: String?, senderUin: Long, expectedEpoch: Long): GroupMemberCache.Member? {
        if (groupCode <= 0L || senderUid.isNullOrEmpty()) return null
        val allowLookup = Config.bool("sender_role_lookup", true)
        val r = synchronized(core) {
            if (!KernelGate.isEpochCurrent(expectedEpoch)) return null
            core.get(groupCode, senderUid, System.nanoTime(), allowLookup)
        }
        if (r.scheduled) {
            ensureWorker()
            if (wake.availablePermits() == 0) wake.release()
        }
        r.member?.let {
            hits.incrementAndGet()
            return it
        }
        misses.incrementAndGet()
        // 成员资料还没查到之前,群列表里现成的"群主是谁"先顶上 —— 这条不需要任何额外请求
        val owner = ContactStore.cachedGroup(groupCode)?.groupOwnerId ?: return null
        val isOwner = (!owner.memberUid.isNullOrEmpty() && owner.memberUid == senderUid) ||
            (senderUin > 0L && owner.memberUin == senderUin)
        return if (isOwner) GroupMemberCache.Member(ROLE_OWNER, "", 0L) else null
    }

    /** 会话丢失/切号:在途的待查项对旧会话才有意义,一并清掉。 */
    fun reset() {
        core.clear()
        synchronized(nicks) { nicks.clear() }
        PicoLog.d("group member store reset")
    }

    private fun ensureWorker() {
        if (!workerStarted.compareAndSet(false, true)) return
        try {
            Thread({ workerLoop() }, "pico-member-lookup").apply { isDaemon = true }.start()
        } catch (t: Throwable) {
            workerStarted.set(false)
            PicoLog.w("member lookup worker start failed: " + t.message)
        }
    }

    private fun workerLoop() {
        while (true) {
            try {
                wake.acquire()
                // 攒一小会儿:同一个群里先后冒出来的几个陌生发言人可以合成一次内核调用
                Thread.sleep(DEBOUNCE_MS)
                wake.drainPermits()
                while (true) {
                    val epoch = KernelGate.currentEpoch()
                    val batch = core.takeBatch(BATCH_MAX) ?: break
                    lookup(batch.first, batch.second, epoch)
                    Thread.sleep(MIN_GAP_MS)
                }
            } catch (_: InterruptedException) {
                // 守护线程,没有人会中断它;真被中断了就继续干活
            } catch (t: Throwable) {
                PicoLog.w("member lookup loop error: " + t.javaClass.simpleName + " " + t.message)
            }
        }
    }

    private fun lookup(groupCode: Long, uids: List<String>, epoch: Long) {
        if (uids.isEmpty() || !KernelGate.ready) return
        val svc = KernelGate.groupService() ?: return
        if (!KernelGate.isEpochCurrent(epoch)) return
        val startedAt = System.nanoTime()
        lookupCalls.incrementAndGet()
        lookupUids.addAndGet(uids.size.toLong())
        try {
            // forceFetch=false:内核本地有就不走网络。回调在内核线程上,只做几次 map 写入。
            svc.getMemberInfoForMqq(
                groupCode, ArrayList(uids), false,
                IGroupMemberListCallback { code, msg, result ->
                    pico.onebot.core.Performance.lookup.record(System.nanoTime() - startedAt)
                    try {
                        if (code != 0) {
                            lookupFailed.incrementAndGet()
                            PicoLog.d("member lookup group=$groupCode code=$code $msg")
                        } else {
                            val infos = result?.infos
                            if (infos != null) {
                                for (m in infos.values) {
                                    feed(groupCode, m, epoch)
                                    lookupFed.incrementAndGet()
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        PicoLog.d("member lookup callback failed: " + t.message)
                    }
                }
            )
        } catch (t: Throwable) {
            lookupFailed.incrementAndGet()
            PicoLog.d("getMemberInfoForMqq(lookup) threw: " + t.javaClass.simpleName + " " + t.message)
        }
    }

    fun stats(): JSONObject = JSONObject()
        .put("size", core.size())
        .put("hits", hits.get())
        .put("misses", misses.get())
        .put("pending", core.pendingCount())
        .put("lookup_cancelled", core.cancelledCount())
        .put("lookup_calls", lookupCalls.get())
        .put("lookup_uids", lookupUids.get())
        .put("lookup_fed", lookupFed.get())
        .put("lookup_failed", lookupFailed.get())
        .put("lookup_enabled", Config.bool("sender_role_lookup", true))
}
