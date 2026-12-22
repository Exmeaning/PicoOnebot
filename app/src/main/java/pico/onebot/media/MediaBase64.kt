package pico.onebot.media

import android.util.Base64
import java.io.InputStream
import java.io.IOException

/** 对齐 3 字节边界，只有最后一块可能含填充。文件变长也不能越过响应上限。 */
internal object MediaBase64 {
    fun encode(input: InputStream, expected: Long, limit: Long,
               encodeBlock: (ByteArray, Int) -> ByteArray = { bytes, count ->
                   Base64.encode(bytes, 0, count, Base64.NO_WRAP)
               }): String {
        require(expected in 0L..limit && limit <= 16L * 1024 * 1024)
        val result = ByteArray(((expected + 2) / 3 * 4).toInt())
        val block = ByteArray(minOf(48 * 1024, expected.toInt()))
        var left = expected.toInt()
        var offset = 0
        while (left > 0) {
            val count = minOf(left, block.size)
            var filled = 0
            while (filled < count) {
                val n = input.read(block, filled, count - filled)
                if (n <= 0) throw IOException("media truncated")
                filled += n
            }
            val part = encodeBlock(block, count)
            part.copyInto(result, offset)
            offset += part.size
            left -= count
        }
        if (input.read() != -1 || offset != result.size) throw IOException("media size changed")
        return String(result, Charsets.US_ASCII)
    }
}
