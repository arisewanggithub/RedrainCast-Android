package dev.screencopy.sender

import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/** One native thread and one queued action per admission-bounded projection owner. */
internal class NativeVideoWorker : Closeable {
    private sealed interface State
    private object Idle : State
    private object Closed : State
    private class Work(val action: () -> Unit) : State
    private val pending = AtomicReference<State>(Idle)
    private val thread = Thread({
        while (true) {
            when (val next = pending.get()) {
                Closed -> return@Thread
                Idle -> LockSupport.park()
                is Work -> if (pending.compareAndSet(next, Idle)) {
                    try { next.action() } finally { Thread.interrupted() }
                }
            }
        }
    }, "projection-native-video").apply { isDaemon = true; start() }

    fun post(action: () -> Unit): Boolean {
        if (!thread.isAlive || !pending.compareAndSet(Idle, Work(action))) return false
        LockSupport.unpark(thread)
        return true
    }

    override fun close() {
        pending.set(Closed)
        LockSupport.unpark(thread)
    }
}
