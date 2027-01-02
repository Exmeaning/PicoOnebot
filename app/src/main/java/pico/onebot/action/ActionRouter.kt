package pico.onebot.action

import org.json.JSONObject
import pico.onebot.core.ActionSuspension
import pico.onebot.core.Performance
import pico.onebot.core.PicoLog
import pico.onebot.kernel.KernelGate
import pico.onebot.proto.Ob

/**
 * OneBot action 路由表。**未注册的 action 明确回 1404,不静默失败。**
 * `get_status.capabilities` 直接读这张表,所以文档与实现不会对不上。
 */
object ActionRouter {

    fun interface Handler {
        /** @return 完整的 OneBot 响应体(用 [Ob.ok] / [Ob.failed] 构造)。 */
        fun handle(params: JSONObject): JSONObject
    }

    private val handlers = LinkedHashMap<String, Handler>()

    private val suspending = HashMap<String, suspend (JSONObject) -> JSONObject>()

    internal fun registerSuspending(name: String, handle: suspend (JSONObject, Long) -> JSONObject) {
        val run: suspend (JSONObject) -> JSONObject = action@{ params ->
            val epoch = KernelGate.currentEpoch()
            if (!KernelGate.ready || !KernelGate.isEpochCurrent(epoch)) return@action Ob.notReady(name)
            val result = handle(params, epoch)
            if (KernelGate.isEpochCurrent(epoch)) result else Ob.sessionChanged(name)
        }
        register(name) { params -> ActionSuspension.sync { run(params) } }
        suspending[name] = run
    }

    internal suspend fun callWs(action: String, params: JSONObject): JSONObject {
        val name = canonical(action)
        val handler = suspending[name] ?: return call(action, params)
        return try {
            Performance.measureAction(name) { handler(params) }
        } catch (t: Throwable) {
            PicoLog.e("action $name failed", t)
            Ob.failed(Ob.RC_KERNEL_ERROR, t.javaClass.simpleName + ": " + t.message)
        }
    }

    fun register(name: String, handler: Handler) {
        suspending.remove(name)
        handlers[name] = handler
    }

    /** 一次请求始终使用入口时的账号代际，覆盖所有返回分支，包括缓存兜底。 */
    internal fun registerSession(name: String, handle: (JSONObject, Long) -> JSONObject) {
        register(name) { params ->
            val epoch = KernelGate.currentEpoch()
            if (!KernelGate.ready || !KernelGate.isEpochCurrent(epoch)) return@register Ob.notReady(name)
            val result = handle(params, epoch)
            if (KernelGate.isEpochCurrent(epoch)) result else Ob.sessionChanged(name)
        }
    }

    fun has(action: String): Boolean = handlers.containsKey(canonical(action))

    fun names(): List<String> = ArrayList(handlers.keys)

    fun call(action: String, params: JSONObject): JSONObject {
        val name = canonical(action)
        val h = handlers[name]
            ?: return Ob.failed(Ob.RC_UNSUPPORTED, "action 未实现: $action")
        return try {
            Performance.measureAction(name) { h.handle(params) }
        } catch (t: Throwable) {
            PicoLog.e("action $name failed", t)
            Ob.failed(Ob.RC_KERNEL_ERROR, t.javaClass.simpleName + ": " + t.message)
        }
    }

    /** 兼容 `_async` 后缀与 `.` 分隔的变体写法。 */
    internal fun canonical(action: String): String {
        var a = action.trim().trimStart('/')
        if (a.endsWith("_async")) a = a.substring(0, a.length - 6)
        if (a.endsWith("_rate_limited")) a = a.substring(0, a.length - 13)
        return a
    }
}
