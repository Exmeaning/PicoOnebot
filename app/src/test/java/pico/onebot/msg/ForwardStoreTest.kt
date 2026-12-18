package pico.onebot.msg

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ForwardStoreTest {

    @After
    fun tearDown() = ForwardStore.reset()

    @Test
    fun topLevelForwardUsesOwnRecordAsRootAndParent() {
        ForwardStore.put("res-top", 2, "123456", 1001L)
        val ref = ForwardStore.locate("res-top")!!
        assertEquals(2, ref.chatType)
        assertEquals("123456", ref.peerUid)
        assertEquals(1001L, ref.rootMsgId)
        assertEquals(1001L, ref.parentMsgId)
    }

    @Test
    fun nestedForwardInheritsRootContextAndKeepsInnerRecordAsParent() {
        val root = ForwardStore.Root(2, "123456", 1001L)
        ForwardStore.withRoot(root) {
            // 内层记录的会话字段可能是空/别的,msgId 是内层记录自己的
            ForwardStore.put("res-inner", 1, "u_inner", 2002L)
        }
        val ref = ForwardStore.locate("res-inner")!!
        assertEquals(2, ref.chatType)
        assertEquals("123456", ref.peerUid)
        assertEquals(1001L, ref.rootMsgId)
        assertEquals(2002L, ref.parentMsgId)
    }

    @Test
    fun rootContextIsRestoredAfterBlock() {
        val outer = ForwardStore.Root(2, "g1", 1L)
        val inner = ForwardStore.Root(2, "g2", 2L)
        ForwardStore.withRoot(outer) {
            ForwardStore.withRoot(inner) { ForwardStore.put("a", 1, "x", 10L) }
            ForwardStore.put("b", 1, "x", 11L)
        }
        ForwardStore.put("c", 1, "x", 12L)
        assertEquals(2L, ForwardStore.locate("a")!!.rootMsgId)
        assertEquals(1L, ForwardStore.locate("b")!!.rootMsgId)
        assertEquals(12L, ForwardStore.locate("c")!!.rootMsgId)
        assertEquals("x", ForwardStore.locate("c")!!.peerUid)
    }

    @Test
    fun emptyResIdOrZeroMsgIdIgnored() {
        ForwardStore.put("", 2, "g", 1L)
        ForwardStore.put("z", 2, "g", 0L)
        assertNull(ForwardStore.locate("z"))
        assertEquals(0, ForwardStore.size())
    }

    @Test
    fun cardCopyDoesNotOverrideOriginalSource() {
        ForwardStore.put("res-x", 2, "groupA", 1L)
        ForwardStore.put("res-x", 2, "groupB", 2L, keepExisting = true)
        assertEquals("groupA", ForwardStore.locate("res-x")!!.peerUid)
        ForwardStore.put("res-y", 2, "groupB", 3L, keepExisting = true)
        assertEquals("groupB", ForwardStore.locate("res-y")!!.peerUid)
    }

    @Test
    fun staleForwardCannotCreateOrReplaceMapping() {
        ForwardStore.put("root", 2, "current", 1001L)
        ForwardStore.put("root", 2, "old", 2001L, expectedEpoch = -1)
        ForwardStore.put("nested", 2, "old", 2002L, expectedEpoch = -1)
        assertEquals(1001L, ForwardStore.locate("root")!!.rootMsgId)
        assertNull(ForwardStore.locate("nested"))
    }
}
