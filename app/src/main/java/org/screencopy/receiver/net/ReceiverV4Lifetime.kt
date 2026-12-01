package org.screencopy.receiver.net

import java.util.concurrent.atomic.AtomicBoolean

/** Keeps the session and its presentation alive until every native attempt has retired. */
internal class ReceiverV4Lifetime(private val owner: AutoCloseable) : AutoCloseable {
    private var references = 1
    private var closing = false
    private val deferred = mutableListOf<AutoCloseable>()

    @Synchronized fun retain(): AutoCloseable? {
        if (closing) return null
        references++
        val released = AtomicBoolean()
        return AutoCloseable { if (released.compareAndSet(false, true)) release() }
    }

    @Synchronized fun defer(resource: AutoCloseable) {
        check(references > 0)
        deferred.add(resource)
    }

    override fun close() {
        synchronized(this) {
            if (closing) return
            closing = true
        }
        release()
    }

    private fun release() {
        val resources = synchronized(this) {
            check(references > 0)
            references--
            if (references == 0) deferred.toList() else return
        }
        var failure: Throwable? = null
        for (resource in resources) {
            try { resource.close() } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
        owner.close()
    }
}
