package pico.onebot.action

import com.tencent.qqnt.kernel.nativeinterface.GroupDetailInfo
import com.tencent.qqnt.kernel.nativeinterface.GroupMemberListResult
import com.tencent.qqnt.kernel.nativeinterface.GroupSimpleInfo
import com.tencent.qqnt.kernel.nativeinterface.IKernelGroupService
import com.tencent.qqnt.kernel.nativeinterface.IKernelProfileService
import com.tencent.qqnt.kernel.nativeinterface.IGroupMemberListCallback
import com.tencent.qqnt.kernel.nativeinterface.IDetailInfoByUinCallback
import com.tencent.qqnt.kernel.nativeinterface.MemberInfo
import com.tencent.qqnt.kernel.nativeinterface.ProfileDetailInfo
import com.tencent.qqnt.kernel.nativeinterface.UserSimpleInfo
import org.json.JSONArray
import org.json.JSONObject
import pico.onebot.core.Config
import pico.onebot.core.PicoLog
import pico.onebot.core.Promise
import pico.onebot.kernel.ContactStore
import pico.onebot.kernel.GroupMemberStore
import pico.onebot.kernel.KernelGate
import pico.onebot.kernel.NickStore
import pico.onebot.kernel.UinUidStore
import pico.onebot.proto.Ob
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 名册查询类动作。**这一组是上游框架的启动自检面** —— 多数插件一上来就调
 * `get_friend_list` / `get_group_list`,拿不到就直接判定协议端不可用,后面的动作再全也没用。
 *
 * 统一口径:
 *  - 内核只认 uid,OneBot 只认 QQ 号,两边的翻译一律走 [UinUidStore];
 *  - 查不到的对象回 1404 而不是空对象 —— 空对象会让上游以为"这个人昵称就是空的";
 *  - `no_cache=true` 才强制向服务器要,默认吃缓存(手表端账号被风控的余量很小)。
 */
object InfoActions {

    private const val SEX_MALE = 1
    private const val SEX_FEMALE = 2

    private data class KernelResult<T>(val code: Int, val msg: String, val payload: T?)

    private val detailThreadSeq = AtomicInteger()
    private val detailExecutor = ThreadPoolExecutor(
        2,
        4,
        60L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(32),
        ThreadFactory { r ->
            Thread(r, "pico-grp-detail-" + detailThreadSeq.incrementAndGet()).apply { isDaemon = true }
        }
    ).apply { allowCoreThreadTimeOut(true) }

    fun register() {
        ActionRouter.register("get_friend_list") { p -> friendList(p) }
        ActionRouter.register("get_group_list") { p -> groupList(p) }
        ActionRouter.register("get_group_info") { p -> groupInfo(p) }
        ActionRouter.register("get_group_member_list") { p -> memberList(p) }
        ActionRouter.register("get_group_member_info") { p -> memberInfo(p) }
        ActionRouter.registerSession("get_group_shut_list") { p, epoch -> groupShutList(p, epoch) }
        ActionRouter.register("get_stranger_info") { p -> strangerInfo(p) }
        // 不少框架把好友信息单独走一个 action,行为与 get_stranger_info 一致
        ActionRouter.register("get_friend_info") { p -> strangerInfo(p) }
    }

    // ---------------- 好友 ----------------

    private fun friendList(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return notReady("get_friend_list")
        val list = ContactStore.friends(p.optBoolean("no_cache", false))
        val arr = JSONArray()
        for (f in list) {
            if (f.uin <= 0) continue // uin 缺失的条目对 OneBot 侧毫无意义,不如不给
            arr.put(
                JSONObject()
                    .put("user_id", f.uin)
                    .put("nickname", f.nick)
                    .put("remark", f.remark)
                    .put("user_uid", f.uid)
            )
        }
        PicoLog.d("get_friend_list raw=" + list.size + " usable=" + arr.length())
        return Ob.ok(arr)
    }

    // ---------------- 群 ----------------

    private fun groupList(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return notReady("get_group_list")
        val list = ContactStore.groups(p.optBoolean("no_cache", false))
        val arr = JSONArray()
        for (g in list) arr.put(groupJson(g))
        return Ob.ok(arr)
    }

