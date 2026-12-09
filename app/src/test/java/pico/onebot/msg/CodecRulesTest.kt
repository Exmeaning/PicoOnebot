package pico.onebot.msg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodecRulesTest {

    @Test
    fun trustedHostsAccepted() {
        assertTrue(CodecRules.isTrustedMediaUrl("https://gchat.qpic.cn/gchatpic_new/0/0-0-ABC/0"))
        assertTrue(CodecRules.isTrustedMediaUrl("https://multimedia.nt.qq.com.cn/download?appid=1407&fileid=x&rkey=y"))
        assertTrue(CodecRules.isTrustedMediaUrl("http://c2cpicdw.qpic.cn/offpic_new/0/x/0"))
        assertTrue(CodecRules.isTrustedMediaUrl("https://GCHAT.QPIC.CN:443/x"))
        assertTrue(CodecRules.isTrustedMediaUrl("https://qq.com"))
    }

    @Test
    fun forgedOrInternalHostsRejected() {
        assertFalse(CodecRules.isTrustedMediaUrl("http://10.0.0.1/x"))
        assertFalse(CodecRules.isTrustedMediaUrl("http://192.168.1.1:8080/x"))
        assertFalse(CodecRules.isTrustedMediaUrl("http://evilqq.com/x"))
        assertFalse(CodecRules.isTrustedMediaUrl("http://qq.com.evil.net/x"))
        assertFalse(CodecRules.isTrustedMediaUrl("https://gchat.qpic.cn@10.0.0.1/x"))
        assertFalse(CodecRules.isTrustedMediaUrl("https://gchat.qpic.cn:6379/x"))
        assertFalse(CodecRules.isTrustedMediaUrl("https://evil.net\\@gchat.qpic.cn/x"))
        assertFalse(CodecRules.isTrustedMediaUrl("https://[::1]/x"))
        assertFalse(CodecRules.isTrustedMediaUrl("https://gchat.qpic.cn./x"))
        assertFalse(CodecRules.isTrustedMediaUrl("ftp://gchat.qpic.cn/x"))
        assertFalse(CodecRules.isTrustedMediaUrl(""))
    }

    @Test
    fun picUrlFiltersAndCompletesPath() {
        assertEquals("https://gchat.qpic.cn/gchatpic_new/1/x/0", CodecRules.picUrl("/gchatpic_new/1/x/0"))
        assertEquals("", CodecRules.picUrl("//evil.net/x"))
        assertEquals("", CodecRules.picUrl("http://172.17.0.1:5700/get_status"))
        assertEquals("", CodecRules.picUrl("garbage"))
        assertEquals("", CodecRules.picUrl(null))
        assertEquals("https://gchat.qpic.cn/x", CodecRules.picUrl("  https://gchat.qpic.cn/x "))
    }

    @Test
    fun legacyGroupPicUrlNeedsRealMd5() {
        assertEquals(
            "https://gchat.qpic.cn/gchatpic_new/0/0-0-0123456789ABCDEF0123456789ABCDEF/0",
            CodecRules.legacyGroupPicUrl("0123456789abcdef0123456789abcdef")
        )
        assertEquals("", CodecRules.legacyGroupPicUrl(""))
        assertEquals("", CodecRules.legacyGroupPicUrl(null))
        assertEquals("", CodecRules.legacyGroupPicUrl("xyz"))
        assertEquals("", CodecRules.legacyGroupPicUrl("0123456789abcdef0123456789abcdeg"))
    }

    @Test
    fun atNameRoundTripDoesNotDoubleAt() {
        assertEquals("小明", CodecRules.atName("@小明"))
        assertEquals("小明", CodecRules.atName("小明"))
        assertEquals("@小明", CodecRules.atName("@@小明"))
        assertEquals("", CodecRules.atName(null))

        assertEquals("@小明", CodecRules.atContent("123", "小明"))
        // 旧版本上报的 name 带 "@",原样回传不能变成 "@@小明"
        assertEquals("@小明", CodecRules.atContent("123", "@小明"))
        assertEquals("@123", CodecRules.atContent("123", ""))
        assertEquals("@小明", CodecRules.atContent("123", CodecRules.atName("@小明")))
    }

    @Test
    fun locatorDetection() {
        assertTrue(CodecRules.isMediaLocator("base64://AAAA"))
        assertTrue(CodecRules.isMediaLocator("HTTPS://x"))
        assertTrue(CodecRules.isMediaLocator("file:///sdcard/a.jpg"))
        assertTrue(CodecRules.isMediaLocator("/data/a.jpg"))
        assertFalse(CodecRules.isMediaLocator("ABCDEF.jpg"))
        assertFalse(CodecRules.isMediaLocator("report.pdf"))
    }
}
