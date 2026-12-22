package pico.onebot.kernel

import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import org.json.JSONObject
import pico.onebot.action.MediaUrlResolver
import pico.onebot.core.Config
import pico.onebot.core.Performance
import pico.onebot.core.PicoLog
import pico.onebot.event.EventBus
import pico.onebot.msg.MsgCodec
import pico.onebot.msg.MsgIdStore
import pico.onebot.proto.Ob
import java.util.LinkedHashSet
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * 收消息的三道闸门(见 docs/PicoOneBot-架构与流程.md §3.2):
 *  1) 去重闸 —— 同一条消息会从 onRecvMsg / onMsgInfoListAdd 各来一次,离线补拉还会再来;
 *  2) 自发闸 —— 自己发的走 message_sent,绝不再当 message 投一次(否则机器人自问自答);
 *  3) 顺序闸 —— 回调只入队,单线程出队转换,内核回调线程绝不被 IO 拖住。
 */
object MsgPipeline {

    private const val DEDUP_CAP = 4096

    /**
     * 更新补投的时效窗口(秒)。去重表只在内存、上限 4096、重启即清,表情回应/语音转文字之类的更新
     * 落到很早的旧消息上时,旧消息早被挤出去重表 —— 不设窗口就会被当新消息再投一次 message。
     */
    private const val REPLAY_WINDOW_SEC = 600L

    private const val PENDING_EMPTY_CAP = 1024

    private val seen = LinkedHashSet<Long>()
    private val recalled = LinkedHashSet<Long>()

    // 以空记录到达、被当垃圾丢掉(没进去重表)的 msgId。它们之后若被 onMsgInfoListUpdate 补齐,
    // 是**从没投过**的消息,补投不受 REPLAY_WINDOW_SEC 限制 —— 停机后重新上线时离线消息的
    // msgTime 本来就老,只看时间会把"先空后补"的离线消息悄悄丢掉。
    private val pendingEmpty = LinkedHashSet<Long>()

    private val queueLock = Any()

    private lateinit var queue: ArrayBlockingQueue<Job>

    private val enqueued = AtomicLong()
    private val duplicates = AtomicLong()
    private val droppedIn = AtomicLong()
    private val droppedJunk = AtomicLong()
    private val droppedStaleUpdate = AtomicLong()

    private val sendErrors = AtomicLong()
    private val noMsgId = AtomicLong()
    private val converted = AtomicLong()

    // 群撤回的操作者取自被撤回记录里的灰条(见 handleUpdate)。这三个计数用来在实机上确认
    // "撤回更新到达时灰条已经在记录里"这个前提是否成立:with_revoke 长期为 0 就说明没有,修复等于没生效。
    private val groupRecalls = AtomicLong()
    private val groupRecallsWithRevoke = AtomicLong()
    private val groupRecallsByOther = AtomicLong()

    @Volatile
    private var running = false

    private class SendErrorPayload(
        val msgId: Long,
        val chatType: Int,
        val peerUid: String,
        val code: Int,
        val msg: String
    )

    private class Job(
        val kind: Int,
        val epoch: Long,
        val records: List<MsgRecord> = emptyList(),
        val sendError: SendErrorPayload? = null,
        val queuedAt: Long = System.nanoTime()
    )

    private const val KIND_INCOMING = 0
    private const val KIND_UPDATE = 1
    private const val KIND_SELF_SENT = 2
    private const val KIND_SEND_ERROR = 3

    fun start() {
        synchronized(this) {
            if (running) return
            queue = ArrayBlockingQueue(Config.eventQueueSize.coerceAtLeast(16))
            running = true
        }
        Thread({ pump() }, "pico-msgpipe").apply { isDaemon = true }.start()
    }

    /** KernelGate 递增会话代际后清空队列与去重表,阻止旧账号消息串发到新会话。 */
    fun reset() {
        if (running) {
            synchronized(queueLock) {
                queue.clear()
            }
        }
        synchronized(seen) { seen.clear() }
        synchronized(recalled) { recalled.clear() }
        synchronized(pendingEmpty) { pendingEmpty.clear() }
        PicoLog.d("msg pipeline reset")
    }

    // ---------------- 内核回调入口(必须极快返回) ----------------

