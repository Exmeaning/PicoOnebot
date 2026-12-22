package pico.onebot

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import pico.onebot.core.LatencyWindow
import pico.onebot.msg.MsgCodec
import pico.onebot.msg.MsgIdCounter
import pico.onebot.msg.MsgIdStore
import pico.onebot.net.EmbeddedWebui
import java.io.ByteArrayOutputStream

class HotPathRegressionTest {
    @Test fun snapshotKeepsLongIdsEscapingOrderAndWraparound() {
        val entries = List(10_000) { i ->
            val peer = when (i) {
                0 -> ""
                1 -> "群\u0000\"\\\r\n 😄".repeat(3000)
                else -> "u_$i"
            }
            MsgIdStore.Entry(i + 1, Long.MIN_VALUE + i, Long.MAX_VALUE - i, 2,
                peer, i.toLong(), 1797900000L, i % 2 == 0)
        }
        val out = ByteArrayOutputStream()
        MsgIdStore.writePayload(out, entries, Int.MAX_VALUE)
        val root = JSONObject(out.toString("UTF-8"))
        assertEquals(MsgIdCounter.RESERVE, root.getInt("counter"))
        assertEquals(MsgIdCounter.RESERVE, root.getInt("reserve"))
        val arr = root.getJSONArray("entries")
        assertEquals(entries.size, arr.length())
        entries.forEachIndexed { i, entry -> assertTrue(entry.toJson().similar(arr.getJSONObject(i))) }
        out.reset()
        MsgIdStore.writePayload(out, emptyList(), 1)
        assertEquals(0, JSONObject(out.toString("UTF-8")).getJSONArray("entries").length())
    }

    @Test fun cqRetainsMalformedTextAndDecodesOnlyOneLayer() {
        val parts = MsgCodec.parseCq("a[CQ:bad type]b[CQ:[CQ:x,k=a=b,k=&#44;&amp;#91;,=ignored,empty=]c&#44;[CQ:")
        assertEquals(3, parts.length())
        assertEquals("a[CQ:bad type]b[CQ:", parts.getJSONObject(0).getJSONObject("data").getString("text"))
        val data = parts.getJSONObject(1).getJSONObject("data")
        assertEquals(",&#91;", data.getString("k"))
        assertEquals("", data.getString("empty"))
        assertEquals(2, data.length())
        assertEquals("c&#44;[CQ:", parts.getJSONObject(2).getJSONObject("data").getString("text"))
        assertEquals(0, MsgCodec.parseCq("").length())
        val text = "[CQ:test], 😄 &amp; &#93; [ ]"
        val segments = JSONArray().put(JSONObject().put("type", "text").put("data", JSONObject().put("text", text)))
            .put(JSONObject().put("type", "face").put("data", JSONObject().put("v", text)))
        assertTrue(segments.similar(MsgCodec.parseCq(MsgCodec.toCq(segments))))
    }

    @Test fun assetReadRetriesAfterFailureAndCachesOnlyCompleteBytes() {
        val page = EmbeddedWebui(4)
        assertNull(page.read { throw java.io.IOException() })
        assertNull(page.read { ByteArray(5).inputStream() })
        val expected = byteArrayOf(1, 2, 3, 4)
        assertArrayEquals(expected, page.read { expected.inputStream() })
        assertArrayEquals(expected, page.read { error("already loaded") })
        val large = EmbeddedWebui(2_000_000)
        assertNotNull(large.read { ByteArray(1_500_000).inputStream() })
        assertNull(large.read { null })
    }

    @Test fun recentLatencyDropsOldOutliersAndCountsFailedCalls() {
        val window = LatencyWindow(4)
        assertFalse(window.stats().has("p95_us"))
        window.record(999_000)
        for (i in 1..4) window.record(i * 1000L)
        val stats = window.stats()
        assertEquals(5, stats.getInt("count"))
        assertEquals(4, stats.getInt("samples"))
        assertEquals(2, stats.getInt("p50_us"))
        assertEquals(4, stats.getInt("p95_us"))
        assertTrue(runCatching { window.measure { error("failed") } }.isFailure)
        assertEquals(6, window.stats().getInt("count"))
    }
}
