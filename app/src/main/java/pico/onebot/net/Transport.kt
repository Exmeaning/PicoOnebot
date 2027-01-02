package pico.onebot.net

import pico.onebot.core.Config
import pico.onebot.core.PicoLog
import pico.onebot.core.Performance
import pico.onebot.event.MetaEvents
import pico.onebot.kernel.KernelGate
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 所有活着的 OneBot 连接(正向 WS 接进来的 + 反向 WS 连出去的)。
 * 事件"序列化一次,多路广播"就发生在这里。
 */
object Transport {

    private const val REPLAY_CAPACITY = 256
    private const val REPLAY_MAX_AGE_NS = 60_000_000_000L
    /** 首个消费者重连回放后保留短时间窗,避免多消费者同时重连时后连上的被饿死。 */
    private const val REPLAY_MULTI_CONSUMER_GRACE_NS = 10_000_000_000L
    private const val MAX_TRACKED_REPLAY_CURSORS = 64

    private data class BufferedEvent(
        val seq: Long,
        val text: String,
        val tsNanos: Long,
        var firstReplayedAtNanos: Long = 0L
    )

    private val conns = CopyOnWriteArrayList<WsConn>()
    private val lock = Any()
    private val replayBuffer = ArrayDeque<BufferedEvent>(REPLAY_CAPACITY)
    private val lastReplayedSeqByTag = LinkedHashMap<String, Long>(16, 0.75f, true)
    private var replaySeq: Long = 0L
    private var epoch: Long = 0L

    /**
     * 每条连接建立时对外宣称的 self_id(反向 WS 是握手头 X-Self-ID,正向 WS 是 lifecycle.connect 里的)。
     * 上游框架(NoneBot/aiocqhttp)只在连接建立时认一次 self_id,之后不会改;所以账号一变,
     * 只能把用旧 self_id 建起来的连接关掉让它重连。按对象身份记,WsConn 没重写 equals。
     */
    private val boundSelfId = java.util.IdentityHashMap<WsConn, Long>()

    @Volatile
    private var selfIdWatchInstalled = false

    fun currentEpoch(): Long = synchronized(lock) { epoch }

    fun add(c: WsConn) {
        add(c, -1L)
    }

    /**
     * 登记一条新的 OneBot WebSocket 连接。
     * 若连接已关闭或热重载代际已过期,拒绝登记并确保返回 false。
     */
    fun add(c: WsConn, expectedEpoch: Long): Boolean = add(c, expectedEpoch, -1L)

    /**
     * @param announcedSelfId 这条连接握手时已经对外宣称的 self_id(反向 WS 的 X-Self-ID);
     *   传负数表示没有握手头,以登记时的当前账号为准(正向 WS,lifecycle.connect 也是按它发的)。
     */
    fun add(c: WsConn, expectedEpoch: Long, announcedSelfId: Long): Boolean {
        // 在拿 Transport 锁之前读 self_id:selfUin() 可能要拿 KernelGate 的锁,别嵌套持锁
        val selfId = if (announcedSelfId >= 0L) announcedSelfId else KernelGate.selfUin()
        val ok = addLocked(c, expectedEpoch, selfId)
        if (ok) {
            // 握手到登记之间账号可能已经变了(状态回调在登记前就跑完了,不会再来),这里补查一次
            val cur = KernelGate.selfUin()
            if (isSelfIdStale(selfId, cur) && c.wantsEvents) {
                PicoLog.i("ws ${c.tag} announced self_id=$selfId but current is $cur; closing for reconnect")
                c.closeAsync(CLOSE_SELF_ID_CHANGED)
            }
        }
        return ok
    }

    private fun addLocked(c: WsConn, expectedEpoch: Long, selfId: Long): Boolean {
        synchronized(lock) {
            if (c.closed) return false
            if (expectedEpoch >= 0L && expectedEpoch != epoch) return false
            conns.add(c)
            boundSelfId[c] = selfId
            PicoLog.i("ws connected: " + c.tag + " role=" + c.role + " total=" + conns.size)
            if (c.wantsEvents && Config.enabled && !c.closed) {
                // OneBot v11: 每条新 WS 连接建立后推送一次 lifecycle.connect。
                val connectEvent = MetaEvents.lifecycleEvent("connect").toString()
                c.sendText(connectEvent)
                if (!c.closed && replayBuffer.isNotEmpty()) {
                    replayLocked(c)
                }
            }
            return true
        }
    }

    fun remove(c: WsConn) {
        synchronized(lock) {
            boundSelfId.remove(c)
            if (conns.remove(c)) {
                PicoLog.i("ws closed: " + c.tag + " total=" + conns.size)
            }
        }
    }

    /** 1012 Service Restart:提示对端"稍后重连即可",而不是 1000 那种正常结束。 */
    private const val CLOSE_SELF_ID_CHANGED = 1012

