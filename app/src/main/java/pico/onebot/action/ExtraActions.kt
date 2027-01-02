package pico.onebot.action

import com.tencent.qqnt.kernel.nativeinterface.*
import com.tencent.qqnt.kernelpublic.nativeinterface.Contact
import org.json.JSONArray
import org.json.JSONObject
import pico.onebot.core.CoalescingWaiters
import pico.onebot.core.Config
import pico.onebot.core.PicoLog
import pico.onebot.core.Promise
import pico.onebot.kernel.ContactStore
import pico.onebot.kernel.ExtraKernelStore
import pico.onebot.kernel.KernelGate
import pico.onebot.kernel.UinUidStore
import pico.onebot.media.MediaFiles
import pico.onebot.msg.MsgCodec
import pico.onebot.msg.MsgIdStore
import pico.onebot.proto.Ob
import java.util.Locale

/**
 * watch QQ 9.0.7 上已确认可用、但当前版本尚未暴露的一组 OneBot action。
 *
 * 这里只实现手表 QQ 9.0.7 上经过实机验证的能力；其中部分只读接口走
 * pan.qun.qq.com / qun.qq.com 的 Web CGI（cookies + bkn 由 QunWeb 生成）。
 * 没有可靠入口的能力不在这里伪造。
 */
object ExtraActions {

    private const val CHAT_PRIVATE = 1
    private const val CHAT_GROUP = 2
    private const val MAX_LOCAL_UPLOAD_BYTES = 20L * 1024 * 1024

    fun register() {
        ActionRouter.registerSession("get_group_msg_history") { p, epoch -> history(p, epoch, true) }
        ActionRouter.registerSession("get_friend_msg_history") { p, epoch -> history(p, epoch, false) }

        ActionRouter.registerSession("_get_group_notice", ::groupNotices)
        ActionRouter.registerSession("fetch_custom_face", ::favEmoji)
        ActionRouter.registerSession("fetch_custom_face_detail", ::favEmojiDetail)
        ActionRouter.registerSession("add_custom_face", ::addFavEmoji)
        ActionRouter.registerSession("delete_custom_face", ::deleteFavEmoji)
        ActionRouter.registerSession("set_custom_face_desc", ::setFavEmojiDesc)

        ActionRouter.registerSession("set_group_ban", ::groupBan)
        ActionRouter.registerSession("set_group_card", ::groupCard)
        ActionRouter.registerSession("set_group_kick", ::groupKick)
        ActionRouter.registerSession("set_group_leave", ::groupLeave)
        ActionRouter.registerSession("set_group_name", ::groupName)
        ActionRouter.registerSession("set_group_reaction") { p, epoch -> react(p, epoch, "set_group_reaction") }
        ActionRouter.registerSession("set_msg_emoji_like") { p, epoch -> react(p, epoch, "set_msg_emoji_like") }

        ActionRouter.registerSession("set_nickname", ::setNickname)
        ActionRouter.registerSession("set_signature", ::setSignature)

        ActionRouter.registerSession("get_friends_with_category", ::friendsWithCategory)
        ActionRouter.registerSession("get_recent_contact", ::recentContacts)

        ActionRouter.registerSession("get_cookies", ::getCookies)
        ActionRouter.registerSession("get_group_root_files", ::groupRootFiles)
        ActionRouter.registerSession("get_group_files_by_folder", ::groupFolderFiles)
        ActionRouter.registerSession("search_group_files", ::searchGroupFiles)
        ActionRouter.registerSession("get_essence_msg_list", ::groupEssence)
        ActionRouter.registerSession("get_group_honor_info", ::groupHonorInfo)
        ActionRouter.registerSession("get_group_system_msg", ::groupSystemMsg)
        ActionRouter.registerSession("set_group_whole_ban", ::groupWholeBan)
        ActionRouter.registerSession("_send_group_notice", ::sendGroupNotice)
        ActionRouter.registerSession("_del_group_notice", ::deleteGroupNotice)
    }

    // ---------------- helpers ----------------

    private data class KernelResult<T>(val code: Int, val message: String, val value: T?)

    private fun <T> awaitKernel(epoch: Long, call: (Promise<KernelResult<T>>) -> Unit): KernelResult<T>? {
        // 取得服务、解析 UID 或查消息映射的过程中都可能切号。不可持锁调用内核。
        if (!KernelGate.isEpochCurrent(epoch)) return KernelResult(Ob.RC_KERNEL_ERROR, "会话已切换", null)
        val promise = Promise<KernelResult<T>>()
        return try {
            call(promise)
            promise.await(Config.kernelTimeoutMs)
        } catch (t: Throwable) {
            KernelResult(Ob.RC_KERNEL_ERROR, t.message ?: t.javaClass.simpleName, null)
        }
    }

    private fun kernelError(label: String, result: KernelResult<*>?): JSONObject? {
        if (result == null) return Ob.failed(Ob.RC_TIMEOUT, "$label:内核回调超时")
        if (result.code != 0) return Ob.failed(Ob.RC_KERNEL_ERROR, "$label 失败(${result.code}): ${result.message}")
        return null
    }

    private fun bad(message: String): JSONObject = Ob.failed(Ob.RC_BAD_PARAM, message)

    private fun str(p: JSONObject, key: String): String =
        if (p.isNull(key)) "" else p.optString(key, "")

    private fun id(p: JSONObject, key: String): Long =
        JsonParamRules.strictLong(p.opt(key)) ?: 0L

    private fun groupContact(groupCode: Long): Contact = Contact(CHAT_GROUP, groupCode.toString(), "")

    private fun friendContact(userId: Long, epoch: Long): Contact? {
        if (userId <= 0L) return null
        val uid = UinUidStore.uid(userId, epoch)
        if (uid.isEmpty()) return null
        return Contact(CHAT_PRIVATE, uid, "")
    }

    private fun uidForUser(userId: Long, epoch: Long): String {
        if (userId <= 0L) return ""
        if (userId == KernelGate.selfUin()) return KernelGate.selfUid()
        return UinUidStore.uid(userId, epoch)
    }

    // ---------------- history ----------------

