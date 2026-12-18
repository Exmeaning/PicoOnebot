package pico.onebot.media

import pico.onebot.kernel.KernelGate

/**
 * 收到的媒体元素 → 定位它所需的四元组。
 *
 * OneBot 的 `get_image` / `get_record` 只给一个 `file` 字符串,而内核要
 * (chatType, peerUid, msgId, elementId) 才下得下来。这层映射不记,收到的图就只能看
 * 不能取 —— 而且 rkey 直链是会过期的,放着不落地等于没有。
 *
 * 键同时登记 fileName 和 md5,因为上游回传的 `file` 两种都见过。
 *
 * 键分两类:
 *  - **唯一键**(elementId / fileUuid / md5 / 内核生成的媒体文件名):后写覆盖前写,和以前一样;
 *  - **弱键**(用户起的原始文件名,如群文件 `report.pdf`):不同会话里同名的文件很常见,
 *    以前后写直接覆盖,`get_file` / 原样回发就会**静默**拿到别的会话的文件。现在同一个弱键
 *    挂着多个内容不同的候选时一律不命中,由调用方提示改用唯一的 `file_id`。
 */
object MediaRefStore {

    private const val CAP = 4096

    /** 一个弱键最多记几个候选。只用来判断"有没有歧义",不需要记全。 */
    private const val WEAK_CANDIDATES_CAP = 4

    class Ref(
        val chatType: Int,
        val peerUid: String,
        val msgId: Long,
        val elementId: Long,
        val elementType: Int,
        val localPath: String,
        val fileName: String,
        val fileSize: Long,
        /**
         * 直链(图片才有)。**合并转发内部的媒体,内核下载是走不通的** ——
         * 内层记录的 msgId 不是该会话里的真实消息,`downloadRichMedia` 定位不到、
         * 永不回调。实测那条 rkey 直链能下到一模一样的原文件,所以留着它当回退路径。
         */
        val url: String = "",
        /** 这个媒体是从合并转发内部解出来的。`get_image` 据此决定先走直链(见 [url]),不去白等内核下载超时。 */
        val inForward: Boolean = false,
        /** 内容 md5(可能为空)。弱键上两个候选 md5 相同说明是同一份内容,不算歧义。 */
        val md5: String = ""
    )

    sealed class Lookup {
        class Hit(val ref: Ref) : Lookup()
        object Miss : Lookup()
        /** 弱键(原始文件名)[key] 挂着 [count] 个内容不同的候选,不能替调用方挑一个。 */
        class Ambiguous(val key: String, val count: Int) : Lookup()
    }

    private class Slot(val weak: Boolean) {
        /** 唯一键只有一个元素;弱键按登记先后排列,最新的在最后。 */
        val refs = ArrayList<Ref>(1)
    }

    private val map = LinkedHashMap<String, Slot>(256, 0.75f, false)

    /** 全部按唯一键登记(后写覆盖)。 */
    @Synchronized
    fun put(ref: Ref, vararg keys: String?) {
        put(ref, keys.asList(), emptyList())
    }

    /**
     * @param keys 唯一键,后写覆盖。
     * @param weakKeys 用户可控、可能跨会话重名的键,同名多候选时 [lookup] 报歧义而不是返回最后一个。
     */
    @Synchronized
    fun put(
        ref: Ref,
        keys: List<String?>,
        weakKeys: List<String?>,
        expectedEpoch: Long? = null
    ) {
        if (expectedEpoch != null && !KernelGate.isEpochCurrent(expectedEpoch)) return
        for (k in keys) {
            if (k.isNullOrEmpty()) continue
            val slot = Slot(false)
            slot.refs.add(ref)
            map[k] = slot
        }
        for (k in weakKeys) {
            if (k.isNullOrEmpty()) continue
            val old = map[k]
            // 同一个名字已经被唯一键占着(比如文件名恰好等于某个 md5),保持唯一键语义不动
            if (old != null && !old.weak) continue
            val slot = old ?: Slot(true).also { map[k] = it }
            // 同一条消息的同一个元素重复解码(get_msg / 历史拉取)只算一个候选
            slot.refs.removeAll { it.msgId == ref.msgId && it.elementId == ref.elementId && it.peerUid == ref.peerUid }
            slot.refs.add(ref)
            while (slot.refs.size > WEAK_CANDIDATES_CAP) slot.refs.removeAt(0)
        }
        while (map.size > CAP) {
            val it = map.entries.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
    }

    /** 只要唯一命中;歧义和未命中都返回 null(调用方要区分时用 [lookup])。 */
    @Synchronized
    fun get(key: String?): Ref? = (lookup(key) as? Lookup.Hit)?.ref

    @Synchronized
    fun lookup(key: String?): Lookup {
        if (key.isNullOrEmpty()) return Lookup.Miss
        val direct = resolveSlot(key, map[key])
        if (direct !is Lookup.Miss) return direct
        // 上游有时把扩展名去掉或加上,再试一次。只对唯一键这么做:弱键是用户起的名字,
        // 查 report.pdf 落到别人起名叫 report 的文件上,等于又串了会话。
        val bare = key.substringBeforeLast('.')
        if (bare != key) {
            val slot = map[bare]
            if (slot != null && !slot.weak) return resolveSlot(bare, slot)
        }
        // 不再做前缀模糊匹配:element_id 很短(如 "3"),startsWith 会命中
        // 任何以它开头的 md5,让 get_image 返回**另一个**媒体而不是明确报错。
        // 宁可返回 null 让调用方看到 "该媒体不在记录里"。
        return Lookup.Miss
    }

    /**
     * 按给定顺序逐个键查,第一个唯一命中的为准;都没命中时,若途中有键报过歧义就返回那个歧义
     * (带着真正有歧义的键,报错文案才对得上),否则 Miss。
     *
     * 调用方应把唯一键(file_id / element_id / md5 …)排在用户起的文件名前面:弱键槽位会被挤出,
     * 同名旧候选淘汰后只剩一个时文件名也会"唯一命中",排在前面就会盖过指向另一条消息的 file_id。
     */
    @Synchronized
    fun lookupFirst(keys: List<String?>): Lookup {
        var ambiguous: Lookup.Ambiguous? = null
        for (k in keys) {
            when (val r = lookup(k)) {
                is Lookup.Hit -> return r
                is Lookup.Ambiguous -> if (ambiguous == null) ambiguous = r
                Lookup.Miss -> Unit
            }
        }
        return ambiguous ?: Lookup.Miss
    }

    private fun resolveSlot(key: String, slot: Slot?): Lookup {
        if (slot == null || slot.refs.isEmpty()) return Lookup.Miss
        val latest = slot.refs[slot.refs.size - 1]
        if (!slot.weak || slot.refs.size == 1) return Lookup.Hit(latest)
        // md5 全都已知且一致 = 同一份内容在不同地方出现,给哪个都对
        val md5s = slot.refs.map { it.md5.lowercase() }.toSet()
        if (md5s.size == 1 && md5s.first().isNotEmpty()) return Lookup.Hit(latest)
        return Lookup.Ambiguous(key, slot.refs.size)
    }

    @Synchronized
    fun reset() {
        map.clear()
    }

    @Synchronized
    fun size(): Int = map.size
}
