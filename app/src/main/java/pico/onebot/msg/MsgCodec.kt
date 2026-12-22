package pico.onebot.msg

import com.tencent.qqnt.kernel.nativeinterface.FaceElement
import com.tencent.qqnt.kernel.nativeinterface.MsgElement
import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import com.tencent.qqnt.kernel.nativeinterface.ReplyElement
import com.tencent.qqnt.kernel.nativeinterface.TextElement
import org.json.JSONArray
import org.json.JSONObject
import pico.onebot.core.Performance
import pico.onebot.core.Config
import pico.onebot.core.PicoLog
import pico.onebot.kernel.KernelGate
import pico.onebot.kernel.NickStore
import pico.onebot.kernel.UinUidStore
import pico.onebot.media.MediaBuilder
import pico.onebot.media.MediaDownloader
import pico.onebot.media.MediaFiles
import pico.onebot.media.MediaRefStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * OneBot message segment / CQ 码  ⇄  NT `MsgElement[]`。
 *
 * 发送侧支持 text / at / face / reply / image / record / video / file,以及复用已有 resId 的 forward;
 * 媒体走 [pico.onebot.media.MediaBuilder](拷进内核缓存路径 + 填元信息,上传由内核在
 * `sendMsg` 时顺带完成,**不需要预先上传**)。剩下真做不到的段仍旧**明确报 1404**,
 * 绝不静默丢内容。
 */
object MsgCodec {

    // NT elementType
    const val T_TEXT = 1
    const val T_PIC = 2
    const val T_FILE = 3
    const val T_PTT = 4
    const val T_VIDEO = 5
    const val T_FACE = 6
    const val T_REPLY = 7
    const val T_GREY_TIP = 8
    const val T_ARK = 10
    const val T_MFACE = 11
    const val T_MULTI_FORWARD = 16

    // GrayTipElement.subElementType
    const val GRAY_SUB_REVOKE = 1
    const val GRAY_SUB_GROUP = 4
    const val GRAY_SUB_XML = 12
    const val GRAY_SUB_JSON = 17

    // TextElement.atType
    const val AT_NONE = 0
    const val AT_ALL = 1
    const val AT_ONE = 2

    class UnsupportedSegment(val type: String) : RuntimeException("segment not supported yet: $type")
    class BadSegmentParam(msg: String) : RuntimeException(msg)

    // ---------------- 内核 → OneBot ----------------

    /**
     * @param inForward 这些元素来自合并转发内部的记录。只影响媒体登记(见 [MediaRefStore.Ref.inForward]),不影响产出的消息段。
     */
    fun toSegments(
        elements: List<MsgElement>?,
        ctx: MsgRecord? = null,
        inForward: Boolean = false,
        expectedEpoch: Long
    ): JSONArray {
        val arr = JSONArray()
        if (elements == null) return arr
        for (e in elements) {
            if (!KernelGate.isEpochCurrent(expectedEpoch)) break
            val seg = try {
                elementToSegment(e, ctx, inForward, expectedEpoch)
            } catch (t: Throwable) {
                PicoLog.w("element convert failed type=" + e.elementType, t)
                null
            }
            if (seg != null) arr.put(seg)
        }
        return arr
    }