    fun onIncoming(source: String, records: ArrayList<MsgRecord>, epoch: Long) {
        if (records.isEmpty() || !KernelGate.isEpochCurrent(epoch)) return
        for (r in records) SendTracker.onRecordSeen(r, epoch)
        offer(Job(KIND_INCOMING, epoch, if (records.size == 1) listOf(records[0]) else ArrayList(records)))
    }

    fun onUpdate(records: ArrayList<MsgRecord>, epoch: Long) {
        if (records.isEmpty() || !KernelGate.isEpochCurrent(epoch)) return
        for (r in records) SendTracker.onRecordSeen(r, epoch)
        offer(Job(KIND_UPDATE, epoch, if (records.size == 1) listOf(records[0]) else ArrayList(records)))
    }

    fun onSelfSent(record: MsgRecord, epoch: Long) {
        if (!KernelGate.isEpochCurrent(epoch)) return
        SendTracker.onRecordSeen(record, epoch)
        offer(Job(KIND_SELF_SENT, epoch, listOf(record)))
    }

    /**
     * 发送失败的异步通知。快路径立即唤醒 SendTracker,耗时的查表/JNI 富化卸载到管道线程执行。
     */
    fun onSendError(msgId: Long, contact: Any?, code: Int, msg: String, epoch: Long) {
        if (!KernelGate.isEpochCurrent(epoch)) return
        val c = contact as? com.tencent.qqnt.kernelpublic.nativeinterface.Contact
        val chatType = c?.chatType ?: 0
        val peerUid = c?.peerUid ?: ""
        sendErrors.incrementAndGet()
        PicoLog.w("send failed msgId=$msgId chat=$chatType peer=$peerUid code=$code $msg")
        SendTracker.onSendError(msgId, chatType, peerUid, code, msg, epoch)
        offer(
            Job(
                kind = KIND_SEND_ERROR,
                epoch = epoch,
                sendError = SendErrorPayload(msgId, chatType, peerUid, code, msg)
            )
        )
    }

    fun onSysMsg(payload: Any?) {
        // P2:onRecvSysMsg 给的是 protobuf 字节(ArrayList<Byte>),解出来才能产 request 事件
        val size = (payload as? java.util.ArrayList<*>)?.size ?: 0
        PicoLog.d("onRecvSysMsg bytes=$size (request 事件解析待 M5)")
    }

    private fun offer(job: Job) {
        if (!running) return
        enqueued.incrementAndGet()
        synchronized(queueLock) {
            if (!KernelGate.isEpochCurrent(job.epoch)) return
            while (!queue.offer(job)) {
                if (queue.poll() != null) droppedIn.incrementAndGet()
            }
        }
    }

    // ---------------- 单线程转换 ----------------

    private fun pump() {
        while (running) {
            val job = try {
                queue.take()
            } catch (t: InterruptedException) {
                if (!running) return
                PicoLog.w("msgpipe interrupted while running, continuing")
                continue
            } catch (t: Throwable) {
                PicoLog.w("msgpipe take failed", t)
                continue
            }
            Performance.recordQueue(job.queuedAt)
            if (!KernelGate.isEpochCurrent(job.epoch)) continue
            if (job.kind == KIND_SEND_ERROR) {
                try {
                    job.sendError?.let { handleSendError(it, job.epoch) }
                } catch (t: Throwable) {
                    PicoLog.w("send error enrich failed msgId=" + (job.sendError?.msgId ?: 0L), t)
                }
                continue
            }
            for (r in job.records) {
                if (!KernelGate.isEpochCurrent(job.epoch)) break
                try {
                    when (job.kind) {
                        KIND_INCOMING -> Performance.inbound.measure { handleIncoming(r, job.epoch, forceSelf = false) }
                        KIND_SELF_SENT -> handleIncoming(r, job.epoch, forceSelf = true)
                        else -> handleUpdate(r, job.epoch)
                    }
                } catch (t: Throwable) {
                    PicoLog.w("msg convert failed msgId=" + r.msgId, t)
                }
            }
        }
    }

