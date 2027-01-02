package pico.onebot.kernel

import com.tencent.qqnt.kernel.nativeinterface.IKernelMsgListener
import com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService
import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import pico.onebot.core.PicoLog
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * `IKernelMsgListener` 有 68 个抽象方法,且**会随 QQ 版本增删**。
 * 用 [Proxy] 动态实现 + 按方法名分发:内核加方法既不会编译不过,也不会 AbstractMethodError。
 *
 * 这里只做"拷贝 + 入队",重活交给 [MsgPipeline] 的单线程 —— 内核回调线程不能被拖住。
 */
object MsgListenerProxy {

    private val inboundCost = pico.onebot.core.LatencyWindow(128)
    private val updateCost = pico.onebot.core.LatencyWindow(128)
    fun callbackStats() = org.json.JSONObject()
        .put("receive", inboundCost.stats()).put("update", updateCost.stats())

    private val callCounts = ConcurrentHashMap<String, AtomicLong>()

    @Volatile
    private var proxy: IKernelMsgListener? = null

    /** @return listenerId,0 表示失败。 */
    fun register(msgService: IKernelMsgService, epoch: Long): Long {
        return try {
            // 旧监听器被移除后仍可能收到在途回调。每次注册都绑定自己的会话代际。
            val p = create(epoch).also { proxy = it }
            msgService.addKernelMsgListener(p)
        } catch (t: Throwable) {
            PicoLog.e("addKernelMsgListener failed", t)
            0L
        }
    }

    private fun create(epoch: Long): IKernelMsgListener {
        val iface = IKernelMsgListener::class.java
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface), Handler(epoch)) as IKernelMsgListener
    }

    fun callStats(): Map<String, Long> {
        val out = LinkedHashMap<String, Long>()
        for ((k, v) in callCounts) out[k] = v.get()
        return out
    }

    private class Handler(private val epoch: Long) : InvocationHandler {

        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            val name = method.name
            when (name) {
                "toString" -> return "PicoKernelMsgListener"
                "hashCode" -> return System.identityHashCode(proxy)
                "equals" -> return proxy === args?.getOrNull(0)
            }
            if (!KernelGate.isEpochCurrent(epoch)) return defaultValue(method.returnType)
            callCounts.getOrPut(name) { AtomicLong() }.incrementAndGet()
            try {
                dispatch(name, args)
            } catch (t: Throwable) {
                // 绝不把异常抛回内核 —— JNI 侧对 Java 异常的容忍度未知
                PicoLog.w("listener $name failed: " + t.javaClass.simpleName + " " + t.message)
            }
            return defaultValue(method.returnType)
        }

        private fun dispatch(name: String, args: Array<out Any?>?) {
            when (name) {
                "onRecvMsg", "onMsgInfoListAdd", "onRecvOnlineFileMsg", "onFileMsgCome" ->
                    records(args)?.let { inboundCost.measure { MsgPipeline.onIncoming(name, it, epoch) } }

                "onMsgInfoListUpdate" ->
                    records(args)?.let { updateCost.measure { MsgPipeline.onUpdate(it, epoch) } }

                "onAddSendMsg" ->
                    (args?.getOrNull(0) as? MsgRecord)?.let { MsgPipeline.onSelfSent(it, epoch) }

                "onKickedOffLine" ->
                    KernelGate.onSessionLost("onKickedOffLine", epoch)

                "onRecvSysMsg" ->
                    MsgPipeline.onSysMsg(args?.getOrNull(0))

                "onRichMediaDownloadComplete" ->
                    pico.onebot.media.MediaDownloader.onComplete(args?.getOrNull(0), epoch)

                // onSendMsgError(msgId, Contact, errType, errMsg):唯一能识破
                // "回调回 0 但其实没发出去"的通道
                "onSendMsgError" -> MsgPipeline.onSendError(
                    args?.getOrNull(0) as? Long ?: 0L,
                    args?.getOrNull(1),
                    args?.getOrNull(2) as? Int ?: 0,
                    args?.getOrNull(3) as? String ?: "",
                    epoch
                )

                "onNtMsgSyncStart", "onNtMsgSyncEnd", "onNtFirstViewMsgSyncEnd" ->
                    PicoLog.d("kernel sync event: $name")

                "onUserOnlineStatusChanged" ->
                    PicoLog.i("kernel user online status changed: online=${args?.getOrNull(0)}")
            }
        }

        @Suppress("UNCHECKED_CAST")
        private fun records(args: Array<out Any?>?): ArrayList<MsgRecord>? =
            args?.getOrNull(0) as? ArrayList<MsgRecord>

        private fun defaultValue(type: Class<*>): Any? = when {
            !type.isPrimitive -> null
            type == java.lang.Boolean.TYPE -> false
            type == java.lang.Byte.TYPE -> 0.toByte()
            type == java.lang.Character.TYPE -> 0.toChar()
            type == java.lang.Short.TYPE -> 0.toShort()
            type == java.lang.Integer.TYPE -> 0
            type == java.lang.Long.TYPE -> 0L
            type == java.lang.Float.TYPE -> 0f
            type == java.lang.Double.TYPE -> 0.0
            else -> null
        }
    }
}
