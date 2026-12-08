package org.screencopy.receiver.net

import dev.redrain.cast.diagnostics.ReceiverLiveDiagnosticBridge
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.Type
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Owns only a retired control connection; it never owns playback resources. */
internal class ReceiverDiagnosticTail(
    private val socket: Socket,
    private val session: Long,
    private val bridge: ReceiverLiveDiagnosticBridge,
    private val currentOwner: () -> Boolean,
    private val read: () -> Message,
    private val closed: () -> Unit,
    private val timeoutMs: Long = 10_000,
    private val worker: Executor = workers
) {
    companion object {
        private val workers = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(1),
            { action -> Thread(action, "receiver-live-tail").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy())
        private val deadlines = java.util.concurrent.ScheduledThreadPoolExecutor(1) {
            Thread(it, "receiver-live-tail-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }

    private val open = AtomicBoolean(true)
    @Volatile private var deadline: java.util.concurrent.ScheduledFuture<*>? = null
    fun current(): Boolean = open.get() && currentOwner() && !socket.isClosed

    fun start(): Boolean {
        if (!current() || !bridge.beginTail()) return false
        deadline = deadlines.schedule({ close() }, timeoutMs, TimeUnit.MILLISECONDS)
        return try {
            worker.execute {
                try {
                    while (current()) {
                        val message = read()
                        if (!current() || message.session != session || message.type != Type.STATUS) break
                        val json = message.json()
                        when (json.optString("state")) {
                            "live-diagnostic-request" -> if (!bridge.request(json)) break
                            "live-diagnostic-stop" -> {
                                if (bridge.matchesRun(json.optString("run"))) break
                            }
                            else -> break
                        }
                    }
                } catch (_: Exception) {
                    // Closing the transport is the explicit failure signal to the sender.
                } finally { close() }
            }
            true
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            close()
            false
        }
    }

    fun close() {
        if (!open.compareAndSet(true, false)) return
        deadline?.cancel(false)
        bridge.close()
        try { socket.close() } catch (_: Exception) { }
        closed()
    }
}