    private fun handleSendError(p: SendErrorPayload, epoch: Long) {
        if (!KernelGate.isEpochCurrent(epoch)) return
        val entry = MsgIdStore.byMsgId(p.msgId)
        val event = Ob.event("notice")
            .put("notice_type", "pico_send_failed")
            .put("message_id", entry?.messageId ?: 0)
            .put("msg_id", p.msgId.toString())
            .put("error_code", p.code)
            .put("error_message", p.msg)
        if (p.chatType == 2) {
            event.put("group_id", p.peerUid.toLongOrNull() ?: 0L)
        } else {
            event.put("user_id", UinUidStore.uin(p.peerUid, epoch))
        }
        if (!KernelGate.isEpochCurrent(epoch)) return
        EventBus.post(event, epoch)
    }

    private fun handleIncoming(rec: MsgRecord, epoch: Long, forceSelf: Boolean = false) {
        if (!KernelGate.isEpochCurrent(epoch)) return
        // 内核会为"发送失败 / 占位 / 已清空"的消息也回调 MsgRecord,elements 是空的。
        // 放它过去就会变成一条 user_id=0、message=[] 的垃圾事件,还白占一个 message_id。
        if ((rec.elements?.size ?: 0) == 0) {
            droppedJunk.incrementAndGet()
            markPendingEmpty(rec.msgId, epoch)
            if (PicoLog.debugEnabled) PicoLog.d("drop empty record " + digest(rec))
            return
        }
        if (rec.msgId == 0L) noMsgId.incrementAndGet()
        if (seenContains(rec.msgId)) {
            duplicates.incrementAndGet()
            return
        }

        val isSelf = forceSelf || MsgCodec.isSelfSent(rec)
        if (isSelf && !Config.reportSelfMessage) {
            markSeen(rec.msgId, epoch)
            return
        }
        if (PicoLog.debugEnabled) PicoLog.d((if (isSelf) "self " else "recv ") + digest(rec))

        val body = MsgCodec.toMessageBody(rec, epoch, isSelf) ?: run {
            if (!KernelGate.isEpochCurrent(epoch)) return
            droppedJunk.incrementAndGet()
            markPendingEmpty(rec.msgId, epoch)
            if (PicoLog.debugEnabled) PicoLog.d("drop empty decoded record " + digest(rec))
            return
        }
        if (!KernelGate.isEpochCurrent(epoch)) return
        // toMessageBody 每次都创建独立对象，已有 time 和 post_type。
        val event = body.put("self_id", KernelGate.selfUin())
        if (isSelf) {
            event.put("post_type", "message_sent")
            // 私聊自发消息里 user_id 是**自己**,不补 target_id 的话"发给了谁"就彻底丢了
            // (群聊有 group_id 所以不受影响)。上游框架靠这个字段归会话。
            if (rec.chatType != 2) {
                val target = if (rec.peerUin > 0) rec.peerUin else UinUidStore.uin(rec.peerUid, epoch)
                if (target > 0) event.put("target_id", target)
            }
        }
        if (!KernelGate.isEpochCurrent(epoch)) return
        if (!markSeen(rec.msgId, epoch)) return
        converted.incrementAndGet()
        pico.onebot.core.Counters.onRecv()
        if (!isSelf) {
            val peer = rec.peerUid ?: ""
            MsgWatchdog.onInboundMessage(rec.chatType, peer, rec.msgSeq, epoch)
            ReadReporter.onInboundMessage(rec.chatType, peer, epoch)
        }
        // 实时路径只发布已经落地的本地文件，绝不在这里等 downloadRichMedia / 直链下载。
        // 否则一个未回调的图片就会占住唯一的消费线程，把后续消息和撤回通知全部堵住。
        // 需要联网回填图片时由历史查询或 get_msg 在动作线程上做，并共用总时间预算。
        if (event.optString("raw_message").contains("[CQ:image")) try {
            val filled = Performance.media.measure {
                MediaUrlResolver.fillMessage(
                    event, MediaUrlResolver.Budget(9), onlyMissing = !isSelf,
                    allowNetwork = false, expectedEpoch = epoch
                )
            }
            if (filled > 0) PicoLog.d("live image urls filled: $filled self=$isSelf")
        } catch (t: Throwable) {
            PicoLog.w("live image url fill failed: " + t.message)
        }
        // 图片发布期间如果已经切号/会话失效，旧账号事件不能进入新会话的 EventBus。
        if (!KernelGate.isEpochCurrent(epoch)) return
        EventBus.post(event, epoch)
    }