    private fun history(p: JSONObject, epoch: Long, group: Boolean): JSONObject {
        val label = if (group) "get_group_msg_history" else "get_friend_msg_history"
        val svc = KernelGate.msgService() ?: return Ob.notReady("$label(msgService)")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val count = JsonParamRules.long(p, "count", 20L)?.coerceIn(1L, 100L)?.toInt()
            ?: return bad("count 非法")

        val groupId = id(p, "group_id")
        val userId = id(p, "user_id")
        val contact: Contact
        if (group) {
            if (groupId <= 0L) return bad("group_id 缺失或非法")
            contact = groupContact(groupId)
        } else {
            if (userId <= 0L) return bad("user_id 缺失或非法")
            contact = friendContact(userId, epoch) ?: return Ob.failed(
                Ob.RC_NOT_READY,
                "拿不到 $userId 的 uid（需要先有一次交互或好友列表同步）"
            )
        }

        val messageId = JsonParamRules.long(p, "message_id", 0L) ?: return bad("message_id 非法")
        var anchorSeq = JsonParamRules.long(p, "message_seq", 0L) ?: return bad("message_seq 非法")
        if (anchorSeq < 0L) return bad("message_seq 非法")
        if (messageId !in 0L..Int.MAX_VALUE.toLong()) return bad("message_id 超出范围")
        if (anchorSeq == 0L && messageId != 0L) {
            val entry = MsgIdStore.byMessageId(messageId.toInt())
            if (entry == null) return bad("未知 message_id: $messageId")
            if (entry.chatType != contact.chatType || entry.peerUid != contact.peerUid) {
                return bad("message_id 与查询会话不一致")
            }
            if (!entry.seqConfirmed || entry.msgSeq <= 0L) {
                return Ob.failed(Ob.RC_NOT_READY, "翻页消息的序号尚未确认")
            }
            anchorSeq = entry.msgSeq
        }

        val result = if (anchorSeq <= 0L) {
            awaitKernel<ArrayList<MsgRecord>>(epoch) { promise ->
                svc.getLatestDbMsgs(contact, count, IMsgOperateCallback { code, msg, records ->
                    promise.resolve(KernelResult(code, msg ?: "", records))
                })
            }
        } else {
            awaitKernel<ArrayList<MsgRecord>>(epoch) { promise ->
                svc.getMsgsBySeqAndCount(
                    contact, anchorSeq, (count + 1).coerceAtMost(100), true, true,
                    IMsgOperateCallback { code, msg, records ->
                        promise.resolve(KernelResult(code, msg ?: "", records))
                    }
                )
            }
        }

        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
        kernelError(label, result)?.let { return it }
        val records = result?.value ?: ArrayList()
        // getMsgsBySeqAndCount(queryOrder=true) 会把锚点自己也算在返回里；
        // 过滤掉它，翻页才不会把已加载的最旧一条重复带回来。
        val older = if (anchorSeq > 0L) records.filter { it.msgSeq < anchorSeq } else records
        val sorted = older.sortedWith(compareBy<MsgRecord> { it.msgSeq }.thenBy { it.msgTime })
        val messages = JSONArray()
        for (rec in sorted.takeLast(count)) {
            // toMessageBody 会把回复引用的消息登记进 MsgIdStore；必须在写缓存前
            // 再确认当前仍是发起请求时的账号代际，不能把迟到回调写进新账号。
            if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
            val body = MsgCodec.toMessageBody(rec, epoch) ?: continue
            if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
            if (!group && body.optLong("user_id") == KernelGate.selfUin()) {
                body.put("target_id", userId)
            }
            messages.put(body)
        }
        fillHistoryImageUrls(messages, epoch)
        return Ob.ok(JSONObject().put("messages", messages))
    }

    /**
     * 历史消息里的图片有三种情况：带一个仍然有效的 originImageUrl、带一个已经过期的
     * originImageUrl、或者只有文件名。只看 url 是否为空不够——过期的 rkey 也会让
     * 浏览器显示“加载图片失败”。所以历史页的图片统一经 get_image 落地，换成本实例的
     * /media/<token> 地址；失败时保留原 url 作为兜底。
     */
    private fun fillHistoryImageUrls(messages: JSONArray, epoch: Long) {
        val budget = MediaUrlResolver.Budget(24)
        var resolved = 0
        for (i in 0 until messages.length()) {
            val body = messages.optJSONObject(i) ?: continue
            resolved += MediaUrlResolver.fillMessage(
                body,
                budget,
                expectedEpoch = epoch
            )
        }
        if (resolved > 0) PicoLog.d("history image urls filled: $resolved")
    }

    // ---------------- group notices / emoji ----------------

    private fun groupNotices(p: JSONObject, epoch: Long): JSONObject {
        val svc = KernelGate.groupService() ?: return Ob.notReady("_get_group_notice(groupService)")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady("_get_group_notice")
        val groupId = id(p, "group_id")
        if (groupId <= 0L) return bad("group_id 缺失或非法")

        val outcome = ExtraKernelStore.awaitBulletin(groupId, epoch) { fail ->
            try {
                svc.getGroupBulletin(groupId, IOperateCallback { code, msg ->
                    if (code != 0) fail(code, msg ?: "")
                })
            } catch (t: Throwable) {
                fail(-1, "getGroupBulletin 抛异常: " + (t.message ?: t.javaClass.simpleName))
            }
        }
        val result = when (outcome) {
            null -> return Ob.failed(Ob.RC_TIMEOUT, "getGroupBulletin 超时")
            is CoalescingWaiters.Outcome.Cancelled ->
                return Ob.sessionChanged("_get_group_notice")
            is CoalescingWaiters.Outcome.Failed ->
                return Ob.failed(
                    Ob.RC_KERNEL_ERROR,
                    "getGroupBulletin 失败(${outcome.code}): ${outcome.message}"
                )
            is CoalescingWaiters.Outcome.Success -> {
                if (!KernelGate.isEpochCurrent(epoch)) {
                    return Ob.sessionChanged("_get_group_notice")
                }
                outcome.value
            }
        }

        val feeds = JSONArray()
        for (feed in result.feedsRecords ?: ArrayList()) {
            val msg = feed.feedsMsg
            val text = StringBuilder()
            val images = JSONArray()
            for (part in msg?.feedsContents ?: ArrayList()) {
                if (!part.contentValue.isNullOrEmpty()) text.append(part.contentValue)
                if (!part.picId.isNullOrEmpty()) {
                    images.put(JSONObject().put("id", part.picId).put("url", part.picUrl ?: ""))
                }
            }
            val message = JSONObject()
                .put("text", text.toString())
                .put("images", images)
                .put("image", images)
            feeds.put(
                JSONObject()
                    .put("sender_id", UinUidStore.uin(feed.fromUid, epoch))
                    .put("sender_nick", "")
                    .put("publish_time", feed.createTime)
                    .put("time", feed.createTime)
                    .put("feed_id", feed.feedsId ?: "")
                    .put("notice_id", feed.feedsId ?: "")
                    .put("message", message)
            )
        }
        return Ob.ok(feeds)
    }

