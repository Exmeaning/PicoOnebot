package pico.onebot.action

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pico.onebot.kernel.KernelGate

class QunWebTest {

    @Test
    fun bknMatchesStandardQqHash() {
        assertEquals("5381", QunWeb.bkn(""))
        assertEquals("193485963", QunWeb.bkn("abc"))
    }

    @Test
    fun domainMustBeStrictQqHost() {
        assertEquals(true, QunWeb.isAllowedDomain("qun.qq.com"))
        assertEquals(true, QunWeb.isAllowedDomain("qq.com"))
        assertEquals(false, QunWeb.isAllowedDomain(".qun.qq.com"))
        assertEquals(false, QunWeb.isAllowedDomain("a..qq.com"))
        assertEquals(false, QunWeb.isAllowedDomain("evil.com/a.qq.com"))
        assertEquals(false, QunWeb.isAllowedDomain("qun.qq.com.evil.com"))
        assertEquals(false, QunWeb.isAllowedDomain("qun.qq.com\\@evil.com"))
    }

    @Test
    fun qzoneDomainMustBeExactOrSubdomain() {
        assertTrue(QunWeb.isQzoneDomain("qzone.qq.com"))
        assertTrue(QunWeb.isQzoneDomain("a.qzone.qq.com"))
        assertFalse(QunWeb.isQzoneDomain("evilqzone.qq.com"))
        assertFalse(QunWeb.isQzoneDomain("qzone.qq.com.evil.com"))
        assertFalse(QunWeb.isQzoneDomain("qun.qq.com"))
    }

    @Test
    fun credentialsRejectStaleEpochAndDisallowedDomainBeforeRuntimeAccess() {
        val stale = runCatching {
            QunWeb.credentials("qun.qq.com", KernelGate.currentEpoch() + 1)
        }.exceptionOrNull()
        assertTrue(stale is IllegalStateException)
        assertTrue(stale?.message?.contains("会话已切换") == true)

        val disallowed = runCatching {
            QunWeb.credentials("evil.com/a.qq.com", KernelGate.currentEpoch())
        }.exceptionOrNull()
        assertTrue(disallowed is IllegalStateException)
        assertTrue(disallowed?.message?.contains("域名不允许") == true)
    }

    @Test
    fun honorNeedsNamesOnlyForRequestedTypeWithValidUin() {
        val data = JSONObject()
            .put(
                "current_talkative",
                JSONObject().put("uin", 123L).put("avatar", "a").put("day_count", 2)
            )
            .put(
                "current_continuous",
                JSONArray()
                    .put(JSONObject().put("uin", 456L).put("continuous_type", 2).put("avatar", "b"))
                    .put(JSONObject().put("uin", 0L).put("continuous_type", 3))
                    .put(JSONObject().put("uin", 789L).put("continuous_type", 5))
            )
        assertTrue(QunWeb.honorNeedsNames("talkative", data))
        assertTrue(QunWeb.honorNeedsNames("performer", data))
        assertFalse(QunWeb.honorNeedsNames("legend", data))
        assertFalse(QunWeb.honorNeedsNames("emotion", data))
        assertTrue(QunWeb.honorNeedsNames("strong_newbie", data))
        assertTrue(QunWeb.honorNeedsNames("all", data))
        assertFalse(QunWeb.honorNeedsNames("unknown", data))

        val empty = JSONObject()
            .put("current_talkative", JSONObject().put("uin", 0L))
            .put("current_continuous", JSONArray().put(JSONObject().put("uin", 0L).put("continuous_type", 2)))
        assertFalse(QunWeb.honorNeedsNames("all", empty))
    }

