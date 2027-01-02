package pico.onebot.action

import com.tencent.qqnt.kernel.nativeinterface.*
import org.json.JSONObject
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import pico.onebot.core.PicoLog
import pico.onebot.kernel.ExtraKernelStore
import pico.onebot.kernel.KernelGate
import pico.onebot.kernel.NickStore
import pico.onebot.kernel.SendTracker
import pico.onebot.media.MediaFiles
import pico.onebot.msg.MsgCodec
import pico.onebot.msg.MsgIdStore
import pico.onebot.proto.Ob
import java.lang.reflect.Proxy

/** 在指定的内核调用中同步切换账号，稳定重现请求开始与返回之间的竞态。 */
class SessionActionsTest {
    private val fields = listOf("state", "sessionRef", "selfUinCache", "selfUidCache", "sessionEpoch")
        .associateWith { KernelGate::class.java.getDeclaredField(it).apply { isAccessible = true } }
    private val original = fields.mapValues { it.value.get(null) }
    private val logLevel = PicoLog::class.java.getDeclaredField("minLevel").apply { isAccessible = true }
    private val originalLevel = logLevel.get(null)

    private inline fun <reified T> mock(crossinline handle: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, args ->
            handle(method.name, args.orEmpty())
        } as T

    private fun session(get: (String) -> Any?) {
        fields.getValue("sessionRef").set(null, mock<IQQNTWrapperSession> { name, _ -> get(name) })
    }

    @Before
    fun setUp() {
        PicoLog.setMinLevel("error")
        fields.getValue("state").set(null, KernelGate.State.ONLINE)
        fields.getValue("selfUinCache").set(null, 12345L)
        fields.getValue("selfUidCache").set(null, "u_me")
        MsgIdStore.onSessionLost()
        ExtraActions.register()
        MsgActions.register()
        ForwardActions.register()
    }

    private fun switchAccount() {
        fields.getValue("sessionEpoch").set(null, KernelGate.currentEpoch() + 1)
        fields.getValue("selfUinCache").set(null, 67890L)
        fields.getValue("selfUidCache").set(null, "u_next")
        session { null }
        MsgIdStore.onSessionLost()
        NickStore.reset()
    }

    @After
    fun tearDown() {
        MsgIdStore.onSessionLost()
        NickStore.reset()
        fields.forEach { (key, field) -> field.set(null, original[key]) }
        logLevel.set(null, originalLevel)
    }

    private fun assertSwitched(reply: JSONObject) {
        assertEquals(67890L, KernelGate.selfUin())
        assertEquals(reply.toString(), Ob.RC_KERNEL_ERROR, reply.getInt("retcode"))
        assertTrue(reply.isNull("data"))
        assertTrue(reply.getString("message").contains("会话已切换"))
    }

    @Test
    fun invalidParametersNeverInvokeKernelOperations() {
        val calls = mutableListOf<String>()
        val group = mock<IKernelGroupService> { name, _ -> calls.add(name); error(name) }
        val msg = mock<IKernelMsgService> { name, _ -> calls.add(name); error(name) }
        val profile = mock<IKernelProfileService> { name, _ -> calls.add(name); error(name) }
        session { when (it) {
            "getGroupService" -> group
            "getMsgService" -> msg
            "getProfileService" -> profile
            else -> null
        } }
        val params = JSONObject().put("group_id", 333).put("user_id", 12345)
        for ((action, field) in listOf(
            "set_group_leave" to "is_dismiss", "set_group_kick" to "reject_add_request",
            "set_group_ban" to "duration", "set_group_card" to "card",
            "set_group_kick" to "reason", "set_group_name" to "group_name", "set_nickname" to "nickname"
        )) {
            params.put(field, JSONObject.NULL)
            assertEquals(action, Ob.RC_BAD_PARAM, ActionRouter.call(action, params).getInt("retcode"))
            params.remove(field)
        }
        params.put("message", "test")
        for (invalid in listOf(333.9, "bad", JSONObject.NULL, 0)) {
            params.put("group_id", invalid)
            for (action in listOf("send_msg", "send_forward_msg")) {
                assertEquals(action, Ob.RC_BAD_PARAM, ActionRouter.call(action, params).getInt("retcode"))
            }
        }
        assertTrue(calls.toString(), calls.isEmpty())
    }

