package pico.onebot.action

import com.tencent.qqnt.kernel.nativeinterface.FetchEssenceMsgContent
import com.tencent.qqnt.kernel.nativeinterface.FetchEssenceMsgInfo
import com.tencent.qqnt.kernel.nativeinterface.FetchGroupEssenceListRsp
import com.tencent.qqnt.kernel.nativeinterface.GroupNotifyGroup
import com.tencent.qqnt.kernel.nativeinterface.GroupNotifyMsg
import com.tencent.qqnt.kernel.nativeinterface.GroupNotifyMsgStatus
import com.tencent.qqnt.kernel.nativeinterface.GroupNotifyMsgType
import com.tencent.qqnt.kernel.nativeinterface.GroupNotifyUser
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import pico.onebot.msg.MsgIdStore

class ExtraActionsMappingTest {

    @Before
    fun setUp() {
        MsgIdStore.onSessionLost()
    }

    @After
    fun tearDown() {
        MsgIdStore.onSessionLost()
    }

    private fun notify(
        type: GroupNotifyMsgType,
        status: GroupNotifyMsgStatus?,
        user1: Pair<String, String>,
        user2: Pair<String, String>,
        actor: Pair<String, String>,
        seq: Long
    ): GroupNotifyMsg = GroupNotifyMsg().apply {
        this.type = type
        this.status = status
        this.seq = seq
        this.postscript = "hello"
        this.group = GroupNotifyGroup().apply {
            groupCode = 333L
            groupName = "TestGroup"
        }
        this.user1 = GroupNotifyUser().apply {
            uid = user1.first
            nickName = user1.second
        }
        this.user2 = GroupNotifyUser().apply {
            uid = user2.first
            nickName = user2.second
        }
        this.actionUser = GroupNotifyUser().apply {
            uid = actor.first
            nickName = actor.second
        }
    }

    @Test
    fun groupSystemMsgMapsRequesterAndInvitorPerNotifyType() {
        val messages = listOf(
            notify(
                GroupNotifyMsgType.INVITEDBYMEMBER, GroupNotifyMsgStatus.KAGREED,
                "u_bot" to "Bot", "u_inv" to "Inviter", "u_admin" to "Admin", 11
            ),
            notify(
                GroupNotifyMsgType.INVITEDNEEDADMINISTRATORPASS, GroupNotifyMsgStatus.KUNHANDLE,
                "u_join" to "Joiner", "u_inv" to "Inviter", "u_admin" to "Admin", 12
            ),
            notify(
                GroupNotifyMsgType.REQUESTJOINNEEDADMINISTRATORPASS, GroupNotifyMsgStatus.KINIT,
                "u_req" to "Requester", "" to "", "" to "", 13
            ),
            notify(
                GroupNotifyMsgType.SETADMIN, GroupNotifyMsgStatus.KAGREED,
                "u_other" to "Other", "" to "", "" to "", 14
            )
        )
        val uins = mapOf(
            "u_bot" to 100L,
            "u_inv" to 200L,
            "u_admin" to 300L,
            "u_join" to 400L,
            "u_req" to 500L
        )
        val resolved = mutableListOf<String>()
        val out = ExtraActions.buildGroupSystemMsg(
            messages,
            epoch = 1L,
            resolveUin = { uid, _ ->
                resolved.add(uid)
                uins[uid] ?: 0L
            },
            stillValid = { true }
        )!!
        val invited = out.getJSONArray("invited_requests")
        assertEquals(1, invited.length())
        assertEquals(1, out.getJSONArray("InvitedRequest").length())
        val invitedItem = invited.getJSONObject(0)
        assertEquals(11L, invitedItem.getLong("request_id"))
        assertEquals(200L, invitedItem.getLong("invitor_uin"))
        assertEquals("Inviter", invitedItem.getString("invitor_nick"))
        assertEquals(100L, invitedItem.getLong("requester_uin"))
        assertEquals("Bot", invitedItem.getString("requester_nick"))
        assertEquals(300L, invitedItem.getLong("actor"))
        assertTrue(invitedItem.getBoolean("checked"))
        assertEquals(333L, invitedItem.getLong("group_id"))
        assertEquals("TestGroup", invitedItem.getString("group_name"))
        assertEquals("hello", invitedItem.getString("message"))

        val joins = out.getJSONArray("join_requests")
        assertEquals(2, joins.length())
        val invitedByMember = joins.getJSONObject(0)
        assertEquals(12L, invitedByMember.getLong("request_id"))
        assertEquals(400L, invitedByMember.getLong("requester_uin"))
        assertEquals("Joiner", invitedByMember.getString("requester_nick"))
        assertEquals(200L, invitedByMember.getLong("invitor_uin"))
        assertEquals("Inviter", invitedByMember.getString("invitor_nick"))
        assertEquals(300L, invitedByMember.getLong("actor"))
        assertFalse(invitedByMember.getBoolean("checked"))

        val requestedJoin = joins.getJSONObject(1)
        assertEquals(13L, requestedJoin.getLong("request_id"))
        assertEquals(500L, requestedJoin.getLong("requester_uin"))
        assertEquals("Requester", requestedJoin.getString("requester_nick"))
        assertEquals(0L, requestedJoin.getLong("invitor_uin"))
        assertEquals(0L, requestedJoin.getLong("actor"))
        assertFalse(requestedJoin.getBoolean("checked"))

        // 无关通知（SETADMIN）不能触发 getUinByUid IPC
        assertEquals(7, resolved.size)
        assertFalse(resolved.contains("u_other"))
    }

