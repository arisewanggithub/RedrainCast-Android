package dev.redrain.cast.diagnostics

import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class LiveSenderPrearm {
    companion object {
        private val cancellationWorker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            ArrayBlockingQueue<Runnable>(1),
            { action -> Thread(action, "live-prearm-cancel").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy())

        fun dispatchCancellation(action: () -> Unit): Boolean = try {
            cancellationWorker.execute { try { action() } catch (_: Exception) { } }
            true
        } catch (_: RejectedExecutionException) { false }
    }
    val id: String = UUID.randomUUID().toString().replace("-", "")
    val owner = AtomicBoolean(true)
    private val cancellation = AtomicReference<(() -> Unit)?>(null)
    private val subscribed = AtomicBoolean()

    fun onCancel(action: () -> Unit) {
        check(subscribed.compareAndSet(false, true))
        check(cancellation.compareAndSet(null, action))
        if (!owner.get()) cancellation.getAndSet(null)?.invoke()
    }

    fun cancel() {
        owner.set(false)
        cancellation.getAndSet(null)?.invoke()
    }
}
