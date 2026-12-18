package pico.onebot.action

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GroupBanRulesTest {

    @Test
    fun omittedDurationUsesOneBotDefault() {
        assertEquals(1800, GroupBanRules.resolve(false, null))
        assertEquals(1800, GroupBanRules.resolve(false, "ignored"))
    }

    @Test
    fun zeroAndPositiveDurationsAreAccepted() {
        assertEquals(0, GroupBanRules.resolve(true, 0))
        assertEquals(1, GroupBanRules.resolve(true, 1L))
        assertEquals(600, GroupBanRules.resolve(true, " 600 "))
        assertEquals(Int.MAX_VALUE, GroupBanRules.resolve(true, Int.MAX_VALUE))
    }

    @Test
    fun invalidValuesAreNotSilentlyTurnedIntoUnban() {
        assertNull(GroupBanRules.resolve(true, -1))
        assertNull(GroupBanRules.resolve(true, "-1"))
        assertNull(GroupBanRules.resolve(true, Int.MAX_VALUE.toLong() + 1L))
        assertNull(GroupBanRules.resolve(true, Long.MAX_VALUE))
        assertNull(GroupBanRules.resolve(true, 1.5))
        assertNull(GroupBanRules.resolve(true, "abc"))
        assertNull(GroupBanRules.resolve(true, ""))
        assertNull(GroupBanRules.resolve(true, null))
        assertNull(GroupBanRules.resolve(true, Double.NaN))
        assertNull(GroupBanRules.resolve(true, Double.POSITIVE_INFINITY))
    }
}
