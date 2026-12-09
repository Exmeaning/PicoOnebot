package pico.onebot.action

/**
 * 合并转发降级时"拼成几条、每条装什么"的纯规划逻辑(不碰内核,单测直接跑)。
 *
 * 手表协议**单条消息有体积上限**,超了服务端直接拒收(实测约 8KB 文本可送达、约 21KB 被拒,
 * `rsp_code 10`),也不会像别的协议那样自动转成长消息上传 —— 那条命令同样被产品权限拦了。
 * 所以降级拼接时要自己切。另外语音 / 文件 / 视频 / 卡片这类元素在 QQ 里只能**独占一条消息**,
 * 和文字拼在一起要么整条失败要么被吞,也得单独成条。
 *
 * 显示规则:
 * - 所有节点同一个显示名(机器人把长回复折叠起来的典型用法)时不加"名字: "前缀;
 * - 否则只在**换人**时加一次前缀,同一个人连续几个节点不重复。
 * - 有前缀时节点之间换一行,没有前缀时空一行,否则看不出节点边界。
 */
object ForwardPlan {

    /** 节点里的一项。[T] 在生产代码里是内核的 MsgElement,单测里随便用什么。 */
    sealed class Item<out T> {
        /** 普通文字,可在行边界处切开。 */
        data class Text(val text: String) : Item<Nothing>()

        /** 能和文字放在同一条里的元素(图片 / 表情 / @),[cost] 是它占的估算字节数。 */
        data class Inline<T>(val element: T, val cost: Int) : Item<T>()

        /** 必须独占一条消息的元素(语音 / 文件 / 视频 / 卡片)。 */
        data class Alone<T>(val element: T) : Item<T>()
    }

    class Node<T>(val name: String, val items: List<Item<T>>)

    /** 规划结果里的一片:要么是一段文字,要么是一个元素。 */
    sealed class Piece<out T> {
        data class Text(val text: String) : Piece<Nothing>()
        data class Elem<T>(val element: T) : Piece<T>()
    }

    class TooManyMessages(val count: Int, val limit: Int) :
        RuntimeException("降级后需要拆成 $count 条消息,超过上限 $limit")

    /**
     * @param separate true 时每个节点至少单独成一条(`separate` 模式),false 时尽量拼到一起(`merge_one`)。
     * @param maxBytes 单条消息的估算体积上限(UTF-8 字节)。
     * @param maxMessages 最多拆成几条;超过就抛 [TooManyMessages],一条都不发,免得刷屏发到一半。
     */
    fun <T> plan(
        nodes: List<Node<T>>,
        header: String,
        separate: Boolean,
        maxBytes: Int,
        maxMessages: Int,
    ): List<List<Piece<T>>> {
        val limit = maxBytes.coerceAtLeast(MIN_BYTES)
        val b = Builder<T>(limit)
        val showNames = nodes.map { it.name }.filter { it.isNotEmpty() }.distinct().size > 1
        if (header.isNotEmpty() && !separate) b.header(header + "\n")
        for (n in nodes) {
            if (separate) b.flush()
            // 和"上一个**真正显示出来的**名字"比:只有卡片/空白的节点名字没印出来,不能算数
            val withName = showNames && n.name.isNotEmpty() && (separate || n.name != b.shownName)
            val sep = when {
                !b.hasContent -> ""
                showNames -> "\n"
                else -> "\n\n"
            }
            b.label(sep + (if (withName) n.name + ": " else ""), if (withName) n.name else null)
            for (item in n.items) {
                when (item) {
                    is Item.Text -> b.text(item.text)
                    is Item.Inline -> b.inline(item.element, item.cost)
                    is Item.Alone -> b.alone(item.element)
                }
            }
        }
        b.flush()
        val out = b.messages
        if (out.size > maxMessages) throw TooManyMessages(out.size, maxMessages)
        return out
    }

