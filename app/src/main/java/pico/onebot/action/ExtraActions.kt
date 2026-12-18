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
import pico.onebot.msg.MsgCodec
import pico.onebot.msg.MsgIdStore
import pico.onebot.proto.Ob

/**
 * watch QQ 9.0.7 上已确认可用、但当前版本尚未暴露的一组 OneBot action。
 *
 * 这里只实现手表 QQ 9.0.7 内核确实提供对应能力的接口；QZone、Cookie、
 * 群专属头衔和文件上传等没有直接内核入口的能力不在这里伪造。
 */
object ExtraActions {

    private const val CHAT_PRIVATE = 1
    private const val CHAT_GROUP = 2

    fun register() {
        ActionRouter.register("get_group_msg_history") { p -> history(p, true) }
        ActionRouter.register("get_friend_msg_history") { p -> history(p, false) }

        ActionRouter.register("_get_group_notice") { p -> groupNotices(p) }
        ActionRouter.register("fetch_custom_face") { p -> favEmoji(p) }

        ActionRouter.register("set_group_ban") { p -> groupBan(p) }
        ActionRouter.register("set_group_card") { p -> groupCard(p) }
        ActionRouter.register("set_group_kick") { p -> groupKick(p) }
        ActionRouter.register("set_group_leave") { p -> groupLeave(p) }
        ActionRouter.register("set_group_name") { p -> groupName(p) }
        ActionRouter.register("set_group_reaction") { p -> react(p, "set_group_reaction") }
        ActionRouter.register("set_msg_emoji_like") { p -> react(p, "set_msg_emoji_like") }

        ActionRouter.register("set_nickname") { p -> setNickname(p) }
        ActionRouter.register("set_signature") { p -> setSignature(p) }

        ActionRouter.register("get_friends_with_category") { p -> friendsWithCategory(p) }
        ActionRouter.register("get_recent_contact") { p -> recentContacts(p) }
    }

    // ---------------- helpers ----------------

    private data class KernelResult<T>(val code: Int, val message: String, val value: T?)

