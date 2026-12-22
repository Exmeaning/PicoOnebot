package pico.onebot.kernel

/**
 * (群号, uid) → 成员在这个群里的角色 / 头衔,外加"哪些成员该去内核查一次"的待查队列。
 *
 * 刻意写成**纯数据结构**:不碰内核、不碰 Android API、不打日志,时间由调用方传入 ——
 * 这样淘汰、过期、限频这些容易写错的逻辑可以直接跑单测。和内核打交道的部分在 [GroupMemberStore]。
 *
 * @param capacity 最多缓存多少个成员条目,超过后淘汰最久没被读过的。
 * @param refreshAfterNs 条目超过这个年龄就算"陈旧":照旧返回,但会安排一次后台重查。
 *   手表上 `onMemberInfoChange` 会不会自发推送还没有实机证据,不能指望靠它感知升降管理员。
 * @param retryAfterNs 同一个成员两次查询之间的最短间隔(查不到的人也受它约束,不会每条消息都去问)。
 * @param pendingCap 待查队列的上限,满了就不再接新的,宁可这一条按默认角色发出去。
 */
class GroupMemberCache(
    private val capacity: Int,
    private val refreshAfterNs: Long,
    private val retryAfterNs: Long,
    private val pendingCap: Int
) {

    /**
     * @param nick 成员的 QQ 昵称(不是群名片)。实时群消息的 `sendNickName` 是空的,
     *   `sender.nickname` 要靠这里补;拿不到时为空串。
     */
    class Member(val role: String, val title: String, internal val atNs: Long, val nick: String = "")

    /** [member] 可能是陈旧的;[scheduled] 为 true 表示这次读取新排进了一个待查项,调用方该去唤醒查询线程。 */
    class Lookup(val member: Member?, val scheduled: Boolean)

    private data class Key(val group: Long, val uid: String)

    private val members = object : LinkedHashMap<Key, Member>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Member>?): Boolean = size > capacity
    }

    /** 上一次把这个成员排进待查队列的时刻。按插入序封顶,和 [members] 同容量。 */
    private val askedAtNs = object : LinkedHashMap<Key, Long>(256, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Long>?): Boolean = size > capacity
    }

    /** 群号 → 待查 uid。按群聚合,一次内核调用可以带一批。 */
    private val pending = LinkedHashMap<Long, LinkedHashSet<String>>()
    private var pendingCount = 0

    private fun cancelPending(group: Long, uid: String) {
        val bucket = pending[group] ?: return
        if (!bucket.remove(uid)) return
        pendingCount--
        if (bucket.isEmpty()) pending.remove(group)
        askedAtNs.remove(Key(group, uid))
        cancelled++
    }

    private var cancelled = 0L
    @Synchronized fun cancelledCount(): Long = cancelled

    @Synchronized
    fun put(group: Long, uid: String, role: String, title: String, nowNs: Long, nick: String = "") {
        if (group <= 0L || uid.isEmpty()) return
        val key = Key(group, uid)
        cancelPending(group, uid)
        // 有些 MemberInfo 推送不带 nick(只改了名片/角色),别把之前拿到的昵称冲成空串
        val keepNick = if (nick.isEmpty()) members[key]?.nick ?: "" else nick
        members[key] = Member(role, title, nowNs, keepNick)
    }

    @Synchronized
    fun remove(group: Long, uid: String) {
        cancelPending(group, uid)
        members.remove(Key(group, uid))
    }

    /**
     * @param allowLookup 为 false 时只读缓存,不排待查项(查询被配置关掉时用)。
     */
    @Synchronized
    fun get(group: Long, uid: String, nowNs: Long, allowLookup: Boolean = true): Lookup {
        if (group <= 0L || uid.isEmpty()) return Lookup(null, false)
        val key = Key(group, uid)
        val m = members[key]
        val fresh = m != null && (nowNs - m.atNs) < refreshAfterNs
        if (fresh || !allowLookup) return Lookup(m, false)

        val asked = askedAtNs[key]
        if (asked != null && (nowNs - asked) < retryAfterNs) return Lookup(m, false)
        if (pendingCount >= pendingCap) return Lookup(m, false)
        val bucket = pending.getOrPut(group) { LinkedHashSet() }
        if (!bucket.add(uid)) return Lookup(m, false)
        pendingCount++
        // 先删再放:LinkedHashMap 覆盖已有键不会刷新插入序,不这样做的话刚问过的人反而最先被淘汰
        askedAtNs.remove(key)
        askedAtNs[key] = nowNs
        return Lookup(m, true)
    }

    /** 取出一个群的一批待查 uid(最多 [max] 个);没有待查项时返回 null。 */
    @Synchronized
    fun takeBatch(max: Int): Pair<Long, List<String>>? {
        val it = pending.entries.iterator()
        if (!it.hasNext()) return null
        val entry = it.next()
        val group = entry.key
        val bucket = entry.value
        val out = ArrayList<String>(minOf(max, bucket.size))
        val uids = bucket.iterator()
        while (uids.hasNext() && out.size < max) {
            out.add(uids.next())
            uids.remove()
        }
        pendingCount -= out.size
        if (bucket.isEmpty()) it.remove()
        return group to out
    }

    /** 内存紧张时只缩减可重查的成员快照，保留待查与重试限流。 */
    @Synchronized
    fun trim() {
        val keep = members.size / 2
        val it = members.entries.iterator()
        while (members.size > keep && it.hasNext()) {
            it.next()
            it.remove()
        }
    }

    @Synchronized
    fun clear() {
        members.clear()
        askedAtNs.clear()
        pending.clear()
        pendingCount = 0
    }

    @Synchronized
    fun size(): Int = members.size

    @Synchronized
    fun pendingCount(): Int = pendingCount
}
