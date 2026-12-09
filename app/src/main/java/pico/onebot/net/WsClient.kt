package pico.onebot.net

import android.os.Build
import android.util.Base64
import androidx.annotation.RequiresApi
import pico.onebot.core.Config
import pico.onebot.core.PicoLog
import pico.onebot.kernel.KernelGate
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 反向 WebSocket:由本端连出去(穿 NAT,真机部署的现实选项)。
 * 支持 `ws://` 与 `wss://`(带 TLS SNI 与主机名校验),断线指数退避重连,直到 [stop]。
 */
class WsClient(
    private val url: String,
    private val accessToken: String,
    private val server: HttpServer,
    private val reconnectInterval: Long = 3000,
    /** 对应的网络配置项 id,WebUI 按它回报这条反向连接的真实状态。 */
    private val configId: String = ""
) {

    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_HANDSHAKE_HEADERS = 64
        private const val MAX_HANDSHAKE_HEADER_BYTES = 32 * 1024
        private const val STABLE_CONN_MS = 5_000L
        /** 未登录时等待登录的轮询上限;状态机变化会提前唤醒,这只是兜底(AppRuntime 登录不一定伴随状态迁移)。 */
        private const val LOGIN_POLL_MS = 1_000L
        /** 因 self_id 变化被回收后,至少隔这么久再重连,登录状态抖动时不至于形成重连风暴。 */
        private const val SELF_ID_RECYCLE_MIN_GAP_MS = 1_000L
        private val rng = SecureRandom()

        private fun hasCrLf(s: String): Boolean = s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0

        private fun isIpLiteral(host: String): Boolean {
            val h = host.trim().removePrefix("[").removeSuffix("]")
            if (h.isEmpty()) return false
            if (h.contains(':')) return true
            val parts = h.split('.')
            return parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }
        }

        fun safeUrl(raw: String): String = try {
            val u = URI(raw)
            val scheme = u.scheme ?: ""
            val host = u.host ?: ""
            val portPart = if (u.port > 0) ":${u.port}" else ""
            val pathPart = u.rawPath ?: ""
            if (scheme.isNotEmpty() && host.isNotEmpty()) "$scheme://$host$portPart$pathPart"
            else redactUrlFallback(raw)
        } catch (_: Throwable) {
            redactUrlFallback(raw)
        }

        private fun redactUrlFallback(raw: String): String {
            val noQuery = raw.substringBefore('?').substringBefore('#')
            val schemeEnd = noQuery.indexOf("://")
            if (schemeEnd < 0) return noQuery
            val authStart = schemeEnd + 3
            val pathStart = noQuery.indexOf('/', authStart).let { if (it < 0) noQuery.length else it }
            val authority = noQuery.substring(authStart, pathStart)
            val atIdx = authority.lastIndexOf('@')
            if (atIdx < 0) return noQuery
            return noQuery.substring(0, authStart) + authority.substring(atIdx + 1) + noQuery.substring(pathStart)
        }

        private fun sanitizeError(t: Throwable, rawUrl: String, redactedUrl: String): String {
            val rawMsg = if (t is URISyntaxException) t.reason else (t.message ?: "")
            val scrubbed = if (rawUrl.isNotEmpty() && rawMsg.contains(rawUrl)) {
                rawMsg.replace(rawUrl, redactedUrl)
            } else {
                rawMsg
            }
            return if (scrubbed.isEmpty()) t.javaClass.simpleName else t.javaClass.simpleName + " " + scrubbed
        }
    }

    @Volatile
    private var running = false

    @Volatile
    private var conn: WsConn? = null

    /** 握手完成且尚未断开才算连上 —— 配置里 enabled 不等于连上了。 */
    val connected: Boolean get() = conn?.closed == false

    /** 当前这条连接建立的时刻;没连上是 0。 */
    @Volatile
    var connectedAt: Long = 0
        private set

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var transportEpoch: Long = -1L

    private var worker: Thread? = null

    /** 等待登录时的唤醒信号:状态机一变就 notify,省得干等满一个轮询周期。 */
    private val loginSignal = Object()

    private var unsubscribeState: (() -> Unit)? = null

    @Synchronized
    fun start() {
        if (running) return
        transportEpoch = Transport.currentEpoch()
        running = true
        unsubscribeState = KernelGate.addStateListener {
            synchronized(loginSignal) { loginSignal.notifyAll() }
        }
        worker = Thread({ loop() }, "pico-rws").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun stop() {
        running = false
        unsubscribeState?.invoke()
        unsubscribeState = null
        synchronized(loginSignal) { loginSignal.notifyAll() }
        connectedAt = 0
        conn?.close()
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        worker?.interrupt()
        worker = null
    }

    private fun loop() {
        val minBackoff = reconnectInterval.coerceAtLeast(100)
        var backoff = minBackoff
        val maxBackoff = Config.long("reverse_reconnect_max_ms", 60000).coerceAtLeast(minBackoff)
        val redactedUrl = safeUrl(url)
        while (running) {
            // 未登录时 self_id 只能是 0:握手带 X-Self-ID: 0 会让 NoneBot 建出 Bot "0"、
            // AstrBot/aiocqhttp 按真实 QQ 号找不到连接,而且登录后也不会纠正。所以先等登录。
            val selfId = awaitLogin() ?: return
            var establishedAtNanos: Long? = null
            var failed = false
            try {
                establishedAtNanos = connectOnce(redactedUrl, selfId)
            } catch (t: Throwable) {
                failed = true
                if (running) PicoLog.w("reverse ws $redactedUrl failed: " + sanitizeError(t, url, redactedUrl))
            } finally {
                try {
                    socket?.close()
                } catch (_: Throwable) {
                }
                socket = null
            }
            if (!running) return
            val lastedMs = if (establishedAtNanos != null) {
                ((System.nanoTime() - establishedAtNanos) / 1_000_000L).coerceAtLeast(0L)
            } else {
                0L
            }
            var sleepMs = if (!failed && lastedMs >= STABLE_CONN_MS) {
                backoff = minBackoff
                200L
            } else {
                val cur = backoff
                backoff = minOf(backoff * 2, maxBackoff)
                val jitterBound = minOf(cur / 4, 1_000L).toInt()
                val jitter = if (jitterBound > 0) rng.nextInt(jitterBound + 1).toLong() else 0L
                cur + jitter
            }
            // 连接是因为账号变了被 Transport 回收的(或断开时账号已变):别 200ms 就扑上去,留个最小间隔
            val nowSelf = KernelGate.selfUin()
            if (establishedAtNanos != null && nowSelf > 0L && nowSelf != selfId) {
                sleepMs = maxOf(sleepMs, SELF_ID_RECYCLE_MIN_GAP_MS)
            }
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    /**
     * 阻塞到拿到非 0 的 self_id(已登录)为止;被 [stop] 打断返回 null。
     * 不忙等:wait 在 [loginSignal] 上,状态机变化或 [stop] 会唤醒,另有 [LOGIN_POLL_MS] 兜底轮询。
     */
    private fun awaitLogin(): Long? {
        var logged = false
        while (running) {
            val uin = KernelGate.selfUin()
            if (uin > 0L) {
                if (logged) PicoLog.i("reverse ws ${safeUrl(url)}: logged in as $uin, connecting")
                return uin
            }
            if (!logged) {
                PicoLog.i("reverse ws ${safeUrl(url)}: waiting for QQ login before connecting")
                logged = true
            }
            try {
                synchronized(loginSignal) {
                    if (running) loginSignal.wait(LOGIN_POLL_MS)
                }
            } catch (_: InterruptedException) {
                return null
            }
        }
        return null
    }

    private fun connectOnce(redactedUrl: String, selfId: Long): Long? {
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: ""
        val secure = when (scheme) {
            "ws" -> false
            "wss" -> true
            else -> throw IllegalArgumentException("unsupported websocket scheme '$scheme' (only ws:// and wss://)")
        }
        val rawHost = uri.host?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("missing host in reverse ws url")
        // 剥离 IPv6 字面量方括号(如 [::1] -> ::1),供 InetSocketAddress / TLS / HostnameVerifier 使用
        val host = rawHost.trim().removePrefix("[").removeSuffix("]")
        if (host.isEmpty()) {
            throw IllegalArgumentException("missing host in reverse ws url")
        }
        val port = if (uri.port > 0) uri.port else if (secure) 443 else 80
        if (port !in 1..65535) throw IllegalArgumentException("invalid port: $port")
        val path = (if (uri.rawPath.isNullOrEmpty()) "/" else uri.rawPath) +
            (if (uri.rawQuery.isNullOrEmpty()) "" else "?" + uri.rawQuery)
        if (hasCrLf(rawHost) || hasCrLf(host) || hasCrLf(path) || hasCrLf(accessToken)) {
            throw IllegalArgumentException("CR/LF not allowed in websocket handshake target or accessToken")
        }

        val rawSock = Socket()
        socket = rawSock
        if (!running) {
            try {
                rawSock.close()
            } catch (_: Throwable) {
            }
            return null
        }
        rawSock.connect(InetSocketAddress(host, port), 10_000)

        val sock: Socket = if (secure) {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket(rawSock, host, port, true) as SSLSocket
            socket = ssl
            ssl.tcpNoDelay = true
            ssl.keepAlive = true
            ssl.soTimeout = 10_000
            configureTls(ssl, host)
            ssl.startHandshake()
            val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
            if (!verifier.verify(host, ssl.session)) {
                try {
                    ssl.close()
                } catch (_: Throwable) {
                }
                throw SSLPeerUnverifiedException("TLS hostname verification failed for $host")
            }
            ssl
        } else {
            rawSock.tcpNoDelay = true
            rawSock.keepAlive = true
            rawSock.soTimeout = 10_000
            rawSock
        }

        val keyBytes = ByteArray(16)
        rng.nextBytes(keyBytes)
        val key = Base64.encodeToString(keyBytes, Base64.NO_WRAP)

        val defaultPort = if (secure) 443 else 80
        val formattedHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val hostHeader = if (port == defaultPort) formattedHost else "$formattedHost:$port"

        val req = StringBuilder()
            .append("GET ").append(path).append(" HTTP/1.1\r\n")
            .append("Host: ").append(hostHeader).append("\r\n")
            .append("Upgrade: websocket\r\n")
            .append("Connection: Upgrade\r\n")
            .append("Sec-WebSocket-Key: ").append(key).append("\r\n")
            .append("Sec-WebSocket-Version: 13\r\n")
            .append("User-Agent: PicoOnebot/").append(pico.onebot.PicoBoot.VERSION).append("\r\n")
            .append("X-Client-Role: Universal\r\n")
            .append("X-Self-ID: ").append(selfId).append("\r\n")
            .apply {
                if (accessToken.isNotEmpty()) {
                    append("Authorization: Bearer ").append(accessToken).append("\r\n")
                }
            }
            .append("\r\n")
            .toString()

        val out = sock.getOutputStream()
        out.write(req.toByteArray(Charsets.UTF_8))
        out.flush()

        val ins = BufferedInputStream(sock.getInputStream(), 8192)
        val handshakeDeadlineNanos = System.nanoTime() + 10_000_000_000L
        val status = WsFrame.readLine(ins, WsFrame.MAX_LINE_BYTES, handshakeDeadlineNanos)
            ?: throw EOFException("no handshake response")
        val statusCode = status.split(" ").getOrNull(1)?.toIntOrNull() ?: -1
        if (statusCode != 101) {
            throw IOException("handshake rejected: $status")
        }

        var acceptHeader: String? = null
        var upgradeOk = false
        var connectionOk = false
        var headerCount = 0
        var headerBytes = 0
        while (true) {
            val line = WsFrame.readLine(ins, WsFrame.MAX_LINE_BYTES, handshakeDeadlineNanos)
                ?: throw EOFException("handshake response truncated before end of headers")
            if (line.isEmpty()) break
            headerCount++
            headerBytes += line.length + 2
            if (headerCount > MAX_HANDSHAKE_HEADERS || headerBytes > MAX_HANDSHAKE_HEADER_BYTES) {
                throw IOException("handshake response headers too large")
            }
            val idx = line.indexOf(':')
            if (idx > 0) {
                val name = line.substring(0, idx).trim().lowercase(Locale.ROOT)
                val value = line.substring(idx + 1).trim()
                when (name) {
                    "sec-websocket-accept" -> acceptHeader = value
                    "upgrade" -> if (value.equals("websocket", ignoreCase = true)) upgradeOk = true
                    "connection" -> {
                        if (value.split(',').any { it.trim().equals("upgrade", ignoreCase = true) }) {
                            connectionOk = true
                        }
                    }
                }
            }
        }
        if (!upgradeOk || !connectionOk) {
            throw IOException("handshake rejected: missing Upgrade/Connection headers")
        }
        val expectedAccept = Base64.encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP
        )
        if (acceptHeader != expectedAccept) {
            throw IOException("handshake rejected: bad or missing Sec-WebSocket-Accept")
        }

        val c = WsConn(sock, ins, out, "rws:$redactedUrl", WsConn.Role.BOTH, true, configId)
        val establishedAtNanos = System.nanoTime()
        conn = c
        connectedAt = System.currentTimeMillis()
        var added = false
        try {
            if (!running) return establishedAtNanos
            // 把握手时用的 self_id 交给 Transport 记账:之后登录完成/切号导致 self_id 变化时由它回收这条连接
            if (!Transport.add(c, transportEpoch, selfId)) return establishedAtNanos
            added = true
            c.loop { text -> server.onActionText(c, text) }
        } finally {
            c.close()
            if (added) Transport.remove(c)
            conn = null
            connectedAt = 0
        }
        return establishedAtNanos
    }

    private fun configureTls(ssl: SSLSocket, host: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            configureTlsApi24(ssl, host)
        } else if (!isIpLiteral(host)) {
            try {
                ssl.javaClass.getMethod("setHostname", String::class.java).invoke(ssl, host)
            } catch (_: Throwable) {
            }
        }
    }

    @RequiresApi(24)
    private fun configureTlsApi24(ssl: SSLSocket, host: String) {
        val params = ssl.sslParameters
        params.endpointIdentificationAlgorithm = "HTTPS"
        if (!isIpLiteral(host)) {
            try {
                params.serverNames = listOf(SNIHostName(host))
            } catch (_: IllegalArgumentException) {
            }
        }
        ssl.sslParameters = params
    }
}