    /**
     * 连接宣称的 self_id 是否已过时:只有当前确实登录着(cur > 0)且与宣称值不同才算。
     * 掉线/登出期间 cur 为 0 不触发 —— 同号重新登录时连接可以原样保留,避免无谓重连。
     */
    internal fun isSelfIdStale(announced: Long, current: Long): Boolean =
        current > 0L && announced != current

    /**
     * 在启动时挂到 KernelGate 状态机上(只挂一次):每次状态迁移都检查一遍,
     * 登录完成(0 -> uin)、切号(A -> B)、session_replaced 后重登都会落到这里。
     */
    fun installSelfIdWatch() {
        synchronized(lock) {
            if (selfIdWatchInstalled) return
            selfIdWatchInstalled = true
        }
        KernelGate.addStateListener { closeStaleSelfId() }
    }

    /**
     * 关闭所有"宣称的 self_id 与当前账号不符"的事件连接,反向 WS 由 WsClient 带新 self_id 重连,
     * 正向 WS 由客户端自行重连(NoneBot 正向模式按首个事件的 self_id 建 Bot,不关连接就永远是旧 Bot)。
     * 纯 `/api` 连接不收事件、也没有 lifecycle,不动它。
     * 每条连接只会被关一次,重连后登记的就是新 self_id,账号不再变就不会再触发,不会形成风暴。
     */
    fun closeStaleSelfId(): Int {
        val cur = KernelGate.selfUin()
        if (cur <= 0L) return 0
        val stale = ArrayList<Pair<WsConn, Long>>()
        synchronized(lock) {
            for (c in conns) {
                if (c.closed || !c.wantsEvents) continue
                val announced = boundSelfId[c] ?: continue
                if (isSelfIdStale(announced, cur)) stale.add(c to announced)
            }
        }
        for ((c, announced) in stale) {
            PicoLog.i("ws ${c.tag}: self_id changed $announced -> $cur, closing for reconnect")
            c.closeAsync(CLOSE_SELF_ID_CHANGED)
        }
        return stale.size
    }

    fun broadcast(text: String) {
        broadcast(text, isMetaEvent(text))
    }

    /**
     * 广播一条已序列化的事件文本。
     * @return 是否至少投递给了一个可接收事件的 WS 消费者。
     */
    fun broadcast(text: String, isMeta: Boolean): Boolean {
        val start = System.nanoTime()
        // 先为每个对端排好序，再在锁外唤醒。即使后续对端异常，也要通知已入队的写线程。
        val wakes = ArrayList<WsConn.Queued>(conns.size)
        try {
            synchronized(lock) {
                val now = System.nanoTime()
                Performance.transportLock.record(now - start)
                if (replayBuffer.isNotEmpty()) pruneExpiredLocked(now)
                var delivered = false
                val shared = OutboundText(text)
                for (c in conns) {
                    if (c.closed) {
                        boundSelfId.remove(c)
                        if (conns.remove(c)) {
                            PicoLog.i("ws closed: " + c.tag + " total=" + conns.size)
                        }
                        continue
                    }
                    if (!c.wantsEvents) continue
                    val queuedAt = System.nanoTime()
                    val ok = c.enqueue(shared, wakes)
                    val elapsed = System.nanoTime() - queuedAt
                    c.broadcastEnqueue.record(elapsed)
                    Performance.enqueue.record(elapsed)
                    if (ok) {
                        delivered = true
                    }
                }
                if (!delivered && Config.enabled && !isMeta) {
                    enqueueReplayLocked(text, now)
                }
                return delivered
            }
        } finally {
            for (item in wakes) item.wake()
        }
    }

    private fun enqueueReplayLocked(text: String, now: Long) {
        pruneExpiredLocked(now)
        while (replayBuffer.size >= REPLAY_CAPACITY) {
            replayBuffer.removeFirst()
        }
        replayBuffer.addLast(BufferedEvent(++replaySeq, text, now))
    }

    /**
     * 非破坏性回放:不立刻把缓冲条目弹空,让在短窗内相继重连的多个 WS 消费者都能收到;
     * 对具备稳定标识的反向 WS 连接按序号去重,避免抖动重连重复投递。
     */
    private fun replayLocked(c: WsConn) {
        val now = System.nanoTime()
        pruneExpiredLocked(now)
        if (replayBuffer.isEmpty()) return
        val stableTag = if (c.tag.startsWith("rws:")) c.tag else null
        val prevSeq = if (stableTag != null) (lastReplayedSeqByTag[stableTag] ?: 0L) else 0L
        var maxSentSeq = prevSeq
        var replayed = 0
        for (ev in replayBuffer) {
            if (ev.seq <= prevSeq) continue
            if (!c.sendText(ev.text)) break
            if (ev.firstReplayedAtNanos == 0L) {
                ev.firstReplayedAtNanos = now
            }
            maxSentSeq = ev.seq
            replayed++
        }
        if (stableTag != null && maxSentSeq > prevSeq) {
            lastReplayedSeqByTag[stableTag] = maxSentSeq
            while (lastReplayedSeqByTag.size > MAX_TRACKED_REPLAY_CURSORS) {
                val it = lastReplayedSeqByTag.entries.iterator()
                if (!it.hasNext()) break
                it.next()
                it.remove()
            }
        }
        if (replayed > 0) {
            PicoLog.i("replayed $replayed buffered event(s) to " + c.tag)
        }
    }

