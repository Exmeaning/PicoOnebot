package pico.onebot.action

import com.tencent.qqnt.kernel.nativeinterface.ArkElement
import com.tencent.qqnt.kernel.nativeinterface.IForwardOperateCallback
import com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback
import com.tencent.qqnt.kernel.nativeinterface.MsgAttributeInfo
import com.tencent.qqnt.kernel.nativeinterface.MsgElement
import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import com.tencent.qqnt.kernelpublic.nativeinterface.Contact
import org.json.JSONArray
import org.json.JSONObject
import pico.onebot.core.Config
import pico.onebot.core.PicoLog
import pico.onebot.core.Promise
import pico.onebot.kernel.KernelGate
import pico.onebot.kernel.UinUidStore
import pico.onebot.msg.ForwardCard
import pico.onebot.msg.MsgCodec
import pico.onebot.msg.MsgIdStore
import pico.onebot.proto.Ob

/**
 * 发送合并转发。
 *
 * **手表协议发不了新的合并转发。** 内核侧一路都能跑通(打包节点、压缩成 multimsg 包),
 * 但最后一步上传(`SsoSendLongMsg`)被服务端按产品权限拒掉:
 *
 * ```
 * multi_msg_upload_op.cc::OnUploadMsg  result=[-10122]
 *     err_msg=Product does not have permission to access cmd
 * ```
 *
 * 更坑的是它**不报错**:本地照样生成一张 multimsg ark 卡片,只有 `meta.detail.resid` 是空的 ——
 * 对方点开是空白。所以这里**根本不去调** `multiForwardMsg`。
 *
 * 能做到的只有**复用服务端上已存在的转发包**:`forward` 段 / 被引用消息里的转发,
 * 用它们的 resId 发卡片(见 [ForwardCard])。自定义内容的节点只能降级,方式由 `forward_mode` 决定
 * (单次调用也可以用 `mode` 参数覆盖):
 *
 * | 模式 | 行为 |
 * |---|---|
 * | `merge_one`(默认) | 拼成普通消息发出;超过单条体积上限自动切成几条,语音/文件/视频/卡片各自单独一条 |
 * | `separate` | 每个节点各发一条(同样按体积切) |
 * | `error` | 直接返回失败(retcode 1404),交给机器人框架自己的回退方案 |
 * | `silent` | 什么都不发,直接回成功(上游不会因为发不出去而反复重试) |
 *
 * 另外提供 NapCat 扩展 `forward_group_single_msg` / `forward_friend_single_msg`:
 * 转发一条已有消息,走内核原生转发。
 */
object ForwardActions {

    private const val CHAT_PRIVATE = 1
    private const val CHAT_GROUP = 2

    const val MODE_MERGE = "merge_one"
    const val MODE_SEPARATE = "separate"
    const val MODE_SILENT = "silent"
    const val MODE_ERROR = "error"
    private val KNOWN_MODES = setOf(MODE_MERGE, MODE_SEPARATE, MODE_SILENT, MODE_ERROR)

    /**
     * 降级时单条消息的文字体积上限(UTF-8 字节)。实测约 8.4KB 文本送达、约 21KB 被拒,
     * 默认留一点余量。可用 `general.forwardMaxBytes` 调整。
     */
    const val DEFAULT_MAX_BYTES = 7000

    /**
     * 超长内容最多拆成几条(`general.forwardMaxMessages`),超过直接失败,一条都不发。
     * 不切分时本来就要单独成条的(separate 的每个节点、语音/卡片等)不占这个额度。
     */
    const val DEFAULT_MAX_MESSAGES = 10

    /** 嵌套 node 最多展开几层。 */
    private const val MAX_NEST = 3

    // 内联元素的估算体积:图片/表情/@ 在 protobuf 里各占几十到几百字节
    private const val COST_PIC = 400
    private const val COST_FACE = 50

    fun register() {
        ActionRouter.registerSession("send_forward_msg") { p, epoch -> send(p, epoch, null) }
        ActionRouter.registerSession("send_group_forward_msg") { p, epoch -> send(p, epoch, "group") }
        ActionRouter.registerSession("send_private_forward_msg") { p, epoch -> send(p, epoch, "private") }
        ActionRouter.registerSession("forward_group_single_msg") { p, epoch -> forwardSingle(p, epoch, "group") }
        ActionRouter.registerSession("forward_friend_single_msg") { p, epoch -> forwardSingle(p, epoch, "private") }
    }