    private fun groupInfo(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return notReady("get_group_info")
        val code = p.optLong("group_id", 0)
        if (code <= 0) return bad("group_id 缺失或非法")
        val noCache = p.optBoolean("no_cache", false)
        val budgetMs = Config.kernelTimeoutMs
        val startNs = System.nanoTime()

        // no_cache=false 时只走已有群列表快照(未加载过才拉一次),避免查询不存在的群号时强刷全量群列表再串行等 detail 叠出 2x 超时
        val simple = if (noCache) {
            ContactStore.group(code, true)
        } else {
            ContactStore.groups(false).firstOrNull { it.groupCode == code }
        }
        // 群列表已经加载过还找不到,基本就是没加入/不存在的群:内核对这种群的 detail 请求不回推送,
        // 再去等只会白白占住一个动作线程满 kernelTimeoutMs(动作池是所有连接共享的)。
        // 已缓存过详情的除外 —— 那说明内核认得这个群,照常返回。
        if (!noCache && simple == null && ContactStore.knownNotInGroupList(code) &&
            ContactStore.cachedGroupDetail(code) == null
        ) {
            return notInGroupList(code)
        }
        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        val remainMs = (budgetMs - elapsedMs).coerceAtLeast(0L)
        val detail = fetchGroupDetailBounded(code, noCache, elapsedMs, remainMs)

        if (simple == null && detail == null) {
            val totalElapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
            return if (totalElapsedMs >= budgetMs) {
                Ob.failed(Ob.RC_TIMEOUT, "拉取群 $code 资料超时")
            } else {
                Ob.failed(Ob.RC_BAD_PARAM, "群 $code 不在本账号的群列表里")
            }
        }
        val o = if (simple != null) groupJson(simple, detail) else JSONObject().put("group_id", code)
        if (detail != null) {
            if (o.optString("group_name").isEmpty()) o.put("group_name", detail.groupName ?: "")
            o.put("member_count", detail.memberNum)
                .put("max_member_count", detail.maxMemberNum)
                .put("group_memo", detail.groupMemo ?: "")
                .put("group_remark", detail.remarkName ?: "")
                .put("shut_up_all", detail.shutUpAllTimestamp > 0)
                .put("shut_up_me_timestamp", detail.shutUpMeTimestamp)
        }
        // 只在解析出非 0 时覆盖:以前 detail 一存在就无条件写 uin(ownerUid),翻译不出来就把好好的值改成 0
        val owner = ownerUin(simple, detail)
        if (owner > 0L || !o.has("owner_id")) o.put("owner_id", owner)
        return Ob.ok(o)
    }

    private fun fetchGroupDetailBounded(
        code: Long,
        noCache: Boolean,
        elapsedMs: Long,
        remainMs: Long
    ): GroupDetailInfo? {
        if (remainMs <= 0L) return null
        if (elapsedMs < 500L) return ContactStore.groupDetail(code, noCache)
        val promise = Promise<GroupDetailInfo>()
        return try {
            detailExecutor.execute {
                try {
                    promise.resolve(ContactStore.groupDetail(code, noCache))
                } catch (_: Throwable) {
                    promise.resolve(null)
                }
            }
            promise.await(remainMs)
        } catch (_: Throwable) {
            null
        }
    }

    /** [detail] 不传时只看已缓存的详情 —— 群列表接口不能为每个群都去拉一次详情。 */
    private fun groupJson(
        g: GroupSimpleInfo,
        detail: GroupDetailInfo? = ContactStore.cachedGroupDetail(g.groupCode)
    ): JSONObject =
        JSONObject()
            .put("group_id", g.groupCode)
            .put("group_name", g.groupName ?: "")
            .put("group_remark", g.remarkName ?: "")
            .put("member_count", g.memberCount)
            .put("max_member_count", g.maxMember)
            .put("group_create_time", g.createTime)
            .put("owner_id", ownerUin(g, detail))

