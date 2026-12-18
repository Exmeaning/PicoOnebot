package pico.onebot.kernel

import com.tencent.qqnt.kernel.nativeinterface.BuddyCategory
import com.tencent.qqnt.kernel.nativeinterface.BuddyListCategory
import com.tencent.qqnt.kernel.nativeinterface.BuddyListReqType
import com.tencent.qqnt.kernel.nativeinterface.GroupDetailInfo
import com.tencent.qqnt.kernel.nativeinterface.GroupInfoSource
import com.tencent.qqnt.kernel.nativeinterface.GroupSimpleInfo
import com.tencent.qqnt.kernel.nativeinterface.IBuddyListCallback
import com.tencent.qqnt.kernel.nativeinterface.IKernelBuddyService
import com.tencent.qqnt.kernel.nativeinterface.IOperateCallback
import com.tencent.qqnt.kernel.nativeinterface.MemberInfo
import org.json.JSONObject
import pico.onebot.action.ForceFetchThrottle
import pico.onebot.action.RosterRules
import pico.onebot.core.Config
import pico.onebot.core.PicoLog
import pico.onebot.core.Promise
import java.util.concurrent.ConcurrentHashMap

/**
 * 好友 / 群 的进程内名册。
 *
 * 之所以必须有这层缓存:内核的 `getGroupList(force, IOperateCallback)` **回调里没有数据** ——
 * 数据是异步从 `IKernelGroupListener.onGroupListUpdate` 推回来的。"请求"和"收货"天然分离,
 * 查询类 action 只能查缓存 + 必要时触发一次拉取再等。
 *
 * 好友侧相反:`getBuddyListFromCache` / `getBuddyNick` / `getBuddyRemark` / `getUinByUid`
 * 全是**同步**读本地库,可以直接在 action 线程里调。
 */
object ContactStore {

    // ---------------- 群 ----------------

    private val groups = ConcurrentHashMap<Long, GroupSimpleInfo>()
    private val groupDetails = ConcurrentHashMap<Long, GroupDetailInfo>()

    /** 监听器推回来的完整好友信息(带 uin/昵称),比纯 uid 列表好用,作为补充来源。 */
    private val buddyRich = ConcurrentHashMap<String, Friend>()

    /** 保护名册写入与 reset 的原子互斥，避免旧会话延迟回调在 reset 之后污染新账号缓存。 */
    private val mutationLock = Any()

    /** 等待队列统一受 waiterLock 保护,杜绝登记/排空/回收竞态与空桶泄漏。 */
    private val waiterLock = Any()
    private var groupWaiters = ArrayList<Promise<Boolean>>()
    private val detailWaiters = HashMap<Long, ArrayList<Promise<Boolean>>>()

    @Volatile
    var groupListLoaded = false
        private set

    /**
     * 是否收到过**全量**群列表(GETALL / REFRESHALL,或快照非空时的 NOTHINGCHANGE)。
     * [groupListLoaded] 收到任何一次推送就置位,包括只带一个群的 MODIFIED / REMOVE 增量;
     * 如果换号/重登后增量先于全量到达,快照里只有部分群。"不在本账号的群列表里"这种
     * 斩钉截铁的结论只能建立在全量快照上,否则真实存在的群会被直接回 10001。
     */
    @Volatile
    var fullGroupListLoaded = false
        private set

    /** 群成员自动强刷的节流状态。放在这里是为了跟着 [reset] 一起清 —— 换号后旧账号的冷却/满载标记没有意义。 */
    internal val memberForceThrottle = ForceFetchThrottle()

    /**
     * 清空所有名册缓存。**换号 / 被踢下线时必须调用**:
     * 这些表是"当前登录账号的视角",留着上一个人的数据会让
     * `get_group_list` / `get_friend_list` / `get_group_info` 串号返回错误内容,
     * 而 `groupListLoaded == true` 还会让 `groups(refresh=false)` 短路,
     * 连"重新向内核要一次"都不做。
     */
    fun reset() {
        synchronized(mutationLock) {
            groups.clear()
            groupDetails.clear()
            buddyRich.clear()
            groupListLoaded = false
            fullGroupListLoaded = false
        }
        memberForceThrottle.clear()
        val allGroup: List<Promise<Boolean>>
        val allDetail: List<Promise<Boolean>>
        synchronized(waiterLock) {
            allGroup = groupWaiters
            groupWaiters = ArrayList()
            allDetail = ArrayList<Promise<Boolean>>().also { acc ->
                for (bucket in detailWaiters.values) acc.addAll(bucket)
            }
            detailWaiters.clear()
        }
        for (w in allGroup) w.resolve(false)
        for (w in allDetail) w.resolve(false)
        PicoLog.i("contact store reset")
    }