    @Test
    fun pendingSelfMessageWithOnlyUinKeepsPreviousSequenceMapping() {
        val previous = MsgIdStore.assign(101, 77, 2, "333", 4444, 1)
        val record = MsgRecord().apply {
            msgId = 102
            msgSeq = 77
            chatType = 2
            peerUid = "333"
            peerUin = 333
            senderUid = ""
            senderUin = 12345
            sendStatus = 1
            elements = arrayListOf(MsgCodec.text("pending"))
        }
        var calls = 0
        val msg = mock<IKernelMsgService> { _, _ -> calls++; error("unexpected kernel call") }
        session { if (it == "getMsgService") msg else null }
        val id = MsgCodec.toMessageBody(record, KernelGate.currentEpoch())!!.getInt("message_id")
        assertFalse(MsgIdStore.byMessageId(id)!!.seqConfirmed)
        assertSame(previous, MsgIdStore.bySeq(2, "333", 77))
        val params = JSONObject().put("group_id", 333).put("message_id", id).put("code", "66")
        for (action in listOf("set_group_reaction", "set_msg_emoji_like", "get_group_msg_history")) {
            assertEquals(action, Ob.RC_NOT_READY, ActionRouter.call(action, params).getInt("retcode"))
        }
        assertEquals(0, calls)
    }

    @Test
    fun oldServiceCannotReactWithNewAccountsSequence() {
        val old = MsgIdStore.assign(101, 100, 2, "333", 4444, 1)
        var calls = 0
        val msg = mock<IKernelMsgService> { _, _ -> calls++; error("unexpected reaction") }
        session {
            if (it == "getMsgService") {
                switchAccount()
                MsgIdStore.assign(102, 200, 2, "333", 4444, 1)
                msg
            } else null
        }
        val params = JSONObject().put("group_id", 333).put("message_id", old.messageId).put("code", "66")
        assertSwitched(ActionRouter.call("set_group_reaction", params))
        assertEquals(200L, MsgIdStore.byMessageId(old.messageId)!!.msgSeq)
        assertEquals(0, calls)
    }

    @Test
    fun switchDuringNoticeSenderLookupDiscardsBulletin() {
        val group = mock<IKernelGroupService> { name, args ->
            check(name == "getGroupBulletin")
            (args[1] as IOperateCallback).onResult(0, "")
            val bulletin = GroupBulletin().apply {
                groupCode = 333
                feedsRecords = arrayListOf(BulletinFeedsRecord().apply { fromUid = "u_notice" })
            }
            ExtraKernelStore.onGroupBulletinChange(KernelGate.currentEpoch(), 333, bulletin)
        }
        val profile = mock<IKernelProfileService> { name, _ ->
            check(name == "getUinByUid")
            switchAccount()
            hashMapOf("u_notice" to 4567L)
        }
        session { when (it) {
            "getGroupService" -> group
            "getProfileService" -> profile
            else -> null
        } }
        assertSwitched(ActionRouter.call("_get_group_notice", JSONObject().put("group_id", 333)))
    }

    @Test
    fun switchDuringCategoryReadDiscardsPrivateRemarks() {
        var reads = 0
        val buddy = mock<IKernelBuddyService> { name, _ ->
            when (name) {
                "getBuddyListFromCache" -> {
                    if (++reads == 2) switchAccount()
                    arrayListOf(BuddyListCategory().apply { buddyUids = arrayListOf("u_friend") })
                }
                "getBuddyNick" -> hashMapOf("u_friend" to "nickname")
                "getBuddyRemark" -> hashMapOf("u_friend" to "private remark")
                else -> error(name)
            }
        }
        val profile = mock<IKernelProfileService> { _, _ -> hashMapOf("u_friend" to 223344L) }
        session { when (it) {
            "getBuddyService" -> buddy
            "getProfileService" -> profile
            else -> null
        } }
        assertSwitched(ActionRouter.call("get_friends_with_category", JSONObject()))
        assertEquals(2, reads)
    }

    @Test
    fun oldSendCompletionCannotResolveOrRemoveNewWaiter() {
        val old = SendTracker.Key(KernelGate.currentEpoch(), 123)
        switchAccount()
        val current = SendTracker.Key(KernelGate.currentEpoch(), 123)
        val waiting = SendTracker.expect(current)
        val record = MsgRecord().apply { msgId = 123; sendStatus = 2; msgSeq = 18 }
        try {
            SendTracker.onRecordSeen(record, old.epoch)
            SendTracker.onSendError(old.msgId, 2, "333", 1, "old", old.epoch)
            SendTracker.forget(old)
            assertFalse(waiting.awaited(0))
            assertNull(SendTracker.takeFailure(current))
            assertNull(SendTracker.awaitConfirmed(current, 0))
            SendTracker.onRecordSeen(record, current.epoch)
            assertSame(record, waiting.await(0))
            assertSame(record, SendTracker.awaitConfirmed(current, 0))
        } finally {
            SendTracker.reset()
        }
    }