    /**
     * 群主 QQ 号。手表内核的 `groupOwnerId` 只填 memberUid、memberUin 恒为 0(生产上 get_group_list 的
     * owner_id 全是 0),所以按 memberUin -> 详情 ownerUin -> uid 翻译 的顺序取第一个非 0 值。
     * uid 翻译走 [UinUidStore](同步读本地库 + 负缓存),放在最后,前面命中就不碰 JNI。
     */
    private fun ownerUin(g: GroupSimpleInfo?, d: GroupDetailInfo?): Long = RosterRules.firstPositive(
        { g?.groupOwnerId?.memberUin ?: 0L },
        { d?.ownerUin ?: 0L },
        { UinUidStore.uin(g?.groupOwnerId?.memberUid) },
        { UinUidStore.uin(d?.ownerUid) }
    )

    // ---------------- 群成员 ----------------

    private fun memberList(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return notReady("get_group_member_list")
        val svc = KernelGate.groupService() ?: return notReady("get_group_member_list(groupService)")
        val code = p.optLong("group_id", 0)
        if (code <= 0) return bad("group_id 缺失或非法")
        val noCache = p.optBoolean("no_cache", false)
        // 不在群列表里的群号内核同样回 code=4,和"本地库没有"分不出来;列表已加载过就先拦下,
        // 免得白白强刷一次再报一个让人误以为是内核故障的 1500
        if (!noCache && ContactStore.knownNotInGroupList(code)) return notInGroupList(code)

        val throttle = ContactStore.memberForceThrottle
        if (noCache) throttle.markForced(code)
        val first = fetchAllMembers(svc, code, noCache) ?: return Ob.failed(Ob.RC_TIMEOUT, "拉取群成员超时")
        var res = first
        val known = ContactStore.knownMemberCount(code)
        // 强刷过仍不够这个人数的群,本地库已经是内核能给的全部,不再拿快照人数比(见 ForceFetchThrottle)
        val expected = if (throttle.isSaturated(code, known)) 0 else known
        val firstGot = first.payload?.infos?.size ?: 0
        if (!noCache && RosterRules.shouldForceRefetchMembers(first.code, firstGot, expected)) {
            if (!throttle.mayAutoForce(code)) {
                // 冷却期内不再自动强刷:判定可能持续成立(快照人数偏大、内核只给一页),
                // 每次都全量拉会翻倍耗时,对手表账号还是风控风险。要强刷请显式带 no_cache=true。
                PicoLog.w("group $code member list incomplete (code=" + first.code + " got=$firstGot expected=$expected), force fetch in cooldown, skip")
            } else {
                // 本地成员库只是平时零散喂进去的,不强制拉经常是 code=4 或寥寥几人(见 RosterRules)。
                // 强制拉一次之后内核会把整群落库,后面不带 no_cache 的调用也就是完整的了。
                PicoLog.i("group $code member list incomplete (code=" + first.code + " got=$firstGot expected=$expected), force fetch")
                throttle.markForced(code)
                val forced = fetchAllMembers(svc, code, true)
                val forcedOk = forced != null && forced.code == 0 && forced.payload != null
                if (forcedOk && (first.code != 0 || first.payload == null ||
                        (forced!!.payload!!.infos?.size ?: 0) >= firstGot)
                ) {
                    res = forced!!
                } else if (first.code != 0) {
                    // 两次都没拿到:强刷超时就报超时,否则报强刷那次的错误(更接近服务端真实状态)
                    res = forced ?: return Ob.failed(Ob.RC_TIMEOUT, "拉取群成员超时")
                }
                // 第一次 code=0 但人少、强刷又失败:退回第一次的结果,残缺总比报错强,日志里会说明
            }
        }
        if (res.code != 0) {
            if (ContactStore.knownNotInGroupList(code)) return notInGroupList(code)
            return kernelError("内核拒绝: code=" + res.code + " " + res.msg)
        }
        val result = res.payload ?: return kernelError("内核返回空群成员列表")

        val infos = result.infos ?: HashMap()
        val arr = JSONArray()
        for (m in infos.values) arr.put(memberJson(code, m))
        // finish=false 说明内核只给了一页。手表账号的群通常不大,真遇到再接分页接口,
        // 但**必须说出来**,否则上游会拿着残缺名单当全量用。
        if (!result.finish) PicoLog.w("group $code member list not finish, got=" + arr.length())
        // 只有这份名单本身来自强刷时才能判定满载;没强刷(没必要/冷却期)或强刷失败退回本地结果都不算
        val fromForce = noCache || res !== first
        if (fromForce && RosterRules.shouldForceRefetchMembers(0, arr.length(), expected)) {
            // 强刷成功仍不够:记成满载,之后已知人数不变就不再触发自动强刷
            throttle.markSaturated(code, known)
            PicoLog.w("group $code member list still short after force, got=" + arr.length() + " expected=$expected")
        }
        return Ob.ok(arr)
    }

