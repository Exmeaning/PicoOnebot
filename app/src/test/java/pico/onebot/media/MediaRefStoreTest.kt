package pico.onebot.media

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MediaRefStoreTest {

    private fun ref(peer: String, msgId: Long, elementId: Long, name: String, md5: String = "") =
        MediaRefStore.Ref(2, peer, msgId, elementId, 3, "", name, 1L, md5 = md5)

    @Before
    fun setUp() = MediaRefStore.reset()

    @After
    fun tearDown() = MediaRefStore.reset()

    @Test
    fun strongKeysStillLastWriteWins() {
        val a = ref("g1", 1, 11, "A.jpg")
        val b = ref("g2", 2, 22, "A.jpg")
        MediaRefStore.put(a, "A.jpg", "md5a")
        MediaRefStore.put(b, "A.jpg")
        assertSame(b, MediaRefStore.get("A.jpg"))
        assertSame(b, MediaRefStore.get("A.jpg.png"))
        assertSame(a, MediaRefStore.get("md5a"))
    }

    @Test
    fun sameUserFileNameInTwoChatsIsAmbiguous() {
        val a = ref("g1", 1, 11, "report.pdf", "aaaa")
        val b = ref("g2", 2, 22, "report.pdf", "bbbb")
        MediaRefStore.put(a, listOf("uuid-a", "11"), listOf("report.pdf"))
        assertSame(a, MediaRefStore.get("report.pdf"))
        MediaRefStore.put(b, listOf("uuid-b", "22"), listOf("report.pdf"))

        val r = MediaRefStore.lookup("report.pdf")
        assertTrue(r is MediaRefStore.Lookup.Ambiguous)
        assertEquals(2, (r as MediaRefStore.Lookup.Ambiguous).count)
        assertNull(MediaRefStore.get("report.pdf"))
        assertEquals("report.pdf", r.key)
        // 去扩展名回退不落到弱键上:report.pdf.tmp 不该命中别人起名叫 report.pdf 的文件
        assertTrue(MediaRefStore.lookup("report.pdf.tmp") === MediaRefStore.Lookup.Miss)
        // 唯一键不受影响
        assertSame(a, MediaRefStore.get("uuid-a"))
        assertSame(b, MediaRefStore.get("22"))
    }

    @Test
    fun sameContentOrRedecodedElementIsNotAmbiguous() {
        val a = ref("g1", 1, 11, "report.pdf", "AAAA")
        val b = ref("g2", 2, 22, "report.pdf", "aaaa")
        MediaRefStore.put(a, emptyList(), listOf("report.pdf"))
        MediaRefStore.put(b, emptyList(), listOf("report.pdf"))
        assertSame(b, MediaRefStore.get("report.pdf"))

        MediaRefStore.reset()
        val c = ref("g1", 1, 11, "x.mp4")
        val c2 = ref("g1", 1, 11, "x.mp4")
        MediaRefStore.put(c, emptyList(), listOf("x.mp4"))
        MediaRefStore.put(c2, emptyList(), listOf("x.mp4"))
        assertSame(c2, MediaRefStore.get("x.mp4"))
    }

    @Test
    fun unknownMd5WithTwoCandidatesIsAmbiguous() {
        MediaRefStore.put(ref("g1", 1, 11, "a.txt"), emptyList(), listOf("a.txt"))
        MediaRefStore.put(ref("g2", 2, 22, "a.txt"), emptyList(), listOf("a.txt"))
        assertTrue(MediaRefStore.lookup("a.txt") is MediaRefStore.Lookup.Ambiguous)
        assertTrue(MediaRefStore.lookup("nope") === MediaRefStore.Lookup.Miss)
    }

    @Test
    fun bareNameFallbackSkipsWeakKey() {
        val a = ref("g1", 1, 11, "report")
        MediaRefStore.put(a, emptyList(), listOf("report"))
        assertSame(a, MediaRefStore.get("report"))
        assertNull(MediaRefStore.get("report.pdf"))
        // 唯一键的去扩展名回退照旧
        MediaRefStore.put(a, "ABCDEF")
        assertSame(a, MediaRefStore.get("ABCDEF.jpg"))
    }

    @Test
    fun lookupFirstPrefersEarlierUniqueKeyAndReportsRealAmbiguousKey() {
        val a = ref("g1", 1, 11, "report.pdf", "aaaa")
        val b = ref("g2", 2, 22, "report.pdf", "bbbb")
        MediaRefStore.put(a, listOf("uuid-a", "11"), listOf("report.pdf"))
        // 只有一个候选时文件名也会唯一命中;file_id 排在前面才不会被它盖过
        MediaRefStore.put(b, listOf("uuid-b", "22"), emptyList())
        assertSame(a, MediaRefStore.get("report.pdf"))
        val hit = MediaRefStore.lookupFirst(listOf("uuid-b", "report.pdf"))
        assertSame(b, (hit as MediaRefStore.Lookup.Hit).ref)

        MediaRefStore.put(b, emptyList(), listOf("report.pdf"))
        val amb = MediaRefStore.lookupFirst(listOf("", "nope", "report.pdf"))
        assertEquals("report.pdf", (amb as MediaRefStore.Lookup.Ambiguous).key)
        assertSame(a, (MediaRefStore.lookupFirst(listOf("nope", "uuid-a", "report.pdf")) as MediaRefStore.Lookup.Hit).ref)
        assertTrue(MediaRefStore.lookupFirst(listOf(null, "nope")) === MediaRefStore.Lookup.Miss)
    }
}
