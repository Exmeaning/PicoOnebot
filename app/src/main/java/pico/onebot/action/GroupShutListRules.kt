package pico.onebot.action

import org.json.JSONArray
import org.json.JSONObject

/** `get_group_shut_list` 的成员列表映射与过滤（独立出来便于单测）。 */
internal object GroupShutListRules {

    /**
     * 从 get_group_member_list 的标准成员对象中筛出 shut_up_timestamp 仍大于
     * nowSec 的成员，转成 NapCat / LLOneBot 同名扩展的响应项：
     * `user_id`、`nickname`、`card`、`shut_up_time`、`shut_up_timestamp`。
     */
    fun filter(members: JSONArray, nowSec: Long): JSONArray {
        val out = JSONArray()
        for (i in 0 until members.length()) {
            val m = members.optJSONObject(i) ?: continue
            val until = m.optLong("shut_up_timestamp", 0L)
            if (until <= nowSec) continue
            out.put(
                JSONObject()
                    .put("user_id", m.optLong("user_id", 0L))
                    .put("nickname", m.optString("nickname", ""))
                    .put("card", m.optString("card", ""))
                    .put("shut_up_time", until)
                    .put("shut_up_timestamp", until)
            )
        }
        return out
    }
}