    private fun optLongParam(p: JSONObject, key: String): Long {
        if (p.isNull(key)) return 0L
        return JsonParamRules.strictLong(p.opt(key)) ?: 0L
    }

    private class Target(val contact: Contact, val chatType: Int)

    /** @return 目标会话,或一个失败回复 */
    private fun resolveTarget(p: JSONObject, type: String, epoch: Long): Any {
        val groupId = optLongParam(p, "group_id")
        val userId = optLongParam(p, "user_id")
        val effectiveType = type.ifEmpty { if (p.has("group_id")) "group" else "private" }
        return when (effectiveType) {
            "group" -> {
                if (groupId <= 0L) return Ob.failed(Ob.RC_BAD_PARAM, "group_id 缺失或非法")
                Target(Contact(CHAT_GROUP, groupId.toString(), ""), CHAT_GROUP)
            }
            "private" -> {
                if (userId <= 0L) return Ob.failed(Ob.RC_BAD_PARAM, "user_id 缺失或非法")
                val uid = UinUidStore.uid(userId, epoch)
                if (uid.isEmpty()) return Ob.failed(Ob.RC_NOT_READY, "拿不到 $userId 的 uid")
                Target(Contact(CHAT_PRIVATE, uid, ""), CHAT_PRIVATE)
            }
            else -> Ob.failed(Ob.RC_BAD_PARAM, "非法 message_type: $effectiveType (仅支持 group / private)")
        }
    }

