package pico.onebot.action

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import pico.onebot.action.ForwardPlan.Item
import pico.onebot.action.ForwardPlan.Node
import pico.onebot.action.ForwardPlan.Piece

class ForwardPlanTest {

    private fun t(s: String) = Item.Text(s)

    /** 把规划结果压成字符串方便断言:元素写成 <名字>,消息之间用 | 分隔。 */
    private fun render(plan: List<List<Piece<String>>>): String =
        plan.joinToString(" | ") { msg ->
            msg.joinToString("") { p ->
                when (p) {
                    is Piece.Text -> p.text
                    is Piece.Elem -> "<" + p.element + ">"
                }
            }
        }

    private fun plan(
        nodes: List<Node<String>>,
        header: String = "",
        separate: Boolean = false,
        maxBytes: Int = 7000,
        maxMessages: Int = 10,
    ) = ForwardPlan.plan(nodes, header, separate, maxBytes, maxMessages)

    @Test
    fun sameNameNodesHaveNoPrefixAndBlankLineBetween() {
        val r = plan(listOf(Node("Bot", listOf(t("a"))), Node("Bot", listOf(t("b")))), header = "〔合并转发〕")
        assertEquals("〔合并转发〕\n\na\n\nb", render(r))
    }

    @Test
    fun namePrefixOnlyWhenSpeakerChanges() {
        val r = plan(
            listOf(
                Node("A", listOf(t("1"))), Node("A", listOf(t("2"))),
                Node("B", listOf(t("3"))), Node("A", listOf(t("4"))),
            )
        )
        assertEquals("A: 1\n2\nB: 3\nA: 4", render(r))
    }

    @Test
    fun aloneElementsGetTheirOwnMessageInOrder() {
        val r = plan(
            listOf(Node("Bot", listOf(t("前"), Item.Alone("voice"), t("后"))), Node("Bot", listOf(Item.Inline("pic", 400)))),
            header = "H"
        )
        assertEquals("H\n\n前 | <voice> | 后\n\n<pic>", render(r))
    }

    @Test
    fun longTextSplitsAtLineBoundariesWithinLimit() {
        val line = "这是一行测试文本\n" // 8 个汉字 = 24 字节 + 换行 1 字节
        val text = line.repeat(100)  // 2500 字节
        val r = plan(listOf(Node("", listOf(t(text)))), maxBytes = 1000)
        assertTrue(r.size == 3)
        for (msg in r) {
            val s = (msg.single() as Piece.Text).text
            assertTrue(ForwardPlan.utf8Len(s) <= 1000)
            assertTrue(s.startsWith("这是"))
        }
        val joined = r.joinToString("\n") { (it.single() as Piece.Text).text }
        assertEquals(text.trimEnd('\n'), joined)
    }

    @Test
    fun singleOverlongLineIsHardSplitWithoutBreakingSurrogates() {
        val s = "😀".repeat(300) // 每个 4 字节,共 1200
        val parts = ForwardPlan.splitText(s, 512)
        assertEquals(s, parts.joinToString(""))
        for (p in parts) {
            assertTrue(ForwardPlan.utf8Len(p) <= 512)
            assertTrue(!Character.isLowSurrogate(p[0]))
        }
    }

    @Test
    fun separateModeOneMessagePerNode() {
        val r = plan(listOf(Node("A", listOf(t("1"))), Node("B", listOf(t("2")))), header = "H", separate = true)
        assertEquals("A: 1 | B: 2", render(r))
    }

    @Test
    fun tooManyMessagesFailsBeforeSending() {
        val text = "x".repeat(600) + "\n"
        try {
            plan(listOf(Node("", listOf(t(text.repeat(5))))), maxBytes = 600, maxMessages = 3)
            fail("应当抛 TooManyMessages")
        } catch (e: ForwardPlan.TooManyMessages) {
            assertEquals(5, e.count)
        }
    }

    @Test
    fun maxBytesHasFloor() {
        val r = plan(listOf(Node("", listOf(t("abc")))), maxBytes = 0)
        assertEquals("abc", render(r))
    }

    @Test
    fun utf8LenMatchesEncoder() {
        for (s in listOf("abc", "中文", "😀a", "é", "\uD800")) {
            if (s == "\uD800") assertEquals(3, ForwardPlan.utf8Len(s))
            else assertEquals(s.toByteArray(Charsets.UTF_8).size, ForwardPlan.utf8Len(s))
        }
    }
}