    private fun <T> awaitKernel(call: (Promise<KernelResult<T>>) -> Unit): KernelResult<T>? {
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

    private fun num(p: JSONObject, key: String, defaultValue: Long = 0L): Long {
        if (!p.has(key) || p.isNull(key)) return defaultValue
        // 不能回退到 optLong：它会把 100.7 截成 100，进而把群管理/回应发到错误目标。
        return JsonParamRules.strictLong(p.opt(key)) ?: defaultValue
    }

    private fun groupContact(groupCode: Long): Contact = Contact(CHAT_GROUP, groupCode.toString(), "")

    private fun friendContact(userId: Long): Contact? {
        if (userId <= 0L) return null
        val uid = UinUidStore.uid(userId)
        if (uid.isEmpty()) return null
        return Contact(CHAT_PRIVATE, uid, "")
    }

    private fun uidForUser(userId: Long): String {
        if (userId <= 0L) return ""
        if (userId == KernelGate.selfUin()) return KernelGate.selfUid()
        return UinUidStore.uid(userId)
    }

    // ---------------- history ----------------

    private fun history(p: JSONObject, group: Boolean): JSONObject {
        val label = if (group) "get_group_msg_history" else "get_friend_msg_history"
        if (!KernelGate.ready) return Ob.notReady(label)
        val epoch = KernelGate.currentEpoch()
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val svc = KernelGate.msgService() ?: return Ob.notReady("$label(msgService)")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady(label)
        val count = num(p, "count", 20L).coerceIn(1L, 100L).toInt()

        val groupId = num(p, "group_id", 0L)
        val userId = num(p, "user_id", 0L)
        val contact: Contact
        var peerUin = 0L
        if (group) {
            if (groupId <= 0L) return bad("group_id 缺失或非法")
            contact = groupContact(groupId)
        } else {
            if (userId <= 0L) return bad("user_id 缺失或非法")
            contact = friendContact(userId) ?: return Ob.failed(
                Ob.RC_NOT_READY,
                "拿不到 $userId 的 uid（需要先有一次交互或好友列表同步）"
            )
        }
        if (!group) peerUin = userId

        val messageId = num(p, "message_id", 0L)
        var anchorSeq = num(p, "message_seq", 0L)
        if (anchorSeq <= 0L && messageId != 0L) {
            if (messageId !in 1L..Int.MAX_VALUE.toLong()) return bad("message_id 超出范围")
            val entry = MsgIdStore.byMessageId(messageId.toInt())
            if (entry == null) return bad("未知 message_id: $messageId")
            anchorSeq = entry.msgSeq
        }

        val result = if (anchorSeq <= 0L) {
            awaitKernel<ArrayList<MsgRecord>> { promise ->
                svc.getLatestDbMsgs(contact, count, IMsgOperateCallback { code, msg, records ->
                    promise.resolve(KernelResult(code, msg, records))
                })
            }
        } else {
            awaitKernel<ArrayList<MsgRecord>> { promise ->
                svc.getMsgsBySeqAndCount(
                    contact, anchorSeq, (count + 1).coerceAtMost(100), true, true,
                    IMsgOperateCallback { code, msg, records ->
                        promise.resolve(KernelResult(code, msg, records))
                    }
                )
            }
        }

        if (!KernelGate.isEpochCurrent(epoch)) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "$label: 会话已切换，旧历史结果已丢弃")
        }
        kernelError(label, result)?.let { return it }
        val records = result?.value ?: ArrayList()
        // getMsgsBySeqAndCount(queryOrder=true) 会把锚点自己也算在返回里；
        // 过滤掉它，翻页才不会把已加载的最旧一条重复带回来。
        val older = if (anchorSeq > 0L) records.filter { it.msgSeq < anchorSeq } else records
        val sorted = older.sortedWith(compareBy<MsgRecord> { it.msgSeq }.thenBy { it.msgTime })
        val messages = JSONArray()
        for (rec in sorted) {
            // toMessageBody 会把回复引用的消息登记进 MsgIdStore；必须在写缓存前
            // 再确认当前仍是发起请求时的账号代际，不能把迟到回调写进新账号。
            if (!KernelGate.isEpochCurrent(epoch)) {
                return Ob.failed(Ob.RC_KERNEL_ERROR, "$label: 会话已切换，旧历史结果已丢弃")
            }
            val body = MsgCodec.toMessageBody(rec, epoch) ?: continue
            if (!KernelGate.isEpochCurrent(epoch)) {
                return Ob.failed(Ob.RC_KERNEL_ERROR, "$label: 会话已切换，旧历史结果已丢弃")
            }
            if (!group && peerUin > 0L) {
                // user_id 始终是发送者（与实时事件、get_msg 一致）；会话对端由
                // MsgCodec 为私聊消息统一补的 peer_id 标识。只有自发消息额外写
                // target_id，和 message_sent 事件的语义保持一致。
                if (body.optLong("user_id", 0L) == KernelGate.selfUin() && KernelGate.selfUin() > 0L) {
                    body.put("target_id", peerUin)
                }
            }
            messages.put(body)
        }
        fillHistoryImageUrls(messages, epoch)
        if (!KernelGate.isEpochCurrent(epoch)) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "$label: 会话已切换，旧历史结果已丢弃")
        }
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
                stillValid = { KernelGate.isEpochCurrent(epoch) }
            )
        }
        if (resolved > 0) PicoLog.d("history image urls filled: $resolved")
    }

    // ---------------- group notices / emoji ----------------

    private fun groupNotices(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return Ob.notReady("_get_group_notice")
        val epoch = KernelGate.currentEpoch()
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady("_get_group_notice")
        val svc = KernelGate.groupService() ?: return Ob.notReady("_get_group_notice(groupService)")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady("_get_group_notice")
        val groupId = num(p, "group_id", 0L)
        if (groupId <= 0L) return bad("group_id 缺失或非法")

        val outcome = ExtraKernelStore.awaitBulletin(groupId, epoch) { fail ->
            try {
                svc.getGroupBulletin(groupId, IOperateCallback { code, msg ->
                    if (code != 0) fail(code, msg)
                })
            } catch (t: Throwable) {
                fail(-1, "getGroupBulletin 抛异常: " + (t.message ?: t.javaClass.simpleName))
            }
        }
        val result = when (outcome) {
            null -> return Ob.failed(Ob.RC_TIMEOUT, "getGroupBulletin 超时")
            is CoalescingWaiters.Outcome.Cancelled ->
                return Ob.failed(Ob.RC_KERNEL_ERROR, "getGroupBulletin: 会话已切换，旧结果已丢弃")
            is CoalescingWaiters.Outcome.Failed ->
                return Ob.failed(
                    Ob.RC_KERNEL_ERROR,
                    "getGroupBulletin 失败(${outcome.code}): ${outcome.message}"
                )
            is CoalescingWaiters.Outcome.Success -> {
                if (!KernelGate.isEpochCurrent(epoch)) {
                    return Ob.failed(Ob.RC_KERNEL_ERROR, "getGroupBulletin: 会话已切换，旧结果已丢弃")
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
                    .put("sender_id", UinUidStore.uin(feed.fromUid ?: ""))
                    .put("sender_nick", "")
                    .put("publish_time", feed.createTime)
                    .put("time", feed.createTime)
                    .put("feed_id", feed.feedsId ?: "")
                    .put("message", message)
            )
        }
        return Ob.ok(feeds)
    }

    private fun favEmoji(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return Ob.notReady("fetch_custom_face")
        val epoch = KernelGate.currentEpoch()
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady("fetch_custom_face")
        val svc = KernelGate.msgService() ?: return Ob.notReady("fetch_custom_face(msgService)")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady("fetch_custom_face")
        val count = num(p, "count", 500L).coerceIn(1L, 1000L).toInt()
        val result = awaitKernel<ArrayList<CustomEmotionData>> { promise ->
            svc.fetchFavEmojiList("", count, true, true, IFetchFavEmojiListCallback { code, msg, list ->
                promise.resolve(KernelResult(code, msg, list))
            })
        }
        if (!KernelGate.isEpochCurrent(epoch)) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "fetch_custom_face: 会话已切换，旧结果已丢弃")
        }
        kernelError("fetch_custom_face", result)?.let { return it }
        val urls = JSONArray()
        for (emoji in result?.value ?: ArrayList()) {
            val url = emoji.url
            if (!url.isNullOrEmpty()) urls.put(url)
        }
        return Ob.ok(urls)
    }

    // ---------------- account / friends / recent ----------------

    private fun setNickname(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return Ob.notReady("set_nickname")
        val svc = KernelGate.profileService() ?: return Ob.notReady("set_nickname(profileService)")
        val nickname = str(p, "nickname")
        if (nickname.isBlank()) return bad("nickname 不能为空")
        val result = awaitKernel<Unit> { promise ->
            svc.setNickName(nickname, IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg, null))
            })
        }
        kernelError("set_nickname", result)?.let { return it }
        return Ob.ok()
    }

    private fun setSignature(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return Ob.notReady("set_signature")
        val svc = KernelGate.profileService() ?: return Ob.notReady("set_signature(profileService)")
        // 参数缺失不能等同于空字符串："" 是明确清空签名，缺失则是非法请求。
        if (!p.has("signature") || p.isNull("signature")) return bad("signature 缺失")
        val signature = p.optString("signature", "")
        val result = awaitKernel<Unit> { promise ->
            svc.setLongNick(signature, IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg, null))
            })
        }
        kernelError("set_signature", result)?.let { return it }
        return Ob.ok()
    }

    private fun friendsWithCategory(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return Ob.notReady("get_friends_with_category")
        val friends = ContactStore.friends(p.optBoolean("no_cache", false))
        val byUid = friends.associateBy { it.uid }
        val svc = KernelGate.buddyService()
        val categories = try {
            svc?.getBuddyListFromCache("", BuddyListReqType.KNOMAL)
        } catch (t: Throwable) {
            PicoLog.w("getBuddyListFromCache failed: ${t.message}")
            null
        } ?: ArrayList()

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

    private fun recentContacts(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return Ob.notReady("get_recent_contact")
        val epoch = KernelGate.currentEpoch()
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady("get_recent_contact")
        val svc = KernelGate.recentContactService() ?: return Ob.notReady("get_recent_contact(recentContactService)")
        if (!KernelGate.isEpochCurrent(epoch)) return Ob.notReady("get_recent_contact")
        val limit = num(p, "count", 100L).coerceIn(1L, 500L).toInt()
        val result = awaitKernel<CompleteRecentContactInfo> { promise ->
            svc.getRecentContactListSnapShot(limit, IKernelRecentSnapShotCallback { code, msg, info ->
                promise.resolve(KernelResult(code, msg, info))
            })
        }
        if (!KernelGate.isEpochCurrent(epoch)) {
            return Ob.failed(Ob.RC_KERNEL_ERROR, "get_recent_contact: 会话已切换，旧结果已丢弃")
        }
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

    private fun groupBan(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return Ob.notReady("set_group_ban")
        val svc = KernelGate.groupService() ?: return Ob.notReady("set_group_ban(groupService)")
        val groupId = num(p, "group_id", 0L)
        val userId = num(p, "user_id", 0L)
        if (groupId <= 0L || userId <= 0L) return bad("group_id/user_id 缺失或非法")
        val durationPresent = p.has("duration")
        val duration = GroupBanRules.resolve(
            durationPresent,
            if (durationPresent) p.opt("duration") else null
        ) ?: return bad("duration 非法（应为 0..${Int.MAX_VALUE} 的整数秒；缺省为 1800）")
        val uid = uidForUser(userId)
        if (uid.isEmpty()) return Ob.failed(Ob.RC_NOT_READY, "拿不到 $userId 的 uid")
        val member = GroupMemberShutUpInfo()
        member.uid = uid
        // 内核 GroupMemberShutUpInfo.timeStamp 单位是秒时长，0 表示解除禁言。
        member.timeStamp = duration
        val members = ArrayList<GroupMemberShutUpInfo>()
        members.add(member)
        val result = awaitKernel<Unit> { promise ->
            svc.setMemberShutUp(groupId, members, IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg, null))
            })
        }
        kernelError("set_group_ban", result)?.let { return it }
        return Ob.ok()
    }

    private fun groupCard(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return Ob.notReady("set_group_card")
        val svc = KernelGate.groupService() ?: return Ob.notReady("set_group_card(groupService)")
        val groupId = num(p, "group_id", 0L)
        val userId = num(p, "user_id", 0L)
        val card = str(p, "card")
        if (groupId <= 0L || userId <= 0L) return bad("group_id/user_id 缺失或非法")
        val uid = uidForUser(userId)
        if (uid.isEmpty()) return Ob.failed(Ob.RC_NOT_READY, "拿不到 $userId 的 uid")
        val result = awaitKernel<Unit> { promise ->
            svc.modifyMemberCardName(groupId, uid, card, IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg, null))
            })
        }
        kernelError("set_group_card", result)?.let { return it }
        return Ob.ok()
    }

    private fun groupKick(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return Ob.notReady("set_group_kick")
        val svc = KernelGate.groupService() ?: return Ob.notReady("set_group_kick(groupService)")
        val groupId = num(p, "group_id", 0L)
        val userId = num(p, "user_id", 0L)
        if (groupId <= 0L || userId <= 0L) return bad("group_id/user_id 缺失或非法")
        val uid = uidForUser(userId)
        if (uid.isEmpty()) return Ob.failed(Ob.RC_NOT_READY, "拿不到 $userId 的 uid")
        val reject = if (p.has("reject_add_request") && !p.isNull("reject_add_request")) {
            JsonParamRules.strictBool(p.opt("reject_add_request"))
                ?: return bad("reject_add_request 必须为布尔值或 true/false")
        } else {
            false
        }
        val members = ArrayList<String>()
        members.add(uid)
        val result = awaitKernel<ArrayList<KickMemberResult>> { promise ->
            svc.kickMember(
                groupId, members, reject,
                str(p, "reason"),
                IKickMemberOperateCallback { code, msg, list ->
                    promise.resolve(KernelResult(code, msg, list))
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

    private fun groupLeave(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return Ob.notReady("set_group_leave")
        val svc = KernelGate.groupService() ?: return Ob.notReady("set_group_leave(groupService)")
        val groupId = num(p, "group_id", 0L)
        if (groupId <= 0L) return bad("group_id 缺失或非法")
        val dismiss = if (p.has("is_dismiss") && !p.isNull("is_dismiss")) {
            JsonParamRules.strictBool(p.opt("is_dismiss"))
                ?: return bad("is_dismiss 必须为布尔值或 true/false")
        } else {
            false
        }
        if (dismiss) {
            return Ob.failed(Ob.RC_UNSUPPORTED, "set_group_leave: 当前版本不支持解散群(is_dismiss=true)")
        }
        val result = awaitKernel<Unit> { promise ->
            svc.quitGroup(groupId, IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg, null))
            })
        }
        kernelError("set_group_leave", result)?.let { return it }
        return Ob.ok()
    }

    private fun groupName(p: JSONObject): JSONObject {
        if (!KernelGate.ready) return Ob.notReady("set_group_name")
        val svc = KernelGate.groupService() ?: return Ob.notReady("set_group_name(groupService)")
        val groupId = num(p, "group_id", 0L)
        val name = str(p, "group_name")
        if (groupId <= 0L || name.isBlank()) return bad("group_id/group_name 缺失或非法")
        val result = awaitKernel<Unit> { promise ->
            svc.modifyGroupName(groupId, name, false, IOperateCallback { code, msg ->
                promise.resolve(KernelResult(code, msg, null))
            })
        }
        kernelError("set_group_name", result)?.let { return it }
        return Ob.ok()
    }

    private fun react(p: JSONObject, label: String): JSONObject {
        if (!KernelGate.ready) return Ob.notReady(label)
        val svc = KernelGate.msgService() ?: return Ob.notReady("$label(msgService)")
        val messageId = num(p, "message_id", 0L)
        if (messageId < 1L || messageId > Int.MAX_VALUE.toLong()) return bad("message_id 缺失或超出 int32 范围")
        val entry = MsgIdStore.byMessageId(messageId.toInt())
            ?: return Ob.failed(Ob.RC_BAD_PARAM, "未知 message_id: $messageId")
        // 自发消息刚发出时，msgSeq 可能是与更早消息撞号的占位值；等服务端确认后再回应，
        // 否则 setMsgEmojiLikes 会顺着占位 seq 回应到上一条真实消息。
        if (!entry.seqConfirmed || entry.msgSeq <= 0L) {
            return Ob.failed(Ob.RC_NOT_READY, "消息序号尚未由服务端确认，暂不能回应")
        }
        if (p.has("group_id") && !p.isNull("group_id")) {
            val suppliedGroup = num(p, "group_id", 0L)
            if (suppliedGroup <= 0L) return bad("group_id 非法")
            if (entry.chatType != CHAT_GROUP || entry.peerUid != suppliedGroup.toString()) {
                return bad("group_id 与消息所属会话不一致")
            }
        }
        if (label == "set_group_reaction" && entry.chatType != CHAT_GROUP) {
            return bad("set_group_reaction 只能用于群消息")
        }
        val emojiId = str(p, "emoji_id").ifEmpty { str(p, "code") }
        if (emojiId.isEmpty()) return bad("emoji_id 缺失或非法")
        val emojiType = num(p, "emoji_type", 1L)
        val setOrCancel = when {
            p.has("is_add") && !p.isNull("is_add") ->
                JsonParamRules.strictBool(p.opt("is_add"))
                    ?: return bad("is_add 必须为布尔值或 true/false")
            p.has("set") && !p.isNull("set") ->
                JsonParamRules.strictBool(p.opt("set"))
                    ?: return bad("set 必须为布尔值或 true/false")
            else -> true
        }
        val result = awaitKernel<Unit> { promise ->
            svc.setMsgEmojiLikes(
                Contact(entry.chatType, entry.peerUid, ""),
                entry.msgSeq,
                emojiId,
                emojiType,
                setOrCancel,
                ISetMsgEmojiLikesCallback { code, msg ->
                    promise.resolve(KernelResult(code, msg, null))
                }
            )
        }
        kernelError(label, result)?.let { return it }
        return Ob.ok()
    }

}
