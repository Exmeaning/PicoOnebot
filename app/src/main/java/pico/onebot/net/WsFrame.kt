package pico.onebot.net

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.security.SecureRandom

/**
 * RFC 6455 帧编解码。自带实现,不引第三方库 ——
 * 理由见 docs/PicoOneBot-架构与流程.md §8(ApkMixin 合并期的同名类冲突)。
 */
object WsFrame {

    const val OP_CONT = 0x0
    const val OP_TEXT = 0x1
    const val OP_BIN = 0x2
    const val OP_CLOSE = 0x8
    const val OP_PING = 0x9
    const val OP_PONG = 0xA

    private const val MAX_PAYLOAD = 32L * 1024 * 1024
    private const val MAX_CONTROL_PAYLOAD = 125

    /**
     * 单条消息(分片累积后)的上限。`MAX_PAYLOAD` 只约束**单帧**,
     * 对端持续发 CONT 帧就能无限占堆 —— 安卓堆只有几百兆,撑爆就是把宿主 QQ 带崩。
     */
    const val MAX_MESSAGE = 32L * 1024 * 1024

    /** 单行 HTTP 请求行 / Header / Chunk 头的硬上限,防未鉴权无换行 OOM DoS。 */
    const val MAX_LINE_BYTES = 8 * 1024

    private val rng = SecureRandom()

    class Frame(val opcode: Int, val payload: ByteArray, val fin: Boolean)

    class ProtocolException(val closeCode: Int, message: String) : IOException(message)

    class LineTooLongException(message: String) : IOException(message)

    private fun isValidOpcode(opcode: Int): Boolean = when (opcode) {
        OP_CONT, OP_TEXT, OP_BIN, OP_CLOSE, OP_PING, OP_PONG -> true
        else -> false
    }

    /** RFC 6455 §7.4.1 / IANA: 合法的线上传输 CLOSE 状态码(排除 1004/1005/1006/1015 等禁用码)。 */
    fun isValidCloseCode(code: Int): Boolean = when (code) {
        in 1000..1003 -> true
        in 1007..1014 -> true
        in 3000..4999 -> true
        else -> false
    }