    private fun revokeElementOf(rec: MsgRecord) = try {
        rec.elements?.firstOrNull { it.elementType == MsgCodec.T_GREY_TIP }?.grayTipElement?.revokeElement
    } catch (t: Throwable) {
        null
    }

    private fun uinOfUid(uid: String?, epoch: Long): Long {
        if (uid.isNullOrEmpty()) return 0L
        if (uid == KernelGate.selfUid()) return KernelGate.selfUin()
        return UinUidStore.uin(uid, epoch)
    }

    private fun handleUpdate(rec: MsgRecord, epoch: Long) {
        if (!KernelGate.isEpochCurrent(epoch)) return
        if (rec.recallTime > 0 && markRecalled(rec.msgId, epoch)) {
            val entry = MsgIdStore.byMsgId(rec.msgId)
            val messageId = entry?.messageId ?: 0
            val operator = if (rec.senderUin > 0) rec.senderUin else UinUidStore.uin(rec.senderUid, epoch)
            // 群里撤回的人不一定是发消息的人(管理员可以撤别人的)。被撤回的记录里,元素会换成一条灰条,
            // 上面写着操作者和原发送者;以前两个字段都填记录的发送者,管理员撤回时 operator_id 是错的。
            // 灰条里拿不到的那一项退回原来的取法。
            var recallUser = operator
            var recallOperator = operator
            if (rec.chatType == 2) {
                groupRecalls.incrementAndGet()
                val revoke = revokeElementOf(rec)
                if (revoke != null) {
                    groupRecallsWithRevoke.incrementAndGet()
                    uinOfUid(revoke.origMsgSenderUid, epoch).let { if (it > 0L) recallUser = it }
                    uinOfUid(revoke.operatorUid, epoch).let { if (it > 0L) recallOperator = it }
                    if (recallOperator != recallUser) groupRecallsByOther.incrementAndGet()
                }
            }
            if (!KernelGate.isEpochCurrent(epoch)) return
            val event = Ob.event("notice")
            // OneBot 11 的 friend_recall.user_id 是**好友**的 QQ 号。以前填被撤回记录的发送者,
            // 机器人撤回自己发给好友的消息时就成了自己的号。私聊会话对端就是好友;取不到才退回发送者。
            val friendUin = if (rec.chatType != 2) {
                val peer = if (rec.peerUin > 0) rec.peerUin else UinUidStore.uin(rec.peerUid, epoch)
                if (peer > 0L) peer else operator
            } else 0L
            if (rec.chatType == 2) {
                event.put("notice_type", "group_recall")
                    .put("group_id", rec.peerUid?.toLongOrNull() ?: rec.peerUin)
                    .put("user_id", recallUser)
                    .put("operator_id", recallOperator)
                    .put("message_id", messageId)
            } else {
                event.put("notice_type", "friend_recall")
                    .put("user_id", friendUin)
                    .put("operator_id", operator)
                    .put("message_id", messageId)
            }
            if (KernelGate.isEpochCurrent(epoch)) EventBus.post(event, epoch)
            return
        }
        // 自己发的消息:sendStatus=成功 的这次更新才带服务端分配的真 seq,纠正登记时的占位值
        if (rec.recallTime <= 0 && rec.sendStatus == SendTracker.SEND_STATUS_OK && rec.msgSeq != 0L) {
            MsgIdStore.updateSeq(rec.msgId, rec.msgSeq, epoch)
        }
        // 未被去重闸放行过的更新(例如离线消息先 update 后 add,或初始空记录后续补齐)也要能成为 message。
        // 但只补投新近的:旧消息的更新(表情回应等)不是新消息,见 REPLAY_WINDOW_SEC。
        // 例外是本进程见过它以空记录到达(pendingEmpty):那是从没投过的消息,无论多老都要补投。
        if (rec.recallTime <= 0 && !seenContains(rec.msgId) && (rec.elements?.size ?: 0) > 0) {
            val wasEmpty = takePendingEmpty(rec.msgId, epoch)
            if (!replayAllowed(wasEmpty, rec.msgTime, System.currentTimeMillis() / 1000L, REPLAY_WINDOW_SEC)) {
                droppedStaleUpdate.incrementAndGet()
                if (PicoLog.debugEnabled) PicoLog.d("skip stale update " + digest(rec))
                return
            }
            handleIncoming(rec, epoch, forceSelf = false)
        }
    }