    fun onGroupListUpdate(updateType: Any?, list: ArrayList<*>?, expectedEpoch: Long? = null) {
        if (list == null) return
        val typeName = updateType?.toString() ?: ""
        val remove = typeName.equals("REMOVE", true)
        var n = 0
        synchronized(mutationLock) {
            if (expectedEpoch != null && !KernelGate.isEpochCurrent(expectedEpoch)) return
            for (g in list) {
                val info = g as? GroupSimpleInfo ?: continue
                n++
                if (remove) groups.remove(info.groupCode) else groups[info.groupCode] = info
            }
            groupListLoaded = true
            if (RosterRules.isFullGroupListPush(typeName, groups.isNotEmpty())) fullGroupListLoaded = true
        }
        PicoLog.d("group list update type=" + updateType + " n=" + n + " total=" + groups.size)
        drainGroupWaiters(true)
    }

    fun onGroupDetailInfo(d: Any?, expectedEpoch: Long? = null) {
        val info = d as? GroupDetailInfo ?: return
        synchronized(mutationLock) {
            if (expectedEpoch != null && !KernelGate.isEpochCurrent(expectedEpoch)) return
            groupDetails[info.groupCode] = info
        }
        drainDetailWaiters(info.groupCode, true)
    }

    /** 群成员信息变更的副产物:顺手喂 uid↔uin 和昵称,省掉后面一堆回查。 */
    fun onMemberInfoChange(groupCode: Long, map: Any?, expectedEpoch: Long? = null) {
        val m = map as? HashMap<*, *> ?: return
        for (v in m.values) {
            if (expectedEpoch != null && !KernelGate.isEpochCurrent(expectedEpoch)) return
            val mi = v as? MemberInfo ?: continue
            UinUidStore.feed(mi.uid, mi.uin, expectedEpoch = expectedEpoch)
            NickStore.feedIfAbsent(mi.uid, if (!mi.cardName.isNullOrEmpty()) mi.cardName else mi.nick, expectedEpoch)
            GroupMemberStore.feed(groupCode, mi, expectedEpoch)
        }
    }

    /**
     * 群列表快照。[refresh] 或从未回填过时先向内核要一次,再等监听器推回来。
     * 等不到就返回当前(可能是空)快照 —— 宁可返回空列表,也不要把调用方吊死。
     */
    fun groups(refresh: Boolean): List<GroupSimpleInfo> {
        if (refresh || !groupListLoaded) {
            val p = Promise<Boolean>()
            addGroupWaiter(p)
            try {
                if (requestGroupList(refresh, p)) p.await(Config.kernelTimeoutMs)
            } finally {
                removeGroupWaiter(p)
            }
        }
        return groups.values.sortedBy { it.groupCode }
    }

    /** 只看已有快照,**绝不**向内核要 —— 给消息管线这种不能等的调用方用。 */
    fun cachedGroup(code: Long): GroupSimpleInfo? = groups[code]

    /** 群详情快照,同样**不**向内核要。群列表接口用它补群主,不能为每个群都去拉一次详情。 */
    fun cachedGroupDetail(code: Long): GroupDetailInfo? = groupDetails[code]

    /**
     * 收到过全量群列表、且快照里确实没有这个群 —— 可以直接判定"不是本账号的群",不必再去等内核。
     * 只收到过增量推送或还没加载过时返回 false(不知道),调用方照常走内核。
     */
    fun knownNotInGroupList(code: Long): Boolean = fullGroupListLoaded && !groups.containsKey(code)

    /** 已知群人数:群列表快照优先,没有再看群详情快照;都不知道返回 0。只读缓存。 */
    fun knownMemberCount(code: Long): Int {
        val n = groups[code]?.memberCount ?: 0
        if (n > 0) return n
        return groupDetails[code]?.memberNum ?: 0
    }

    fun group(code: Long, refresh: Boolean = false): GroupSimpleInfo? {
        if (!refresh) groups[code]?.let { return it }
        groups(refresh = true)
        return groups[code]
    }