    @Test
    fun staleMediaCannotGetNewDownloadToken() {
        val epoch = KernelGate.currentEpoch()
        switchAccount()
        assertNull(MediaFiles.publish(java.io.File("old.jpg"), epoch))
    }

    @Test fun asyncGetMsgDoesNotPublishAcrossSessions() {
        val callback = java.util.concurrent.atomic.AtomicReference<com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback>()
        val svc = mock<IKernelMsgService> { name, args ->
            if (name == "getMsgsByMsgId") callback.set(args.last() as com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback)
            null
        }
        session { if (it == "getMsgService") svc else null }
        val entry = MsgIdStore.assign(112L, 12, 2, "333", 456, 10)
        val reply = java.util.concurrent.LinkedBlockingQueue<JSONObject>()
        pico.onebot.core.ActionSuspension.start({
            ActionRouter.callWs("get_msg", JSONObject().put("message_id", entry.messageId))
        }) { reply.add(it.getOrThrow()) }
        assertTrue(reply.isEmpty())
        switchAccount()
        val cb = callback.get()
        val method = com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback::class.java.declaredMethods.single()
        method.invoke(cb, 0, "", arrayListOf<MsgRecord>())
        assertSwitched(checkNotNull(reply.poll(2, java.util.concurrent.TimeUnit.SECONDS)))
        assertTrue(reply.isEmpty())
    }

    @Test fun asyncSendTracksServerConfirmationAndFailure() {
        val callback = java.util.concurrent.atomic.AtomicReference<IOperateCallback>()
        var id = 800L
        val svc = mock<IKernelMsgService> { name, args ->
            when (name) {
                "generateMsgUniqueId" -> ++id
                "sendMsg" -> callback.set(args.last() as IOperateCallback)
                else -> error(name)
            }
        }
        session { if (it == "getMsgService") svc else null }
        val replies = java.util.concurrent.LinkedBlockingQueue<JSONObject>()
        val epoch = KernelGate.currentEpoch()
        try {
            for (failed in listOf(false, true)) {
                val params = JSONObject().put("group_id", 333).put("message", "test")
                pico.onebot.core.ActionSuspension.start({
                    ActionRouter.callWs("send_group_msg", params)
                }) { replies.add(it.getOrThrow()) }
                assertTrue(replies.toString(), replies.isEmpty())
                assertEquals(1, SendTracker.pending())
                val cb = callback.getAndSet(null)
                cb.onResult(0, "")
                cb.onResult(42, "duplicate")
                SendTracker.onRecordSeen(MsgRecord().apply { msgId = id; sendStatus = 1 }, epoch)
                if (failed) {
                    SendTracker.onSendError(id, 2, "333", 10, "rejected", epoch)
                } else {
                    SendTracker.onRecordSeen(MsgRecord().apply { msgId = id; sendStatus = 2; msgSeq = 77 }, epoch)
                }
                val reply = checkNotNull(replies.poll(2, java.util.concurrent.TimeUnit.SECONDS))
                if (failed) {
                    assertEquals(reply.toString(), Ob.RC_KERNEL_ERROR, reply.getInt("retcode"))
                    assertTrue(reply.getString("message").contains("rejected"))
                    assertNull(MsgIdStore.byMsgId(id))
                } else {
                    assertEquals(reply.toString(), 0, reply.getInt("retcode"))
                    assertEquals(77L, MsgIdStore.byMsgId(id)!!.msgSeq)
                }
                assertEquals(0, SendTracker.pending())
                assertNull(SendTracker.confirmation(SendTracker.Key(epoch, id)))
                assertTrue(replies.isEmpty())
            }
        } finally { SendTracker.reset() }
    }