    // ---------------- group bulletin write ----------------

    private fun groupPskey(label: String, epoch: Long): String {
        return try {
            QunWeb.credentials("qun.qq.com", epoch).pskey
        } catch (t: Throwable) {
            throw IllegalStateException("$label: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    /** gocq 扩展 `_send_group_notice`；image 统一经 MediaFiles.resolve 解析并校验大小。 */
    private fun sendGroupNotice(p: JSONObject, epoch: Long): JSONObject {
        val label = "_send_group_notice"
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val svc = KernelGate.groupService() ?: return Ob.notReady("$label(groupService)")
        val groupId = id(p, "group_id")
        if (groupId <= 0L) return bad("group_id 缺失或非法")
        val content = str(p, "content").trim()
        if (content.isEmpty()) return bad("content 缺失或非法")
        val image = str(p, "image").trim()
        val pinned = when (val raw = p.opt("pinned")) {
            null -> 0
            is Boolean -> if (raw) 1 else 0
            else -> JsonParamRules.strictLong(raw)?.takeIf { it in 0L..1L }?.toInt()
                ?: return bad("pinned 必须是 0/1 或布尔值")
        }
        val pskey = try { groupPskey(label, epoch) } catch (t: Throwable) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, t.message ?: "$label: 拿不到 pskey")
        }
        if (pskey.isBlank()) return Ob.failed(Ob.RC_KERNEL_ERROR, "$label: 拿不到 qun.qq.com pskey")
        val req = GroupBulletinPublishReq().apply {
            text = content
            this.pinned = pinned
        }
        try {
            if (image.isNotEmpty()) {
                val file = MediaFiles.resolve(image, "bulletin_image")
                if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
                if (file.length() <= 0L || file.length() > MAX_LOCAL_UPLOAD_BYTES) {
                    return Ob.failed(Ob.RC_KERNEL_ERROR, "$label: 图片为空或超过 20MB")
                }
                val uploaded = awaitKernel<GroupBulletinPicInfo?>(epoch) { promise ->
                    svc.uploadGroupBulletinPic(groupId, pskey, file.absolutePath, IUploadGroupBulletinPicCallback { code, msg, pic ->
                        promise.resolve(KernelResult(code, msg ?: "", pic))
                    })
                }
                if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
                kernelError(label, uploaded)?.let { return it }
                req.picInfo = uploaded?.value ?: return Ob.failed(Ob.RC_KERNEL_ERROR, "$label: 图片上传没有返回 picInfo")
            }
            val result = awaitKernel<Unit>(epoch) { promise ->
                svc.publishGroupBulletin(groupId, pskey, req, IOperateCallback { code, msg ->
                    promise.resolve(KernelResult(code, msg ?: "", null))
                })
            }
            if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
            kernelError(label, result)?.let { return it }
            return Ob.ok()
        } catch (t: Throwable) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "$label: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    /** gocq 扩展 `_del_group_notice`：按 feedId 删除群公告。 */
    private fun deleteGroupNotice(p: JSONObject, epoch: Long): JSONObject {
        val label = "_del_group_notice"
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val svc = KernelGate.groupService() ?: return Ob.notReady("$label(groupService)")
        val groupId = id(p, "group_id")
        if (groupId <= 0L) return bad("group_id 缺失或非法")
        val noticeId = str(p, "notice_id").trim()
        if (noticeId.isEmpty()) return bad("notice_id 缺失或非法")
        val pskey = try { groupPskey(label, epoch) } catch (t: Throwable) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, t.message ?: "$label: 拿不到 pskey")
        }
        if (pskey.isBlank()) return Ob.failed(Ob.RC_KERNEL_ERROR, "$label: 拿不到 qun.qq.com pskey")
        val result = awaitKernel<Unit>(epoch) { promise ->
            svc.deleteGroupBulletin(groupId, pskey, noticeId, IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg ?: "", null))
            })
        }
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
        kernelError(label, result)?.let { return it }
        return Ob.ok()
    }

    private fun favEmoji(p: JSONObject, epoch: Long): JSONObject {
        val svc = KernelGate.msgService() ?: return Ob.notReady("fetch_custom_face(msgService)")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady("fetch_custom_face")
        val count = JsonParamRules.long(p, "count", 500L)?.coerceIn(1L, 1000L)?.toInt()
            ?: return bad("count 非法")
        val result = awaitKernel<ArrayList<CustomEmotionData>>(epoch) { promise ->
            svc.fetchFavEmojiList("", count, true, true, IFetchFavEmojiListCallback { code, msg, list ->
                promise.resolve(KernelResult(code, msg ?: "", list))
            })
        }
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("fetch_custom_face")
        kernelError("fetch_custom_face", result)?.let { return it }
        val urls = JSONArray()
        for (emoji in result?.value ?: ArrayList()) {
            val url = emoji.url
            if (!url.isNullOrEmpty()) urls.put(url)
        }
        return Ob.ok(urls)
    }

    /** NapCat 扩展：返回收藏表情的 resId/md5/emojiId 等可操作 ID。 */
    private fun favEmojiDetail(p: JSONObject, epoch: Long): JSONObject {
        val label = "fetch_custom_face_detail"
        val svc = KernelGate.msgService() ?: return Ob.notReady("$label(msgService)")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val count = JsonParamRules.long(p, "count", 500L)?.takeIf { it in 1L..1000L }?.toInt()
            ?: return bad("count 必须是 1..1000 的整数")
        val result = awaitKernel<ArrayList<CustomEmotionData>>(epoch) { promise ->
            svc.fetchFavEmojiList("", count, true, true, IFetchFavEmojiListCallback { code, msg, list ->
                promise.resolve(KernelResult(code, msg ?: "", list))
            })
        }
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
        kernelError(label, result)?.let { return it }
        val out = JSONArray()
        for (emoji in result?.value ?: ArrayList()) {
            out.put(
                JSONObject()
                    .put("emoji_id", emoji.emoId)
                    .put("res_id", emoji.resId ?: "")
                    .put("md5", emoji.md5 ?: "")
                    .put("desc", emoji.desc ?: "")
                    .put("url", emoji.url ?: "")
                    .put("path", emoji.emoPath ?: "")
                    .put("e_id", emoji.eId ?: "")
                    .put("ep_id", emoji.epId ?: "")
                    .put("mark_face", emoji.isMarkFace)
            )
        }
        return Ob.ok(out)
    }

    /** NapCat 扩展：file 统一经 MediaFiles.resolve（URL/base64/file/本地路径）解析。 */
    private fun addFavEmoji(p: JSONObject, epoch: Long): JSONObject {
        val label = "add_custom_face"
        val svc = KernelGate.msgService() ?: return Ob.notReady("$label(msgService)")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val spec = str(p, "file").trim()
        if (spec.isEmpty()) return bad("file 缺失或非法")
        // 标量参数必须先校验完，再触发 MediaFiles.resolve 的网络下载/落盘。
        val packageId = JsonParamRules.long(p, "package_id", 0L)
            ?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
            ?: return bad("package_id 非法")
        val declaredFileSize = if (p.has("file_size")) {
            JsonParamRules.strictLong(p.opt("file_size"))
                ?.takeIf { it in 1L..MAX_LOCAL_UPLOAD_BYTES }
                ?: return bad("file_size 非法")
        } else {
            null
        }
        val isMarkFace = JsonParamRules.bool(p, "is_mark_face", false)
            ?: return bad("is_mark_face 必须为布尔值")
        val isOrigin = JsonParamRules.bool(p, "is_origin", true)
            ?: return bad("is_origin 必须为布尔值")
        try {
            val file = MediaFiles.resolve(spec, "custom_face")
            if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
            if (file.length() <= 0L || file.length() > MAX_LOCAL_UPLOAD_BYTES) {
                return Ob.failed(Ob.RC_KERNEL_ERROR, "$label: 文件为空或超过 20MB")
            }
            val fileSize = declaredFileSize ?: file.length()
            val md5 = str(p, "md5").trim().ifEmpty {
                MediaFiles.md5File(file)
            }
            val req = AddFavEmojiReq().apply {
                emojiId = str(p, "emoji_id")
                this.packageId = packageId
                emojiPath = file.absolutePath
                fileName = str(p, "file_name").ifEmpty { file.name }
                this.fileSize = fileSize
                this.md5 = md5
                this.isMarkFace = isMarkFace
                this.isOrigin = isOrigin
            }
            if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
            val result = awaitKernel<Int>(epoch) { promise ->
                svc.addFavEmoji(req, IAddFavEmojiCallback { code, msg, emojiId ->
                    promise.resolve(KernelResult(code, msg ?: "", emojiId))
                })
            }
            if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
            kernelError(label, result)?.let { return it }
            return Ob.ok(JSONObject().put("emoji_id", result?.value ?: 0))
        } catch (t: Throwable) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "$label: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    /** NapCat 扩展：按 res_id/id/ids 删除收藏表情；不传 md5（md5 不能直接删除）。 */
    private fun deleteFavEmoji(p: JSONObject, epoch: Long): JSONObject {
        val label = "delete_custom_face"
        val svc = KernelGate.msgService() ?: return Ob.notReady("$label(msgService)")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val ids = parseDeleteFavEmojiIds(p)
            ?: return bad("res_id/id/ids 必须为非空字符串或字符串数组")
        if (ids.isEmpty()) return bad("res_id 或 ids 必填")
        val result = awaitKernel<Unit>(epoch) { promise ->
            svc.deleteFavEmoji(ArrayList(ids), IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg ?: "", null))
            })
        }
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
        kernelError(label, result)?.let { return it }
        return Ob.ok()
    }

    /**
     * 解析 delete_custom_face 的 `res_id` / `id` / `ids`。
     *
     * NapCat 的 schema 只允许字符串或字符串数组；数字、null、对象、空数组元素都要显式拒绝，
     * 不能把 1.5 之类的数字直接转成 "1.5" 传给内核，也不能在数组里静默跳过非法元素。
     * 返回 null 表示参数非法；全部合法但为空集由调用方报"必填"。
     */
    internal fun parseDeleteFavEmojiIds(p: JSONObject): LinkedHashSet<String>? {
        val ids = LinkedHashSet<String>()
        for (key in listOf("ids", "res_id", "id")) {
            if (!p.has(key)) continue
            when (val raw = p.opt(key)) {
                is String -> {
                    val value = raw.trim()
                    if (value.isEmpty()) return null
                    ids.add(value)
                }
                is JSONArray -> {
                    for (i in 0 until raw.length()) {
                        val value = raw.opt(i)
                        if (value !is String) return null
                        val trimmed = value.trim()
                        if (trimmed.isEmpty()) return null
                        ids.add(trimmed)
                    }
                }
                else -> return null
            }
        }
        return ids
    }

    private fun setFavEmojiDesc(p: JSONObject, epoch: Long): JSONObject {
        val label = "set_custom_face_desc"
        val svc = KernelGate.msgService() ?: return Ob.notReady("$label(msgService)")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val emojiId = JsonParamRules.strictLong(p.opt("emoji_id"))?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }
            ?: return bad("emoji_id 非法")
        val resId = str(p, "res_id").trim()
        val md5 = str(p, "md5").trim()
        if (!p.has("desc") || p.isNull("desc")) return bad("desc 缺失")
        val desc = p.opt("desc") as? String ?: return bad("desc 必须为字符串")
        if (resId.isEmpty() || md5.isEmpty()) return bad("res_id/md5 缺失或非法")
        val info = EmojiDescInfo().apply {
            this.emojiId = emojiId.toInt()
            this.resId = resId
            this.md5 = md5
            this.desc = desc
        }
        val result = awaitKernel<ArrayList<EmojiDescInfo>>(epoch) { promise ->
            svc.modifyFavEmojiDesc(arrayListOf(info), IModifyFavEmojiDescCallback { code, msg, list ->
                promise.resolve(KernelResult(code, msg ?: "", list))
            })
        }
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
        kernelError(label, result)?.let { return it }
        return Ob.ok(JSONObject().put("updated", result?.value?.size ?: 0))
    }

    // ---------------- account / friends / recent ----------------

    private fun setNickname(p: JSONObject, epoch: Long): JSONObject {
        val svc = KernelGate.profileService() ?: return Ob.notReady("set_nickname(profileService)")
        val nickname = p.opt("nickname") as? String ?: return bad("nickname 必须为字符串")
        if (nickname.isBlank()) return bad("nickname 不能为空")
        val result = awaitKernel<Unit>(epoch) { promise ->
            svc.setNickName(nickname, IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg ?: "", null))
            })
        }
        kernelError("set_nickname", result)?.let { return it }
        return Ob.ok()
    }

    private fun setSignature(p: JSONObject, epoch: Long): JSONObject {
        val svc = KernelGate.profileService() ?: return Ob.notReady("set_signature(profileService)")
        // 参数缺失不能等同于空字符串："" 是明确清空签名，缺失则是非法请求。
        if (!p.has("signature") || p.isNull("signature")) return bad("signature 缺失")
        val signature = p.opt("signature") as? String ?: return bad("signature 必须为字符串")
        val result = awaitKernel<Unit>(epoch) { promise ->
            svc.setLongNick(signature, IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg ?: "", null))
            })
        }
        kernelError("set_signature", result)?.let { return it }
        return Ob.ok()
    }

    private fun friendsWithCategory(p: JSONObject, epoch: Long): JSONObject {
        val refresh = JsonParamRules.bool(p, "no_cache", false) ?: return bad("no_cache 必须为布尔值")
        val friends = ContactStore.friends(refresh, epoch)
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("get_friends_with_category")
        val byUid = friends.associateBy { it.uid }
        val svc = KernelGate.buddyService()
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("get_friends_with_category")
        val categories = try {
            svc?.getBuddyListFromCache("", BuddyListReqType.KNOMAL)
        } catch (t: Throwable) {
            PicoLog.w("getBuddyListFromCache failed: ${t.message}")
            null
        } ?: ArrayList()

        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("get_friends_with_category")

        fun friendJson(friend: ContactStore.Friend): JSONObject = JSONObject()
            .put("user_id", friend.uin)
            .put("nickname", friend.nick)
            .put("remark", friend.remark)
            .put("longNick", "")

        if (categories.isEmpty()) {
            val list = JSONArray()
            for (f in friends) if (f.uin > 0L) list.put(friendJson(f))
            return Ob.ok(
                JSONArray().put(
                    JSONObject()
                        .put("categoryId", 0)
                        .put("categoryName", "我的好友")
                        .put("categorySortId", 0)
                        .put("buddyList", list)
                )
            )
        }

        val data = JSONArray()
        for (cat in categories) {
            val list = JSONArray()
            for (uid in cat.buddyUids ?: ArrayList()) {
                val f = byUid[uid] ?: continue
                if (f.uin > 0L) list.put(friendJson(f))
            }
            data.put(
                JSONObject()
                    .put("categoryId", cat.categoryId)
                    .put("categoryName", cat.categroyName ?: "")
                    .put("categorySortId", cat.categorySortId)
                    .put("buddyList", list)
            )
        }
        return Ob.ok(data)
    }

    private fun recentContacts(p: JSONObject, epoch: Long): JSONObject {
        val svc = KernelGate.recentContactService() ?: return Ob.notReady("get_recent_contact(recentContactService)")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady("get_recent_contact")
        val limit = JsonParamRules.long(p, "count", 100L)?.coerceIn(1L, 500L)?.toInt()
            ?: return bad("count 非法")
        val result = awaitKernel<CompleteRecentContactInfo>(epoch) { promise ->
            svc.getRecentContactListSnapShot(limit, IKernelRecentSnapShotCallback { code, msg, info ->
                promise.resolve(KernelResult(code, msg ?: "", info))
            })
        }
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("get_recent_contact")
        kernelError("get_recent_contact", result)?.let { return it }
        val info = result?.value ?: return Ob.failed(Ob.RC_KERNEL_ERROR, "getRecentContactListSnapShot 返回空")
        if (info.errCode != 0) return Ob.failed(Ob.RC_KERNEL_ERROR, "getRecentContactListSnapShot 失败: ${info.errMsg}")
        val list = (info.changedList ?: ArrayList()).sortedByDescending { it.msgTime }
        val data = JSONArray()
        for (c in list) {
            data.put(
                JSONObject()
                    .put("user_id", c.peerUin)
                    .put("peerUin", c.peerUin)
                    .put("peerUid", c.peerUid ?: "")
                    .put("peerName", c.peerName ?: "")
                    .put("msgTime", c.msgTime)
                    .put("time", c.msgTime)
                    .put("chatType", c.chatType)
                    .put("chat_type", c.chatType)
                    .put("unreadCnt", c.unreadCnt)
                    .put("msgSeq", c.msgSeq)
                    .put("msgId", c.msgId)
            )
        }
        return Ob.ok(data)
    }

    // ---------------- group management ----------------

    private fun groupBan(p: JSONObject, epoch: Long): JSONObject {
        val svc = KernelGate.groupService() ?: return Ob.notReady("set_group_ban(groupService)")
        val groupId = id(p, "group_id")
        val userId = id(p, "user_id")
        if (groupId <= 0L || userId <= 0L) return bad("group_id/user_id 缺失或非法")
        val durationPresent = p.has("duration")
        val duration = GroupBanRules.resolve(
            durationPresent,
            if (durationPresent) p.opt("duration") else null
        ) ?: return bad("duration 非法（应为 0..${Int.MAX_VALUE} 的整数秒；缺省为 1800）")
        val uid = uidForUser(userId, epoch)
        if (uid.isEmpty()) return Ob.failed(Ob.RC_NOT_READY, "拿不到 $userId 的 uid")
        val member = GroupMemberShutUpInfo()
        member.uid = uid
        // 内核 GroupMemberShutUpInfo.timeStamp 单位是秒时长，0 表示解除禁言。
        member.timeStamp = duration
        val members = ArrayList<GroupMemberShutUpInfo>()
        members.add(member)
        val result = awaitKernel<Unit>(epoch) { promise ->
            svc.setMemberShutUp(groupId, members, IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg ?: "", null))
            })
        }
        kernelError("set_group_ban", result)?.let { return it }
        return Ob.ok()
    }

    private fun groupCard(p: JSONObject, epoch: Long): JSONObject {
        val svc = KernelGate.groupService() ?: return Ob.notReady("set_group_card(groupService)")
        val groupId = id(p, "group_id")
        val userId = id(p, "user_id")
        val card = if (p.has("card")) p.opt("card") as? String ?: return bad("card 必须为字符串") else ""
        if (groupId <= 0L || userId <= 0L) return bad("group_id/user_id 缺失或非法")
        val uid = uidForUser(userId, epoch)
        if (uid.isEmpty()) return Ob.failed(Ob.RC_NOT_READY, "拿不到 $userId 的 uid")
        val result = awaitKernel<Unit>(epoch) { promise ->
            svc.modifyMemberCardName(groupId, uid, card, IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg ?: "", null))
            })
        }
        kernelError("set_group_card", result)?.let { return it }
        return Ob.ok()
    }

    private fun groupKick(p: JSONObject, epoch: Long): JSONObject {
        val svc = KernelGate.groupService() ?: return Ob.notReady("set_group_kick(groupService)")
        val groupId = id(p, "group_id")
        val userId = id(p, "user_id")
        if (groupId <= 0L || userId <= 0L) return bad("group_id/user_id 缺失或非法")
        val reject = JsonParamRules.bool(p, "reject_add_request", false)
            ?: return bad("reject_add_request 必须为布尔值或 true/false")
        val reason = if (p.has("reason")) p.opt("reason") as? String ?: return bad("reason 必须为字符串") else ""
        val uid = uidForUser(userId, epoch)
        if (uid.isEmpty()) return Ob.failed(Ob.RC_NOT_READY, "拿不到 $userId 的 uid")
        val members = ArrayList<String>()
        members.add(uid)
        val result = awaitKernel<ArrayList<KickMemberResult>>(epoch) { promise ->
            svc.kickMember(
                groupId, members, reject,
                reason,
                IKickMemberOperateCallback { code, msg, list ->
                    promise.resolve(KernelResult(code, msg ?: "", list))
                }
            )
        }
        kernelError("set_group_kick", result)?.let { return it }
        // 内核可能 code=0 但 list 里返回目标成员失败；不能把这种情况报成功。
        val memberResults = result?.value
        if (!memberResults.isNullOrEmpty()) {
            val target = memberResults.firstOrNull { it.uid == uid }
                ?: return Ob.failed(Ob.RC_KERNEL_ERROR, "set_group_kick: 内核未返回目标成员执行结果")
            if (target.result != 0) {
                return Ob.failed(
                    Ob.RC_KERNEL_ERROR,
                    "set_group_kick: 目标成员执行失败(result=${target.result})"
                )
            }
        }
        return Ob.ok()
    }

    private fun groupLeave(p: JSONObject, epoch: Long): JSONObject {
        val svc = KernelGate.groupService() ?: return Ob.notReady("set_group_leave(groupService)")
        val groupId = id(p, "group_id")
        if (groupId <= 0L) return bad("group_id 缺失或非法")
        val dismiss = JsonParamRules.bool(p, "is_dismiss", false)
            ?: return bad("is_dismiss 必须为布尔值或 true/false")
        if (dismiss) {
            return Ob.failed(Ob.RC_UNSUPPORTED, "set_group_leave: 当前版本不支持解散群(is_dismiss=true)")
        }
        val result = awaitKernel<Unit>(epoch) { promise ->
            svc.quitGroup(groupId, IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg ?: "", null))
            })
        }
        kernelError("set_group_leave", result)?.let { return it }
        return Ob.ok()
    }

    private fun groupName(p: JSONObject, epoch: Long): JSONObject {
        val svc = KernelGate.groupService() ?: return Ob.notReady("set_group_name(groupService)")
        val groupId = id(p, "group_id")
        val name = p.opt("group_name") as? String ?: return bad("group_name 必须为字符串")
        if (groupId <= 0L || name.isBlank()) return bad("group_id/group_name 缺失或非法")
        val result = awaitKernel<Unit>(epoch) { promise ->
            svc.modifyGroupName(groupId, name, false, IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg ?: "", null))
            })
        }
        kernelError("set_group_name", result)?.let { return it }
        return Ob.ok()
    }

    private fun react(p: JSONObject, epoch: Long, label: String): JSONObject {
        val svc = KernelGate.msgService() ?: return Ob.notReady("$label(msgService)")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
        val messageId = id(p, "message_id")
        if (messageId < 1L || messageId > Int.MAX_VALUE.toLong()) return bad("message_id 缺失或超出 int32 范围")
        val entry = MsgIdStore.byMessageId(messageId.toInt())
            ?: return Ob.failed(Ob.RC_BAD_PARAM, "未知 message_id: $messageId")
        // 自发消息刚发出时，msgSeq 可能是与更早消息撞号的占位值；等服务端确认后再回应，
        // 否则 setMsgEmojiLikes 会顺着占位 seq 回应到上一条真实消息。
        if (!entry.seqConfirmed || entry.msgSeq <= 0L) {
            return Ob.failed(Ob.RC_NOT_READY, "消息序号尚未由服务端确认，暂不能回应")
        }
        if (p.has("group_id")) {
            val suppliedGroup = id(p, "group_id")
            if (suppliedGroup <= 0L) return bad("group_id 非法")
            if (entry.chatType != CHAT_GROUP || entry.peerUid != suppliedGroup.toString()) {
                return bad("group_id 与消息所属会话不一致")
            }
        }
        if (label == "set_group_reaction" && entry.chatType != CHAT_GROUP) {
            return bad("set_group_reaction 只能用于群消息")
        }
        val emojiId = str(p, "emoji_id").ifEmpty { str(p, "code") }
        if (emojiId.isBlank()) return bad("emoji_id 缺失或非法")
        val emojiType = JsonParamRules.long(p, "emoji_type", 1L) ?: return bad("emoji_type 非法")
        val set = JsonParamRules.bool(p, "set", true) ?: return bad("set 必须为布尔值或 true/false")
        val setOrCancel = JsonParamRules.bool(p, "is_add", set) ?: return bad("is_add 必须为布尔值或 true/false")
        if (p.has("set") && set != setOrCancel) return bad("is_add 和 set 不一致")
        val result = awaitKernel<Unit>(epoch) { promise ->
            svc.setMsgEmojiLikes(
                Contact(entry.chatType, entry.peerUid, ""),
                entry.msgSeq,
                emojiId,
                emojiType,
                setOrCancel,
                ISetMsgEmojiLikesCallback { code, msg ->
                    promise.resolve(KernelResult(code, msg ?: "", null))
                }
            )
        }
        kernelError(label, result)?.let { return it }
        return Ob.ok()
    }

    // ---------------- Web cookies / group files ----------------

    /** 缺省或显式空串都用 qun.qq.com；显式 null 或非字符串非法。 */
    internal fun parseCookieDomain(p: JSONObject): String? {
        if (!p.has("domain")) return "qun.qq.com"
        val raw = p.opt("domain")
        if (raw !is String) return null
        return raw.trim().lowercase(Locale.ROOT).ifEmpty { "qun.qq.com" }
    }

    /** 常见扩展 `get_cookies`：返回一个 QQ Web 域名的 cookies 与 bkn。 */
    private fun getCookies(p: JSONObject, epoch: Long): JSONObject {
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady("get_cookies")
        val domain = parseCookieDomain(p) ?: return bad("domain 必须为字符串")
        if (!QunWeb.isAllowedDomain(domain)) {
            return bad("domain 必须是 qq.com 或其子域名")
        }
        return try {
            val credentials = QunWeb.credentials(domain, epoch)
            if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged("get_cookies")
            Ob.ok(JSONObject().put("cookies", credentials.cookies).put("bkn", credentials.bkn))
        } catch (t: Throwable) {
            Ob.failed(Ob.RC_KERNEL_ERROR, "get_cookies: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    private fun groupRootFiles(p: JSONObject, epoch: Long): JSONObject =
        groupFilesWeb(p, epoch, root = true)

    private fun groupFolderFiles(p: JSONObject, epoch: Long): JSONObject =
        groupFilesWeb(p, epoch, root = false)

    private fun searchGroupFiles(p: JSONObject, epoch: Long): JSONObject {
        val label = "search_group_files"
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val groupId = id(p, "group_id")
        if (groupId <= 0L) return bad("group_id 缺失或非法")
        val keyword = str(p, "keyword").trim().ifEmpty { str(p, "key_word").trim() }
        if (keyword.isEmpty()) return bad("keyword 缺失或非法")
        val count = JsonParamRules.long(p, "count", 10L)?.takeIf { it in 1L..100L }?.toInt()
            ?: return bad("count 必须是 1..100 的整数")
        return try {
            val result = QunWeb.searchGroupFiles(groupId, keyword, count, epoch)
            if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
            Ob.ok(result)
        } catch (t: Throwable) {
            Ob.failed(Ob.RC_KERNEL_ERROR, "$label: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    /**
     * `get_group_root_files` / `get_group_files_by_folder` 的 Web 实现。
     *
     * watch 的 getGroupFileList 内核命令被产品权限拒绝，但 pan.qun.qq.com 的
     * Web CGI 用 cookies/bkn 可以正常返回列表（实机验证）。
     */
    private fun groupFilesWeb(p: JSONObject, epoch: Long, root: Boolean): JSONObject {
        val label = if (root) "get_group_root_files" else "get_group_files_by_folder"
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val groupId = id(p, "group_id")
        if (groupId <= 0L) return bad("group_id 缺失或非法")
        val folderId = if (root) "/" else str(p, "folder_id").trim()
        if (!root && folderId.isEmpty()) return bad("folder_id 缺失或非法")
        val start = JsonParamRules.long(p, "start_index", 0L)
            ?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
            ?: return bad("start_index 非法")
        val count = JsonParamRules.long(p, "count", 50L)?.takeIf { it in 1L..100L }?.toInt()
            ?: return bad("count 必须是 1..100 的整数")
        return try {
            val result = QunWeb.groupFiles(groupId, folderId, start, count, epoch)
            if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
            Ob.ok(result)
        } catch (t: Throwable) {
            Ob.failed(Ob.RC_KERNEL_ERROR, "$label: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    /**
     * go-cqhttp / Stapxs 的 `get_essence_msg_list`。
     *
     * fetchGroupEssenceList 的 pskey 不是 cookies，而是 qun.qq.com 的 domain pskey；
     * 实机空列表返回 code=0。这里按 NapCat 的响应字段名做映射。
     */
    private fun groupEssence(p: JSONObject, epoch: Long): JSONObject {
        val label = "get_essence_msg_list"
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val svc = KernelGate.groupService() ?: return Ob.notReady("$label(groupService)")
        val groupId = id(p, "group_id")
        if (groupId <= 0L) return bad("group_id 缺失或非法")
        val count = JsonParamRules.long(p, "count", 50L)?.takeIf { it in 1L..300L }?.toInt()
            ?: return bad("count 必须是 1..300 的整数")
        val pskey = try {
            QunWeb.credentials("qun.qq.com", epoch).pskey
        } catch (t: Throwable) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "$label: " + (t.message ?: t.javaClass.simpleName))
        }
        if (pskey.isBlank()) return Ob.failed(Ob.RC_KERNEL_ERROR, "$label: 拿不到 qun.qq.com pskey")
        val req = FetchGroupEssenceListReq()
        req.groupCode = groupId
        req.pageStart = 0
        req.pageLimit = count
        val result = awaitKernel<FetchGroupEssenceListRsp>(epoch) { promise ->
            svc.fetchGroupEssenceList(req, pskey, IFetchGroupEssenceListCallback { code, msg, rsp ->
                promise.resolve(KernelResult(code, msg ?: "", rsp))
            })
        }
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
        kernelError(label, result)?.let { return it }
        val rsp = result?.value ?: return Ob.failed(Ob.RC_KERNEL_ERROR, "$label: 内核没有返回数据")
        return Ob.ok(buildEssenceList(rsp, groupId))
    }

    /** 把内核的精华消息结构映射成 go-cqhttp/NapCat 字段；独立出来便于锁定纯逻辑单测。 */
    internal fun buildEssenceList(
        rsp: FetchGroupEssenceListRsp,
        groupId: Long,
        messageIdBySeq: (Int) -> Int = { seq ->
            MsgIdStore.bySeq(CHAT_GROUP, groupId.toString(), seq.toUInt().toLong())?.messageId ?: 0
        }
    ): JSONArray {
        val out = JSONArray()
        for (m in rsp.msgList ?: ArrayList()) {
            val content = JSONArray()
            for (part in m.msgContent ?: ArrayList()) {
                when {
                    part.faceIndex > 0 -> content.put(
                        JSONObject().put("type", "face").put(
                            "data",
                            JSONObject().put("id", part.faceIndex.toString())
                        )
                    )
                    !part.text.isNullOrEmpty() -> content.put(
                        JSONObject().put("type", "text").put("data", JSONObject().put("text", part.text))
                    )
                    !part.imageUrl.isNullOrEmpty() -> content.put(
                        JSONObject().put("type", "image").put(
                            "data",
                            JSONObject().put("file", "").put("url", part.imageUrl)
                        )
                    )
                    !part.fileId.isNullOrEmpty() -> content.put(
                        JSONObject().put("type", "file").put(
                            "data",
                            JSONObject().put("file", part.fileId).put("name", part.fileName ?: "")
                        )
                    )
                    !part.faceText.isNullOrEmpty() -> content.put(
                        JSONObject().put("type", "text").put(
                            "data",
                            JSONObject().put("text", part.faceText)
                        )
                    )
                    !part.shareUrl.isNullOrEmpty() -> content.put(
                        JSONObject().put("type", "text").put(
                            "data",
                            JSONObject().put("text", listOf(part.shareTitle, part.shareSummary, part.shareUrl)
                                .filterNotNull().filter { it.isNotBlank() }.joinToString(" "))
                        )
                    )
                }
            }
            val messageId = messageIdBySeq(m.msgSeq)
            out.put(
                JSONObject()
                    .put("msg_seq", m.msgSeq)
                    .put("msg_random", m.msgRandom)
                    .put("sender_id", m.senderUin)
                    .put("sender_nick", m.senderNick ?: "")
                    .put("sender_time", m.senderTime)
                    .put("operator_id", m.addDigestUin)
                    .put("operator_nick", m.addDigestNick ?: "")
                    .put("operator_time", m.addDigestTime)
                    .put("message_id", messageId)
                    .put("content", content)
            )
        }
        return out
    }

    /** gocq 标准 `get_group_honor_info` 的 Web 实现（kernel 版本在 watch 上被 -10122 拒绝）。 */
    private fun groupHonorInfo(p: JSONObject, epoch: Long): JSONObject {
        val label = "get_group_honor_info"
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val groupId = id(p, "group_id")
        if (groupId <= 0L) return bad("group_id 缺失或非法")
        val type = if (!p.has("type") || p.isNull("type")) {
            "all"
        } else {
            (p.opt("type") as? String)?.trim()?.lowercase(Locale.ROOT)?.ifEmpty { "all" }
                ?: return bad("type 必须为字符串")
        }
        if (type !in setOf("all", "talkative", "performer", "legend", "emotion", "strong_newbie")) {
            return bad("type 非法")
        }
        return try {
            val result = QunWeb.groupHonorInfo(groupId, type, epoch)
            if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
            Ob.ok(result)
        } catch (t: Throwable) {
            Ob.failed(Ob.RC_KERNEL_ERROR, "$label: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    /**
     * gocq/NapCat 标准 `get_group_system_msg`。
     *
     * watch 的 fetchGroupNotify 只给 IOperateCallback，结果靠 listener 推送；
     * getSingleScreenNotifiesV2 则有带 ArrayList<GroupNotifyMsg> 的直接回调，
     * 等价拿到同一批 GroupNotifyMsg，且不用另建监听缓存。
     */
    private fun groupSystemMsg(p: JSONObject, epoch: Long): JSONObject {
        val label = "get_group_system_msg"
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val svc = KernelGate.groupService() ?: return Ob.notReady("$label(groupService)")
        val count = JsonParamRules.long(p, "count", 50L)?.takeIf { it in 1L..100L }?.toInt()
            ?: return bad("count 必须是 1..100 的整数")
        val result = awaitKernel<ArrayList<GroupNotifyMsg>>(epoch) { promise ->
            svc.getSingleScreenNotifiesV2(
                false,
                0L,
                count,
                0,
                IGetGroupSingleScreenNotifiesCallback { _, _, _, messages, _ ->
                    promise.resolve(KernelResult(0, "", messages))
                }
            )
        }
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
        kernelError(label, result)?.let { return it }
        val messages = result?.value ?: ArrayList()
        val out = buildGroupSystemMsg(messages, epoch) ?: return Ob.sessionChanged(label)
        return Ob.ok(out)
    }

    /**
     * 映射 `get_group_system_msg` 的通知列表。
     *
     * 手表 QQ 9.0.7 的 `NotificationSummaryUtils` 字节码确认：
     *  - `INVITEDBYMEMBER`：`user2` 是邀请人，`user1` 是被邀请人（Bot 自己）；
     *  - `INVITEDNEEDADMINISTRATORPASS`：`user1` 是被邀请入群者/申请人，`user2` 是邀请人，
     *    按 go-cqhttp/NapCat 语义归入 `join_requests`；
     *  - `REQUESTJOINNEEDADMINISTRATORPASS`：`user1` 是申请人。
     * 先按类型过滤再查 UID：无关通知不应触发 getUinByUid IPC；每次 IPC 后都检查 epoch。
     */
    internal fun buildGroupSystemMsg(
        messages: List<GroupNotifyMsg>,
        epoch: Long,
        resolveUin: (String, Long) -> Long = { uid, e -> UinUidStore.uin(uid, e) },
        stillValid: () -> Boolean = { KernelGate.isEpochCurrent(epoch) }
    ): JSONObject? {
        val invited = JSONArray()
        val joins = JSONArray()
        for (m in messages) {
            if (!stillValid()) return null
            val target = when (m.type) {
                GroupNotifyMsgType.INVITEDBYMEMBER -> 0
                GroupNotifyMsgType.INVITEDNEEDADMINISTRATORPASS,
                GroupNotifyMsgType.REQUESTJOINNEEDADMINISTRATORPASS -> 1
                else -> continue
            }
            val requester = m.user1
            val invitor = m.user2
            val actionUser = m.actionUser
            fun uin(user: GroupNotifyUser?): Long {
                val uid = user?.uid
                if (uid.isNullOrEmpty()) return 0L
                return resolveUin(uid, epoch)
            }
            val requesterUin = uin(requester)
            if (!stillValid()) return null
            val invitorUin = uin(invitor)
            if (!stillValid()) return null
            val actorUin = uin(actionUser)
            if (!stillValid()) return null
            val status = m.status
            val checked = status != null &&
                status != GroupNotifyMsgStatus.KUNHANDLE &&
                status != GroupNotifyMsgStatus.KINIT
            val common = JSONObject()
                .put("request_id", m.seq)
                .put("invitor_uin", invitorUin)
                .put("invitor_nick", invitor?.nickName ?: "")
                .put("requester_uin", requesterUin)
                .put("group_id", m.group?.groupCode ?: 0L)
                .put("message", m.postscript ?: "")
                .put("group_name", m.group?.groupName ?: "")
                .put("checked", checked)
                .put("actor", actorUin)
                .put("requester_nick", requester?.nickName ?: "")
            if (target == 0) invited.put(common) else joins.put(common)
        }
        return JSONObject()
            .put("invited_requests", invited)
            .put("InvitedRequest", invited)
            .put("join_requests", joins)
    }

    // ---------------- whole group ban ----------------

    /** OneBot 11 `set_group_whole_ban`，对应 watch 内核的 setGroupShutUp（实测可用）。 */
    private fun groupWholeBan(p: JSONObject, epoch: Long): JSONObject {
        val label = "set_group_whole_ban"
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val svc = KernelGate.groupService() ?: return Ob.notReady("$label(groupService)")
        val groupId = id(p, "group_id")
        if (groupId <= 0L) return bad("group_id 缺失或非法")
        val enable = JsonParamRules.bool(p, "enable", true) ?: return bad("enable 必须是布尔值")
        val result = awaitKernel<Unit>(epoch) { promise ->
            svc.setGroupShutUp(groupId, enable, IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg ?: "", null))
            })
        }
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.sessionChanged(label)
        kernelError(label, result)?.let { return it }
        return Ob.ok()
    }

}