    private fun send(p: JSONObject, epoch: Long, forcedType: String?): JSONObject {
        val rawType = forcedType ?: MsgCodec.optNonNullString(p, "message_type").trim()
        val target = resolveTarget(p, rawType, epoch)
        if (target !is Target) return target as JSONObject
        val dst = target.contact
        val dstChatType = target.chatType

        // 单次调用传了不认识的 mode 是调用方的错,直接报;配置里写错(大小写、空串、旧值)则照旧按 merge_one,
        // 不能因为一处手误让所有合并转发都失败
        val callMode = MsgCodec.optNonNullString(p, "mode").trim().lowercase()
        val mode = if (callMode.isNotEmpty()) callMode else {
            val cfg = Config.str("forward_mode", MODE_MERGE).trim().lowercase()
            if (cfg in KNOWN_MODES) cfg else {
                PicoLog.w("forward: 配置的 forwardMode=\"$cfg\" 不认识,按 merge_one 处理")
                MODE_MERGE
            }
        }
        when (mode) {
            MODE_SILENT -> {
                PicoLog.i("forward: silent 模式,丢弃 " + dstChatType + "/" + dst.peerUid)
                return Ob.ok(
                    JSONObject().put("message_id", 0).put("mode", MODE_SILENT)
                        .put("note", "forward_mode=silent,本条合并转发按配置丢弃")
                )
            }
            MODE_ERROR -> return Ob.failed(
                Ob.RC_UNSUPPORTED,
                "手表协议发不了合并转发(服务端拒绝上传转发内容);当前 forward_mode=error,请在机器人框架侧回退"
            ).put("data", JSONObject().put("mode", MODE_ERROR))
            MODE_MERGE, MODE_SEPARATE -> {}
            else -> return Ob.failed(Ob.RC_BAD_PARAM, "未知 mode: $mode(可选 merge_one / separate / error / silent)")
        }

        val rawMsg = when {
            !p.isNull("messages") -> p.opt("messages")
            !p.isNull("message") -> p.opt("message")
            else -> null
        }
        val raw = MsgCodec.normalize(rawMsg)
        if (raw.length() == 0) return Ob.failed(Ob.RC_BAD_PARAM, "messages 为空")

        val nodes = ArrayList<ForwardPlan.Node<MsgElement>>()
        for (i in 0 until raw.length()) {
            if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("send_forward_msg")
            val seg = raw.optJSONObject(i) ?: continue
            if (MsgCodec.optNonNullString(seg, "type") != "node") {
                return Ob.failed(Ob.RC_BAD_PARAM, "第 $i 段不是 node")
            }
            val node = try {
                toNode(seg.optJSONObject("data") ?: JSONObject(), i, epoch)
            } catch (t: MsgCodec.BadSegmentParam) {
                return Ob.failed(Ob.RC_BAD_PARAM, "node[$i] 参数非法: " + (t.message ?: ""))
            } catch (t: MsgCodec.UnsupportedSegment) {
                return Ob.failed(Ob.RC_UNSUPPORTED, "node[$i] 含不支持的段: " + t.type)
            } catch (t: pico.onebot.media.MediaFiles.ResolveError) {
                return Ob.failed(Ob.RC_BAD_PARAM, "node[$i] 媒体来源无法读取: " + t.message)
            } catch (t: pico.onebot.media.MediaDownloader.DownloadError) {
                return Ob.failed(Ob.RC_KERNEL_ERROR, "node[$i] 媒体下载失败: " + t.message)
            } catch (t: pico.onebot.media.MediaBuilder.BuildError) {
                return Ob.failed(Ob.RC_KERNEL_ERROR, "node[$i] 媒体元素构造失败: " + t.message)
            } catch (t: NodeError) {
                return Ob.failed(Ob.RC_BAD_PARAM, t.message ?: "node 解析失败")
            } catch (t: Throwable) {
                return Ob.failed(Ob.RC_BAD_PARAM, "node[$i] 解析失败: " + t.javaClass.simpleName + " " + t.message)
            }
            if (node.items.isNotEmpty()) nodes.add(node)
        }
        if (nodes.isEmpty()) return Ob.failed(Ob.RC_BAD_PARAM, "没有可发送的节点")

        val separate = mode == MODE_SEPARATE
        val header = if (separate) "" else Config.str("forward_merge_header", "〔合并转发〕")
        // 上限只约束"因为太长被切开"多出来的条数:不切时本来就要几条(separate 一节点一条、
        // 语音/卡片各自一条)是调用方要的,不算刷屏
        val baseline = ForwardPlan.plan(nodes, header, separate, Int.MAX_VALUE, Int.MAX_VALUE).size
        if (baseline == 0) return Ob.failed(Ob.RC_BAD_PARAM, "没有可发送的内容(节点都是空白)")
        val extra = Config.int("forward_max_messages", DEFAULT_MAX_MESSAGES).coerceAtLeast(1) - 1
        val plan = try {
            ForwardPlan.plan(
                nodes, header, separate,
                maxBytes = Config.int("forward_max_bytes", DEFAULT_MAX_BYTES),
                maxMessages = if (extra > Int.MAX_VALUE - baseline) Int.MAX_VALUE else baseline + extra,
            )
        } catch (t: ForwardPlan.TooManyMessages) {
            return Ob.failed(
                Ob.RC_BAD_PARAM,
                t.message + "(可调大 forwardMaxMessages,或在机器人框架侧缩短内容)"
            ).put("data", JSONObject().put("mode", mode).put("planned_count", t.count))
        }
        return sendPlanned(dst, dstChatType, plan, mode, nodes.size, epoch)
    }

    private class NodeError(msg: String) : RuntimeException(msg)

    /** node 既可能带自定义 content,也可能只给一个已存在消息的 id。 */
    private fun toNode(data: JSONObject, index: Int, epoch: Long): ForwardPlan.Node<MsgElement> {
        val name = MsgCodec.optNonNullString(data, "nickname")
            .ifEmpty { MsgCodec.optNonNullString(data, "name") }
        if (!data.isNull("content")) {
            val content = expandNested(MsgCodec.normalize(data.opt("content")), 1)
            return ForwardPlan.Node(name, classify(MsgCodec.toElements(content, epoch)))
        }
        val refId = MsgCodec.optNonNullString(data, "id").trim()
            .ifEmpty { MsgCodec.optNonNullString(data, "message_id").trim() }
        if (refId.isEmpty()) throw NodeError("node[$index] 既没有 content 也没有 id")
        val entry = MsgIdStore.byMessageId(refId.toIntOrNull() ?: -1)
            ?: throw NodeError("node[$index] 的 id 不是已知 message_id: $refId")
        val rec = loadRecord(entry.chatType, entry.peerUid, entry.msgId, epoch)
            ?: throw NodeError("node[$index] 引用的消息已取不到 (message_id=$refId)")
        val shown = name.ifEmpty {
            // 不用 sendRemarkName:那是机器人账号给好友起的备注,降级后的文字可能发进别的群
            listOf(rec.sendMemberName, rec.sendNickName)
                .firstOrNull { !it.isNullOrEmpty() } ?: ""
        }
        return ForwardPlan.Node(shown, fromRecord(rec, entry))
    }