    /** 群详情。群公告、群主 uid、全员禁言状态只在这里有,GroupSimpleInfo 里没有。 */
    fun groupDetail(code: Long, refresh: Boolean): GroupDetailInfo? {
        if (!refresh) groupDetails[code]?.let { return it }
        val svc = KernelGate.groupService() ?: return groupDetails[code]
        val p = Promise<Boolean>()
        addDetailWaiter(code, p)
        try {
            svc.getGroupDetailInfo(code, GroupInfoSource.KDATACARD, IOperateCallback { c, m ->
                if (c != 0) {
                    PicoLog.w("getGroupDetailInfo code=$c $m")
                    p.resolve(false)
                }
            })
            p.await(Config.kernelTimeoutMs)
        } catch (t: Throwable) {
            PicoLog.d("getGroupDetailInfo failed: " + t.message)
        } finally {
            removeDetailWaiter(code, p)
        }
        return groupDetails[code]
    }

    private fun requestGroupList(force: Boolean, waiter: Promise<Boolean>): Boolean {
        val svc = KernelGate.groupService() ?: return false
        return try {
            // 这个回调只说明"请求发出去了",真正的数据走 onGroupListUpdate;
            // 若直接返回错误码,立刻唤醒等待者避免白等 30s 超时。
            svc.getGroupList(force, IOperateCallback { code, msg ->
                if (code != 0) {
                    PicoLog.w("getGroupList code=$code $msg")
                    waiter.resolve(false)
                }
            })
            true
        } catch (t: Throwable) {
            PicoLog.w("getGroupList threw: " + t.message)
            false
        }
    }

    private fun addGroupWaiter(p: Promise<Boolean>) = synchronized(waiterLock) {
        groupWaiters.add(p)
    }

    private fun removeGroupWaiter(p: Promise<Boolean>) = synchronized(waiterLock) {
        groupWaiters.remove(p)
    }

    private fun drainGroupWaiters(value: Boolean) {
        val toRelease = synchronized(waiterLock) {
            if (groupWaiters.isEmpty()) return
            val snap = groupWaiters
            groupWaiters = ArrayList()
            snap
        }
        for (w in toRelease) w.resolve(value)
    }

    private fun addDetailWaiter(code: Long, p: Promise<Boolean>) = synchronized(waiterLock) {
        detailWaiters.getOrPut(code) { ArrayList() }.add(p)
    }

    private fun removeDetailWaiter(code: Long, p: Promise<Boolean>) = synchronized(waiterLock) {
        val bucket = detailWaiters[code] ?: return
        bucket.remove(p)
        if (bucket.isEmpty()) detailWaiters.remove(code)
    }

    private fun drainDetailWaiters(code: Long, value: Boolean) {
        val toRelease = synchronized(waiterLock) {
            detailWaiters.remove(code)
        } ?: return
        for (w in toRelease) w.resolve(value)
    }

    // ---------------- 好友 ----------------

    class Friend(val uid: String, val uin: Long, val nick: String, val remark: String)

    /** 监听器推回来的好友资料,只读缓存;给 get_stranger_info 拿到空壳时兜底用。 */
    fun cachedFriend(uid: String?): Friend? = if (uid.isNullOrEmpty()) null else buddyRich[uid]

    fun onBuddyListChange(list: ArrayList<*>?, expectedEpoch: Long? = null) {
        if (list == null) return
        synchronized(mutationLock) {
            if (expectedEpoch != null && !KernelGate.isEpochCurrent(expectedEpoch)) return
            for (c in list) {
                val cat = c as? BuddyCategory ?: continue
                for (u in cat.buddyList ?: ArrayList()) {
                    val uid = u.uid ?: continue
                    val core = u.coreInfo
                    val nick = core?.nick ?: ""
                    val remark = core?.remark ?: ""
                    val uin = if (u.uin > 0) u.uin else (core?.uin ?: 0L)
                    buddyRich[uid] = Friend(uid, uin, nick, remark)
                    UinUidStore.feed(uid, uin)
                    NickStore.feed(uid, if (remark.isNotEmpty()) remark else nick, expectedEpoch)
                }
            }
        }
        PicoLog.d("buddy list change, rich=" + buddyRich.size)
    }

