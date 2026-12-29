package pico.onebot.msg

import org.junit.Assert.assertEquals
import org.junit.Test

class MarketFaceRulesTest {

    @Test
    fun buildsCdnUrlForValidEmojiId() {
        assertEquals(
            "https://i.gtimg.cn/club/item/parcel/item/88/880abf31129d7edb885b5bb68b18b7d1/200x200.png",
            MsgCodec.marketFaceCdnUrl("880abf31129d7edb885b5bb68b18b7d1")
        )
        assertEquals(
            "https://i.gtimg.cn/club/item/parcel/item/88/880abf31129d7edb885b5bb68b18b7d1/200x200.png",
            MsgCodec.marketFaceCdnUrl("880ABF31129D7EDB885B5BB68B18B7D1")
        )
    }

    @Test
    fun rejectsPathOrQueryInjectionInEmojiId() {
        assertEquals("", MsgCodec.marketFaceCdnUrl("../../etc/passwd"))
        assertEquals("", MsgCodec.marketFaceCdnUrl("880abf31129d7edb885b5bb68b18b7d1?x=1"))
        assertEquals("", MsgCodec.marketFaceCdnUrl("880abf31129d7edb885b5bb68b18b7d1/../../x"))
        assertEquals("", MsgCodec.marketFaceCdnUrl(""))
    }
}
