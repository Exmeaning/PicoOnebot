package pico.onebot.action

/**
 * 名册类动作里不依赖内核类的判断规则,单独拎出来是为了能在 JVM 上直接单测
 * ([InfoActions] 本身一加载就要碰内核类和 android 的 org.json)。
 */
internal object RosterRules {

    /**
     * `getAllMemberList(forceFetch=false)` 的结果要不要再用 forceFetch=true 重拉一次。
     *
     * 手表内核的本地成员库**不是**进群时全量灌的,而是平时按 uid 零散喂进去的(收消息、查单个成员),
     * 所以不强制拉时常见两种坏结果:直接回 code=4 "Data Not Existed!",或者 code=0、finish=true
     * 却只有寥寥几个人(生产实测 1601 人群回 3 人)。内核自己不会告诉我们"这是残缺的",
     * 只能拿群列表/群详情里已知的人数来比。
     *
     * @param kernelCode 内核回调的错误码;非 0 一律重拉(code=4 最常见)
     * @param got 本次拿到的成员数
     * @param expected 已知的群人数(群列表快照/群详情),不知道传 0
     */
    fun shouldForceRefetchMembers(kernelCode: Int, got: Int, expected: Int): Boolean {
        if (kernelCode != 0) return true
        if (expected <= 0) return false
        // 少于已知人数的 90% 才算残缺:人数快照本身会因为进退群有出入,差一两个人不值得强刷一次全量
        return got.toLong() * 10L < expected.toLong() * 9L
    }

    /**
     * 群主 QQ 号按来源可信度挑第一个非 0 的。手表内核的 `GroupSimpleInfo.groupOwnerId.memberUin`
     * 不填(只有 memberUid),所以必须往后退到群详情的 ownerUin、再退到 uid→uin 翻译。
     * 候选用 lambda 传入,前面命中就不去碰后面那些要过 JNI 的来源。
     */
    fun firstPositive(vararg candidates: () -> Long): Long {
        for (c in candidates) {
            val v = try {
                c()
            } catch (_: Throwable) {
                0L
            }
            if (v > 0L) return v
        }
        return 0L
    }

    /**
     * 一次 `onGroupListUpdate` 推送能不能当"全量群列表"看(GroupListUpdateType:
     * REFRESHALL / GETALL / MODIFIED / REMOVE / NOTHINGCHANGE)。
     * 只有 GETALL / REFRESHALL 算。NOTHINGCHANGE 的意思是"和内核本地库一样",不是"和我们的快照一样":
     * reset 后先来一条只带一两个群的 MODIFIED、再来一条空的 NOTHINGCHANGE,快照非空却是残缺的,
     * 据此判"不在群列表里"会把真实存在的群直接拒掉。宁可不开快速失败,退回去问内核。
     * [snapshotNonEmpty] 保留参数只为调用点兼容,不再参与判断。
     */
    @Suppress("UNUSED_PARAMETER")
    fun isFullGroupListPush(updateType: String, snapshotNonEmpty: Boolean): Boolean = when (updateType.uppercase()) {
        "GETALL", "REFRESHALL" -> true
        else -> false
    }
}

/**
 * 自动强刷群成员(`getAllMemberList(forceFetch=true)`)的节流。
 *
 * 不带 no_cache 的调用判定"残缺"后会自己强刷一次,但这个判定可能**持续成立**:
 * 群列表快照的人数偏大(退群后没更新)、强刷后内核仍只给一页(大群常见)、
 * 或者反复查一个已经退群的 uin。不节流的话每次调用都发一次全量请求,耗时翻倍,
 * 对手表账号还是风控风险。所以:
 * - 同一个群强刷过后 [cooldownMs] 内不再自动强刷(显式 no_cache=true 不受限,那是调用方自己要的);
 * - 强刷成功但人数仍少于当时的已知人数,记下这个"已知人数",之后已知人数没变就不再拿它比较
 *   (本地库已经是内核能给的全部了),已知人数变了才重新比较。
 */
internal class ForceFetchThrottle(
    private val cooldownMs: Long = 10 * 60 * 1000L,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val lastForceAt = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    private val saturatedAt = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    /** 冷却期内返回 false。 */
    fun mayAutoForce(group: Long): Boolean {
        val t = lastForceAt[group] ?: return true
        return clock() - t >= cooldownMs
    }

    fun markForced(group: Long) {
        lastForceAt[group] = clock()
    }

    /** 强刷成功后人数仍不够 [expected],说明内核就只能给这么多,记下来别再拿 [expected] 比。 */
    fun markSaturated(group: Long, expected: Int) {
        if (expected > 0) saturatedAt[group] = expected
    }

    fun isSaturated(group: Long, expected: Int): Boolean = expected > 0 && saturatedAt[group] == expected

    fun clear() {
        lastForceAt.clear()
        saturatedAt.clear()
    }
}
