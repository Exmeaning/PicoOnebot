package pico.onebot.action

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JsonParamRulesTest {

    @Test
    fun decimalNumbersAreNotTruncated() {
        assertNull(JsonParamRules.strictLong(100.7))
        assertNull(JsonParamRules.strictLong("23456.8"))
        assertNull(JsonParamRules.strictLong("2.9"))
        assertEquals(100L, JsonParamRules.strictLong(100))
        assertEquals(23456L, JsonParamRules.strictLong("23456"))
        assertEquals(100L, JsonParamRules.strictLong(100.0))
    }

    @Test
    fun booleanStringsMustBeTrueOrFalse() {
        assertEquals(true, JsonParamRules.strictBool(true))
        assertEquals(false, JsonParamRules.strictBool("false"))
        assertEquals(true, JsonParamRules.strictBool(" TRUE "))
        // 之前 optBoolean("1") 回落成 false，会误执行 quitGroup。
        assertNull(JsonParamRules.strictBool("1"))
        assertNull(JsonParamRules.strictBool("0"))
        assertNull(JsonParamRules.strictBool("yes"))
        assertNull(JsonParamRules.strictBool(1))
        assertNull(JsonParamRules.strictBool(null))
    }
}
