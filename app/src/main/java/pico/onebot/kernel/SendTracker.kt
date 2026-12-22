package pico.onebot.kernel

import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import pico.onebot.core.Promise
import java.util.concurrent.ConcurrentHashMap

/**
 * 发送回执关联:我们**预生成** msgId 传给 `sendMsg`,内核随后会在
 * `onAddSendMsg` / `onMsgInfoListAdd` 里带着同一个 msgId 把落库记录送回来。
 * 于是"发送结果"和"事件流"能精确对上,不靠时间窗 + 内容 hash 猜。
 */
object SendTracker {

    private const val FAILURE_CAP = 256
    private const val FAILURE_TTL_NS = 60_000_000_000L

    /** KSENDSTATUS:0 失败、1 发送中、2 成功、3 成功但没有 seq。只有 2 带的 msgSeq 是服务端分配的真值。 */
    const val SEND_STATUS_OK = 2

    /** 切号后 msgId 可重用，旧请求的 finally 不能移除新请求的回执。 */
    data class Key(val epoch: Long, val msgId: Long)

    private val waiting = ConcurrentHashMap<Key, Promise<MsgRecord>>()

    /**
     * 同一 msgId 的"服务端确认"记录。`onAddSendMsg` 的首条记录 seq 是占位值,真 seq 要等
     * sendStatus=2 的那次 `onMsgInfoListUpdate`;两者分开等,首条记录照旧立即返回。
     * 生命周期与 [waiting] 一致:[expect] 建、[forget] 删。
     */
    private val confirmed = ConcurrentHashMap<Key, Promise<MsgRecord>>()

    fun expect(key: Key): Promise<MsgRecord> {
        val p = Promise<MsgRecord>()
        waiting[key] = p
        confirmed[key] = Promise()
        return p
    }

    fun forget(key: Key) {
        waiting.remove(key)
        confirmed.remove(key)
    }

    fun onRecordSeen(record: MsgRecord, epoch: Long) {
        // 期待回执的键在调用 sendMsg 前已经发布。普通收消息避免构造键和两次查表。
        if (waiting.isEmpty() && confirmed.isEmpty()) return
        val key = Key(epoch, record.msgId)
        if (record.sendStatus == SEND_STATUS_OK && record.msgSeq != 0L) {
            confirmed[key]?.resolve(record)
        }
        val p = waiting.remove(key) ?: return
        p.resolve(record)
    }

    /**
     * 最多等 [timeoutMs] 拿服务端确认后的记录;拿不到返回 null(调用方照旧用首条记录,
     * 之后的确认更新由 MsgPipeline 补写进 MsgIdStore)。不是 [expect] 过的 msgId 直接返回 null。
     */
    fun awaitConfirmed(key: Key, timeoutMs: Long): MsgRecord? =
        confirmed[key]?.await(timeoutMs)

    internal fun confirmation(key: Key): Promise<MsgRecord>? = confirmed[key]

    fun pending(): Int = waiting.size

    /** 会话丢失/切号时释放全部在途发送等待并清空旧账号失败记录。 */
    fun reset() {
        val pendingList = ArrayList<Promise<MsgRecord>>()
        val it = waiting.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (waiting.remove(e.key, e.value)) {
                pendingList.add(e.value)
            }
        }
        synchronized(failuresLock) {
            failures.clear()
        }
        val confirmIt = confirmed.entries.iterator()
        while (confirmIt.hasNext()) {
            val e = confirmIt.next()
            if (confirmed.remove(e.key, e.value)) pendingList.add(e.value)
        }
        for (p in pendingList) p.resolve(null)
    }

    // ---------------- 真实发送失败 ----------------

    /**
     * `IOperateCallback(code=0)` 只说明内核**本地受理**了,真正的投递失败是异步回来的
     * (`onSendMsgError`)。实测合并转发就栽在这上面:回调回 0、本地记录齐全、事件也发了,
     * 但群里根本没收到。所以失败必须单独记账,不能只看回调。
     */
    class SendFailure(
        val msgId: Long,
        val chatType: Int,
        val peerUid: String,
        val code: Int,
        val msg: String
    ) {
        val at: Long = System.currentTimeMillis()
        internal val atNs: Long = System.nanoTime()
    }

    /**
     * 按会话代际与 `msgId` 索引,以插入序保存(最旧在前),避免哈希序淘汰误删刚写入的失败记录。
     */
    private val failuresLock = Any()
    private val failures = LinkedHashMap<Key, SendFailure>()

    fun onSendError(msgId: Long, chatType: Int, peerUid: String, code: Int, msg: String, epoch: Long) {
        val key = Key(epoch, msgId)
        if (msgId == 0L) return
        val f = SendFailure(msgId, chatType, peerUid, code, msg)
        val nowNs = f.atNs
        synchronized(failuresLock) {
            if (!KernelGate.isEpochCurrent(epoch)) return
            failures.remove(key)
            failures[key] = f
            if (failures.size > FAILURE_CAP) {
                val ttlIt = failures.entries.iterator()
                while (ttlIt.hasNext()) {
                    val e = ttlIt.next()
                    if (e.key != key && (nowNs - e.value.atNs).coerceAtLeast(0L) > FAILURE_TTL_NS) {
                        ttlIt.remove()
                    }
                }
                val evictIt = failures.entries.iterator()
                while (failures.size > FAILURE_CAP && evictIt.hasNext()) {
                    val e = evictIt.next()
                    if (e.key != key) evictIt.remove()
                }
            }
        }
        // 正在等这条 msgId 落库的调用方不该再干等到超时
        waiting.remove(key)?.resolve(null)
        confirmed[key]?.resolve(null)
    }

    /** 取走这条 msgId 的异步投递失败(取走即清)。 */
    fun takeFailure(key: Key): SendFailure? {
        if (key.msgId == 0L) return null
        return synchronized(failuresLock) { failures.remove(key) }
    }
}