    /** 文本的 UTF-8 字节数(不分配字节数组)。 */
    fun utf8Len(s: CharSequence): Int {
        var n = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            n += when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> {
                    i++
                    4
                }
                else -> 3
            }
            i++
        }
        return n
    }

    /**
     * 把超长文字切成每片不超过 [maxBytes] 字节:优先在换行处切,单行本身超长才硬切
     * (硬切不拆代理对)。切点处的换行留在前一片末尾。
     */
    fun splitText(text: String, maxBytes: Int): List<String> {
        if (utf8Len(text) <= maxBytes) return listOf(text)
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var curBytes = 0
        for (line in splitKeepNewline(text)) {
            val lb = utf8Len(line)
            if (curBytes + lb <= maxBytes) {
                cur.append(line); curBytes += lb
                continue
            }
            if (cur.isNotEmpty()) {
                out.add(cur.toString()); cur.setLength(0); curBytes = 0
            }
            if (lb <= maxBytes) {
                cur.append(line); curBytes = lb
                continue
            }
            // 单行超长:按字符硬切
            var i = 0
            while (i < line.length) {
                val cp = line.codePointAt(i)
                val w = Character.charCount(cp)
                val cb = utf8Len(line.substring(i, i + w))
                if (curBytes + cb > maxBytes && cur.isNotEmpty()) {
                    out.add(cur.toString()); cur.setLength(0); curBytes = 0
                }
                cur.append(line, i, i + w); curBytes += cb
                i += w
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    private fun splitKeepNewline(s: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        while (start < s.length) {
            val nl = s.indexOf('\n', start)
            if (nl < 0) {
                out.add(s.substring(start)); break
            }
            out.add(s.substring(start, nl + 1))
            start = nl + 1
        }
        return out
    }

    /** 下限,防止配置写错(比如 0)时每个字一条。 */
    const val MIN_BYTES = 512

    /**
     * 抬头和"分隔符 + 名字: "是**引导文字**:只在后面真有内容时才和内容一起落进同一条消息。
     * 否则切分点恰好落在节点边界时,"B: " 会被挤到上一条末尾、或者抬头单独发成一条;
     * 独占元素(卡片/语音)前的引导文字则顺延到它后面的第一段内容上,没有后续内容就丢掉。
     */
    private class Builder<T>(val maxBytes: Int) {
        val messages = ArrayList<List<Piece<T>>>()
        private val cur = ArrayList<Piece<T>>()
        private val pendingText = StringBuilder()
        private var bytes = 0
        private var headerLead = ""
        private var nodeLead = ""
        private var leadName: String? = null
        /** 引导文字后面跟着的空行;装不下时最先丢掉的就是它们。 */
        private val leadPad = StringBuilder()

        /** 最近一次真正输出到消息里的名字前缀。 */
        var shownName: String? = null
            private set

        /** 当前这条里是否已有真正的内容(非空白文字或元素)。 */
        var hasContent = false
            private set

        fun header(s: String) {
            headerLead = s
        }

        /** 新节点的引导文字;上一个节点没用掉的(它只有独占元素或空白)作废。 */
        fun label(s: String, name: String?) {
            nodeLead = s
            leadName = name
            leadPad.setLength(0)
        }

        private fun hasLead() = headerLead.isNotEmpty() || nodeLead.isNotEmpty()
        private fun leadBytes() = utf8Len(headerLead) + utf8Len(nodeLead) + utf8Len(leadPad)

        /** 引导文字落进当前这条;要放 [need] 字节内容而装不下时先丢掉跟在后面的空行。 */
        private fun takeLead(need: Int) {
            if (bytes + leadBytes() + need > maxBytes) leadPad.setLength(0)
            val lead = headerLead + nodeLead + leadPad
            if (leadName != null && nodeLead.isNotEmpty()) shownName = leadName
            headerLead = ""
            nodeLead = ""
            leadName = null
            leadPad.setLength(0)
            if (lead.isEmpty()) return
            pendingText.append(lead); bytes += utf8Len(lead)
        }

        /** 按行装填:当前这条装不下就另起一条;单行本身超长才按字符硬切。 */
        fun text(s: String) {
            if (s.isEmpty()) return
            for (line in splitKeepNewline(s)) {
                val lb = utf8Len(line)
                if (line.isBlank()) {
                    // 空行跟着引导文字走(装不下就不要了);消息开头的空行没有意义;
                    // 消息中间的空行装不下就在这里断开,别让后面的行跨过它塞进同一条
                    when {
                        hasLead() -> if (bytes + leadBytes() + lb <= maxBytes) leadPad.append(line)
                        !hasContent -> {}
                        bytes + lb <= maxBytes -> { pendingText.append(line); bytes += lb }
                        else -> flush()
                    }
                    continue
                }
                if (bytes + leadBytes() + lb > maxBytes && hasContent) flush()
                takeLead(lb)
                // 引导文字很短(名字/抬头),一行本身装得下就整行放,宁可略超一点也不在行中间切
                if (bytes + lb <= maxBytes || lb <= maxBytes) {
                    pendingText.append(line); bytes += lb; hasContent = true
                    continue
                }
                var i = 0
                while (i < line.length) {
                    val cp = line.codePointAt(i)
                    val w = Character.charCount(cp)
                    val cb = utf8Len(line.substring(i, i + w))
                    val blank = Character.isWhitespace(cp)
                    if (bytes + cb > maxBytes && hasContent) {
                        // 切点上的空白(典型是行尾换行)直接丢掉,别让它单独开一条
                        if (blank) { i += w; continue }
                        flush()
                    }
                    pendingText.append(line, i, i + w); bytes += cb
                    if (!blank) hasContent = true
                    i += w
                }
            }
        }

        fun inline(e: T, cost: Int) {
            val c = cost.coerceAtLeast(0)
            if (bytes + leadBytes() + c > maxBytes && hasContent) flush()
            takeLead(c)
            commitText()
            cur.add(Piece.Elem(e)); bytes += c; hasContent = true
        }

        fun alone(e: T) {
            flush()
            messages.add(listOf(Piece.Elem(e)))
        }

        private fun commitText() {
            if (pendingText.isNotEmpty()) {
                cur.add(Piece.Text(pendingText.toString())); pendingText.setLength(0)
            }
        }

        /** 结束当前这条。没用掉的引导文字留给下一条。 */
        fun flush() {
            commitText()
            if (hasContent) messages.add(trimEdges(cur.toList()))
            cur.clear(); bytes = 0; hasContent = false
        }

        /** 去掉一条消息开头/结尾多余的换行(切分边界上留下的)。 */
        private fun trimEdges(ps: List<Piece<T>>): List<Piece<T>> {
            val out = ps.toMutableList()
            val f = out.firstOrNull()
            if (f is Piece.Text) {
                val t = f.text.trimStart('\n')
                if (t.isEmpty()) out.removeAt(0) else out[0] = Piece.Text(t)
            }
            val l = out.lastOrNull()
            if (l is Piece.Text) {
                val t = l.text.trimEnd('\n')
                if (t.isEmpty()) out.removeAt(out.lastIndex) else out[out.lastIndex] = Piece.Text(t)
            }
            return out
        }
    }
}