    private fun elementToSegment(
        e: MsgElement,
        ctx: MsgRecord?,
        inForward: Boolean,
        expectedEpoch: Long
    ): JSONObject? = when (e.elementType) {
        T_TEXT -> {
            val t = e.textElement
            when {
                t == null -> null
                t.atType == AT_ALL -> seg("at", JSONObject().put("qq", "all"))
                t.atType != AT_NONE -> {
                    val uin = if (t.atUid > 0) t.atUid else UinUidStore.uin(t.atNtUid, expectedEpoch)
                    // uin 解析不出来时**绝不能**下发 "0":发送侧会把 "0" 当成 @全体,
                    // 上游原样回传一次普通的 @某人 就会变成 @全体成员。降级成纯文本。
                    if (uin <= 0) {
                        seg("text", JSONObject().put("text", t.content ?: "@"))
                    } else {
                        // content 自带 "@";name 里再带着它,上游原样回发时发送侧又补一个就成了 "@@昵称"
                        seg("at", JSONObject().put("qq", uin.toString()).put("name", CodecRules.atName(t.content)))
                    }
                }
                else -> seg("text", JSONObject().put("text", t.content ?: ""))
            }
        }

        T_FACE -> e.faceElement?.let {
            seg("face", JSONObject().put("id", it.faceIndex.toString()))
        }

        T_REPLY -> e.replyElement?.let { re ->
            // 字段名是坑:sourceMsgIdInRecords 是"记录数组内的编号",不是全局 msgId,
            // 拿它查映射表必然落空 —— 旧代码就是这么把 reply.id 打成 0 的。真正的是 replayMsgId。
            val srcMsgId = if (re.replayMsgId != 0L) re.replayMsgId else (re.sourceMsgIdInRecords ?: 0L)
            val srcSeq = re.replayMsgSeq ?: 0L
            var entry = if (srcMsgId != 0L) MsgIdStore.byMsgId(srcMsgId) else null
            // 跨设备同步过来的记录 msgId 可能对不上,seq 在同一会话内是稳的。
            if (entry == null && ctx != null) {
                entry = MsgIdStore.bySeq(ctx.chatType, ctx.peerUid ?: "", srcSeq)
            }
            // 被引用的消息早于本进程启动时,映射表里本来就没有它。但我们手上有真实
            // msgId,就地登记一个,上游才拿得到非 0 的 id,之后 get_msg 也能查回来。
            if (entry == null && srcMsgId != 0L && ctx != null) {
                entry = MsgIdStore.assignForEpoch(
                    srcMsgId, srcSeq, ctx.chatType, ctx.peerUid ?: "", 0L, re.replyMsgTime ?: 0L,
                    expectedEpoch = expectedEpoch
                )
            }
            seg(
                "reply",
                JSONObject()
                    .put("id", (entry?.messageId ?: 0).toString())
                    .put("msg_id", srcMsgId.toString())
                    .put("seq", srcSeq.toString())
            )
        }

        T_PIC -> e.picElement?.let {
            // 合并转发内部的图片**不带 fileName**,直接透出去上游按 `file` 取图必然落空;
            // 用 md5 补一个稳定的名字。
            val name = it.fileName?.takeIf { n -> n.isNotEmpty() }
                ?: (it.md5HexStr?.let { m -> m + picExt(it.picType) } ?: "")
            // 直链来自消息内容,发送方可伪造(尤其合并转发内层),只认腾讯媒体 CDN 主机,见 CodecRules.picUrl
            val url = CodecRules.picUrl(it.originImageUrl)
            remember(
                ctx, e, T_PIC, it.sourcePath, name, it.fileSize, it.md5HexStr, it.fileUuid, url, inForward,
                expectedEpoch = expectedEpoch
            )
            // 实时群图常常不带 originImageUrl,url 就留空:上游(NoneBot/Koishi/lunabot)见到空 url 会改调
            // get_image 走内核下载,这条路是通的。不拿 md5 拼老式 gchat 直链填进来 —— 那个地址对 NT 新图
            // 未经实机验证,404 或 200 返回"图片已失效"占位图时,上游会静默拿到错图,比空 url 更糟。
            seg(
                "image",
                JSONObject()
                    .put("file", name)
                    .put("url", url)
                    .put("size", it.fileSize)
                    .put("md5", it.md5HexStr ?: "")
                    .put("sub_type", it.picSubType)
                    .put("path", it.sourcePath ?: "")
                    .put("element_id", e.elementId.toString())
            )
        }

        T_PTT -> e.pttElement?.let {
            val name = it.fileName ?: (it.md5HexStr ?: "")
            remember(
                ctx, e, T_PTT, it.filePath, name, it.fileSize, it.md5HexStr, it.fileUuid,
                inForward = inForward, expectedEpoch = expectedEpoch
            )
            seg(
                "record",
                JSONObject()
                    .put("file", name)
                    .put("path", it.filePath ?: "")
                    .put("duration", it.duration)
                    .put("format", it.formatType)
                    .put("md5", it.md5HexStr ?: "")
                    .put("element_id", e.elementId.toString())
            )
        }

        T_VIDEO -> e.videoElement?.let {
            val name = it.fileName ?: (it.videoMd5 ?: "")
            remember(
                ctx, e, T_VIDEO, it.filePath, name, it.fileSize, it.videoMd5, it.fileUuid,
                inForward = inForward, nameIsUserChosen = true, expectedEpoch = expectedEpoch
            )
            seg(
                "video",
                JSONObject()
                    .put("file", name)
                    .put("path", it.filePath ?: "")
                    .put("size", it.fileSize)
                    .put("duration", it.fileTime)
                    .put("md5", it.videoMd5 ?: "")
                    .put("element_id", e.elementId.toString())
            )
        }

        T_FILE -> e.fileElement?.let {
            val name = it.fileName ?: ""
            remember(
                ctx, e, T_FILE, it.filePath, name, it.fileSize, it.fileMd5, it.fileUuid,
                inForward = inForward, nameIsUserChosen = true, expectedEpoch = expectedEpoch
            )
            seg(
                "file",
                JSONObject()
                    .put("file", name)
                    // 原名是用户起的,不同会话重名很常见;给一个唯一键,get_file 按它查不会串到别的会话
                    .put("file_id", it.fileUuid?.takeIf { u -> u.isNotEmpty() } ?: e.elementId.toString())
                    .put("name", name)
                    .put("size", it.fileSize)
                    .put("uuid", it.fileUuid ?: "")
                    .put("path", it.filePath ?: "")
                    .put("element_id", e.elementId.toString())
            )
        }

        T_ARK -> e.arkElement?.let {
            val raw = it.bytesData ?: ""
            // **自己发出去的**合并转发在记录里是一张 multimsg ark 卡片,不是
            // MultiForwardMsgElement —— 原样透出去上游只会看到一坨 json,认不出这是转发。
            val resId = multiMsgResId(raw)
            if (resId != null) {
                // 同一个 resId 现在可以被机器人复用发到别的会话(见 ForwardCard)。卡片副本不覆盖已有的登记:
                // 副本可能是投递失败的本地记录,覆盖后 get_forward_msg / 再次复用都会去拉那条坏记录
                if (ctx != null) ForwardStore.put(
                    resId, ctx.chatType, ctx.peerUid, ctx.msgId, keepExisting = true, expectedEpoch = expectedEpoch
                )
                seg("forward", JSONObject().put("id", resId))
            } else {
                seg("json", JSONObject().put("data", raw))
            }
        }

        T_MFACE -> e.marketFaceElement?.let {
            val facePath = listOf(it.staticFacePath, it.dynamicFacePath)
                .filterNotNull()
                .map { path -> java.io.File(path) }
                .firstOrNull { file -> file.isFile }
            var faceUrl = ""
            if (facePath != null) {
                try {
                    val tokenPath = MediaFiles.publish(facePath, expectedEpoch)
                    if (tokenPath != null) {
                        faceUrl = pico.onebot.action.MediaActions.baseUrl() + tokenPath
                    }
                } catch (t: Throwable) {
                    PicoLog.w("mface publish failed: " + t.message)
                }
            }
            val emojiId = it.emojiId ?: ""
            val cdnUrl = if (emojiId.length >= 4) {
                "https://i.gtimg.cn/club/item/parcel/item/${emojiId.take(2)}/$emojiId/200x200.png"
            } else ""
            seg(
                "mface",
                JSONObject()
                    .put("emoji_id", emojiId)
                    .put("emoji_package_id", it.emojiPackageId)
                    .put("summary", it.faceName ?: "")
                    .put("key", it.key ?: "")
                    .put("url", faceUrl.ifBlank { cdnUrl })
                    .put("path", facePath?.absolutePath ?: "")
            )
        }

        T_MULTI_FORWARD -> e.multiForwardMsgElement?.let {
            // resId 只是个句柄,内容要另外用 getMultiMsg 拉;而那个接口要的是会话+msgId,
            // 所以这里把 resId → 承载消息的对应关系记下来,get_forward_msg 才回查得到。
            if (ctx != null) ForwardStore.put(it.resId, ctx.chatType, ctx.peerUid, ctx.msgId, expectedEpoch = expectedEpoch)
            seg("forward", JSONObject().put("id", it.resId ?: ""))
        }

        T_GREY_TIP -> {
            // 灰条(撤回提示/入群/禁言/拍一拍)不进 message。目前也还没有转成 notice,
            // 所以先把"到底收到了哪些灰条"记下来:这是判断哪类事件在手表上真的会到达的唯一依据。
            noteDroppedGrayTip(e, ctx)
            null
        }

        else -> {
            val md = e.markdownElement?.content
            if (!md.isNullOrEmpty()) {
                seg("text", JSONObject().put("text", md))
            } else {
                countDropped("element:type=" + e.elementType)
                PicoLog.w("unmapped msg element type=" + e.elementType + " msgId=" + (ctx?.msgId ?: 0L))
                null
            }
        }
    }

