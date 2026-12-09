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
}
