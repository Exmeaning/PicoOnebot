package pico.onebot.msg

import pico.onebot.kernel.KernelGate

/**
 * 合并转发 `resId` → 拉取它所需的上下文(根消息所在会话 + 根 msgId + 父 msgId)。
 *
 * 内核拉转发内容的接口是 `getMultiMsg(Contact, rootMsgId, parentMsgId, cb)` ——
 * 它要的是**会话和 msgId**,而 OneBot 的 `get_forward_msg` 标准参数是 `resId` 字符串。
 * 两者对不上,所以在解码转发元素时把这层对应关系记下来,否则收到 resId 也没法回查。
 *
 * 嵌套转发(转发里套转发)时,内层转发元素所在的记录只存在于外层转发内部,它自己的会话字段
 * 和 msgId 在真实会话里查不到。按 NapCat 的语义(parentMsgPeer / parentMsgIdList):
 * Contact 和 rootMsgId 要用**最外层那条真实消息**的,parentMsgId 才是承载内层转发元素的那条记录。
 * 解码内层记录时由调用方用 [withRoot] 把根上下文挂在当前线程上,[put] 读它来登记。
 */
object ForwardStore {

    private const val CAP = 512

    /**
     * @param chatType / peerUid 根消息所在的真实会话
     * @param rootMsgId 根消息(真实会话里的那条)的 msgId
     * @param parentMsgId 承载该转发元素的记录的 msgId;顶层转发时等于 rootMsgId
     */
    class Ref(val chatType: Int, val peerUid: String, val rootMsgId: Long, val parentMsgId: Long)

    /** 解码某个转发的内层记录时,内层再出现的转发应继承的根上下文 */
    class Root(val chatType: Int, val peerUid: String, val rootMsgId: Long)

    private val map = LinkedHashMap<String, Ref>(64, 0.75f, false)

    // MsgCodec 的解码是同步的、在调用 get_forward_msg 的同一个线程里完成,所以用线程局部量传根上下文,
    // 不必改 MsgCodec 的调用签名;其他线程(收消息管道)看不到,照旧按顶层登记。
    private val currentRoot = ThreadLocal<Root?>()

    /** 在 [block] 期间,本线程解码出的转发元素都按 [root] 作为根登记。可嵌套,退出时恢复外层值。 */
    fun <T> withRoot(root: Root, block: () -> T): T {
        val prev = currentRoot.get()
        currentRoot.set(root)
        try {
            return block()
        } finally {
            if (prev == null) currentRoot.remove() else currentRoot.set(prev)
        }
    }

    /**
     * 登记 resId。chatType/peerUid/msgId 是承载转发元素的那条记录自己的会话和 msgId;
     * 若当前线程挂着根上下文(正在解码某个转发的内层记录),改记为 (根会话, 根 msgId, 父=msgId)。
     */
    fun put(
        resId: String?, chatType: Int, peerUid: String?, msgId: Long,
        keepExisting: Boolean = false, expectedEpoch: Long = KernelGate.currentEpoch()
    ) {
        if (resId.isNullOrEmpty() || msgId == 0L) return
        putRef(resId, resolveRef(currentRoot.get(), chatType, peerUid, msgId), keepExisting, expectedEpoch)
    }

    internal fun resolveRef(root: Root?, chatType: Int, peerUid: String?, msgId: Long): Ref =
        if (root != null && root.rootMsgId != 0L) {
            Ref(root.chatType, root.peerUid, root.rootMsgId, msgId)
        } else {
            Ref(chatType, peerUid ?: "", msgId, msgId)
        }

    @Synchronized
    private fun putRef(resId: String, ref: Ref, keepExisting: Boolean, expectedEpoch: Long) {
        if (!KernelGate.isEpochCurrent(expectedEpoch)) return
        if (keepExisting && map.containsKey(resId)) return
        map[resId] = ref
        while (map.size > CAP) {
            val it = map.entries.iterator()
            if (!it.hasNext()) break
            it.next()
            it.remove()
        }
    }

    @Synchronized
    fun locate(resId: String): Ref? = map[resId]

    @Synchronized
    fun reset() {
        map.clear()
    }

    @Synchronized
    fun size(): Int = map.size
}
