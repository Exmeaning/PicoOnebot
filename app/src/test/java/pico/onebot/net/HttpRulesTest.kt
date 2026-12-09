package pico.onebot.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpRulesTest {

    // 测试里不碰 Config(会拉起 Android 依赖),用一个等价的简化回环判定代替
    private val loopback: (String) -> Boolean = { h ->
        h == "localhost" || h == "::1" || h.startsWith("127.")
    }

    @Test
    fun checkTokenDistinguishesMissingAndMismatch() {
        assertEquals(HttpRules.Auth.OK, HttpRules.checkToken("", null, null))
        assertEquals(HttpRules.Auth.OK, HttpRules.checkToken("", "Bearer whatever", null))

        assertEquals(HttpRules.Auth.OK, HttpRules.checkToken("s3cret", "Bearer s3cret", null))
        assertEquals(HttpRules.Auth.OK, HttpRules.checkToken("s3cret", "bearer s3cret", null))
        assertEquals(HttpRules.Auth.OK, HttpRules.checkToken("s3cret", "s3cret", null))
        assertEquals(HttpRules.Auth.OK, HttpRules.checkToken("s3cret", null, "s3cret"))
        // 头里错、query 对:仍放行(与原逻辑一致)
        assertEquals(HttpRules.Auth.OK, HttpRules.checkToken("s3cret", "Bearer nope", "s3cret"))

        assertEquals(HttpRules.Auth.MISSING, HttpRules.checkToken("s3cret", null, null))
        assertEquals(HttpRules.Auth.MISSING, HttpRules.checkToken("s3cret", "", ""))

        assertEquals(HttpRules.Auth.MISMATCH, HttpRules.checkToken("s3cret", "Bearer nope", null))
        assertEquals(HttpRules.Auth.MISMATCH, HttpRules.checkToken("s3cret", null, "nope"))

        assertEquals(401, HttpRules.authFailStatus(HttpRules.Auth.MISSING))
        assertEquals(403, HttpRules.authFailStatus(HttpRules.Auth.MISMATCH))
    }

    @Test
    fun looksLikeJsonObjectSkipsLeadingWhitespace() {
        assertTrue(HttpRules.looksLikeJsonObject("{\"a\":1}"))
        assertTrue(HttpRules.looksLikeJsonObject(" \r\n\t{\"a\":1}"))
        assertTrue(HttpRules.looksLikeJsonObject("﻿{}"))
        assertFalse(HttpRules.looksLikeJsonObject("user_id=1&message=hi"))
        assertFalse(HttpRules.looksLikeJsonObject("[1,2]"))
        assertFalse(HttpRules.looksLikeJsonObject("   "))
        assertFalse(HttpRules.looksLikeJsonObject(""))
    }

    @Test
    fun tokenlessHostAllowsOnlyLoopbackOrBoundAddress() {
        assertTrue(HttpRules.isTrustedTokenlessHost("127.0.0.1:3001", "127.0.0.1", loopback))
        assertTrue(HttpRules.isTrustedTokenlessHost("localhost:3001", "127.0.0.1", loopback))
        assertTrue(HttpRules.isTrustedTokenlessHost("LOCALHOST", "127.0.0.1", loopback))
        assertTrue(HttpRules.isTrustedTokenlessHost("[::1]:3001", "::1", loopback))
        assertTrue(HttpRules.isTrustedTokenlessHost("127.1.2.3", "127.0.0.1", loopback))
        // 缺 Host 的只可能是非浏览器客户端,放行
        assertTrue(HttpRules.isTrustedTokenlessHost(null, "127.0.0.1", loopback))
        assertTrue(HttpRules.isTrustedTokenlessHost("", "127.0.0.1", loopback))
        // 监听自身绑定的地址
        assertTrue(HttpRules.isTrustedTokenlessHost("10.0.0.5:3001", "10.0.0.5", loopback))

        // DNS rebinding:攻击者域名解析到 127.0.0.1,Host 仍是攻击者域名
        assertFalse(HttpRules.isTrustedTokenlessHost("evil.example:3001", "127.0.0.1", loopback))
        assertFalse(HttpRules.isTrustedTokenlessHost("evil.example", "0.0.0.0", loopback))
        // 通配地址不算"自身地址"
        assertFalse(HttpRules.isTrustedTokenlessHost("0.0.0.0:3001", "0.0.0.0", loopback))
        // 畸形 Host
        assertFalse(HttpRules.isTrustedTokenlessHost("[::1", "127.0.0.1", loopback))
        assertFalse(HttpRules.isTrustedTokenlessHost("127.0.0.1:99999", "127.0.0.1", loopback))
    }

    @Test
    fun parseHostHeaderHandlesIpv6AndPorts() {
        assertEquals("example.com" to 8080, HttpRules.parseHostHeader("Example.com:8080"))
        assertEquals("example.com" to null, HttpRules.parseHostHeader("example.com"))
        assertEquals("::1" to 3001, HttpRules.parseHostHeader("[::1]:3001"))
        assertEquals("::1" to null, HttpRules.parseHostHeader("[::1]"))
        assertNull(HttpRules.parseHostHeader("[::1]x"))
        assertNull(HttpRules.parseHostHeader(""))
    }

    @Test
    fun selfIdStaleOnlyWhenLoggedInAndDifferent() {
        assertTrue(Transport.isSelfIdStale(0L, 10001L))
        assertTrue(Transport.isSelfIdStale(10001L, 10002L))
        assertFalse(Transport.isSelfIdStale(10001L, 10001L))
        // 掉线/登出期间(当前为 0)不回收,同号重登可保留连接
        assertFalse(Transport.isSelfIdStale(10001L, 0L))
        assertFalse(Transport.isSelfIdStale(0L, 0L))
    }
}
