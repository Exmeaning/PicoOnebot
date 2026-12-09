package pico.onebot.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MaskedSecretGuardTest {

    @Test
    fun outboundSameUrlRestores() {
        assertTrue(MaskedSecretGuard.mayRestore("wsClients", "ws://127.0.0.1:8080/onebot/v11/ws", "ws://127.0.0.1:8080/onebot/v11/ws"))
        // 前后空白与 validateNetwork 一样忽略,WebUI 提交里多个空格不该被当成改地址
        assertTrue(MaskedSecretGuard.mayRestore("httpClients", "http://bot:8080/ ", " http://bot:8080/"))
    }

    @Test
    fun outboundChangedUrlRefuses() {
        assertFalse(MaskedSecretGuard.mayRestore("wsClients", "ws://127.0.0.1:8080/ws", "ws://evil.example:8080/ws"))
        assertFalse(MaskedSecretGuard.mayRestore("httpClients", "http://bot:8080/", "http://bot:8081/"))
    }

    @Test
    fun outboundUnknownOldTargetRefuses() {
        // 损坏恢复时抠不出旧 url:不知道原来发往哪,就不能把真值发往新地址
        assertFalse(MaskedSecretGuard.mayRestore("wsClients", null, "ws://evil.example/ws"))
        assertFalse(MaskedSecretGuard.mayRestore("httpClients", "", "http://evil.example/"))
    }

    @Test
    fun serversIgnoreTarget() {
        // 正向监听的 token 只校验来访者,不外发;改 host/port 不涉及泄露
        assertTrue(MaskedSecretGuard.mayRestore("wsServers", null, null))
        assertTrue(MaskedSecretGuard.mayRestore("httpServers", "a", "b"))
    }
}