    /**
     * content 里再出现的 node(嵌套转发)发不出去,展开成"名字: 内容"的文字,
     * 前面加一行 `┊` 缩进标出层级;超过 [MAX_NEST] 层只留一个占位。
     */
    private fun expandNested(segments: JSONArray, depth: Int): JSONArray {
        var hasNode = false
        for (i in 0 until segments.length()) {
            if (MsgCodec.optNonNullString(segments.optJSONObject(i) ?: continue, "type") == "node") {
                hasNode = true; break
            }
        }
        if (!hasNode) return segments
        val out = JSONArray()
        val indent = "┊ ".repeat(depth)
        for (i in 0 until segments.length()) {
            val s = segments.optJSONObject(i) ?: continue
            if (MsgCodec.optNonNullString(s, "type") != "node") {
                out.put(s); continue
            }
            val d = s.optJSONObject("data") ?: JSONObject()
            val n = MsgCodec.optNonNullString(d, "nickname").ifEmpty { MsgCodec.optNonNullString(d, "name") }
            out.put(textSeg("\n" + indent + (if (n.isEmpty()) "" else "$n: ")))
            if (depth >= MAX_NEST) {
                out.put(textSeg("[聊天记录]")); continue
            }
            if (!d.isNull("content")) {
                val inner = expandNested(MsgCodec.normalize(d.opt("content")), depth + 1)
                for (j in 0 until inner.length()) inner.optJSONObject(j)?.let { out.put(it) }
            } else {
                out.put(textSeg("[消息]"))
            }
        }
        return out
    }

    private fun textSeg(t: String) =
        JSONObject().put("type", "text").put("data", JSONObject().put("text", t))

    /** 自定义 content 构造出来的元素(都是本进程新建的)按能否和文字同条分类。 */
    private fun classify(elements: List<MsgElement>): List<ForwardPlan.Item<MsgElement>> {
        val out = ArrayList<ForwardPlan.Item<MsgElement>>()
        for (e in elements) {
            when (e.elementType) {
                MsgCodec.T_TEXT -> out.add(textItem(e))
                MsgCodec.T_PIC -> out.add(ForwardPlan.Item.Inline(e, COST_PIC))
                MsgCodec.T_FACE -> out.add(ForwardPlan.Item.Inline(e, COST_FACE))
                // 节点里的回复引用在降级后的消息里没有意义,还可能引到别的会话去
                MsgCodec.T_REPLY -> {}
                else -> out.add(ForwardPlan.Item.Alone(e))
            }
        }
        return out
    }

    private fun textItem(e: MsgElement): ForwardPlan.Item<MsgElement> {
        val t = e.textElement
        return if (t == null || t.atType == MsgCodec.AT_NONE) ForwardPlan.Item.Text(t?.content ?: "")
        else ForwardPlan.Item.Inline(e, ForwardPlan.utf8Len(t.content ?: "") + COST_FACE)
    }

