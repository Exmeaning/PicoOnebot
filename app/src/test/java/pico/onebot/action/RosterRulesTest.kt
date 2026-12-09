package pico.onebot.action

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RosterRulesTest {

    @Test
    fun kernelErrorAlwaysRefetches() {
        // code=4 "Data Not Existed!":本地成员库里根本没有这个群
        assertTrue(RosterRules.shouldForceRefetchMembers(4, 0, 0))
        assertTrue(RosterRules.shouldForceRefetchMembers(4, 0, 111))
        assertTrue(RosterRules.shouldForceRefetchMembers(-1, 50, 50))
    }

    @Test
    fun obviouslyShortListRefetches() {
        // 生产实测:1601 人群回 3 人,111 人群回 1 人
        assertTrue(RosterRules.shouldForceRefetchMembers(0, 3, 1601))
        assertTrue(RosterRules.shouldForceRefetchMembers(0, 1, 111))
        assertTrue(RosterRules.shouldForceRefetchMembers(0, 0, 5))
        assertTrue(RosterRules.shouldForceRefetchMembers(0, 2, 3))
    }

    @Test
    fun nearlyCompleteOrUnknownDoesNotRefetch() {
        // 人数快照会因进退群有出入,差几个人不值得强刷全量
        assertFalse(RosterRules.shouldForceRefetchMembers(0, 105, 111))
        assertFalse(RosterRules.shouldForceRefetchMembers(0, 1601, 1601))
        assertFalse(RosterRules.shouldForceRefetchMembers(0, 120, 111))
        // 不知道群人数时没有比较基准,code=0 就照单全收
        assertFalse(RosterRules.shouldForceRefetchMembers(0, 1, 0))
    }

    @Test
    fun firstPositivePicksFirstNonZeroAndSkipsLaterSources() {
        var touched = false
        val v = RosterRules.firstPositive({ 0L }, { 12345L }, { touched = true; 999L })
        assertEquals(12345L, v)
        assertFalse(touched)
    }

    @Test
    fun firstPositiveTreatsThrowingSourceAsMissing() {
        assertEquals(7L, RosterRules.firstPositive({ throw IllegalStateException() }, { -1L }, { 7L }))
        assertEquals(0L, RosterRules.firstPositive({ 0L }, { 0L }))
    }

    @Test
    fun onlyFullPushesCountAsFullGroupList() {
        assertTrue(RosterRules.isFullGroupListPush("GETALL", false))
        assertTrue(RosterRules.isFullGroupListPush("REFRESHALL", true))
        // 增量推送只带个别群,不能据此判定"不在群列表里"
        assertFalse(RosterRules.isFullGroupListPush("MODIFIED", true))
        assertFalse(RosterRules.isFullGroupListPush("REMOVE", true))
        assertFalse(RosterRules.isFullGroupListPush("", true))
        // NOTHINGCHANGE 说明不了我们的快照完整(快照可能只来自增量推送)
        assertFalse(RosterRules.isFullGroupListPush("NOTHINGCHANGE", true))
        assertFalse(RosterRules.isFullGroupListPush("NOTHINGCHANGE", false))
    }

    @Test
    fun throttleCooldown() {
        var now = 1_000_000L
        val t = ForceFetchThrottle(cooldownMs = 600_000L, clock = { now })
        assertTrue(t.mayAutoForce(1L))
        t.markForced(1L)
        assertFalse(t.mayAutoForce(1L))
        assertTrue(t.mayAutoForce(2L))
        now += 599_999L
        assertFalse(t.mayAutoForce(1L))
        now += 1L
        assertTrue(t.mayAutoForce(1L))
        t.markForced(1L)
        t.clear()
        assertTrue(t.mayAutoForce(1L))
    }

    @Test
    fun throttleSaturationTiedToKnownCount() {
        val t = ForceFetchThrottle()
        assertFalse(t.isSaturated(1L, 100))
        t.markSaturated(1L, 100)
        assertTrue(t.isSaturated(1L, 100))
        // 已知人数变了(快照更新),重新比较
        assertFalse(t.isSaturated(1L, 120))
        // 不知道人数时不记、也不算
        t.markSaturated(2L, 0)
        assertFalse(t.isSaturated(2L, 0))
    }
}