    @Test
    fun groupSystemMsgHandlesNullStatusAndEpochSwitch() {
        val message = notify(
            GroupNotifyMsgType.REQUESTJOINNEEDADMINISTRATORPASS, GroupNotifyMsgStatus.KUNHANDLE,
            "u_req" to "Requester", "" to "", "" to "", 21
        )
        message.status = null
        val out = ExtraActions.buildGroupSystemMsg(
            listOf(message),
            epoch = 1L,
            resolveUin = { _, _ -> 500L },
            stillValid = { true }
        )!!
        assertFalse(out.getJSONArray("join_requests").getJSONObject(0).getBoolean("checked"))

        var resolves = 0
        val switched = ExtraActions.buildGroupSystemMsg(
            listOf(message),
            epoch = 1L,
            resolveUin = { _, _ ->
                resolves++
                500L
            },
            stillValid = { resolves == 0 }
        )
        assertNull(switched)
        assertEquals(1, resolves)
    }

    @Test
    fun essenceListMapsContentAndUnsignedSequence() {
        // 消息 9001 的 msgSeq 是 uint32 的 4294967295；内核以 Int -1 返回，
        // 默认回填必须按无符号值换算，否则永远查不到 message_id。
        val mappedEntry = MsgIdStore.assign(9001L, 4294967295L, 2, "333", 111L, 1L)
        val info = FetchEssenceMsgInfo().apply {
            msgSeq = -1
            msgRandom = 77
            senderUin = 123L
            senderNick = "Sender"
            senderTime = 999
            addDigestUin = 456L
            addDigestNick = "Operator"
            addDigestTime = 1000
            msgContent = arrayListOf(
                FetchEssenceMsgContent().apply { faceIndex = 14 },
                FetchEssenceMsgContent().apply { text = "hello" },
                FetchEssenceMsgContent().apply { imageUrl = "https://example.test/a.jpg" },
                FetchEssenceMsgContent().apply { fileId = "fid"; fileName = "a.txt" },
                FetchEssenceMsgContent().apply { faceText = "face" },
                FetchEssenceMsgContent().apply {
                    shareTitle = "T"
                    shareSummary = "S"
                    shareUrl = "https://example.test/share"
                }
            )
        }
        val rsp = FetchGroupEssenceListRsp().apply { msgList = arrayListOf(info) }
        val arr = ExtraActions.buildEssenceList(rsp, 333L)
        assertEquals(1, arr.length())
        val item = arr.getJSONObject(0)
        assertEquals(-1, item.getInt("msg_seq"))
        assertEquals(mappedEntry.messageId, item.getInt("message_id"))
        assertEquals(77, item.getInt("msg_random"))
        assertEquals(123L, item.getLong("sender_id"))
        assertEquals("Sender", item.getString("sender_nick"))
        assertEquals(456L, item.getLong("operator_id"))
        assertEquals("Operator", item.getString("operator_nick"))
        val content = item.getJSONArray("content")
        assertEquals(6, content.length())
        assertEquals("face", content.getJSONObject(0).getString("type"))
        assertEquals("14", content.getJSONObject(0).getJSONObject("data").getString("id"))
        assertEquals("text", content.getJSONObject(1).getString("type"))
        assertEquals("hello", content.getJSONObject(1).getJSONObject("data").getString("text"))
        assertEquals("image", content.getJSONObject(2).getString("type"))
        assertEquals(
            "https://example.test/a.jpg",
            content.getJSONObject(2).getJSONObject("data").getString("url")
        )
        assertEquals("file", content.getJSONObject(3).getString("type"))
        assertEquals("fid", content.getJSONObject(3).getJSONObject("data").getString("file"))
        assertEquals("face", content.getJSONObject(4).getJSONObject("data").getString("text"))
        assertEquals(
            "T S https://example.test/share",
            content.getJSONObject(5).getJSONObject("data").getString("text")
        )
    }

