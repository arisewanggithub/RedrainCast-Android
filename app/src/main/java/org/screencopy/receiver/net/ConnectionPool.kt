package org.screencopy.receiver.net

import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class ConnectionPool<C>(
    private val abort: (C) -> Unit,
    private val executor: ExecutorService = ThreadPoolExecutor(0, 32, 30, TimeUnit.SECONDS, SynchronousQueue()),
    private val overflowFactory: () -> ExecutorService = {
        ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, SynchronousQueue())
    }
) : AutoCloseable {
    private val connections = mutableSetOf<C>()
    private var closed = false
    private var overflow: ExecutorService? = null

    fun submit(connection: C, run: () -> Unit): Boolean {
        val admitted = try {
            trySubmit(connection, run)
        } catch (error: Exception) {
            try { abort(connection) } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
            throw error
        }
        if (!admitted) abort(connection)
        return admitted
    }

    /** A rejection does not close the socket; caller retains ownership. */
    @Synchronized
    fun trySubmit(connection: C, run: () -> Unit): Boolean {
        if (closed || connections.size >= 32 || !connections.add(connection)) return false
        val task = Runnable {
            try { run() } finally {
                synchronized(this) {
                    connections.remove(connection)
                }
            }
        }
        var submitted = false
        try {
            try {
                executor.execute(task)
            } catch (_: RejectedExecutionException) {
                try {
                    val extra = overflow ?: overflowFactory().also { overflow = it }
                    extra.execute(task)
                } catch (_: RejectedExecutionException) {
                    return false
                }
            }
            submitted = true
            return true
        } finally {
            if (!submitted) {
                connections.remove(connection)
            }
        }
    }

    @Synchronized
    fun snapshot(): List<C> = connections.toList()

    @Synchronized internal fun ordinaryCount(): Int = connections.size

    override fun close() {
        val owned = synchronized(this) {
            if (closed) return
            closed = true
            executor.shutdown()
            overflow?.shutdown()
            connections.toList()
        }
        val errors = mutableListOf<Exception>()
        owned.forEach {
            try { abort(it) } catch (e: Exception) { errors.add(e) }
        }
        if (errors.isNotEmpty()) throw IllegalStateException("Could not close all client sockets", errors.first()).also {
            errors.drop(1).forEach(it::addSuppressed)
        }
    }

    fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean {
        val nanos = unit.toNanos(timeout)
        val started = System.nanoTime()
        if (!executor.awaitTermination(nanos, TimeUnit.NANOSECONDS)) return false
        val remaining = (nanos - (System.nanoTime() - started)).coerceAtLeast(0)
        val extra = synchronized(this) { overflow }
        return extra?.awaitTermination(remaining, TimeUnit.NANOSECONDS) ?: true
    }
}
