package pico.onebot.action

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class GroupShutListRulesTest {

    private fun member(id: Long, nick: String, card: String, until: Long): JSONObject =
        JSONObject().put("user_id", id).put("nickname", nick).put("card", card)
            .put("shut_up_timestamp", until)

    @Test
    fun keepsOnlyFutureShutUpMembersWithNapCatFields() {
        val now = 1_797_644_000L
        val members = JSONArray()
            .put(member(1001, "n1", "c1", now + 600))
            .put(member(1002, "n2", "c2", now))
            .put(member(1003, "n3", "c3", now - 1))
            .put(member(1004, "n4", "c4", 0))
            .put(member(1005, "n5", "c5", now + 1))
        val out = GroupShutListRules.filter(members, now)
        assertEquals(2, out.length())
        val first = out.getJSONObject(0)
        assertEquals(1001, first.getLong("user_id"))
        assertEquals("n1", first.getString("nickname"))
        assertEquals("c1", first.getString("card"))
        assertEquals(now + 600, first.getLong("shut_up_time"))
        assertEquals(now + 600, first.getLong("shut_up_timestamp"))
        assertEquals(1005, out.getJSONObject(1).getLong("user_id"))
    }

    @Test
    fun noMutedMembersProducesEmptyArray() {
        val now = 1_797_644_000L
        val out = GroupShutListRules.filter(
            JSONArray().put(member(1, "a", "", 0)).put(member(2, "b", "", now - 1)),
            now
        )
        assertEquals(0, out.length())
        assertEquals(0, GroupShutListRules.filter(JSONArray(), now).length())
    }
}