    // ---------------- 被丢弃元素的可观测性 ----------------

    /**
     * 被丢弃的元素按类别计数,经 `_pico_diagnostics.dropped_elements` 暴露。
     * logcat 的主缓冲只留得住几分钟,低频出现的灰条靠日志根本等不到,所以必须有累计计数。
     */
    private val droppedCounts = ConcurrentHashMap<String, AtomicLong>()

    /** XML/JSON 灰条的 busiId 由服务端下发,键的种类不受我们控制,封顶防止无限增长。 */
    private const val DROPPED_KEYS_CAP = 256

    private fun countDropped(key: String) {
        val counter = droppedCounts[key] ?: run {
            if (droppedCounts.size >= DROPPED_KEYS_CAP) return
            droppedCounts.getOrPut(key) { AtomicLong() }
        }
        counter.incrementAndGet()
    }

    /** 灰条的类别键:细分到 subElementType,群灰条再带 type,XML/JSON 灰条再带 busiId。 */
    private fun grayTipKey(e: MsgElement): String {
        val g = e.grayTipElement ?: return "graytip:null"
        return when (g.subElementType) {
            GRAY_SUB_GROUP -> "graytip:group:" + (g.groupElement?.type?.toString() ?: "null")
            GRAY_SUB_XML -> {
                val x = g.xmlElement
                if (x == null) "graytip:xml:null" else "graytip:xml:" + x.busiId + "/" + x.busiType
            }
            GRAY_SUB_JSON -> "graytip:json:" + (g.jsonGrayTipElement?.busiId?.toString() ?: "null")
            else -> "graytip:sub=" + g.subElementType
        }
    }

    private fun noteDroppedGrayTip(e: MsgElement, ctx: MsgRecord?) {
        val key = try {
            grayTipKey(e)
        } catch (t: Throwable) {
            "graytip:unreadable"
        }
        countDropped(key)
        if (PicoLog.debugEnabled) {
            PicoLog.d("drop " + key + " msgId=" + (ctx?.msgId ?: 0L) + " chat=" + (ctx?.chatType ?: 0))
        }
    }

