package org.screencopy.receiver.ui

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** One queued UI task and one latest update; the media thread never waits for layout. */
internal class LatestVideoRotation(private val postUi: (() -> Unit) -> Unit) {
    private class Update(val current: () -> Boolean, val apply: () -> Unit)
    private class State(val owner: Any?, val epoch: Any, val reset: Update?, val pending: Update?)
    private val state = AtomicReference(State(null, Any(), null, null))
    private val scheduled = AtomicBoolean()

    fun beginSession(current: () -> Boolean, reset: () -> Unit): Any {
        val owner = Any()
        val update = Update({ state.get().owner === owner && current() }, reset)
        state.set(State(owner, owner, update, null))
        schedule()
        return owner
    }

    fun endSession(owner: Any) {
        while (true) {
            val previous = state.get()
            if (previous.owner !== owner) return
            if (state.compareAndSet(previous, State(null, Any(), previous.reset, previous.pending))) return
        }
    }
    fun hasSession(): Boolean = state.get().owner != null

    fun offerSession(current: () -> Boolean, apply: () -> Unit) {
        val initial = state.get()
        if (initial.owner == null) return
        val epoch = initial.epoch
        val update = Update({ state.get().epoch === epoch && current() }, apply)
        while (true) {
            val previous = state.get()
            if (previous.epoch !== epoch || !current()) return
            if (state.compareAndSet(previous, State(previous.owner, epoch, previous.reset, update))) break
        }
        schedule()
    }

    fun offer(current: () -> Boolean, apply: () -> Unit) {
        val update = Update(current, apply)
        while (true) {
            val previous = state.get()
            if (!current()) return
            if (state.compareAndSet(previous, State(previous.owner, previous.epoch, previous.reset, update))) break
        }
        schedule()
    }

    fun clear() { state.set(State(null, Any(), null, null)) }

    private fun schedule() {
        val snapshot = state.get()
        if ((snapshot.reset != null || snapshot.pending != null) &&
            scheduled.compareAndSet(false, true)) postUi(::applyLatest)
    }

    private fun applyLatest() {
        val snapshot = state.get()
        var applied = false
        try {
            val update = snapshot.pending?.takeIf { it.current() } ?: snapshot.reset?.takeIf { it.current() }
            if (update != null && state.get() === snapshot) {
                update.apply()
                applied = true
            }
        } finally {
            while (true) {
                val previous = state.get()
                if (previous.epoch !== snapshot.epoch) break
                val samePending = previous.pending === snapshot.pending
                val reset = if (previous.reset === snapshot.reset && (applied || samePending)) null else previous.reset
                val pending = if (samePending) null else previous.pending
                if (state.compareAndSet(previous, State(previous.owner, previous.epoch, reset, pending))) break
            }
            scheduled.set(false)
            schedule()
        }
    }
}
