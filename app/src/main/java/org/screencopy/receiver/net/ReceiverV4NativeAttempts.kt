package org.screencopy.receiver.net

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One native attempt per track, shared across receiver sessions. The caller obtains the counted
 * session/Surface lease before claiming a slot and retains it on a rejected claim.
 */
internal class ReceiverV4NativeAttempts {
    companion object {
        val process = ReceiverV4NativeAttempts()
    }

    private val slots = Array(2) { AtomicReference<Attempt?>() }

    fun occupied(): Boolean = slots.any { it.get() != null }
    fun tryAcquire(track: Int, owner: AutoCloseable): Attempt? {
        require(track in 1..2)
        val slot = slots[track - 1]
        val attempt = Attempt(track, owner, slot)
        return attempt.takeIf { slot.compareAndSet(null, it) }
    }

    internal class Attempt internal constructor(
        val track: Int,
        private val owner: AutoCloseable,
        private val slot: AtomicReference<Attempt?>
    ) {
        private val retired = AtomicBoolean()
        private val cleanupStarted = AtomicBoolean()
        private val failure = AtomicReference<Throwable?>()
        private val completed = CountDownLatch(1)
        private val succeeded = AtomicBoolean()

        fun current(): Boolean = !retired.get() && slot.get() === this
        fun retire() { retired.set(true) }
        fun cleanupFailure(): Throwable? = failure.get()
        fun settled(): Boolean = completed.count == 0L
        fun succeeded(): Boolean = settled() && succeeded.get()
        fun await(timeoutNanos: Long): Boolean =
            completed.await(timeoutNanos.coerceAtLeast(0), TimeUnit.NANOSECONDS) && succeeded()

        /** Run on the native owner, never the session/track bookkeeping path. */
        fun finish(cleanup: () -> Unit): Boolean {
            retire()
            if (!cleanupStarted.compareAndSet(false, true)) return false
            try {
                cleanup()
                owner.close()
                check(slot.compareAndSet(this, null))
                succeeded.set(true)
                return true
            } catch (error: Throwable) {
                failure.set(error)
                throw error
            } finally {
                completed.countDown()
            }
        }
    }
}