    /**
     * 常见扩展 `get_group_shut_list`（NapCat / LLOneBot 同名）。
     *
     * 直接调 getGroupShutUpMemberList 在 watch QQ 9.0.7 上实测：IOperateCallback
     * 不回调，onShutUpMemberListChanged 收到的 group 是 0、列表为空（无法按群匹配）。
     * 因此改从已正常工作的完整群成员列表里筛选 shutUpTime，数据来源与
     * get_group_member_list 一致，也不会增加新的 listener 等待路径。
     */
    private fun groupShutList(p: JSONObject, epoch: Long): JSONObject {
        val resp = memberList(p)
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("get_group_shut_list")
        if (resp.optInt("retcode", -1) != 0) return resp
        val nowSec = System.currentTimeMillis() / 1000L
        val list = resp.optJSONArray("data") ?: JSONArray()
        return Ob.ok(GroupShutListRules.filter(list, nowSec))
    }

    /**
     * 调一次 `getAllMemberList`。返回 null 表示超时;调用本身抛异常折算成 code=-1,
     * 让调用方和内核拒绝走同一条报错路径。
     */
    private fun fetchAllMembers(
        svc: IKernelGroupService,
        code: Long,
        force: Boolean
    ): KernelResult<GroupMemberListResult>? {
        val promise = Promise<KernelResult<GroupMemberListResult>>()
        try {
            svc.getAllMemberList(code, force, IGroupMemberListCallback { c, m, r ->
                promise.resolve(KernelResult(c, m ?: "", r))
            })
        } catch (t: Throwable) {
            return KernelResult(-1, "getAllMemberList 调用失败: " + t.javaClass.simpleName, null)
        }
        return promise.await(Config.kernelTimeoutMs)
    }

    private fun memberInfo(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return notReady("get_group_member_info")
        val svc = KernelGate.groupService() ?: return notReady("get_group_member_info(groupService)")
        val code = p.optLong("group_id", 0)
        val uin = p.optLong("user_id", 0)
        if (code <= 0) return bad("group_id 缺失或非法")
        if (uin <= 0) return bad("user_id 缺失或非法")
        val noCache = p.optBoolean("no_cache", false)

        val uid = UinUidStore.uid(uin)
        if (uid.isEmpty()) return memberInfoByList(svc, code, uin, noCache)

        val promise = Promise<KernelResult<GroupMemberListResult>>()
        try {
            svc.getMemberInfoForMqq(
                code, arrayListOf(uid), noCache,
                IGroupMemberListCallback { c, m, r ->
                    promise.resolve(KernelResult(c, m ?: "", r))
                }
            )
        } catch (t: Throwable) {
            return kernelError("getMemberInfoForMqq 调用失败: " + t.javaClass.simpleName)
        }
        val res = promise.await(Config.kernelTimeoutMs)
            ?: return Ob.failed(Ob.RC_TIMEOUT, "拉取群成员资料超时")
        if (res.code != 0) return kernelError("内核拒绝: code=" + res.code + " " + res.msg)
        val m = res.payload?.infos?.get(uid)
            ?: return Ob.failed(Ob.RC_BAD_PARAM, "群 $code 里没有 $uin")
        return Ob.ok(memberJson(code, m))
    }

