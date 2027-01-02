package pico.onebot.kernel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupMemberCacheTest {

    private val refresh = 1_000L
    private val retry = 300L

    private fun cache(capacity: Int = 100, pendingCap: Int = 100) =
        GroupMemberCache(capacity, refresh, retry, pendingCap)

    @Test
    fun missSchedulesExactlyOneLookupUntilRetryWindowPasses() {
        val c = cache()

        val first = c.get(10L, "u1", nowNs = 0L)
        assertNull(first.member)
        assertTrue(first.scheduled)
        assertEquals(1, c.pendingCount())

        // 还在待查队列里:不重复排
        assertFalse(c.get(10L, "u1", nowNs = 1L).scheduled)
        assertEquals(1, c.pendingCount())

        // 已经取走去查了、但内核没给结果:重试窗口内不再问
        assertEquals(10L to listOf("u1"), c.takeBatch(30))
        assertEquals(0, c.pendingCount())
        assertFalse(c.get(10L, "u1", nowNs = retry - 1).scheduled)
        assertEquals(0, c.pendingCount())

        // 窗口过了才允许再问一次
        assertTrue(c.get(10L, "u1", nowNs = retry).scheduled)
        assertEquals(1, c.pendingCount())
    }

    @Test
    fun freshEntryIsReturnedWithoutLookupAndStaleEntryIsReturnedWithOne() {
        val c = cache()
        c.put(10L, "u1", "admin", "头衔", nowNs = 0L)

        val fresh = c.get(10L, "u1", nowNs = refresh - 1)
        assertEquals("admin", fresh.member?.role)
        assertEquals("头衔", fresh.member?.title)
        assertFalse(fresh.scheduled)
        assertEquals(0, c.pendingCount())

        // 陈旧:旧值照样返回(不能因为要刷新就把管理员降回 member),同时排一次重查
        val stale = c.get(10L, "u1", nowNs = refresh)
        assertEquals("admin", stale.member?.role)
        assertTrue(stale.scheduled)

        // 重查的结果写回来之后又是新鲜的
        c.takeBatch(30)
        c.put(10L, "u1", "member", "", nowNs = refresh + 5)
        val after = c.get(10L, "u1", nowNs = refresh + 6)
        assertEquals("member", after.member?.role)
        assertFalse(after.scheduled)
    }

    @Test
    fun sameUidInDifferentGroupsIsKeptApart() {
        val c = cache()
        c.put(10L, "u1", "owner", "", nowNs = 0L)
        c.put(20L, "u1", "member", "", nowNs = 0L)

        assertEquals("owner", c.get(10L, "u1", nowNs = 1L).member?.role)
        assertEquals("member", c.get(20L, "u1", nowNs = 1L).member?.role)
        assertNull(c.get(30L, "u1", nowNs = 1L, allowLookup = false).member)

        c.remove(10L, "u1")
        assertNull(c.get(10L, "u1", nowNs = 2L, allowLookup = false).member)
        assertNotNull(c.get(20L, "u1", nowNs = 2L, allowLookup = false).member)
    }

    @Test
    fun lookupDisabledNeverSchedules() {
        val c = cache()
        assertFalse(c.get(10L, "u1", nowNs = 0L, allowLookup = false).scheduled)

        c.put(10L, "u2", "admin", "", nowNs = 0L)
        val stale = c.get(10L, "u2", nowNs = refresh * 10, allowLookup = false)
        assertEquals("admin", stale.member?.role)
        assertFalse(stale.scheduled)

        assertEquals(0, c.pendingCount())
        assertNull(c.takeBatch(30))
    }

    @Test
    fun invalidKeysAreIgnored() {
        val c = cache()
        c.put(0L, "u1", "admin", "", nowNs = 0L)
        c.put(10L, "", "admin", "", nowNs = 0L)
        assertEquals(0, c.size())

        assertFalse(c.get(0L, "u1", nowNs = 0L).scheduled)
        assertFalse(c.get(10L, "", nowNs = 0L).scheduled)
        assertEquals(0, c.pendingCount())
    }

    @Test
    fun takeBatchGroupsByGroupAndRespectsMax() {
        val c = cache()
        for (i in 1..5) c.get(10L, "a$i", nowNs = 0L)
        for (i in 1..2) c.get(20L, "b$i", nowNs = 0L)
        assertEquals(7, c.pendingCount())

        // 先来的群先出,一批不超过上限,同一批只属于一个群
        assertEquals(10L to listOf("a1", "a2", "a3"), c.takeBatch(3))
        assertEquals(4, c.pendingCount())
        assertEquals(10L to listOf("a4", "a5"), c.takeBatch(3))
        assertEquals(20L to listOf("b1", "b2"), c.takeBatch(3))
        assertEquals(0, c.pendingCount())
        assertNull(c.takeBatch(3))
    }

    @Test
    fun pendingQueueIsCapped() {
        val c = cache(pendingCap = 3)
        for (i in 1..3) assertTrue(c.get(10L, "u$i", nowNs = 0L).scheduled)

        // 满了:这一条不排,也不记"问过",腾出位置后可以立刻再排
        assertFalse(c.get(10L, "u4", nowNs = 0L).scheduled)
        assertEquals(3, c.pendingCount())

        c.takeBatch(30)
        assertTrue(c.get(10L, "u4", nowNs = 1L).scheduled)
    }

    @Test
    fun capacityEvictsLeastRecentlyReadMember() {
        val c = cache(capacity = 2)
        c.put(10L, "u1", "owner", "", nowNs = 0L)
        c.put(10L, "u2", "admin", "", nowNs = 0L)

        // 读一下 u1,让 u2 成为最久没被读的
        assertNotNull(c.get(10L, "u1", nowNs = 1L).member)
        c.put(10L, "u3", "member", "", nowNs = 2L)

        assertEquals(2, c.size())
        assertNotNull(c.get(10L, "u1", nowNs = 3L, allowLookup = false).member)
        assertNull(c.get(10L, "u2", nowNs = 3L, allowLookup = false).member)
        assertNotNull(c.get(10L, "u3", nowNs = 3L, allowLookup = false).member)
    }

    @Test
    fun clearDropsMembersPendingAndRetryHistory() {
        val c = cache()
        c.put(10L, "u1", "admin", "", nowNs = 0L)
        c.get(10L, "u2", nowNs = 0L)
        c.takeBatch(30)
        c.get(10L, "u3", nowNs = 0L)

        c.clear()

        assertEquals(0, c.size())
        assertEquals(0, c.pendingCount())
        assertNull(c.takeBatch(30))
        // 切号之后旧会话的"刚问过"不该拦住新会话的查询
        assertTrue(c.get(10L, "u2", nowNs = 1L).scheduled)
    }

    @Test
    fun nickIsStoredAlongsideRole() {
        val c = cache()
        c.put(10L, "u1", "admin", "", nowNs = 0L, nick = "真实昵称")
        assertEquals("真实昵称", c.get(10L, "u1", nowNs = 1L).member?.nick)
        // 旧调用方不传 nick 时为空串,群昵称会继续往后回退
        c.put(10L, "u2", "member", "", nowNs = 0L)
        assertEquals("", c.get(10L, "u2", nowNs = 1L).member?.nick)
    }

    @Test fun pushAndDeleteCancelOnlyMatchingQueuedLookups() {
        val c = cache()
        for (uid in listOf("a", "b", "c")) c.get(1, uid, 1)
        c.get(2, "a", 1)
        c.put(1, "a", "admin", "", 2)
        c.remove(1, "b")
        assertEquals(2, c.pendingCount())
        assertEquals(2L, c.cancelledCount())
        assertEquals(1L to listOf("c"), c.takeBatch(30))
        assertEquals(2L to listOf("a"), c.takeBatch(30))
        assertNull(c.takeBatch(30))
    }

    @Test fun memoryTrimKeepsRecentMemberAndOutstandingLookup() {
        val c = cache()
        c.put(1, "a", "owner", "", 1)
        c.put(1, "b", "admin", "", 1)
        c.get(1, "a", 2)
        c.get(1, "c", 2)
        c.trim()
        assertEquals(1, c.size())
        assertEquals("owner", c.get(1, "a", 3, false).member?.role)
        assertNull(c.get(1, "b", 3, false).member)
        assertEquals(1L to listOf("c"), c.takeBatch(10))
        assertFalse(c.get(1, "c", 3).scheduled)
    }
}
