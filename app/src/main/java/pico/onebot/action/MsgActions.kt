package pico.onebot.action

import com.tencent.qqnt.kernelpublic.nativeinterface.Contact
import com.tencent.qqnt.kernel.nativeinterface.IGetMultiMsgCallback
import com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback
import com.tencent.qqnt.kernel.nativeinterface.IOperateCallback
import com.tencent.qqnt.kernel.nativeinterface.MsgAttributeInfo
import com.tencent.qqnt.kernel.nativeinterface.MsgElement
import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import org.json.JSONArray
import org.json.JSONObject
import pico.onebot.core.ActionSuspension
import pico.onebot.core.Config
import pico.onebot.core.Performance
import pico.onebot.core.PicoLog
import pico.onebot.core.Promise
import pico.onebot.core.RateLimiter
import pico.onebot.kernel.KernelGate
import pico.onebot.kernel.ReadReporter
import pico.onebot.kernel.SendTracker
import pico.onebot.kernel.UinUidStore
import pico.onebot.kernel.NickStore
import pico.onebot.msg.ForwardStore
import pico.onebot.msg.MsgCodec
import pico.onebot.msg.MsgIdStore
import pico.onebot.proto.Ob

/**
 * 消息类动作。发送路径按 docs §4 实现:**预生成 msgId → sendMsg → 等回执 + 等落库记录**。
 * 未登录时每个动作都明确回 1400(不是抛异常,也不是静默成功)。
 */
object MsgActions {

    private const val CHAT_PRIVATE = 1
    private const val CHAT_GROUP = 2

    /** 发送后等服务端确认 seq 的上限。sendMsg 回执通常在服务端确认之后才回,多数情况下不用真等。 */
    private const val CONFIRM_WAIT_MS = 300L

    private data class OpResult(val code: Int, val msg: String)
    private data class MsgListResult(val code: Int, val msg: String, val records: ArrayList<MsgRecord>?)

    // 取值器而非值:WebUI 改发送速率后立刻生效,不必重启
    private val limiter by lazy { RateLimiter { Config.sendRatePerSec } }

    fun register() {
        ActionRouter.registerSuspending("send_msg") { p, epoch ->
            val rawType = MsgCodec.optNonNullString(p, "message_type").trim()
            val type = if (rawType.isNotEmpty()) {
                rawType
            } else if (p.has("group_id")) {
                // 显式群号即使非法也只能走群号校验，不能把内容改发给 user_id。
                "group"
            } else {
                "private"
            }
            when (type) {
                "group" -> sendGroup(p, epoch)
                "private" -> sendPrivate(p, epoch)
                else -> Ob.failed(Ob.RC_BAD_PARAM, "非法 message_type: $type (仅支持 group / private)")
            }
        }
        ActionRouter.registerSuspending("send_group_msg", ::sendGroup)
        ActionRouter.registerSuspending("send_private_msg", ::sendPrivate)
        ActionRouter.registerSession("delete_msg", ::deleteMsg)
        ActionRouter.registerSuspending("get_msg", ::getMsg)
        ActionRouter.registerSession("get_forward_msg", ::getForwardMsg)
        ActionRouter.registerSession("mark_msg_as_read") { p, epoch -> markMsgAsRead(p, epoch, null) }
        ActionRouter.registerSession("mark_group_msg_as_read") { p, epoch -> markMsgAsRead(p, epoch, CHAT_GROUP) }
        ActionRouter.registerSession("mark_private_msg_as_read") { p, epoch -> markMsgAsRead(p, epoch, CHAT_PRIVATE) }
    }

    private fun optLongParam(p: JSONObject, key: String): Long {
        if (!p.has(key) || p.isNull(key)) return 0L
        return JsonParamRules.strictLong(p.opt(key)) ?: 0L
    }

    private fun optIntParam(p: JSONObject, key: String): Int {
        if (!p.has(key) || p.isNull(key)) return 0
        val value = JsonParamRules.strictLong(p.opt(key)) ?: return 0
        if (value < Int.MIN_VALUE.toLong() || value > Int.MAX_VALUE.toLong()) return 0
        return value.toInt()
    }