    /**
     * uin->uid 翻译不出来时的兜底:没在本账号面前说过话的群成员,本地映射里就是没有,
     * 以前这里直接回 10001。群成员列表里每条 MemberInfo 同时带 uid 和 uin,按 uin 找到人,
     * 顺手把整群的映射回填进 [UinUidStore],下一次就不用再走这条路。
     * 先吃内核本地库,找不到再强制拉一次 —— 本地库常常只有零散几个人(见 get_group_member_list)。
     */
    private fun memberInfoByList(svc: IKernelGroupService, code: Long, uin: Long, noCache: Boolean): JSONObject {
        // 和 get_group_member_list / get_group_info 一致:no_cache=true 表示"别信快照、直接问内核"
        // (比如刚进的群列表还没跟上),不能再被快照拦下
        if (!noCache && ContactStore.knownNotInGroupList(code)) return notInGroupList(code)
        val throttle = ContactStore.memberForceThrottle
        var timedOut = false
        var lastErr: KernelResult<GroupMemberListResult>? = null
        for (force in if (noCache) listOf(true) else listOf(false, true)) {
            if (force) {
                // 反复查一个已退群的 uin 会每次都走到这里;冷却期内不再自动强刷(显式 no_cache=true 除外)
                if (!noCache && !throttle.mayAutoForce(code)) {
                    PicoLog.w("group $code member $uin not found locally, force fetch in cooldown, skip")
                    break
                }
                throttle.markForced(code)
            }
            val res = fetchAllMembers(svc, code, force)
            if (res == null) {
                // 超时就别再强刷一次叠出第二个 kernelTimeoutMs,动作线程池是共享的
                timedOut = true
                break
            }
            if (res.code != 0) {
                lastErr = res
                continue
            }
            // 只要有一次成功拿到名单,结论就以名单为准("没有这个人"),不再报前一次的内核错误
            lastErr = null
            val infos = res.payload?.infos ?: continue
            var hit: MemberInfo? = null
            for (m in infos.values) {
                UinUidStore.feed(m.uid, m.uin)
                if (m.uin == uin) hit = m
            }
            if (hit != null) return Ob.ok(memberJson(code, hit))
        }
        if (timedOut) return Ob.failed(Ob.RC_TIMEOUT, "拉取群成员列表超时")
        if (lastErr != null) return kernelError("内核拒绝: code=" + lastErr.code + " " + lastErr.msg)
        return Ob.failed(Ob.RC_BAD_PARAM, "群 $code 里没有 $uin")
    }

    private fun memberJson(groupCode: Long, m: MemberInfo): JSONObject {
        UinUidStore.feed(m.uid, m.uin)
        val card = m.cardName ?: ""
        val nick = m.nick ?: ""
        // 群名片是弱来源(只对某个群成立),不该覆盖好友备注
        NickStore.feedIfAbsent(m.uid, if (card.isNotEmpty()) card else nick)
        // 群消息的 sender.role 靠这份缓存;这里已经拿到了现成的资料,顺手喂进去
        GroupMemberStore.feed(groupCode, m)
        return JSONObject()
            .put("group_id", groupCode)
            .put("user_id", if (m.uin > 0) m.uin else UinUidStore.uin(m.uid))
            .put("user_uid", m.uid ?: "")
            .put("nickname", nick)
            .put("card", card)
            .put("sex", "unknown")
            .put("age", 0)
            .put("area", "")
            .put("join_time", m.joinTime)
            .put("last_sent_time", m.lastSpeakTime)
            .put("level", m.memberLevel.toString())
            .put("role", role(m.role))
            .put("unfriendly", false)
            .put("title", m.memberSpecialTitle ?: "")
            .put("title_expire_time", m.specialTitleExpireTime)
            .put("card_changeable", false)
            .put("shut_up_timestamp", m.shutUpTime)
            .put("is_robot", m.isRobot)
    }

    /** MemberRole 是枚举,取值只可能是 OWNER/ADMIN/MEMBER/STRANGER/UNSPECIFIED。 */
    private fun role(r: Any?): String = GroupMemberStore.roleName(r)

    // ---------------- 陌生人 / 好友资料 ----------------

