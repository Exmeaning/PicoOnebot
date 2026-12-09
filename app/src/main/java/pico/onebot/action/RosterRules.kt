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
}
