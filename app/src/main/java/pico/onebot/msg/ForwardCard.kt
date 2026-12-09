package pico.onebot.msg

import com.tencent.qqnt.kernel.nativeinterface.ArkElement
import com.tencent.qqnt.kernel.nativeinterface.IGetMultiMsgCallback
import com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback
import com.tencent.qqnt.kernel.nativeinterface.MsgElement
import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import com.tencent.qqnt.kernelpublic.nativeinterface.Contact
import org.json.JSONArray
import org.json.JSONObject
import pico.onebot.core.Config
import pico.onebot.core.PicoLog
import pico.onebot.core.Promise
import pico.onebot.kernel.KernelGate

/**
 * 用**已存在的** resId 拼一张合并转发卡片(`com.tencent.multimsg` ark)。
 *
 * 手表产品上传不了新的转发包(`SsoSendLongMsg` → -10122),但服务端上已经有的转发包
 * —— 别人发来的、或者机器人以前收到过的 —— 它的 resId 是现成的。把 resId 填进 multimsg ark
 * 用普通 `sendMsg` 发出去,对方手机上就是一张能点开的真卡片(实机已验证:同群发出、手机端点开正常)。
 * 跨会话(把 A 群的转发发到 B 群/私聊)尚未实测,按服务端按 resId 取包的机制推断大概率可用。
 *
 * 卡片上的预览(前几条"名字: 内容"和条数)只是显示用,点开看到的内容由 resId 决定。
 * 能拿到原转发内容时如实生成预览;拿不到就给一张通用的。
 */
object ForwardCard {

    private const val CHAT_GROUP = 2
    private const val PREVIEW_LINES = 4
    private const val PREVIEW_CHARS = 60

    private data class ListRes(val code: Int, val msg: String, val records: ArrayList<MsgRecord>?)

    /** `forward` 段 `{id: resId}` → ark 元素。 */
    fun fromResId(resId: String): MsgElement {
        val id = resId.trim()
        if (id.isEmpty()) throw MsgCodec.BadSegmentParam("forward 的 id(resId)缺失")
        val ref = ForwardStore.locate(id)
        if (ref == null) {
            PicoLog.i("forward card: resId 未被本实例见过,用通用预览")
            return element(buildJson(id, emptyList(), 0, "聊天记录"))
        }
        // 顶层转发且承载它的是机器人自己发过的卡片:原样复用那张卡片的 json,预览和原来一模一样
        if (ref.rootMsgId == ref.parentMsgId) {
            reuseArk(ref.chatType, ref.peerUid, ref.rootMsgId, id)?.let { return element(it) }
        }
        return fromContext(ref.chatType, ref.peerUid, ref.rootMsgId, ref.parentMsgId, id)
    }

    /** 已知转发所在的根消息上下文(例如被引用消息里的转发元素) → ark 元素。 */
    fun fromContext(chatType: Int, peerUid: String, rootMsgId: Long, parentMsgId: Long, resId: String): MsgElement {
        val records = fetchMulti(chatType, peerUid, rootMsgId, parentMsgId)
        if (records == null) {
            return element(buildJson(resId, emptyList(), 0, sourceTitle(chatType, emptyList())))
        }
        val names = records.map { displayName(it) }
        val news = records.take(PREVIEW_LINES).mapIndexed { i, r ->
            val line = names[i].let { if (it.isEmpty()) "" else "$it: " } + summarize(r.elements)
            if (line.length > PREVIEW_CHARS) line.substring(0, PREVIEW_CHARS) else line
        }
        return element(buildJson(resId, news, records.size, sourceTitle(chatType, names)))
    }

    /** 这条记录本身是一张带 [resId] 的 multimsg 卡片时,返回它的 json 原文。 */
    private fun reuseArk(chatType: Int, peerUid: String, msgId: Long, resId: String): String? {
        val rec = fetchRecord(chatType, peerUid, msgId) ?: return null
        for (e in rec.elements ?: return null) {
            if (e.elementType != MsgCodec.T_ARK) continue
            val raw = e.arkElement?.bytesData ?: continue
            if (!raw.contains("com.tencent.multimsg")) continue
            val got = try {
                JSONObject(raw).optJSONObject("meta")?.optJSONObject("detail")?.optString("resid")
            } catch (_: Throwable) {
                null
            }
            if (got == resId) return raw
        }
        return null
    }

    /**
     * 是不是一张**能点开**的转发卡片(multimsg 且 resid 非空)。内核 forwardMsg 转发合并转发失败时
     * 会在本地留一张 resid 为空的死卡片,不能把它再发出去。
     */
    fun liveMultiMsg(raw: String?): Boolean {
        if (raw.isNullOrEmpty() || !raw.contains("com.tencent.multimsg")) return false
        return try {
            val j = JSONObject(raw)
            j.optString("app") == "com.tencent.multimsg" &&
                !j.optJSONObject("meta")?.optJSONObject("detail")?.optString("resid").isNullOrEmpty()
        } catch (_: Throwable) {
            false
        }
    }