    private fun strangerInfo(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return notReady("get_stranger_info")
        val uin = p.optLong("user_id", 0)
        if (uin <= 0) return bad("user_id 缺失或非法")
        val profile = KernelGate.profileService() ?: return notReady("get_stranger_info(profileService)")
        val noCache = p.optBoolean("no_cache", false)

        // 先走同步的本地缓存(好友/聊过天的人都在里面),够用就不打扰服务器
        val knownUid = UinUidStore.uid(uin)
        var triedSimple = false
        if (!noCache && knownUid.isNotEmpty()) {
            triedSimple = true
            val simple = coreAndBase(profile, knownUid)
            if (simple != null && !simple.coreInfo?.nick.isNullOrEmpty()) {
                return Ob.ok(simpleJson(uin, knownUid, simple))
            }
        }

        // 缓存没有就按 uin 直接问服务器 —— 这条路不需要事先知道 uid
        val promise = Promise<KernelResult<ProfileDetailInfo>>()
        try {
            profile.getUserDetailInfoByUin(uin, IDetailInfoByUinCallback { code, msg, info ->
                if (code != 0) PicoLog.d("getUserDetailInfoByUin code=$code $msg")
                promise.resolve(KernelResult(code, msg ?: "", info))
            })
        } catch (t: Throwable) {
            return strangerFallback(profile, uin, knownUid, null, !triedSimple)?.let { Ob.ok(it) }
                ?: kernelError("getUserDetailInfoByUin 调用失败: " + t.javaClass.simpleName)
        }
        val res = promise.await(Config.kernelTimeoutMs)
        // 服务器那条路失败时,本地已有的资料仍然比一个错误码有用(no_cache 只是"尽量要新的")
        if (res == null) {
            return strangerFallback(profile, uin, knownUid, null, !triedSimple)?.let { Ob.ok(it) }
                ?: Ob.failed(Ob.RC_TIMEOUT, "拉取用户资料超时")
        }
        if (res.code != 0) {
            return strangerFallback(profile, uin, knownUid, null, !triedSimple)?.let { Ob.ok(it) }
                ?: kernelError("内核拒绝: code=" + res.code + " " + res.msg)
        }
        val d = res.payload
            ?: return strangerFallback(profile, uin, knownUid, null, !triedSimple)?.let { Ob.ok(it) }
                ?: Ob.failed(Ob.RC_BAD_PARAM, "内核未返回 $uin 的用户资料")
        if (!d.uid.isNullOrEmpty()) UinUidStore.feed(d.uid, if (d.uin > 0) d.uin else uin)
        if (d.nick.isNullOrEmpty()) {
            // code=0 的空壳(非好友、或 no_cache 强制走网络时常见):nickname/uid 全空。
            // 原样返回会让上游以为"这个人昵称就是空的",并且让 no_cache=true 比默认调用还差。
            val uid = if (!d.uid.isNullOrEmpty()) d.uid else knownUid
            val base = detailJson(uin, d)
            if (base.optString("user_uid").isEmpty() && uid.isNotEmpty()) base.put("user_uid", uid)
            val fb = strangerFallback(profile, uin, uid, base, !triedSimple)
            if (fb == null) PicoLog.d("get_stranger_info $uin: kernel returned empty profile, no fallback")
            return Ob.ok(fb ?: base)
        }
        NickStore.feed(d.uid, if (!d.remark.isNullOrEmpty()) d.remark else d.nick)
        return Ob.ok(detailJson(uin, d))
    }

    private fun coreAndBase(profile: IKernelProfileService, uid: String): UserSimpleInfo? = try {
        profile.getCoreAndBaseInfo("pico", arrayListOf(uid))?.get(uid)
    } catch (t: Throwable) {
        null
    }

