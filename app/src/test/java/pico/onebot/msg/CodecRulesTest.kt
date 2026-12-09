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
    }

    @Test
    fun forgedOrInternalHostsRejected() {
        assertFalse(CodecRules.isTrustedMediaUrl("http://10.0.0.1/x"))
        assertFalse(CodecRules.isTrustedMediaUrl("http://192.168.1.1:8080/x"))
        assertFalse(CodecRules.isTrustedMediaUrl("http://evilqq.com/x"))
        assertFalse(CodecRules.isTrustedMediaUrl("http://qq.com.evil.net/x"))
        // 不放开整个 qq.com / qq.com.cn:业务子域太多,有开放跳转就能绕过
        assertFalse(CodecRules.isTrustedMediaUrl("https://qq.com/x"))
        assertFalse(CodecRules.isTrustedMediaUrl("https://some-biz.qq.com/redirect?url=http://172.17.0.1/"))
        assertFalse(CodecRules.isTrustedMediaUrl("https://evil.nt.qq.com.cn/x"))
        assertFalse(CodecRules.isTrustedMediaUrl("https://xmultimedia.nt.qq.com.cn/x"))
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

    private fun ip(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    @Test
    fun privateNetworkAddressDetection() {
        assertTrue(CodecRules.isPrivateNetworkAddress(ip(10, 1, 2, 3)))
        assertTrue(CodecRules.isPrivateNetworkAddress(ip(172, 17, 0, 1)))
        assertTrue(CodecRules.isPrivateNetworkAddress(ip(172, 31, 255, 255)))
        assertFalse(CodecRules.isPrivateNetworkAddress(ip(172, 32, 0, 1)))
        assertTrue(CodecRules.isPrivateNetworkAddress(ip(192, 168, 0, 1)))
        assertTrue(CodecRules.isPrivateNetworkAddress(ip(100, 64, 0, 1)))
        assertTrue(CodecRules.isPrivateNetworkAddress(ip(100, 127, 0, 1)))
        assertFalse(CodecRules.isPrivateNetworkAddress(ip(100, 128, 0, 1)))
        assertTrue(CodecRules.isPrivateNetworkAddress(ip(198, 19, 0, 1)))
        assertFalse(CodecRules.isPrivateNetworkAddress(ip(183, 47, 101, 192)))
        // fd00::1 ULA
        assertTrue(CodecRules.isPrivateNetworkAddress(ip(0xfd, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)))
        // ::ffff:172.17.0.1
        assertTrue(CodecRules.isPrivateNetworkAddress(ip(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, 172, 17, 0, 1)))
        // 64:ff9b::10.0.0.1
        assertTrue(CodecRules.isPrivateNetworkAddress(ip(0, 0x64, 0xff, 0x9b, 0, 0, 0, 0, 0, 0, 0, 0, 10, 0, 0, 1)))
        // 2408:: 公网
        assertFalse(CodecRules.isPrivateNetworkAddress(ip(0x24, 0x08, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)))
    }
}