    private fun element(json: String): MsgElement {
        val e = MsgElement()
        e.elementType = MsgCodec.T_ARK
        e.arkElement = ArkElement(json, null, null)
        return e
    }

    /** 与内核 forwardMsg 生成的卡片同构(字段取自实机抓到的那张)。 */
    internal fun buildJson(resId: String, news: List<String>, total: Int, source: String): String {
        val newsArr = JSONArray()
        if (news.isEmpty()) newsArr.put(JSONObject().put("text", "[聊天记录]"))
        news.forEach { newsArr.put(JSONObject().put("text", it)) }
        val summary = if (total > 0) "查看${total}条转发消息" else "查看转发消息"
        return JSONObject()
            .put("app", "com.tencent.multimsg")
            .put(
                "config", JSONObject().put("autosize", 1).put("forward", 1).put("round", 1)
                    .put("type", "normal").put("width", 300)
            )
            .put("desc", "[聊天记录]")
            .put("extra", JSONObject().put("filename", "").put("tsum", total).toString())
            .put(
                "meta", JSONObject().put(
                    "detail", JSONObject().put("news", newsArr).put("resid", resId)
                        .put("source", source).put("summary", summary).put("uniseq", "")
                )
            )
            .put("prompt", "[聊天记录]")
            .put("ver", "0.0.0.5")
            .put("view", "contact")
            .toString()
    }

    private fun sourceTitle(chatType: Int, names: List<String>): String {
        if (chatType == CHAT_GROUP) return "群聊的聊天记录"
        val distinct = names.filter { it.isNotEmpty() }.distinct()
        return when (distinct.size) {
            1 -> distinct[0] + "的聊天记录"
            2 -> distinct[0] + "和" + distinct[1] + "的聊天记录"
            else -> "聊天记录"
        }
    }

    /**
     * 预览里的名字只用转发包里**本来就带着**的(群名片 / 昵称)。不能用 sendRemarkName 或 NickStore:
     * 前者是机器人账号自己给好友起的备注,后者可能是别的群的群名片 —— 卡片发进别的群,
     * 这些本地信息就跟着漏出去了。
     */
    private fun displayName(r: MsgRecord): String =
        listOf(r.sendMemberName, r.sendNickName).firstOrNull { !it.isNullOrEmpty() } ?: ""

    /** 预览用的一行摘要,和 QQ 自己的写法一致(图片写成 [图片] 等)。 */
    fun summarize(elements: List<MsgElement>?): String {
        val sb = StringBuilder()
        for (e in elements ?: return "") {
            when (e.elementType) {
                MsgCodec.T_TEXT -> sb.append(e.textElement?.content ?: "")
                MsgCodec.T_PIC -> sb.append("[图片]")
                MsgCodec.T_FACE -> sb.append("[表情]")
                MsgCodec.T_MFACE -> sb.append(e.marketFaceElement?.faceName?.takeIf { it.isNotEmpty() } ?: "[表情]")
                MsgCodec.T_PTT -> sb.append("[语音]")
                MsgCodec.T_VIDEO -> sb.append("[视频]")
                MsgCodec.T_FILE -> sb.append("[文件]")
                MsgCodec.T_MULTI_FORWARD -> sb.append("[聊天记录]")
                MsgCodec.T_ARK -> sb.append(
                    if (e.arkElement?.bytesData?.contains("com.tencent.multimsg") == true) "[聊天记录]" else "[卡片]"
                )
                else -> {}
            }
        }
        return sb.toString().replace('\n', ' ').trim()
    }

    private fun fetchMulti(chatType: Int, peerUid: String, rootMsgId: Long, parentMsgId: Long): List<MsgRecord>? {
        val svc = KernelGate.msgService() ?: return null
        val pr = Promise<ListRes>()
        return try {
            svc.getMultiMsg(
                Contact(chatType, peerUid, ""), rootMsgId, parentMsgId,
                IGetMultiMsgCallback { c, m, r -> pr.resolve(ListRes(c, m ?: "", r)) }
            )
            val r = pr.await(Config.kernelTimeoutMs)
            when {
                r == null -> { PicoLog.w("forward card: getMultiMsg 超时,用通用预览"); null }
                r.code != 0 -> { PicoLog.w("forward card: getMultiMsg code=${r.code} ${r.msg},用通用预览"); null }
                else -> r.records ?: ArrayList()
            }
        } catch (t: Throwable) {
            PicoLog.w("forward card: getMultiMsg 失败,用通用预览", t)
            null
        }
    }

    private fun fetchRecord(chatType: Int, peerUid: String, msgId: Long): MsgRecord? {
        val svc = KernelGate.msgService() ?: return null
        val pr = Promise<ListRes>()
        return try {
            svc.getMsgsByMsgId(
                Contact(chatType, peerUid, ""), arrayListOf(msgId),
                IMsgOperateCallback { c, m, r -> pr.resolve(ListRes(c, m ?: "", r)) }
            )
            pr.await(Config.kernelTimeoutMs)?.takeIf { it.code == 0 }?.records?.firstOrNull()
        } catch (t: Throwable) {
            PicoLog.w("forward card: 取承载消息失败", t)
            null
        }
    }
}