    /**
     * 内核资料拿不到/是空壳时,从本地其它来源拼一个有昵称的结果;一个名字都找不到返回 null。
     * 来源按可信度:默认路径的 getCoreAndBaseInfo → 好友表 → 群成员资料里的 QQ 昵称 → [NickStore]
     * (后者可能是备注或群名片,只作最后兜底)。全部只读本地,不再发网络请求。
     *
     * @param base 内核给的空壳 JSON(保留它的其余字段),没有传 null
     * @param trySimple 默认路径已经试过 getCoreAndBaseInfo 就不再重复调
     */
    private fun strangerFallback(
        profile: IKernelProfileService,
        uin: Long,
        uidHint: String,
        base: JSONObject?,
        trySimple: Boolean
    ): JSONObject? {
        val uid = uidHint.ifEmpty { UinUidStore.uid(uin) }
        if (uid.isEmpty()) return null
        if (trySimple) {
            val simple = coreAndBase(profile, uid)
            if (simple != null && !simple.coreInfo?.nick.isNullOrEmpty()) {
                val sj = simpleJson(uin, uid, simple)
                if (base == null) return sj
                val keys = sj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    base.put(k, sj.get(k))
                }
                return base
            }
        }
        val friend = ContactStore.cachedFriend(uid)
        val nick = friend?.nick?.takeIf { it.isNotEmpty() }
            ?: GroupMemberStore.nickOf(uid).takeIf { it.isNotEmpty() }
            ?: NickStore.of(uid).takeIf { it.isNotEmpty() }
            ?: return null
        val o = base ?: JSONObject()
            .put("user_id", uin)
            .put("sex", "unknown")
            .put("age", 0)
            .put("qid", "")
            .put("long_nick", "")
            .put("level", 0)
        o.put("user_uid", uid).put("nickname", nick)
        if (friend != null) {
            o.put("remark", friend.remark).put("is_friend", true)
        } else if (!o.has("remark")) {
            o.put("remark", "")
        }
        return o
    }

    private fun simpleJson(uin: Long, uid: String, u: UserSimpleInfo): JSONObject {
        val core = u.coreInfo
        val base = u.baseInfo
        return JSONObject()
            .put("user_id", if (u.uin > 0) u.uin else uin)
            .put("user_uid", uid)
            .put("nickname", core?.nick ?: "")
            .put("remark", core?.remark ?: "")
            .put("sex", sex(base?.sex ?: 0))
            .put("age", base?.age ?: 0)
            .put("qid", base?.qid ?: "")
            .put("long_nick", base?.longNick ?: "")
            .put("level", 0)
            .put("is_friend", u.isBuddy)
    }

    private fun detailJson(uin: Long, d: ProfileDetailInfo): JSONObject {
        val q = d.qqLevel
        // QQ 等级的图标换算:皇冠 64 / 太阳 16 / 月亮 4 / 星星 1
        val level = if (q == null) 0 else q.crownNum * 64 + q.sunNum * 16 + q.moonNum * 4 + q.starNum
        return JSONObject()
            .put("user_id", if (d.uin > 0) d.uin else uin)
            .put("user_uid", d.uid ?: "")
            .put("nickname", d.nick ?: "")
            .put("remark", d.remark ?: "")
            .put("sex", sex(d.sex))
            .put("age", age(d.birthdayYear))
            .put("qid", d.qid ?: "")
            .put("long_nick", d.longNick ?: "")
            .put("level", level)
            .put("login_days", 0)
            .put("reg_time", d.regTime)
            .put("country", d.country ?: "")
            .put("province", d.province ?: "")
            .put("city", d.city ?: "")
            .put("birthday_year", d.birthdayYear)
            .put("birthday_month", d.birthdayMonth)
            .put("birthday_day", d.birthdayDay)
            .put("is_vip", d.vipFlag)
            .put("is_years_vip", d.yearVipFlag)
            .put("vip_level", d.vipLevel)
    }

    private fun sex(v: Int): String = when (v) {
        SEX_MALE -> "male"
        SEX_FEMALE -> "female"
        else -> "unknown"
    }

    /** 内核给的是出生年份而不是年龄;年份为 0 就老实回 0,别算出一个 2026 岁的人。 */
    private fun age(birthYear: Int): Int {
        if (birthYear <= 1900) return 0
        val now = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        val a = now - birthYear
        return if (a in 0..150) a else 0
    }

    // ---------------- 小工具 ----------------

    private fun notReady(what: String) = Ob.notReady(what)
    private fun notInGroupList(code: Long) = Ob.failed(Ob.RC_BAD_PARAM, "群 $code 不在本账号的群列表里")
    private fun bad(msg: String) = Ob.failed(Ob.RC_BAD_PARAM, msg)
    private fun kernelError(msg: String) =
        Ob.failed(Ob.RC_KERNEL_ERROR, msg)
}