    fun droppedElementStats(): JSONObject {
        val out = JSONObject()
        for (k in droppedCounts.keys.sorted()) out.put(k, droppedCounts[k]?.get() ?: 0L)
        return out
    }

    /**
     * 登记"这个媒体属于哪条消息的哪个元素"。
     * 不记的话 `get_image` / `get_record` 只拿到一个文件名,内核那边无从下手 ——
     * `downloadRichMedia` 要的是 (chatType, peerUid, msgId, elementId)。
     */
    private fun remember(
        ctx: MsgRecord?,
        e: MsgElement,
        elementType: Int,
        localPath: String?,
        fileName: String,
        fileSize: Long,
        md5: String?,
        uuid: String?,
        url: String = "",
        inForward: Boolean = false,
        nameIsUserChosen: Boolean = false,
        expectedEpoch: Long
    ) {
        if (ctx == null || e.elementId == 0L) return
        val ref = MediaRefStore.Ref(
            ctx.chatType, ctx.peerUid ?: "", ctx.msgId, e.elementId,
            elementType, localPath ?: "", fileName, fileSize, url, inForward, md5 ?: ""
        )
        // 用户起的原名(report.pdf)不能当全局唯一键:不同会话重名时后写的会盖掉前写的,
        // get_file / 原样回发就静默拿到别的会话的文件。登记成弱键,重名有歧义时不命中。
        val strong = listOf(md5, uuid, e.elementId.toString())
        if (nameIsUserChosen) {
            MediaRefStore.put(ref, strong, listOf(fileName), expectedEpoch)
        } else {
            MediaRefStore.put(ref, listOf<String?>(fileName) + strong, emptyList(), expectedEpoch)
        }
    }

    /** @return multimsg ark 卡片里的 resid;不是合并转发卡片则返回 null。 */
    private fun multiMsgResId(raw: String): String? {
        if (!raw.contains("com.tencent.multimsg")) return null
        return try {
            val detail = JSONObject(raw).optJSONObject("meta")?.optJSONObject("detail")
            detail?.let { optNonNullString(it, "resid") }?.takeIf { it.isNotEmpty() }
        } catch (t: Throwable) {
            null
        }
    }

    /** picType(1000=jpg/1001=png/…)反推扩展名,用于补齐转发内图片的空文件名。 */
    private fun picExt(picType: Int?): String = when (picType) {
        1001 -> ".png"
        1002 -> ".webp"
        1005 -> ".bmp"
        2000 -> ".gif"
        2001 -> ".apng"
        else -> ".jpg"
    }

    /**
     * Android `org.json.JSONObject.optString(key, "")` 在值为 `JSONObject.NULL` 时返回字面量 `"null"`。
     * 统一经由这里读取字符串字段，把缺失与 JSON `null` 一律按 [def] 处理。
     */
    fun optNonNullString(obj: JSONObject, key: String, def: String = ""): String {
        if (obj.isNull(key)) return def
        val v = obj.opt(key) ?: return def
        if (v === JSONObject.NULL) return def
        return v.toString()
    }

    private fun seg(type: String, data: JSONObject): JSONObject =
        JSONObject().put("type", type).put("data", data)

    /**
     * 按 `message_format` 决定 `message` 字段的形态。
     * 段数组是 OneBot v11 的默认,但老 CQHTTP 系插件只会正则匹配 CQ 码字符串 ——
     * 两种都要能出,否则那一半插件根本接不上。
     */
    fun formatted(segments: JSONArray): Any =
        if (Config.messageFormat == "string") toCq(segments) else segments

