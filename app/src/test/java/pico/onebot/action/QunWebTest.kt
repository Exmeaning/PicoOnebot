package pico.onebot.action

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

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