    @Test
    fun extraActionsRejectInvalidParametersBeforeResolveOrNetwork() {
        val calls = mutableListOf<String>()
        val group = mock<IKernelGroupService> { name, _ -> calls.add("group.$name"); error(name) }
        val msg = mock<IKernelMsgService> { name, _ -> calls.add("msg.$name"); error(name) }
        session { when (it) {
            "getGroupService" -> group
            "getMsgService" -> msg
            else -> null
        } }
        val addCases = listOf(
            JSONObject().put("file", "file:///definitely/not/exists").put("package_id", 1.5),
            JSONObject().put("file", "file:///definitely/not/exists").put("package_id", 4294967296L),
            JSONObject().put("file", "file:///definitely/not/exists").put("package_id", JSONObject.NULL),
            JSONObject().put("file", "file:///definitely/not/exists").put("file_size", 0),
            JSONObject().put("file", "file:///definitely/not/exists").put("file_size", 1.5),
            JSONObject().put("file", "file:///definitely/not/exists").put("file_size", 20L * 1024 * 1024 + 1),
            JSONObject().put("file", "file:///definitely/not/exists").put("is_mark_face", JSONObject.NULL),
            JSONObject().put("file", "file:///definitely/not/exists").put("is_origin", "yes")
        )
        for (params in addCases) {
            assertEquals(
                params.toString(),
                Ob.RC_BAD_PARAM,
                ActionRouter.call("add_custom_face", params).getInt("retcode")
            )
        }
        for (count in listOf<Any>(0, 1.5, 4294967297L, JSONObject.NULL)) {
            assertEquals(
                "get_group_system_msg count=$count",
                Ob.RC_BAD_PARAM,
                ActionRouter.call("get_group_system_msg", JSONObject().put("count", count)).getInt("retcode")
            )
            assertEquals(
                "get_essence_msg_list count=$count",
                Ob.RC_BAD_PARAM,
                ActionRouter.call(
                    "get_essence_msg_list",
                    JSONObject().put("group_id", 333).put("count", count)
                ).getInt("retcode")
            )
        }
        val deleteCases = listOf(
            JSONObject().put("res_id", 1.5),
            JSONObject().put("res_id", 123),
            JSONObject().put("res_id", JSONObject.NULL),
            JSONObject().put("ids", JSONArray().put("ok").put(123)),
            JSONObject().put("ids", JSONArray().put("ok").put(JSONObject.NULL)),
            JSONObject().put("ids", JSONArray().put("ok").put(""))
        )
        for (params in deleteCases) {
            assertEquals(
                params.toString(),
                Ob.RC_BAD_PARAM,
                ActionRouter.call("delete_custom_face", params).getInt("retcode")
            )
        }
        for (domain in listOf<Any>("evil.com/a.qq.com", "qun.qq.com.evil.com", JSONObject.NULL, 1)) {
            val params = JSONObject().put("domain", domain)
            assertEquals(
                params.toString(),
                Ob.RC_BAD_PARAM,
                ActionRouter.call("get_cookies", params).getInt("retcode")
            )
        }
        assertTrue(calls.toString(), calls.isEmpty())
    }

    @Test
    fun deleteCustomFaceUsesStrictIdsAndDropsResultAfterSwitch() {
        var captured: List<String>? = null
        val msg = mock<IKernelMsgService> { name, args ->
            check(name == "deleteFavEmoji")
            @Suppress("UNCHECKED_CAST")
            captured = ArrayList(args[0] as List<String>)
            switchAccount()
            (args[1] as IOperateCallback).onResult(0, "")
            Unit
        }
        session { if (it == "getMsgService") msg else null }
        val params = JSONObject()
            .put("res_id", " r1 ")
            .put("ids", JSONArray().put("r2").put(" r3 "))
        assertSwitched(ActionRouter.call("delete_custom_face", params))
        assertEquals(listOf("r2", "r3", "r1"), captured)
    }

    @Test
    fun setGroupWholeBanDefaultsEnableAndRejectsNonBoolean() {
        var captured: Boolean? = null
        val group = mock<IKernelGroupService> { name, args ->
            check(name == "setGroupShutUp")
            captured = args[1] as Boolean
            (args[2] as IOperateCallback).onResult(0, "")
            Unit
        }
        session { if (it == "getGroupService") group else null }
        assertEquals(
            0,
            ActionRouter.call("set_group_whole_ban", JSONObject().put("group_id", 333)).getInt("retcode")
        )
        assertEquals(true, captured)
        captured = null
        assertEquals(
            0,
            ActionRouter.call(
                "set_group_whole_ban",
                JSONObject().put("group_id", 333).put("enable", false)
            ).getInt("retcode")
        )
        assertEquals(false, captured)
        for (bad in listOf<Any>("yes", 1, JSONObject.NULL)) {
            val reply = ActionRouter.call(
                "set_group_whole_ban",
                JSONObject().put("group_id", 333).put("enable", bad)
            )
            assertEquals("enable=$bad", Ob.RC_BAD_PARAM, reply.getInt("retcode"))
        }
    }

    @Test
    fun switchDuringGroupSystemMsgCallbackDiscards() {
        val group = mock<IKernelGroupService> { name, args ->
            check(name == "getSingleScreenNotifiesV2")
            val callback = args[4] as IGetGroupSingleScreenNotifiesCallback
            switchAccount()
            callback.onResult(
                0L,
                0L,
                false,
                arrayListOf<GroupNotifyMsg>(),
                arrayListOf<GroupNotifyTemplateItem>()
            )
            Unit
        }
        session { if (it == "getGroupService") group else null }
        assertSwitched(
            ActionRouter.call("get_group_system_msg", JSONObject().put("count", 10))
        )
    }
}