    /** segments → CQ 码字符串(raw_message)。 */
    fun toCq(segments: JSONArray): String {
        if (segments.length() == 1) {
            val only = segments.optJSONObject(0)
            if (only?.optString("type") == "text") {
                val data = only.optJSONObject("data") ?: return ""
                val text = optNonNullString(data, "text")
                if ('&' !in text && '[' !in text && ']' !in text) return text
            }
        }
        val sb = StringBuilder()
        for (i in 0 until segments.length()) {
            val s = segments.optJSONObject(i) ?: continue
            val type = optNonNullString(s, "type")
            val data = s.optJSONObject("data") ?: JSONObject()
            if (type == "text") {
                appendEscaped(sb, optNonNullString(data, "text"), false)
                continue
            }
            sb.append("[CQ:").append(type)
            val keys = data.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (data.isNull(k)) continue
                sb.append(',').append(k).append('=')
                appendEscaped(sb, optNonNullString(data, k), true)
            }
            sb.append("]")
        }
        return sb.toString()
    }

    private fun appendEscaped(out: StringBuilder, s: String, param: Boolean) {
        var start = 0
        for (i in s.indices) {
            val entity = when (s[i]) {
                '&' -> "&amp;"
                '[' -> "&#91;"
                ']' -> "&#93;"
                ',' -> if (param) "&#44;" else continue
                else -> continue
            }
            out.append(s, start, i).append(entity)
            start = i + 1
        }
        out.append(s, start, s.length)
    }

    // 只解一层，&amp;#91; 必须保留为字面量 &#91;。
    private fun unescape(s: String, param: Boolean = false): String {
        var i = s.indexOf('&')
        if (i < 0) return s
        val out = StringBuilder(s.length)
        var start = 0
        while (i >= 0) {
            val decoded = when {
                s.startsWith("&amp;", i) -> '&'
                s.startsWith("&#91;", i) -> '['
                s.startsWith("&#93;", i) -> ']'
                param && s.startsWith("&#44;", i) -> ','
                else -> null
            }
            if (decoded != null) {
                out.append(s, start, i).append(decoded)
                start = i + 5
            }
            i = s.indexOf('&', maxOf(start, i + 1))
        }
        return out.append(s, start, s.length).toString()
    }

    private fun isValidCqType(type: String): Boolean {
        if (type.isEmpty()) return false
        for (c in type) {
            val ok = (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_' || c == '-' || c == '.'
            if (!ok) return false
        }
        return true
    }

    // ---------------- OneBot → 内核 ----------------

    /** 接受 String(CQ 码)/ JSONArray(段数组)/ JSONObject(单段)。 */
    fun normalize(message: Any?): JSONArray = when {
        message == null || message === JSONObject.NULL -> JSONArray()
        message is JSONArray -> message
        message is JSONObject -> JSONArray().put(message)
        message is String -> parseCq(message)
        else -> parseCq(message.toString())
    }

    fun parseCq(text: String): JSONArray {
        val arr = JSONArray()
        var textStart = 0
        var search = 0
        // 保留未识别的整段文本。遇到嵌套开括号直接继续，避免对同一个后缀反复找闭括号。
        while (true) {
            val start = text.indexOf("[CQ:", search)
            if (start < 0) break
            val body = start + 4
            var end = body
            var comma = -1
            while (end < text.length && text[end] != ']' && text[end] != '[') {
                if (text[end] == ',' && comma < 0) comma = end
                end++
            }
            if (end == text.length) break
            if (text[end] == '[') {
                search = end
                continue
            }
            search = end + 1
            val type = text.substring(body, if (comma < 0) end else comma)
            if (!isValidCqType(type)) continue
            if (start > textStart) {
                arr.put(seg("text", JSONObject().put("text", unescape(text.substring(textStart, start)))))
            }
            val data = JSONObject()
            if (comma >= 0) {
                var key = comma + 1
                var eq = -1
                for (pos in key..end) {
                    if (pos == end || text[pos] == ',') {
                        if (eq > key) data.put(text.substring(key, eq), unescape(text.substring(eq + 1, pos), true))
                        key = pos + 1
                        eq = -1
                    } else if (text[pos] == '=' && eq < 0) {
                        eq = pos
                    }
                }
            }
            arr.put(seg(type, data))
            textStart = search
        }
        if (textStart < text.length) {
            arr.put(seg("text", JSONObject().put("text", unescape(text.substring(textStart)))))
        }
        return arr
    }

    /**
     * segments → MsgElement[]。
     * @throws UnsupportedSegment 遇到本阶段还做不到的段(调用方转成 retcode 1404)。
     * @throws BadSegmentParam 已知消息段但参数缺失或非法(调用方转成 retcode 10001)。
     */
    fun toElements(segments: JSONArray, epoch: Long): ArrayList<MsgElement> {
        val out = ArrayList<MsgElement>()
        for (i in 0 until segments.length()) {
            if (!KernelGate.isEpochCurrent(epoch)) break
            val s = segments.optJSONObject(i) ?: continue
            val type = optNonNullString(s, "type")
            val data = s.optJSONObject("data") ?: JSONObject()
            when (type) {
                "text" -> out.add(textElement(optNonNullString(data, "text")))
                "at" -> out.add(atElement(data, epoch))
                "face" -> {
                    val rawId = optNonNullString(data, "id").trim()
                    val faceId = rawId.toIntOrNull()
                        ?: throw BadSegmentParam("face 的 id 缺失或非法: $rawId")
                    out.add(faceElement(faceId))
                }
                "reply" -> out.add(replyElement(data))
                "image" -> {
                    val subType = if (!data.isNull("sub_type")) data.optInt("sub_type", 0)
                    else data.optInt("subType", 0)
                    out.add(
                        MediaBuilder.image(
                            sourceOf(data, "image", epoch),
                            subType,
                            optNonNullString(data, "summary")
                        )
                    )
                }
                "record", "voice" -> out.add(
                    MediaBuilder.record(sourceOf(data, "record", epoch), data.optInt("duration", 0))
                )
                "video" -> out.add(MediaBuilder.video(sourceOf(data, "video", epoch)))
                "file" -> out.add(
                    MediaBuilder.file(sourceOf(data, "file", epoch), optNonNullString(data, "name"))
                )
                // 只能复用已存在的转发包(resId),新建转发包的上传在手表产品上被拒;见 ForwardCard
                "forward" -> out.add(
                    ForwardCard.fromResId(
                        optNonNullString(data, "id").ifEmpty { optNonNullString(data, "res_id") }
                    )
                )
                else -> throw UnsupportedSegment(type)
            }
        }
        return out
    }

    /**
     * 媒体段的来源。上游把路径塞在哪个键上并不统一(`file` / `url` / `path` 都见过),
     * 而且**转发收到的媒体时会把原样的 `file` 名字回传回来** —— 那种情况下它既不是
     * URL 也不是本地路径,只有查 [MediaRefStore] 才认得出来。
     */
    private fun sourceOf(data: JSONObject, kind: String, epoch: Long): java.io.File {
        val spec = listOf("file", "url", "path", "src")
            .map { optNonNullString(data, it).trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: throw BadSegmentParam("$kind 缺少 file/url/path")
        if (CodecRules.isMediaLocator(spec)) return MediaFiles.resolve(spec, optNonNullString(data, "name"))

        // 先按段里带着的唯一键查(我们上报的 file_id / element_id / uuid / md5),最后才查 spec 这个名字:
        // 文件 / 视频的名字是用户起的弱键,重名时查不到;只查名字的话,同一段里明明带着能唯一定位的键,
        // 还没下载的文件(没 path、文件段也没 url)就会掉到最后报"本地文件不存在"。
        val lookup = MediaRefStore.lookupFirst(
            listOf("file_id", "element_id", "uuid", "md5").map { optNonNullString(data, it).trim() } + spec
        )
        if (lookup is MediaRefStore.Lookup.Hit) fromRef(lookup.ref, epoch)?.let { return it }
        // `file` 是收到时的裸文件名,但表里查不到(重启后、被挤出,或重名有歧义):同一段里上游往往
        // 原样带着我们上报的 path / url,以前只看第一个非空键,直接报"本地文件不存在",有效的路径反而没用上。
        val path = optNonNullString(data, "path").trim()
        if (path.isNotEmpty() && path != spec) {
            val local = try {
                MediaFiles.resolve(path, optNonNullString(data, "name"))
            } catch (t: Throwable) {
                PicoLog.d("media segment path fallback failed: " + t.message)
                null
            }
            if (local != null) return local
        }
        val url = optNonNullString(data, "url").trim()
        if (url.isNotEmpty() && url != spec && CodecRules.isMediaLocator(url)) {
            return MediaFiles.resolve(url, optNonNullString(data, "name").ifEmpty { spec })
        }
        if (lookup is MediaRefStore.Lookup.Ambiguous) {
            throw BadSegmentParam(
                "$kind 的文件名 " + lookup.key + " 对应 " + lookup.count + " 个不同的媒体(不同会话重名),请带上消息段里的 file_id"
            )
        }
        return MediaFiles.resolve(spec, optNonNullString(data, "name"))
    }

    /** 表里查到的媒体 → 本地文件:已落地的优先,其次直链,最后让内核去下。记录不完整时返回 null,交给调用方继续回退。 */
    private fun fromRef(ref: MediaRefStore.Ref, epoch: Long): java.io.File? {
        if (ref.localPath.isNotEmpty()) {
            val f = java.io.File(ref.localPath)
            if (f.isFile && f.length() > 0L) return f
        }
        // 合并转发内的图片没有可下载的会话 msgId,若带直链先尝试直链避免白等超时。
        // 直链来自消息内容,用严格模式:跳转后的每一跳也得是腾讯媒体 CDN,且不许解析到内网。
        if (ref.url.isNotEmpty()) {
            try {
                return MediaFiles.resolve(ref.url, ref.fileName, trustedMediaOnly = true)
            } catch (t: Throwable) {
                PicoLog.w("media ref url fallback failed for " + ref.fileName, t)
            }
        }
        // 本地尚未下载(常见于刚收到的语音/视频/文件或 rkey 过期图片)时,回退到内核主动下载
        if (ref.msgId != 0L && ref.elementId != 0L) {
            return MediaDownloader.fetch(
                ref.chatType,
                ref.peerUid,
                ref.msgId,
                ref.elementId,
                ref.localPath,
                expectedEpoch = epoch
            )
        }
        return null
    }

    /** 纯文本元素(合并转发拼接节点前缀时要用)。 */
    fun text(content: String): MsgElement = textElement(content)

    private fun textElement(content: String): MsgElement {
        val e = MsgElement()
        e.elementType = T_TEXT
        e.textElement = TextElement().also {
            it.content = content
            it.atType = AT_NONE
        }
        return e
    }

    private fun atElement(data: JSONObject, epoch: Long): MsgElement {
        val qq = optNonNullString(data, "qq").trim()
        val e = MsgElement()
        e.elementType = T_TEXT
        val t = TextElement()
        // 只有 "all" 才是 @全体。历史实现把 qq="0" 也当 @全体,而上游完全可能
        // 因为「收不到 uin」而回传 qq="0"(旧版本接收侧就会这么发),那等于静默全员 @。
        if (qq == "all") {
            t.atType = AT_ALL
            t.content = "@全体成员"
        } else {
            val uin = qq.toLongOrNull() ?: 0L
            if (uin <= 0) throw BadSegmentParam("at 的 qq 非法: $qq")
            val uid = UinUidStore.uid(uin, epoch)
            if (uid.isEmpty()) throw BadSegmentParam("at 的 uid 未知: $qq")
            t.atType = AT_ONE
            t.atUid = uin
            t.atNtUid = uid
            t.content = CodecRules.atContent(qq, optNonNullString(data, "name"))
        }
        e.textElement = t
        return e
    }

    private fun faceElement(id: Int): MsgElement {
        val e = MsgElement()
        e.elementType = T_FACE
        e.faceElement = FaceElement().also {
            it.faceIndex = id
            it.faceType = if (id < 260) 1 else 2
        }
        return e
    }

    private fun replyElement(data: JSONObject): MsgElement {
        val id = optNonNullString(data, "id").trim().toIntOrNull() ?: 0
        val entry = MsgIdStore.byMessageId(id) ?: throw BadSegmentParam("reply 的 message_id 未知: $id")
        val e = MsgElement()
        e.elementType = T_REPLY
        e.replyElement = ReplyElement().also {
            it.replayMsgId = entry.msgId
            it.replayMsgSeq = entry.msgSeq
            it.sourceMsgIdInRecords = entry.msgId
            it.senderUid = entry.senderUin
        }
        return e
    }

    // ---------------- 事件组装 ----------------

    /**
     * NT 的**私聊**记录不填 sendNickName,只有 peerName —— 直接用就会让所有私聊事件
     * 带着空昵称出去。注意 peerName 是"会话对端"的名字,自发消息里它是**收件人**,
     * 拿它当发件人昵称是错的,所以自发时不回退。
     */
    private fun nickname(
        rec: MsgRecord, member: pico.onebot.kernel.GroupMemberCache.Member?, isSelfRec: Boolean, epoch: Long
    ): String {
        if (rec.chatType == 2) return groupNickname(rec, member, epoch)
        val direct = rec.sendNickName?.takeIf { it.isNotEmpty() }
            ?: rec.sendMemberName?.takeIf { it.isNotEmpty() }
            ?: rec.sendRemarkName?.takeIf { it.isNotEmpty() }
            ?: rec.peerName?.takeIf { !isSelfRec && it.isNotEmpty() }
        if (direct != null) {
            // 逐条消息里的名字是弱来源:群名片不该盖掉好友备注,只在没值时补齐
            NickStore.feedIfAbsent(rec.senderUid, direct, epoch)
            return direct
        }
        // 私聊记录三个名字字段全是空(peerName 也是)—— 只能回查好友表。
        return NickStore.of(rec.senderUid, epoch)
    }

    /**
     * 群消息的 `sender.nickname` 要的是 QQ 昵称,群名片另有 `sender.card`。
     *
     * 实时推来的群记录 `sendNickName` 是空的,只有 `sendMemberName`(群名片);而 `get_msg` 从数据库
     * 取回的同一条记录 `sendNickName` 是有值的。以前按顺序退到 sendMemberName,结果实时事件的
     * nickname 全成了群名片,和 `get_msg` 对不上;还顺手把群名片当昵称喂进了 [NickStore]。
     * 现在名片放到最后:先用本群成员缓存里的昵称,再用任意群成员资料里见过的昵称
     * (都在 [pico.onebot.kernel.GroupMemberStore],首条消息可能还没查到),实在没有才拿名片顶上,至少不是空的。
     */
    private fun groupNickname(
        rec: MsgRecord, member: pico.onebot.kernel.GroupMemberCache.Member?, epoch: Long
    ): String {
        val nick = rec.sendNickName
        if (!nick.isNullOrEmpty()) {
            // 只有记录里真实的昵称才配喂进去;群名片只对某个群成立,不能当昵称存
            NickStore.feedIfAbsent(rec.senderUid, nick, epoch)
            return nick
        }
        member?.nick?.takeIf { it.isNotEmpty() }?.let { return it }
        // 不查 NickStore:它里面混着好友备注和别的群的名片(memberJson / onMemberInfoChange 会喂名片),
        // 拿来当 QQ 昵称会把机器人主人的私人备注带进群事件。这里只认成员资料里的 MemberInfo.nick。
        pico.onebot.kernel.GroupMemberStore.nickOf(rec.senderUid).takeIf { it.isNotEmpty() }?.let { return it }
        return listOf(rec.sendRemarkName, rec.sendMemberName).firstOrNull { !it.isNullOrEmpty() } ?: ""
    }

    /** 实时事件和历史记录共用自发判定。内核可能只提供 UID 或只提供 UIN。 */
    fun isSelfSent(rec: MsgRecord): Boolean =
        (!rec.senderUid.isNullOrEmpty() && rec.senderUid == KernelGate.selfUid()) ||
            (rec.senderUin > 0L && rec.senderUin == KernelGate.selfUin())

    fun toMessageBody(rec: MsgRecord, expectedEpoch: Long, isSelf: Boolean = isSelfSent(rec)): JSONObject? {
        if (!KernelGate.isEpochCurrent(expectedEpoch)) return null
        UinUidStore.feed(rec.senderUid, rec.senderUin, expectedEpoch = expectedEpoch)
        if (rec.chatType == 1) UinUidStore.feed(rec.peerUid, rec.peerUin, expectedEpoch = expectedEpoch)

        val segments = Performance.decode.measure { toSegments(rec.elements, rec, expectedEpoch = expectedEpoch) }
        if (!KernelGate.isEpochCurrent(expectedEpoch)) return null
        if (segments.length() == 0) return null
        // senderUin 为 0 且 uid 映射还没热时,至少认得出"是我自己发的"或私聊对端,
        // 否则消息会带着 user_id=0 出去,上游框架无从判断甚至丢弃。
        val senderUin = when {
            rec.senderUin > 0L -> rec.senderUin
            else -> {
                val mapped = UinUidStore.uin(rec.senderUid, expectedEpoch)
                when {
                    mapped > 0L -> mapped
                    isSelf -> KernelGate.selfUin()
                    rec.chatType != 2 && rec.peerUin > 0L && !rec.senderUid.isNullOrEmpty() && rec.senderUid == rec.peerUid -> {
                        UinUidStore.feed(rec.senderUid, rec.peerUin, expectedEpoch = expectedEpoch)
                        rec.peerUin
                    }
                    else -> {
                        PicoLog.w("sender uin unresolved msgId=" + rec.msgId + " chat=" + rec.chatType)
                        0L
                    }
                }
            }
        }
        val groupCode = if (rec.chatType == 2) rec.peerUid?.toLongOrNull() else null
        val peerUin = groupCode ?: if (rec.peerUin > 0) rec.peerUin else UinUidStore.uin(rec.peerUid, expectedEpoch)
        if (!KernelGate.isEpochCurrent(expectedEpoch)) return null
        // 自发消息在 onAddSendMsg 时就会经管线走到这里(report_self_message 默认开),那时的 msgSeq
        // 还是服务端未确认的占位值,可能恰好等于会话里另一条消息的真 seq;不能让它抢占 bySeq 索引,
        // 真 seq 由确认后的 updateSeq 补写(见 MsgIdStore.assign 的 seqUnconfirmed)。
        val isSelfRec = isSelf || (senderUin > 0L && senderUin == KernelGate.selfUin())
        val entry = Performance.mapping.measure {
            MsgIdStore.assignForEpoch(
                rec.msgId, rec.msgSeq, rec.chatType, rec.peerUid ?: "", senderUin, rec.msgTime,
                seqUnconfirmed = isSelfRec && rec.sendStatus != pico.onebot.kernel.SendTracker.SEND_STATUS_OK,
                expectedEpoch = expectedEpoch
            )
        } ?: return null

        val format = Config.messageFormat
        val raw = Performance.cq.measure { toCq(segments) }
        val body = JSONObject()
            .put("message_id", entry.messageId)
            .put("message_seq", rec.msgSeq)
            .put("real_id", entry.messageId)
            .put("time", if (rec.msgTime > 0L) rec.msgTime else (System.currentTimeMillis() / 1000L))
            .put("user_id", senderUin)
            .put("message", if (format == "string") raw else segments)
            .put("raw_message", raw)
            .put("font", 0)
            .put("message_format", format)
            .put("post_type", "message")

        if (rec.chatType == 2) {
            body.put("message_type", "group")
                .put("sub_type", "normal")
                .put("group_id", peerUin)
                // OneBot 11 群消息必带 anonymous,非匿名为 null;缺字段时部分框架的模型校验会报错
                .put("anonymous", JSONObject.NULL)
        } else {
            body.put("message_type", "private")
                .put("sub_type", "friend")
            // 与会话对端无关的字段仍由 user_id 表示发送者；私聊单独给 peer_id，
            // 这样自发消息在 message/message_sent/history/get_msg 里发送者始终一致。
            if (peerUin > 0L) body.put("peer_id", peerUin)
        }

        // 记录里没有发送者的群内角色和昵称,只能查缓存。**这里不等内核**:没命中就先按 member 发,
        // 后台补到之后同一个人的下一条消息就是对的(见 GroupMemberStore)。
        val member = if (rec.chatType == 2) {
            Performance.sender.measure {
                pico.onebot.kernel.GroupMemberStore.resolve(peerUin, rec.senderUid, senderUin, expectedEpoch)
            }
        } else {
            null
        }
        val sender = JSONObject()
            .put("user_id", senderUin)
            .put("nickname", nickname(rec, member, isSelfRec, expectedEpoch))
            .put("card", rec.sendMemberName ?: "")
        if (rec.chatType == 2) {
            sender.put("role", member?.role ?: pico.onebot.kernel.GroupMemberStore.ROLE_MEMBER)
                .put("title", member?.title ?: "")
        } else {
            sender.put("role", "member")
        }
        body.put("sender", sender)
        return body
    }
}