    private fun pruneExpiredLocked(nowNanos: Long) {
        val it = replayBuffer.iterator()
        while (it.hasNext()) {
            val ev = it.next()
            val tooOld = (nowNanos - ev.tsNanos) > REPLAY_MAX_AGE_NS
            val graceExpired = ev.firstReplayedAtNanos != 0L &&
                (nowNanos - ev.firstReplayedAtNanos) > REPLAY_MULTI_CONSUMER_GRACE_NS
            if (tooOld || graceExpired) {
                it.remove()
            }
        }
    }

    /**
     * 轻量扫描顶层 JSON 的 `post_type` 字段,避免为了判断是否为 meta_event
     * 而完整构造整棵 `JSONObject` DOM。
     */
    internal fun isMetaEvent(text: String): Boolean {
        if (!text.contains("\"meta_event\"")) return false
        var i = 0
        val n = text.length
        var depth = 0
        while (i < n) {
            when (text[i]) {
                '{' -> {
                    depth++
                    i++
                }
                '}' -> {
                    depth--
                    i++
                }
                '"' -> {
                    val keyStart = i + 1
                    val keyEnd = scanJsonStringEnd(text, i)
                    if (keyEnd < 0) return false
                    if (depth == 1 && regionMatchesKey(text, keyStart, keyEnd, "post_type")) {
                        var j = skipWs(text, keyEnd + 1)
                        if (j < n && text[j] == ':') {
                            j = skipWs(text, j + 1)
                            if (j < n && text[j] == '"') {
                                val valEnd = scanJsonStringEnd(text, j)
                                if (valEnd < 0) return false
                                return regionMatchesKey(text, j + 1, valEnd, "meta_event")
                            }
                            return false
                        }
                    }
                    i = keyEnd + 1
                }
                else -> i++
            }
        }
        return false
    }

    private fun scanJsonStringEnd(s: String, openQuoteIdx: Int): Int {
        var i = openQuoteIdx + 1
        val n = s.length
        while (i < n) {
            when (s[i]) {
                '\\' -> i += 2
                '"' -> return i
                else -> i++
            }
        }
        return -1
    }

    private fun skipWs(s: String, start: Int): Int {
        var i = start
        val n = s.length
        while (i < n) {
            when (s[i]) {
                ' ', '\t', '\r', '\n' -> i++
                else -> return i
            }
        }
        return n
    }

    private fun regionMatchesKey(s: String, start: Int, end: Int, expected: String): Boolean {
        if (end - start != expected.length) return false
        return s.regionMatches(start, expected, 0, expected.length)
    }

    fun count(): Int = conns.size

    /** 当前存活且订阅事件(`/event` 或 `/`)的 WS 消费者数量(不含纯 `/api` 连接)。 */
    fun eventConsumerCount(): Int = conns.count { !it.closed && it.wantsEvents }

    /** 某个网络配置项当前真正挂着的对端数量(WebUI 的在线灯只认这个,不认 enabled)。 */
    fun peers(ownerId: String): Int =
        if (ownerId.isEmpty()) 0 else conns.count { !it.closed && it.ownerId == ownerId }

    fun enqueueStats() = org.json.JSONArray().apply {
        for (c in conns) if (c.wantsEvents) put(c.stats())
    }

    fun describe(): List<String> = conns.map {
        it.tag + "(" + it.role + (if (it.overflowCount() > 0) ", overflow=" + it.overflowCount() else "") + ")"
    }

    /** 会话失效或切号时清空重连回放缓冲与游标,防止重连 WS 收到旧账号事件。 */
    fun clearReplay() {
        synchronized(lock) {
            replayBuffer.clear()
            lastReplayedSeqByTag.clear()
        }
    }

    fun closeAll() {
        val snapshot: List<WsConn>
        synchronized(lock) {
            epoch++
            snapshot = ArrayList(conns)
            conns.clear()
            boundSelfId.clear()
            if (!Config.enabled) {
                replayBuffer.clear()
                lastReplayedSeqByTag.clear()
            }
        }
        for (c in snapshot) {
            c.close()
        }
    }
}
