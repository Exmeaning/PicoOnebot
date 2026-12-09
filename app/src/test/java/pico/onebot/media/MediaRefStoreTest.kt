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
        assertTrue(MediaRefStore.lookup("report.pdf.tmp") is MediaRefStore.Lookup.Ambiguous)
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
}