    /**
     * 被引用消息的元素。只把**实测能原样重发**的类型(文字 / 图片 / 表情)照搬,
     * 转发换成复用 resId 的卡片;语音 / 视频 / 文件这类没验证过原样重发的,换成文字占位,
     * 免得内核碰到意外元素原生崩溃或整条失败。
     */
    private fun fromRecord(rec: MsgRecord, entry: MsgIdStore.Entry): List<ForwardPlan.Item<MsgElement>> {
        val out = ArrayList<ForwardPlan.Item<MsgElement>>()
        for (e in rec.elements ?: return out) {
            when (e.elementType) {
                MsgCodec.T_TEXT -> {
                    e.elementId = 0L
                    out.add(textItem(e))
                }
                MsgCodec.T_PIC -> {
                    // 新消息里应当是新元素;这是 JNI 新反序列化的副本,改它不影响内核里的原记录
                    e.elementId = 0L
                    out.add(ForwardPlan.Item.Inline(e, COST_PIC))
                }
                MsgCodec.T_FACE -> {
                    e.elementId = 0L
                    out.add(ForwardPlan.Item.Inline(e, COST_FACE))
                }
                MsgCodec.T_MULTI_FORWARD -> {
                    val resId = e.multiForwardMsgElement?.resId ?: ""
                    if (resId.isEmpty()) out.add(ForwardPlan.Item.Text("[聊天记录]"))
                    else out.add(
                        ForwardPlan.Item.Alone(
                            ForwardCard.fromContext(entry.chatType, entry.peerUid, entry.msgId, entry.msgId, resId)
                        )
                    )
                }
                MsgCodec.T_ARK -> {
                    // 只复用带 resid 的转发卡片;小程序/分享这类 ark 带签名,原样重发会被服务端拒
                    val raw = e.arkElement?.bytesData ?: ""
                    if (ForwardCard.liveMultiMsg(raw)) out.add(ForwardPlan.Item.Alone(arkOf(raw)))
                    else out.add(ForwardPlan.Item.Text(ForwardCard.summarize(listOf(e))))
                }
                MsgCodec.T_REPLY, MsgCodec.T_GREY_TIP -> {}
                else -> {
                    val s = ForwardCard.summarize(listOf(e))
                    if (s.isNotEmpty()) out.add(ForwardPlan.Item.Text(s))
                }
            }
        }
        return out
    }

    private fun arkOf(raw: String): MsgElement {
        val el = MsgElement()
        el.elementType = MsgCodec.T_ARK
        el.arkElement = ArkElement(raw, null, null)
        return el
    }

    private data class LoadResult(val code: Int, val msg: String, val records: ArrayList<MsgRecord>?)

    private fun loadRecord(chatType: Int, peerUid: String, msgId: Long, epoch: Long): MsgRecord? {
        val svc = KernelGate.msgService() ?: return null
        if (!KernelGate.isEpochCurrent(epoch)) return null
        val result = Promise<LoadResult>()
        return try {
            svc.getMsgsByMsgId(
                Contact(chatType, peerUid, ""), arrayListOf(msgId),
                IMsgOperateCallback { code, msg, records ->
                    result.resolve(LoadResult(code, msg ?: "", records))
                }
            )
            val res = result.await(Config.kernelTimeoutMs)
            if (!KernelGate.isEpochCurrent(epoch)) return null
            if (res == null) {
                PicoLog.w("加载被引用消息超时 msgId=$msgId")
                null
            } else if (res.code != 0) {
                PicoLog.w("加载被引用消息失败 msgId=$msgId code=${res.code} ${res.msg}")
                null
            } else {
                res.records?.firstOrNull { it.msgId == msgId }
            }
        } catch (t: Throwable) {
            PicoLog.w("加载被引用消息失败 msgId=$msgId", t)
            null
        }
    }

    // ---------------- 按规划逐条发送 ----------------

    private fun sendPlanned(
        dst: Contact,
        chatType: Int,
        plan: List<List<ForwardPlan.Piece<MsgElement>>>,
        mode: String,
        nodeCount: Int,
        epoch: Long,
    ): JSONObject {
        val ids = JSONArray()
        for ((i, msg) in plan.withIndex()) {
            val elements = ArrayList<MsgElement>()
            for (piece in msg) {
                when (piece) {
                    is ForwardPlan.Piece.Text -> elements.add(MsgCodec.text(piece.text))
                    is ForwardPlan.Piece.Elem -> elements.add(piece.element)
                }
            }
            val resp = MsgActions.sendElements(dst, chatType, elements, epoch)
            if (resp.optInt("retcode", -1) != 0) {
                // 前面已经发出去的收不回来,所以如实报告"发了几条、断在哪"
                return Ob.failed(
                    resp.optInt("retcode", Ob.RC_KERNEL_ERROR),
                    "合并转发降级发送在第 " + (i + 1) + "/" + plan.size + " 条中断: " + resp.optString("message")
                ).put(
                    "data",
                    JSONObject()
                        .put("message_id", if (ids.length() > 0) ids.optInt(0) else 0)
                        .put("message_ids", ids)
                        .put("mode", mode)
                        .put("sent_count", ids.length())
                        .put("total_count", plan.size)
                )
            }
            ids.put(resp.optJSONObject("data")?.optInt("message_id", 0) ?: 0)
        }
        PicoLog.i("forward $mode: " + nodeCount + " 个节点发成 " + ids.length() + " 条")
        // merge_one 回第一条(上游拿它回复/撤回时指向开头);separate 沿用以前的行为回最后一条
        val primary = if (mode == MODE_SEPARATE) ids.optInt(ids.length() - 1) else ids.optInt(0)
        return Ob.ok(
            JSONObject()
                .put("message_id", primary)
                .put("message_ids", ids)
                .put("mode", mode)
                .put("nodes", nodeCount)
                .put("count", ids.length())
        )
    }

