package org.screencopy.receiver.net

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * One native attempt per track, shared across receiver sessions. The caller obtains the counted
 * session/Surface lease before claiming a slot and retains it on a rejected claim.
 */
internal class ReceiverV4NativeAttempts {
    companion object {
        val process = ReceiverV4NativeAttempts()
    }

    private val slots = Array(2) { AtomicReference<Attempt?>() }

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

        fun current(): Boolean = !retired.get() && slot.get() === this
        fun retire() { retired.set(true) }
        fun cleanupFailure(): Throwable? = failure.get()

        /** Run on the native owner, never the session/track bookkeeping path. */
        fun finish(cleanup: () -> Unit): Boolean {
            retire()
            if (!cleanupStarted.compareAndSet(false, true)) return false
            try {
                cleanup()
                owner.close()
                check(slot.compareAndSet(this, null))
                return true
            } catch (error: Throwable) {
                failure.set(error)
                throw error
            }
        }
    }
}