    @Test
    fun cookieDomainAcceptsOmittedAndEmptyStringOnly() {
        assertEquals("qun.qq.com", ExtraActions.parseCookieDomain(JSONObject()))
        assertEquals("qun.qq.com", ExtraActions.parseCookieDomain(JSONObject().put("domain", "")))
        assertEquals("qun.qq.com", ExtraActions.parseCookieDomain(JSONObject().put("domain", "   ")))
        assertEquals("qun.qq.com", ExtraActions.parseCookieDomain(JSONObject().put("domain", " QUN.QQ.COM ")))
        assertNull(ExtraActions.parseCookieDomain(JSONObject().put("domain", JSONObject.NULL)))
        assertNull(ExtraActions.parseCookieDomain(JSONObject().put("domain", 1)))
        assertNull(ExtraActions.parseCookieDomain(JSONObject().put("domain", JSONArray())))
    }

    @Test
    fun deleteCustomFaceIdsAcceptOnlyStringsOrStringArrays() {
        assertNull(ExtraActions.parseDeleteFavEmojiIds(JSONObject().put("res_id", 1.5)))
        assertNull(ExtraActions.parseDeleteFavEmojiIds(JSONObject().put("res_id", 123)))
        assertNull(ExtraActions.parseDeleteFavEmojiIds(JSONObject().put("res_id", JSONObject.NULL)))
        assertNull(ExtraActions.parseDeleteFavEmojiIds(JSONObject().put("ids", JSONArray().put("ok").put(1))))
        assertNull(ExtraActions.parseDeleteFavEmojiIds(JSONObject().put("ids", JSONArray().put("ok").put(1.5))))
        assertNull(ExtraActions.parseDeleteFavEmojiIds(JSONObject().put("ids", JSONArray().put("ok").put(JSONObject.NULL))))
        assertNull(ExtraActions.parseDeleteFavEmojiIds(JSONObject().put("ids", JSONArray().put("ok").put(""))))
        assertNull(ExtraActions.parseDeleteFavEmojiIds(JSONObject().put("ids", "  ")))

        val ids = ExtraActions.parseDeleteFavEmojiIds(
            JSONObject()
                .put("res_id", " r1 ")
                .put("ids", JSONArray().put("r2").put(" r3 "))
                .put("id", "r4")
        )!!
        assertEquals(listOf("r2", "r3", "r1", "r4"), ids.toList())
        assertTrue(ExtraActions.parseDeleteFavEmojiIds(JSONObject())!!.isEmpty())
        assertTrue(ExtraActions.parseDeleteFavEmojiIds(JSONObject().put("ids", JSONArray()))!!.isEmpty())
    }
}
