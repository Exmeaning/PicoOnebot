package pico.onebot.action

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 图片回填的回归测试：实时路径不能触发网络下载，网络回填必须受总预算限制，
 * 切号回调不能写回旧结果，数组和 CQ 码两种 message_format 都要同步 raw_message。
 */
class MediaUrlResolverTest {

    private fun imageSeg(file: String = "a.jpg"): JSONObject =
        JSONObject().put("type", "image").put(
            "data",
            JSONObject().put("file", file).put("url", "").put("path", "")
        )

    private fun bodyWithImages(count: Int): JSONObject {
        val arr = JSONArray()
        repeat(count) { arr.put(imageSeg("img$it.jpg")) }
        return JSONObject().put("message", arr).put("raw_message", "old")
    }

    @Test
    fun liveModeNeverCallsNetworkResolver() {
        val body = bodyWithImages(2)
        var calls = 0
        val n = MediaUrlResolver.fillMessage(
            body,
            MediaUrlResolver.Budget(9),
            allowNetwork = false,
            urlAvailable = { true },
            resolve = { calls++; error("network must not be called from message consumer") }
        )
        assertEquals(0, n)
        assertEquals(0, calls)
        assertEquals("", body.getJSONArray("message").getJSONObject(0)
            .getJSONObject("data").optString("url"))
    }

    @Test
    fun networkFillUsesPassedBudgetAsTotalDeadline() {
        var nowNs = 0L
        val requestedTimeouts = ArrayList<Long>()
        val budget = MediaUrlResolver.Budget(10, 100L, nowNs = { nowNs })
        val body = bodyWithImages(2)
        val resolve: (JSONObject) -> JSONObject = { params ->
            val timeout = params.optLong("_timeout_ms")
            requestedTimeouts.add(timeout)
            // 模拟 get_image 把这笔时间全部用掉（真实内核下载会按 _timeout_ms 返回）。
            nowNs += timeout * 1_000_000L
            JSONObject().put("retcode", 0).put(
                "data",
                JSONObject().put("url", "http://100.70.120.64:3001/media/first")
            )
        }
        val n = MediaUrlResolver.fillMessage(
            body,
            budget,
            urlAvailable = { true },
            resolve = resolve
        )
        assertEquals(1, n)
        assertEquals(listOf(100L), requestedTimeouts)
        val segments = body.getJSONArray("message")
        assertTrue(segments.getJSONObject(0).getJSONObject("data").getString("url").endsWith("/media/first"))
        assertEquals("", segments.getJSONObject(1).getJSONObject("data").optString("url"))
    }

    @Test
    fun accountSwitchDuringDownloadDoesNotWriteResult() {
        var valid = true
        val body = bodyWithImages(1)
        val n = MediaUrlResolver.fillMessage(
            body,
            MediaUrlResolver.Budget(1, 1_000L),
            urlAvailable = { true },
            stillValid = { valid },
            resolve = {
                valid = false
                JSONObject().put("retcode", 0).put(
                    "data",
                    JSONObject().put("url", "http://100.70.120.64:3001/media/stale")
                )
            }
        )
        assertEquals(0, n)
        val data = body.getJSONArray("message").getJSONObject(0).getJSONObject("data")
        assertEquals("", data.optString("url"))
    }

    @Test
    fun arrayModeRefreshesRawMessageWithFilledUrl() {
        val body = bodyWithImages(1)
        val url = "http://100.70.120.64:3001/media/fresh"
        val n = MediaUrlResolver.fillMessage(
            body,
            MediaUrlResolver.Budget(1, 1_000L),
            urlAvailable = { true },
            resolve = { JSONObject().put("retcode", 0).put("data", JSONObject().put("url", url)) }
        )
        assertEquals(1, n)
        val data = body.getJSONArray("message").getJSONObject(0).getJSONObject("data")
        assertEquals(url, data.getString("url"))
        assertTrue(body.getString("raw_message").contains(url))
    }

    @Test
    fun cqStringModeRefreshesMessageAndRawMessage() {
        val old = "[CQ:image,file=a.jpg,url=]"
        val body = JSONObject().put("message", old).put("raw_message", old)
        val url = "http://100.70.120.64:3001/media/fresh"
        val n = MediaUrlResolver.fillMessage(
            body,
            MediaUrlResolver.Budget(1, 1_000L),
            urlAvailable = { true },
            resolve = { JSONObject().put("retcode", 0).put("data", JSONObject().put("url", url)) }
        )
        assertEquals(1, n)
        assertTrue(body.getString("message").contains(url))
        assertTrue(body.getString("raw_message").contains(url))
    }

    @Test
    fun noMediaBasePreservesOriginalUrl() {
        val body = bodyWithImages(1)
        body.getJSONArray("message").getJSONObject(0)
            .getJSONObject("data").put("url", "https://original.example/pic.jpg")
        var calls = 0
        val n = MediaUrlResolver.fillMessage(
            body,
            MediaUrlResolver.Budget(1, 1_000L),
            urlAvailable = { false },
            resolve = { calls++; error("must not call get_image when no media base is available") }
        )
        assertEquals(0, n)
        assertEquals(0, calls)
        val data = body.getJSONArray("message").getJSONObject(0).getJSONObject("data")
        assertEquals("https://original.example/pic.jpg", data.getString("url"))
    }

    @Test
    fun exhaustedNetworkBudgetStillPublishesLaterLocalImages() {
        val segments = bodyWithImages(2).getJSONArray("message")
        var networkCalls = 0
        val n = MediaUrlResolver.fillSegments(
            segments,
            MediaUrlResolver.Budget(0, 1_000L),
            allowNetwork = true,
            urlAvailable = { true },
            resolve = { networkCalls++; error("budget exhausted; network must not be called") },
            resolveLocal = { data ->
                if (data.optString("file") == "img1.jpg") {
                    "http://100.70.120.64:3001/media/later-local"
                } else {
                    ""
                }
            }
        )
        assertEquals(1, n)
        assertEquals(0, networkCalls)
        assertEquals(
            "http://100.70.120.64:3001/media/later-local",
            segments.getJSONObject(1).getJSONObject("data").getString("url")
        )
    }

    @Test
    fun accountSwitchDuringLocalLookupPreservesOriginalUrl() {
        var valid = true
        val segments = bodyWithImages(1).getJSONArray("message")
        val count = MediaUrlResolver.fillSegments(
            segments, MediaUrlResolver.Budget(0),
            urlAvailable = { true },
            stillValid = { valid },
            resolveLocal = {
                valid = false
                "http://example.test/media/stale"
            }
        )
        assertEquals(0, count)
        assertEquals("", segments.getJSONObject(0).getJSONObject("data").getString("url"))
    }
}