    // ---------------- 转发单条已有消息(NapCat 扩展) ----------------

    private class FwdResult(val code: Int, val msg: String)

    private fun forwardSingle(p: JSONObject, epoch: Long, type: String): JSONObject {
        val svc = KernelGate.msgService() ?: return Ob.notReady("forward_single_msg(msgService)")
        val target = resolveTarget(p, type, epoch)
        if (target !is Target) return target as JSONObject

        val messageId = MsgCodec.optNonNullString(p, "message_id").trim().toIntOrNull()
            ?: return Ob.failed(Ob.RC_BAD_PARAM, "message_id 缺失或非法")
        val entry = MsgIdStore.byMessageId(messageId)
            ?: return Ob.failed(Ob.RC_BAD_PARAM, "未知 message_id: $messageId")
        val rec = loadRecord(entry.chatType, entry.peerUid, entry.msgId, epoch)
            ?: return Ob.failed(Ob.RC_KERNEL_ERROR, "取不到 message_id=$messageId 对应的消息")

        // 内核转发一条合并转发时要重新上传转发包,手表上这一步被拒,而且回调照样报成功(实测)。
        // 所以含转发的消息改为复用 resId 直接发卡片。
        cardOf(rec, entry)?.let { card ->
            val resp = MsgActions.sendElements(target.contact, target.chatType, arrayListOf(card), epoch)
            if (resp.optInt("retcode", -1) == 0) PicoLog.i("forward single: 以卡片方式转发 message_id=$messageId")
            return resp
        }

        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("forward_single_msg")
        val pr = Promise<FwdResult>()
        try {
            svc.forwardMsg(
                arrayListOf(entry.msgId),
                Contact(entry.chatType, entry.peerUid, ""),
                arrayListOf(target.contact),
                HashMap<Int, MsgAttributeInfo>(),
                IForwardOperateCallback { code, msg, _ -> pr.resolve(FwdResult(code, msg ?: "")) }
            )
        } catch (t: Throwable) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "forwardMsg 调用失败: " + t.javaClass.simpleName + " " + t.message)
        }
        val r = pr.await(Config.kernelTimeoutMs) ?: return Ob.failed(Ob.RC_TIMEOUT, "forwardMsg 超时")
        if (r.code != 0) return Ob.failed(Ob.RC_KERNEL_ERROR, "内核拒绝转发 code=" + r.code + " " + r.msg)
        PicoLog.i("forward single: forwardMsg message_id=$messageId -> " + target.chatType + "/" + target.contact.peerUid)
        // 内核转发出去的那条由它自己生成 msgId,这里拿不到,和 NapCat 一样不回 message_id
        return Ob.ok()
    }

    /** 记录里有合并转发(收到的转发元素,或自己发的 multimsg 卡片)就返回可直接发的卡片元素。 */
    private fun cardOf(rec: MsgRecord, entry: MsgIdStore.Entry): MsgElement? {
        for (e in rec.elements ?: return null) {
            if (e.elementType == MsgCodec.T_MULTI_FORWARD) {
                val resId = e.multiForwardMsgElement?.resId ?: continue
                if (resId.isEmpty()) continue
                return ForwardCard.fromContext(entry.chatType, entry.peerUid, entry.msgId, entry.msgId, resId)
            }
            if (e.elementType == MsgCodec.T_ARK) {
                val raw = e.arkElement?.bytesData ?: continue
                if (ForwardCard.liveMultiMsg(raw)) return arkOf(raw)
            }
        }
        return null
    }
}