    /**
     * @param requireMask 读到的帧是否**必须**带掩码位。
     *   服务端读客户端帧时必须为 true(RFC 6455 §5.1),否则不符合规范的对端
     *   会被静默当成正常连接用下去;客户端读服务端帧时必须为 false,且不得带掩码。
     */
    @Throws(IOException::class)
    fun read(ins: InputStream, requireMask: Boolean = false): Frame {
        val b0 = ins.read()
        if (b0 < 0) throw EOFException("stream closed")
        val b1 = readByte(ins)
        if ((b0 and 0x70) != 0) {
            throw ProtocolException(1002, "protocol error: non-zero RSV bits")
        }
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        if (!isValidOpcode(opcode)) {
            throw ProtocolException(1002, "protocol error: reserved opcode $opcode")
        }
        val isControl = (opcode and 0x08) != 0
        if (isControl && !fin) {
            throw ProtocolException(1002, "protocol error: fragmented control frame")
        }
        val masked = (b1 and 0x80) != 0
        if (requireMask && !masked) {
            throw ProtocolException(1002, "protocol error: client frame without mask")
        }
        if (!requireMask && masked) {
            throw ProtocolException(1002, "protocol error: server frame must not be masked")
        }
        val rawLen = b1 and 0x7F
        if (isControl && rawLen > MAX_CONTROL_PAYLOAD) {
            throw ProtocolException(1002, "protocol error: control frame payload too large")
        }
        var len = rawLen.toLong()
        if (len == 126L) {
            len = ((readByte(ins).toLong() shl 8) or readByte(ins).toLong())
        } else if (len == 127L) {
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or readByte(ins).toLong()
            len = v
        }
        if (len < 0) throw ProtocolException(1002, "protocol error: invalid frame length $len")
        if (len > MAX_PAYLOAD) throw ProtocolException(1009, "frame too large: $len")
        if (opcode == OP_CLOSE && len == 1L) {
            throw ProtocolException(1002, "protocol error: close frame payload length 1")
        }
        val mask = if (masked) ByteArray(4).also { readFully(ins, it) } else null
        val data = ByteArray(len.toInt())
        readFully(ins, data)
        if (mask != null) {
            for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        return Frame(opcode, data, fin)
    }

    /**
     * 不加掩码的帧,负载不超过这个大小时把帧头和负载拼成一次写。
     * 更大的负载不值得为了省一次写而整块再拷一份(`get_image` 的 base64 响应能到十几 MB)。
     */
    private const val COALESCE_MAX = 16 * 1024
    private const val MASK_CHUNK = 64 * 1024

    /**
     * 服务端发帧不加掩码;客户端(反向 WS)必须加掩码。
     *
     * [out] 是没有缓冲的 socket 流,而且连接开了 `TCP_NODELAY`:每调一次 `write` 就是一次系统调用加一个
     * TCP 段(wss 下是一条独立的 TLS 记录)。所以帧头、扩展长度、掩码键和负载要尽量**一次写出去** ——
     * 以前拆成 2~4 次写,每条事件乘以每条连接都要付这笔开销。
     */
    @Throws(IOException::class)
    fun write(out: OutputStream, opcode: Int, payload: ByteArray, mask: Boolean) {
        val len = payload.size
        val extLen = when {
            len < 126 -> 0
            len <= 0xFFFF -> 2
            else -> 8
        }
        val headLen = 2 + extLen + (if (mask) 4 else 0)
        // 反向 WS 的大媒体帧只保留一块掩码缓冲，仍按单帧发送。
        val coalesce = mask || len <= COALESCE_MAX
        val buf = ByteArray(if (coalesce) headLen + minOf(len, MASK_CHUNK) else headLen)
        buf[0] = (0x80 or opcode).toByte()
        val maskBit = if (mask) 0x80 else 0x00
        when (extLen) {
            0 -> buf[1] = (maskBit or len).toByte()
            2 -> {
                buf[1] = (maskBit or 126).toByte()
                buf[2] = (len shr 8).toByte()
                buf[3] = len.toByte()
            }
            else -> {
                buf[1] = (maskBit or 127).toByte()
                var v = len.toLong()
                for (i in 9 downTo 2) {
                    buf[i] = (v and 0xFF).toByte()
                    v = v shr 8
                }
            }
        }
        var pos = 2 + extLen
        if (mask) {
            val key = ByteArray(4)
            rng.nextBytes(key)
            System.arraycopy(key, 0, buf, pos, 4)
            pos += 4
            var offset = 0
            do {
                val count = minOf(MASK_CHUNK, len - offset)
                // 块大小是 4 的倍数，同一帧内掩码连续。
                for (i in 0 until count) {
                    buf[pos + i] = (payload[offset + i].toInt() xor key[i and 3].toInt()).toByte()
                }
                out.write(buf, 0, pos + count)
                offset += count
                pos = 0
            } while (offset < len)
        } else if (coalesce) {
            System.arraycopy(payload, 0, buf, pos, len)
            out.write(buf)
        } else {
            out.write(buf)
            out.write(payload)
        }
        out.flush()
    }

    @Throws(IOException::class)
    private fun readByte(ins: InputStream): Int {
        val b = ins.read()
        if (b < 0) throw EOFException("stream closed")
        return b
    }

    @Throws(IOException::class)
    fun readFully(ins: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = ins.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException("stream closed")
            off += n
        }
    }

    /**
     * 读一行(以 \r\n 或 \n 结束,拒绝行中裸 \r 并限制最大长度与可选单调截止时间);流结束返回 null。
     * 若同时提供 [deadlineNanos] 与 [setSoTimeout],则在每次 `read()` 前按剩余截止时间动态收缩超时。
     */
    @JvmOverloads
    @Throws(IOException::class)
    fun readLine(
        ins: InputStream,
        maxLen: Int = MAX_LINE_BYTES,
        deadlineNanos: Long? = null,
        setSoTimeout: ((Int) -> Unit)? = null
    ): String? {
        val sb = StringBuilder()
        var count = 0
        var prevCr = false
        var lastTimeoutMs = -1
        while (true) {
            if (deadlineNanos != null) {
                val remNanos = deadlineNanos - System.nanoTime()
                if (remNanos <= 0L) {
                    throw SocketTimeoutException("line read deadline exceeded")
                }
                if (setSoTimeout != null) {
                    val remMs = ((remNanos + 999_999L) / 1_000_000L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                    if (remMs != lastTimeoutMs) {
                        setSoTimeout(remMs)
                        lastTimeoutMs = remMs
                    }
                }
            }
            val b = ins.read()
            if (b < 0) {
                if (prevCr) throw IOException("malformed line: truncated after CR")
                return if (sb.isEmpty()) null else sb.toString()
            }
            if (prevCr) {
                if (b == '\n'.code) break
                throw IOException("malformed line: bare CR")
            }
            if (b == '\n'.code) break
            if (b == '\r'.code) {
                prevCr = true
                continue
            }
            count++
            if (count > maxLen) {
                throw LineTooLongException("line exceeds $maxLen bytes")
            }
            sb.append(b.toChar())
        }
        return sb.toString()
    }
}