    /**
     * 好友列表。先拿 uid 清单(同步缓存 → 不行再走 V2 异步),
     * 再用同步批量接口补昵称/备注/QQ 号 —— 这三个都是读本地库,不走网络。
     */
    fun friends(refresh: Boolean, epoch: Long = KernelGate.currentEpoch()): List<Friend> {
        if (!KernelGate.isEpochCurrent(epoch)) return emptyList()
        val buddy = KernelGate.buddyService()
            ?: return if (KernelGate.isEpochCurrent(epoch)) buddyRich.values.sortedBy { it.uin } else emptyList()
        if (!KernelGate.isEpochCurrent(epoch)) return emptyList()
        var uids = if (refresh) emptyList() else uidsFromCache(buddy)
        if (uids.isEmpty()) uids = uidsFromV2(buddy, refresh)
        if (uids.isEmpty()) uids = uidsFromCache(buddy)
        if (!KernelGate.isEpochCurrent(epoch)) return emptyList()
        if (uids.isEmpty()) return buddyRich.values.sortedBy { it.uin }

        val out = ArrayList<Friend>(uids.size)
        // 分片:uid 清单可能上千,单次 JNI 调用塞太多没有好处
        for (chunk in uids.chunked(200)) {
            if (!KernelGate.isEpochCurrent(epoch)) return emptyList()
            val list = ArrayList(chunk)
            val nicks = safeMap { buddy.getBuddyNick(list) }
            val remarks = safeMap { buddy.getBuddyRemark(list) }
            val uins = try {
                if (!KernelGate.isEpochCurrent(epoch)) HashMap()
                else KernelGate.profileService()?.getUinByUid("pico", list) ?: HashMap()
            } catch (t: Throwable) {
                HashMap<String, Long>()
            }
            if (!KernelGate.isEpochCurrent(epoch)) return emptyList()
            for (uid in chunk) {
                val rich = buddyRich[uid]
                val nick = nicks[uid]?.takeIf { it.isNotEmpty() } ?: rich?.nick ?: ""
                val remark = remarks[uid]?.takeIf { it.isNotEmpty() } ?: rich?.remark ?: ""
                val uin = (uins[uid] ?: 0L).takeIf { it > 0 } ?: rich?.uin ?: UinUidStore.uin(uid, epoch)
                if (!KernelGate.isEpochCurrent(epoch)) return emptyList()
                if (uin > 0) UinUidStore.feed(uid, uin, expectedEpoch = epoch)
                if (nick.isNotEmpty() || remark.isNotEmpty()) {
                    NickStore.feed(uid, if (remark.isNotEmpty()) remark else nick, epoch)
                }
                out.add(Friend(uid, uin, nick, remark))
            }
        }
        return if (KernelGate.isEpochCurrent(epoch)) out.sortedBy { it.uin } else emptyList()
    }

    /**
     * 9.0.7(2563)起 `getBuddyListFromCache/getBuddyListV2` 多了一个前导 String(内核侧的 callFrom/trace 标记,
     * 宿主 ContactRepo 自己传的就是空串 "")。9.0.1/9.0.3 没有这个参数。
     */
    private const val BUDDY_CALL_FROM = ""

    private fun uidsFromCache(buddy: IKernelBuddyService): List<String> = try {
        val cats: ArrayList<BuddyListCategory>? = buddy.getBuddyListFromCache(BUDDY_CALL_FROM, BuddyListReqType.KNOMAL)
        cats?.flatMap { it.buddyUids ?: ArrayList() } ?: emptyList()
    } catch (t: Throwable) {
        PicoLog.d("getBuddyListFromCache failed: " + t.message)
        emptyList()
    }

    private fun uidsFromV2(buddy: IKernelBuddyService, force: Boolean): List<String> {
        val p = Promise<ArrayList<BuddyListCategory>>()
        return try {
            buddy.getBuddyListV2(BUDDY_CALL_FROM, force, BuddyListReqType.KNOMAL, IBuddyListCallback { code, msg, cats ->
                if (code != 0) PicoLog.w("getBuddyListV2 code=$code $msg")
                p.resolve(cats)
            })
            p.await(Config.kernelTimeoutMs)?.flatMap { it.buddyUids ?: ArrayList() } ?: emptyList()
        } catch (t: Throwable) {
            PicoLog.d("getBuddyListV2 failed: " + t.message)
            emptyList()
        }
    }

    private fun safeMap(block: () -> HashMap<String, String>?): Map<String, String> = try {
        block() ?: emptyMap()
    } catch (t: Throwable) {
        emptyMap()
    }

    // ---------------- 杂项 ----------------

    fun stats(): JSONObject = JSONObject()
        .put("groups", groups.size)
        .put("group_details", groupDetails.size)
        .put("group_list_loaded", groupListLoaded)
        .put("full_group_list_loaded", fullGroupListLoaded)
        .put("buddy_rich", buddyRich.size)

    /** 面板用的轻量计数,读缓存 size,不触发内核拉取。 */
    fun groupCount(): Int = groups.size
    fun friendCount(): Int = buddyRich.size
}
