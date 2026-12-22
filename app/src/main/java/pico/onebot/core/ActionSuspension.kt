package pico.onebot.core

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.*

/** WS 回调在专用线程继续执行，避免在 QQ 回调和超时线程上解码、写盘或等待其他 RPC。 */
internal object ActionSuspension : AbstractCoroutineContextElement(Key) {
    object Key : CoroutineContext.Key<ActionSuspension>
    private val deadlines = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "pico-deadline").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val workers = ThreadPoolExecutor(
        4, 4, 60L, TimeUnit.SECONDS, LinkedBlockingQueue(),
        java.util.concurrent.ThreadFactory { r -> Thread(r, "pico-resume").apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }

    private fun <T> completion(done: (Result<T>) -> Unit) = object : Continuation<T> {
        override val context = ActionSuspension
        override fun resumeWith(result: Result<T>) = done(result)
    }

    fun <T> start(block: suspend () -> T, done: (Result<T>) -> Unit) =
        block.startCoroutine(completion(done))

    fun <A, T> start(input: A, block: suspend (A) -> T, done: (Result<T>) -> Unit) =
        block.startCoroutine(input, completion(done))

    // HTTP 与合并转发仍沿用原线程阻塞语义，EmptyCoroutineContext 下 waitFor 不挂起。
    fun <T> sync(block: suspend () -> T): T {
        var output: Result<T>? = null
        block.startCoroutine(object : Continuation<T> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<T>) { output = result }
        })
        return checkNotNull(output).getOrThrow()
    }

    // 限速等待复用超时调度器，定时线程只派发恢复任务。同步调用保留中断语义。
    suspend fun pause(ms: Long): Boolean {
        if (coroutineContext[Key] == null) return sleep(ms)
        return suspendCoroutine { next ->
            deadlines.schedule({ workers.execute { next.resume(true) } }, ms, TimeUnit.MILLISECONDS)
        }
    }

    fun sleep(ms: Long): Boolean = try {
        Thread.sleep(ms)
        true
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    suspend fun <T> waitFor(promise: Promise<T>, ms: Long): T? {
        if (coroutineContext[Key] == null || ms <= 0 || promise.awaited(0)) return promise.await(ms)
        return suspendCoroutine { continuation ->
            val pending = AtomicReference<Continuation<T?>?>(continuation)
            fun finish(result: T?) {
                val next = pending.getAndSet(null) ?: return
                workers.execute { next.resume(result) }
            }
            val timeout = deadlines.schedule({ finish(null) }, ms, TimeUnit.MILLISECONDS)
            promise.whenComplete { value ->
                timeout.cancel(false)
                finish(value)
            }
        }
    }
}
