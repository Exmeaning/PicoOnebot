package pico.onebot.core

/**
 * 把同一 key 的并发调用合并成一次底层请求。
 *
 * 第一个调用者负责执行 [await] 传入的 start；其余调用者直接等同一个 Promise。
 * 任何调用者超时都只减少自己的计数，只有最后一个调用者离开时才移除等待项，
 * 这样即使最早发起的那个 action 已超时，其他并发调用者仍能收到结果。
 * 没有 Android 依赖，便于单测。
 */
class CoalescingWaiters<K : Any, T : Any> {

    sealed class Outcome<out T> {
        class Success<T>(val value: T) : Outcome<T>()
        class Failed(val code: Int, val message: String) : Outcome<Nothing>()
        object Cancelled : Outcome<Nothing>()
    }

    private class Waiter<T : Any>(val promise: Promise<Outcome<T>>) {
        var callers: Int = 0
    }

    private val lock = Any()
    private val waiters = HashMap<K, Waiter<T>>()

    /**
     * @param start 只由第一个调用者执行。内核明确失败时调用 fail；成功后由别处 complete。
     * @return 结果；超时返回 null。
     */
    fun await(
        key: K,
        timeoutMs: Long,
        start: (fail: (Int, String) -> Unit) -> Unit
    ): Outcome<T>? {
        var startNow = false
        val waiter = synchronized(lock) {
            val existing = waiters[key]
            if (existing != null) {
                existing.callers++
                existing
            } else {
                val created = Waiter<T>(Promise())
                created.callers = 1
                waiters[key] = created
                startNow = true
                created
            }
        }
        if (startNow) {
            val fail: (Int, String) -> Unit = { code, msg ->
                // 只移除本次 start 对应的 waiter。A 超时后 B 可能已建立新 waiter；
                // A 的迟到失败回调不能把 B 的等待项删掉或把 A 的错误递给 B。
                completeFor(key, waiter, Outcome.Failed(code, msg))
            }
            try {
                start(fail)
            } catch (t: Throwable) {
                fail(-1, t.message ?: t.javaClass.simpleName)
            }
        }
        val result = waiter.promise.await(timeoutMs.coerceAtLeast(1L))
        synchronized(lock) {
            waiter.callers--
            if (waiter.callers <= 0 && waiters[key] === waiter) waiters.remove(key)
        }
        return result
    }

    fun complete(key: K, result: Outcome<T>) {
        val waiter = synchronized(lock) { waiters.remove(key) } ?: return
        waiter.promise.resolve(result)
    }

    private fun completeFor(key: K, expected: Waiter<T>, result: Outcome<T>) {
        val waiter = synchronized(lock) {
            if (waiters[key] === expected) waiters.remove(key) else null
        } ?: return
        waiter.promise.resolve(result)
    }

    /** 会话失效/切号：唤醒所有等待者并清空。 */
    fun reset() {
        val snapshot = synchronized(lock) {
            val list = waiters.values.toList()
            waiters.clear()
            list
        }
        for (waiter in snapshot) waiter.promise.resolve(Outcome.Cancelled)
    }
}