    // ---------------- 发送 ----------------

    private suspend fun sendGroup(p: JSONObject, epoch: Long): JSONObject {
        val groupId = optLongParam(p, "group_id")
        if (groupId <= 0) return Ob.failed(Ob.RC_BAD_PARAM, "group_id 缺失或非法")
        return send(Contact(CHAT_GROUP, groupId.toString(), ""), CHAT_GROUP, p, epoch)
    }

    private suspend fun sendPrivate(p: JSONObject, epoch: Long): JSONObject {
        val userId = optLongParam(p, "user_id")
        if (userId <= 0) return Ob.failed(Ob.RC_BAD_PARAM, "user_id 缺失或非法")
        // 私聊的 peerUid 要的是 uid 字符串,不是 QQ 号
        val uid = UinUidStore.uid(userId, epoch)
        if (uid.isEmpty()) {
            return Ob.failed(Ob.RC_NOT_READY, "拿不到 $userId 的 uid(需要先有一次交互或好友列表同步)")
        }
        return send(Contact(CHAT_PRIVATE, uid, ""), CHAT_PRIVATE, p, epoch)
    }

    private suspend fun send(contact: Contact, chatType: Int, p: JSONObject, epoch: Long): JSONObject {
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("send_msg")

        val raw = if (p.isNull("message")) null else p.opt("message")
        val elements: ArrayList<MsgElement> = try {
            // auto_escape=true 时整条当纯文本,不解析 CQ 码
            val segments = if (p.optBoolean("auto_escape", false) && raw is String) {
                MsgCodec.normalize(
                    JSONObject().put("type", "text").put("data", JSONObject().put("text", raw))
                )
            } else {
                MsgCodec.normalize(raw)
            }
            Performance.sendPrepare.measure { MsgCodec.toElements(segments, epoch) }
        } catch (t: MsgCodec.BadSegmentParam) {
            return Ob.failed(Ob.RC_BAD_PARAM, t.message ?: "消息段参数非法")
        } catch (t: MsgCodec.UnsupportedSegment) {
            return Ob.failed(Ob.RC_UNSUPPORTED, "消息段暂不支持: " + t.type)
        } catch (t: pico.onebot.media.MediaFiles.ResolveError) {
            // 取不到源文件是调用方的问题(路径/URL/base64),要说清楚是哪一步失败
            return Ob.failed(Ob.RC_BAD_PARAM, "媒体来源无法读取: " + t.message)
        } catch (t: pico.onebot.media.MediaDownloader.DownloadError) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "媒体下载失败: " + t.message)
        } catch (t: pico.onebot.media.MediaBuilder.BuildError) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "媒体元素构造失败: " + t.message)
        } catch (t: Throwable) {
            return Ob.failed(Ob.RC_BAD_PARAM, "message 解析失败: " + t.javaClass.simpleName + " " + t.message)
        }
        if (elements.isEmpty()) return Ob.failed(Ob.RC_BAD_PARAM, "message 为空")
        // 卡片(forward 段生成的 ark)在 QQ 里只能独占一条,和别的段拼在一起会被内核/服务端整条拒掉
        if (elements.size > 1 && elements.any { it.elementType == MsgCodec.T_ARK }) {
            return Ob.failed(Ob.RC_BAD_PARAM, "forward 段只能单独发送,不能和其他消息段放在同一条里")
        }
        return sendAwaiting(contact, chatType, elements, epoch)
    }

    /** 发送主干:预生成 msgId → sendMsg → 等回执 + 等落库。合并转发的降级路径也走这里。 */
    fun sendElements(contact: Contact, chatType: Int, elements: ArrayList<MsgElement>, epoch: Long): JSONObject =
        ActionSuspension.sync { sendAwaiting(contact, chatType, elements, epoch) }

    private suspend fun sendAwaiting(contact: Contact, chatType: Int, elements: ArrayList<MsgElement>, epoch: Long): JSONObject {
        if (!KernelGate.ready) return Ob.notReady("send_msg")
        val msgService = KernelGate.msgService() ?: return Ob.notReady("send_msg(msgService)")

        if (!Performance.rateLimit.measure { limiter.acquireSuspending() }) return Ob.failed(Ob.RC_TIMEOUT, "发送限速排队超时")

        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("send_msg")
        val msgId = try {
            msgService.generateMsgUniqueId(chatType, System.currentTimeMillis())
        } catch (t: Throwable) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "generateMsgUniqueId 失败: " + t.message)
        }

        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("send_msg")
        val key = SendTracker.Key(epoch, msgId)
        val recordPromise = SendTracker.expect(key)
        val result = Promise<OpResult>()
        val record: MsgRecord?
        val entry: MsgIdStore.Entry
        try {
            if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("send_msg")
            val kind = when (elements.singleOrNull()?.elementType) {
                MsgCodec.T_TEXT -> "text"
                MsgCodec.T_PIC -> "image"
                MsgCodec.T_PTT -> "voice"
                MsgCodec.T_VIDEO -> "video"
                MsgCodec.T_FILE -> "file"
                null -> "mixed"
                else -> "other"
            }
            val kernelStart = System.nanoTime()
            try {
                msgService.sendMsg(
                    msgId,
                    contact,
                    elements,
                    HashMap<Int, MsgAttributeInfo>(),
                    IOperateCallback { code, msg ->
                        result.resolve(OpResult(code, msg ?: ""))
                    }
                )
            } catch (t: Throwable) {
                return Ob.failed(Ob.RC_KERNEL_ERROR, "sendMsg 抛出: " + t.javaClass.simpleName + " " + t.message)
            }

            Performance.sendInvoke.record(System.nanoTime() - kernelStart)
            val op = Performance.sendCallbackWait.measure { ActionSuspension.waitFor(result, Config.kernelTimeoutMs) }.also {
                val elapsed = System.nanoTime() - kernelStart
                Performance.kernelSend.record(elapsed)
                Performance.kernelByType[kind]?.record(elapsed)
            } ?: return Ob.failed(Ob.RC_TIMEOUT, "sendMsg 回执超时(msgId=$msgId)")
            if (op.code != 0) {
                // 刚登录/刚重启时 BDH(富媒体上传通道)的 host 列表还没下发,发图必然失败
                // (内核日志:`Bdh host list is empty No IP use`)。这是**瞬态**的,但不能自动重试 ——
                // 失败时本地其实已经落了一条记录,重发会变成两条。
                val hint = if (op.msg.contains("rich media")) {
                    "(富媒体上传通道未就绪,常见于刚登录/刚重启后的头一两分钟,稍后重发即可)"
                } else ""
                return Ob.failed(Ob.RC_KERNEL_ERROR, "内核拒绝发送 code=" + op.code + " " + op.msg + hint)
            }

            // 落库记录用来拿 msgSeq;拿不到也不算失败(消息已被内核接受)
            record = Performance.recordWait.measure { ActionSuspension.waitFor(recordPromise, 5000) }
            if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("send_msg")
            // 但**异步投递失败**必须在这里结账:onSendMsgError 会把 recordPromise 用 null 完成,
            // 与"超时"不可区分。只看回调就回 ok,等于向上游谎报发送成功。
            val failure = SendTracker.takeFailure(key)
            if (failure != null) {
                return Ob.failed(
                    Ob.RC_KERNEL_ERROR,
                    "内核受理后投递失败 code=" + failure.code + " " + failure.msg + oversizeHint(elements)
                )
            }
            // onAddSendMsg 那条记录的 msgSeq 是占位值(服务端还没分配,连发几条会共用同一个),
            // 真 seq 随 sendStatus=成功 的更新回来。等一小会儿就用真值;等不到也不拖慢发送,
            // 之后的确认更新由 MsgPipeline 补写进 MsgIdStore。
            val confirmedRec = if (record != null && record.sendStatus == SendTracker.SEND_STATUS_OK && record.msgSeq != 0L) {
                record
            } else {
                Performance.confirmWait.measure { SendTracker.confirmation(key)?.let { ActionSuspension.waitFor(it, CONFIRM_WAIT_MS) } }
            }
            // 等确认期间服务端拒收的话,onSendError 会以 null 提前放行确认等待 —— 这里不再结一次账,
            // 就会对一条投递失败的消息回 ok(失败记录只能等 TTL 过期)。
            if (confirmedRec == null) {
                SendTracker.takeFailure(key)?.let { late ->
                    return Ob.failed(
                        Ob.RC_KERNEL_ERROR,
                        "内核受理后投递失败 code=" + late.code + " " + late.msg + oversizeHint(elements)
                    )
                }
            }
            val seqRec = confirmedRec ?: record
            // 登记必须在 forget 之前:确认更新若恰好在"读确认"和登记之间到达,SendTracker 这边漏了,
            // 但管道线程处理它一定在登记之后,updateSeq 能找到条目;反过来下面的二次检查兜住更早到的。
            entry = MsgIdStore.assignForEpoch(
                msgId,
                seqRec?.msgSeq ?: 0L,
                chatType,
                contact.peerUid ?: "",
                KernelGate.selfUin(),
                seqRec?.msgTime ?: (System.currentTimeMillis() / 1000),
                seqUnconfirmed = confirmedRec == null,
                expectedEpoch = epoch
            ) ?: return Ob.sessionChanged("send_msg")
            if (confirmedRec != null) {
                MsgIdStore.updateSeq(msgId, confirmedRec.msgSeq, epoch)
            } else {
                SendTracker.awaitConfirmed(key, 0L)?.let { MsgIdStore.updateSeq(msgId, it.msgSeq, epoch) }
            }
        } finally {
            SendTracker.forget(key)
        }
        val finalEntry = MsgIdStore.byMsgId(msgId) ?: entry
        PicoLog.i("sent msgId=$msgId message_id=" + entry.messageId + " seq=" + finalEntry.msgSeq)
        pico.onebot.core.Counters.onSent()
        return Ob.ok(JSONObject().put("message_id", entry.messageId).put("msg_id", msgId.toString()))
    }

    /**
     * 手表协议单条消息有体积上限,超过的服务端直接拒收(`rsp_code 10`),不会像别的协议那样
     * 自动转成长消息上传(那条命令被产品权限拦了)。失败时文字明显偏长,就把原因说出来。
     */
    private fun oversizeHint(elements: List<MsgElement>): String {
        var bytes = 0
        for (e in elements) {
            if (e.elementType == MsgCodec.T_TEXT) bytes += ForwardPlan.utf8Len(e.textElement?.content ?: "")
        }
        val limit = Config.int("forward_max_bytes", ForwardActions.DEFAULT_MAX_BYTES)
        return if (bytes > limit) {
            "(文字约 $bytes 字节,手表协议单条消息超过约 8KB 会被服务端拒收,请拆成几条发送)"
        } else ""
    }

    // ---------------- 撤回 / 取回 ----------------

    private fun deleteMsg(p: JSONObject, epoch: Long): JSONObject {
        val msgService = KernelGate.msgService() ?: return Ob.notReady("delete_msg(msgService)")
        val messageId = optIntParam(p, "message_id")
        val entry = MsgIdStore.byMessageId(messageId)
            ?: return Ob.failed(Ob.RC_BAD_PARAM, "未知 message_id: $messageId")

        val result = Promise<OpResult>()
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("delete_msg")
        try {
            msgService.recallMsg(
                Contact(entry.chatType, entry.peerUid, ""),
                arrayListOf(entry.msgId),
                IOperateCallback { code, msg ->
                    result.resolve(OpResult(code, msg ?: ""))
                }
            )
        } catch (t: Throwable) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "recallMsg 调用失败: " + t.javaClass.simpleName)
        }
        val op = result.await(Config.kernelTimeoutMs)
            ?: return Ob.failed(Ob.RC_TIMEOUT, "recallMsg 超时")
        return if (op.code == 0) Ob.ok()
        else Ob.failed(Ob.RC_KERNEL_ERROR, "撤回失败 code=" + op.code + " " + op.msg)
    }

    /**
     * 合并转发内容。标准 OneBot 用 `id`(转发 resId),但 resId 只有"见过那条消息"才拿得到;
     * 所以这里也接受 `message_id` —— 调用方手里现成就有。两条路最终都落到
     * `getMultiMsg(Contact, rootMsgId, parentMsgId, cb)`。
     */
    private fun getForwardMsg(p: JSONObject, epoch: Long): JSONObject {
        val msgService = KernelGate.msgService() ?: return Ob.notReady("get_forward_msg(msgService)")

        // chatType/peerUid/rootMsgId 是根消息(真实会话里那条)的;parentMsgId 是承载这个转发元素的记录。
        // 顶层转发两者相同;嵌套转发的内层记录在真实会话里查不到,必须带根消息去拉(见 ForwardStore)。
        val chatType: Int
        val peerUid: String
        val msgId: Long
        val parentMsgId: Long
        val resId = MsgCodec.optNonNullString(p, "id").trim()
            .ifEmpty { MsgCodec.optNonNullString(p, "res_id").trim() }
        val hasMessageId = !p.isNull("message_id") && MsgCodec.optNonNullString(p, "message_id").trim().isNotEmpty()
        if (hasMessageId) {
            val entry = MsgIdStore.byMessageId(optIntParam(p, "message_id"))
                ?: return Ob.failed(Ob.RC_BAD_PARAM, "未知 message_id")
            chatType = entry.chatType
            peerUid = entry.peerUid
            msgId = entry.msgId
            parentMsgId = entry.msgId
        } else if (resId.isNotEmpty()) {
            val ref = ForwardStore.locate(resId)
                ?: return Ob.failed(Ob.RC_BAD_PARAM, "该 resId 未被本实例见过,请改用 message_id")
            chatType = ref.chatType
            peerUid = ref.peerUid
            msgId = ref.rootMsgId
            parentMsgId = ref.parentMsgId
        } else {
            return Ob.failed(Ob.RC_BAD_PARAM, "需要 id(转发 resId)或 message_id")
        }

        val promise = Promise<MsgListResult>()
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("get_forward_msg")
        try {
            msgService.getMultiMsg(
                Contact(chatType, peerUid, ""), msgId, parentMsgId,
                IGetMultiMsgCallback { code, msg, records ->
                    promise.resolve(MsgListResult(code, msg ?: "", records))
                }
            )
        } catch (t: Throwable) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "getMultiMsg 调用失败: " + t.javaClass.simpleName)
        }

        val r = promise.await(Config.kernelTimeoutMs)
            ?: return Ob.failed(Ob.RC_TIMEOUT, "内核拉取合并转发超时")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("get_forward_msg")
        if (r.code != 0) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "内核拒绝: code=" + r.code + " " + r.msg)
        }

        val records = r.records ?: ArrayList()
        val nodes = JSONArray()
        val messages = JSONArray()
        // 内层记录里再出现的转发,登记时继承本次的根消息,父消息则是承载它的那条内层记录
        val root = ForwardStore.Root(chatType, peerUid, msgId)
        for (rec in records) {
            if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("get_forward_msg")
            // 内层记录的会话字段经常是空的 —— 直接拿它去 downloadRichMedia 就定位不到,
            // 转发里的图片于是永远只能看见文件名。补成承载它的那个会话再往下走。
            if (rec.peerUid.isNullOrEmpty()) {
                rec.peerUid = peerUid
                rec.chatType = chatType
            }
            val uin = if (rec.senderUin > 0) rec.senderUin else UinUidStore.uin(rec.senderUid, epoch)
            val nick = listOf(rec.sendNickName, rec.sendMemberName, rec.sendRemarkName)
                .firstOrNull { !it.isNullOrEmpty() } ?: NickStore.of(rec.senderUid, epoch)
            val segments = ForwardStore.withRoot(root) {
                MsgCodec.toSegments(rec.elements, rec, inForward = true, expectedEpoch = epoch)
            }
            val content = MsgCodec.formatted(segments)
            nodes.put(
                JSONObject().put("type", "node").put(
                    "data",
                    JSONObject()
                        .put("user_id", uin)
                        .put("nickname", nick)
                        .put("time", rec.msgTime)
                        .put("content", content)
                )
            )
            messages.put(forwardMessageObject(rec, chatType, peerUid, uin, nick, segments, content))
        }
        if (PicoLog.debugEnabled) PicoLog.d(
            "get_forward_msg msgId=" + msgId + " parent=" + parentMsgId + " nodes=" + nodes.length() +
                " inner=" + records.joinToString(",") { r ->
                    r.msgId.toString() + "/" + (r.elements?.size ?: 0) +
                        "/" + (r.elements?.firstOrNull()?.elementType ?: -1)
                }.take(160)
        )
        // 两个键的形态不同,不能指向同一个数组:
        // - message:OneBot 11 文档与 Lagrange 的形态,node 段数组(data 里 user_id/nickname/time/content);
        // - messages:go-cqhttp / NapCat 的形态,**消息对象**数组。下游(如 lunabot)看到 messages 就按
        //   NapCat 解析,逐条读 message / sender.nickname / user_id / time / message_id;
        //   v0.23 曾让 messages 也指向 node 段数组,这些下游读转发时全部 KeyError。
        return Ob.ok(JSONObject().put("message", nodes).put("messages", messages))
    }

    /**
     * 合并转发里的一条内层记录 → go-cqhttp / NapCat 风格的消息对象。
     * 内层记录不是会话里的真实消息,没有可用的 message_id(拿去 get_msg 也查不到),
     * 所以 message_id / real_id 给 0;`message` 永远是段数组(NapCat 如此,下游按数组遍历),
     * `content` 沿用 go-cqhttp 的字段名,形态随 message_format。
     */
    private fun forwardMessageObject(
        rec: MsgRecord,
        rootChatType: Int,
        rootPeerUid: String,
        uin: Long,
        nick: String,
        segments: JSONArray,
        content: Any
    ): JSONObject {
        val isGroup = rootChatType == 2
        val sender = JSONObject().put("user_id", uin).put("nickname", nick)
        if (isGroup) sender.put("card", rec.sendMemberName ?: "")
        val o = JSONObject()
            .put("message_id", 0)
            .put("real_id", 0)
            .put("message_seq", rec.msgSeq)
            .put("time", rec.msgTime)
            .put("user_id", uin)
            .put("message_type", if (isGroup) "group" else "private")
            .put("sender", sender)
            .put("message", segments)
            .put("raw_message", content as? String ?: MsgCodec.toCq(segments))
            .put("content", content)
            .put("font", 0)
        if (isGroup) o.put("group_id", rootPeerUid.toLongOrNull() ?: 0L)
        return o
    }

    private suspend fun getMsg(p: JSONObject, epoch: Long): JSONObject {
        val msgService = KernelGate.msgService() ?: return Ob.notReady("get_msg(msgService)")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady("get_msg")
        val messageId = optIntParam(p, "message_id")
        val entry = MsgIdStore.byMessageId(messageId)
            ?: return Ob.failed(Ob.RC_BAD_PARAM, "未知 message_id: $messageId")

        val result = Promise<MsgListResult>()
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("get_msg")
        try {
            msgService.getMsgsByMsgId(
                Contact(entry.chatType, entry.peerUid, ""),
                arrayListOf(entry.msgId),
                IMsgOperateCallback { code, msg, records ->
                    result.resolve(MsgListResult(code, msg ?: "", records))
                }
            )
        } catch (t: Throwable) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "getMsgsByMsgId 调用失败: " + t.javaClass.simpleName)
        }
        val res = ActionSuspension.waitFor(result, Config.kernelTimeoutMs)
            ?: return Ob.failed(Ob.RC_TIMEOUT, "getMsgsByMsgId 超时")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("get_msg")
        if (res.code != 0) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "内核拒绝: code=" + res.code + " " + res.msg)
        }
        val rec = res.records?.firstOrNull { it.msgId == entry.msgId }
            ?: return Ob.failed(Ob.RC_KERNEL_ERROR, "内核没有返回该消息")
        // 即使无法解码消息段，也可以用已确认的服务端序号纠正发送时的占位值。
        if (rec.sendStatus == SendTracker.SEND_STATUS_OK) {
            MsgIdStore.updateSeq(rec.msgId, rec.msgSeq, expectedEpoch = epoch)
        }
        val body = MsgCodec.toMessageBody(rec, epoch)
            ?: return Ob.failed(Ob.RC_KERNEL_ERROR, "该消息无法解码为 OneBot 格式")
        // 刚发出的图片在实时事件里 url 可能尚未落定，get_msg 回填时再经 get_image
        // 落成本实例的媒体地址，避免客户端加载失败后切走再切回才恢复。
        MediaUrlResolver.fillMessage(
            body,
            MediaUrlResolver.Budget(9),
            expectedEpoch = epoch
        )
        return Ob.ok(body)
    }

    /** 主动上报指定会话已读(发送 SsoReadedReport 推进服务端 read_msg_seq)。 */
    private fun markMsgAsRead(p: JSONObject, epoch: Long, requiredType: Int?): JSONObject {
        val groupId = optLongParam(p, "group_id")
        val userId = optLongParam(p, "user_id")
        val messageId = optIntParam(p, "message_id")

        val chatType: Int
        val peerUid: String
        when {
            p.has("group_id") -> {
                if (groupId <= 0L || requiredType == CHAT_PRIVATE) return Ob.failed(Ob.RC_BAD_PARAM, "group_id 非法")
                chatType = CHAT_GROUP
                peerUid = groupId.toString()
            }
            p.has("user_id") -> {
                if (userId <= 0L || requiredType == CHAT_GROUP) return Ob.failed(Ob.RC_BAD_PARAM, "user_id 非法")
                val uid = UinUidStore.uid(userId, epoch)
                if (uid.isEmpty()) {
                    return Ob.failed(Ob.RC_NOT_READY, "拿不到 $userId 的 uid(需要先有一次交互或好友列表同步)")
                }
                chatType = CHAT_PRIVATE
                peerUid = uid
            }
            messageId != 0 -> {
                val entry = MsgIdStore.byMessageId(messageId)
                    ?: return Ob.failed(Ob.RC_BAD_PARAM, "未知 message_id: $messageId")
                chatType = entry.chatType
                peerUid = entry.peerUid
            }
            else -> return Ob.failed(Ob.RC_BAD_PARAM, "需要 group_id、user_id 或 message_id")
        }

        if (requiredType != null && requiredType != chatType) {
            return Ob.failed(Ob.RC_BAD_PARAM, "消息所属会话与已读接口不一致")
        }
        val (ok, detail) = ReadReporter.markReadNow(chatType, peerUid, epoch)
        return if (ok) {
            Ob.ok(JSONObject().put("chat_type", chatType).put("peer_uid", peerUid))
        } else {
            val rc = when {
                detail.startsWith("kernel not ready") || detail.startsWith("msgService unavailable") -> Ob.RC_NOT_READY
                detail.startsWith("timeout") || detail.contains("rate limit") -> Ob.RC_TIMEOUT
                detail.startsWith("unsupported ") || detail.startsWith("peerUid") -> Ob.RC_BAD_PARAM
                else -> Ob.RC_KERNEL_ERROR
            }
            Ob.failed(rc, "已读上报失败: $detail")
        }
    }
}