    @Test
    fun honorInfoFiltersByRequestedType() {
        val data = JSONObject()
            .put("current_talkative", JSONObject().put("uin", 123L).put("avatar", "a").put("day_count", 2))
            .put("current_emotion", JSONObject().put("uin", 321L).put("avatar", "e"))
            .put(
                "current_continuous",
                JSONArray()
                    .put(JSONObject().put("uin", 456L).put("continuous_type", 2).put("avatar", "b"))
                    .put(JSONObject().put("uin", 654L).put("continuous_type", 3).put("avatar", "c"))
                    .put(JSONObject().put("uin", 789L).put("continuous_type", 5).put("avatar", "d"))
            )
        val names = mapOf(123L to "Talker", 456L to "Performer", 654L to "Legend", 789L to "Newbie", 321L to "Emotion")

        val performer = QunWeb.buildHonorInfo(333L, "performer", data, names)
        assertEquals(333L, performer.getLong("group_id"))
        assertTrue(performer.isNull("current_talkative"))
        assertEquals(0, performer.getJSONArray("talkative_list").length())
        assertEquals(0, performer.getJSONArray("emotion_list").length())
        assertEquals(1, performer.getJSONArray("performer_list").length())
        val item = performer.getJSONArray("performer_list").getJSONObject(0)
        assertEquals(456L, item.getLong("user_id"))
        assertEquals("Performer", item.getString("nickname"))
        assertEquals("b", item.getString("avatar"))
        assertEquals(0, performer.getJSONArray("legend_list").length())
        assertEquals(0, performer.getJSONArray("strong_newbie_list").length())

        val talkative = QunWeb.buildHonorInfo(333L, "talkative", data, names)
        assertEquals(123L, talkative.getJSONObject("current_talkative").getLong("user_id"))
        assertEquals("Talker", talkative.getJSONObject("current_talkative").getString("nickname"))
        assertEquals(1, talkative.getJSONArray("talkative_list").length())
        assertEquals(0, talkative.getJSONArray("performer_list").length())

        val all = QunWeb.buildHonorInfo(333L, "all", data, names)
        assertEquals(1, all.getJSONArray("performer_list").length())
        assertEquals(1, all.getJSONArray("legend_list").length())
        assertEquals(1, all.getJSONArray("strong_newbie_list").length())
        assertEquals(1, all.getJSONArray("emotion_list").length())
        assertEquals("performer", QunWeb.honorTypeOf("  Performer  "))
        assertEquals("all", QunWeb.honorTypeOf("   "))
    }

    @Test
    fun mapsPanFileListToStapsxFields() {
        val list = JSONArray()
            .put(
                JSONObject()
                    .put("id", "/online_doc_folder_1073016439")
                    .put("name", "群在线文档")
                    .put("type", 2)
                    .put("create_time", 100L)
            )
            .put(
                JSONObject()
                    .put("id", "/4d695480-a365-4a56-bc67-f25b3b97140a")
                    .put("name", "video.mp4")
                    .put("type", 1)
                    .put("bus_id", 102)
                    .put("size", 3361765L)
                    .put("modify_time", 200L)
                    .put("download_times", 129)
                    .put("dead_time", 0L)
                    .put("owner_name", "uploader")
            )
        val result = QunWeb.mapGroupFiles(list)
        assertEquals(1, result.getJSONArray("folders").length())
        assertEquals(1, result.getJSONArray("files").length())
        val folder = result.getJSONArray("folders").getJSONObject(0)
        assertEquals("/online_doc_folder_1073016439", folder.getString("folder_id"))
        assertEquals("群在线文档", folder.getString("folder_name"))
        assertEquals("", folder.getString("creator_name"))
        assertEquals("", folder.getString("create_name"))
        val file = result.getJSONArray("files").getJSONObject(0)
        assertEquals("/4d695480-a365-4a56-bc67-f25b3b97140a", file.getString("file_id"))
        assertEquals("video.mp4", file.getString("file_name"))
        assertEquals(3361765L, file.getLong("file_size"))
        assertEquals(102, file.getInt("bus_id"))
        assertEquals(102, file.getInt("busid"))
        assertEquals(200L, file.getLong("upload_time"))
        assertEquals(200L, file.getLong("modify_time"))
        assertEquals("uploader", file.getString("uploader_name"))
        assertFalse(file.has("folder_id"))
    }
}