    /**
     * 更新记录能否补投为 message。msgTime 缺失(<=0)时无从判断,保持旧行为放行;
     * 时间在未来(时钟偏差)也放行。
     */
    internal fun replayAllowed(wasPendingEmpty: Boolean, msgTimeSec: Long, nowSec: Long, windowSec: Long): Boolean =
        wasPendingEmpty || isFreshForReplay(msgTimeSec, nowSec, windowSec)

    internal fun isFreshForReplay(msgTimeSec: Long, nowSec: Long, windowSec: Long): Boolean {
        if (msgTimeSec <= 0L) return true
        return msgTimeSec >= nowSec - windowSec
    }

    /** sendStatus / sendType 没有公开枚举,取值只能靠线上样本认,所以原样打出来。 */
    private fun digest(rec: MsgRecord): String =
        "msgId=" + rec.msgId + " seq=" + rec.msgSeq + " chat=" + rec.chatType +
            " elems=" + (rec.elements?.size ?: 0) + " sendStatus=" + rec.sendStatus +
            " sendType=" + rec.sendType + " senderUin=" + rec.senderUin +
            " senderUid=" + shortUid(rec.senderUid) + " peerUid=" + (rec.peerUid ?: "") +
            " peerUin=" + rec.peerUin + " online=" + rec.isOnlineMsg

    private fun shortUid(uid: String?): String =
        if (uid.isNullOrEmpty()) "" else if (uid.length <= 6) uid else uid.take(6) + "***"

    // ---------------- 去重 ----------------

    private fun markSeen(msgId: Long, epoch: Long): Boolean = synchronized(seen) {
        if (!KernelGate.isEpochCurrent(epoch)) return false
        if (msgId == 0L) return true
        if (!seen.add(msgId)) return false
        trim(seen)
        true
    }

    private fun markPendingEmpty(msgId: Long, epoch: Long) {
        if (msgId == 0L) return
        synchronized(pendingEmpty) {
            if (!KernelGate.isEpochCurrent(epoch)) return
            pendingEmpty.add(msgId)
            while (pendingEmpty.size > PENDING_EMPTY_CAP) {
                val it = pendingEmpty.iterator()
                if (!it.hasNext()) break
                it.next()
                it.remove()
            }
        }
    }

    private fun takePendingEmpty(msgId: Long, epoch: Long): Boolean =
        msgId != 0L && synchronized(pendingEmpty) { KernelGate.isEpochCurrent(epoch) && pendingEmpty.remove(msgId) }

    private fun seenContains(msgId: Long): Boolean = synchronized(seen) { seen.contains(msgId) }

    private fun markRecalled(msgId: Long, epoch: Long): Boolean = synchronized(recalled) {
        if (!KernelGate.isEpochCurrent(epoch)) return false
        if (!recalled.add(msgId)) return false
        trim(recalled)
        true
    }

    private fun trim(set: LinkedHashSet<Long>) {
        while (set.size > DEDUP_CAP) {
            val it = set.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
    }

    fun stats(): JSONObject = JSONObject()
        .put("enqueued", enqueued.get())
        .put("duplicates", duplicates.get())
        .put("converted", converted.get())
        .put("dropped", droppedIn.get())
        .put("dropped_junk", droppedJunk.get())
        .put("dropped_stale_update", droppedStaleUpdate.get())
        .put("send_errors", sendErrors.get())
        .put("no_msgid", noMsgId.get())
        .put("group_recalls", groupRecalls.get())
        .put("group_recalls_with_revoke", groupRecallsWithRevoke.get())
        .put("group_recalls_by_other", groupRecallsByOther.get())
        .put("pending", if (running) queue.size else 0)
        .put("dedup_size", synchronized(seen) { seen.size })
        .put("last_recv_at", pico.onebot.core.Counters.lastRecvAt())
}
