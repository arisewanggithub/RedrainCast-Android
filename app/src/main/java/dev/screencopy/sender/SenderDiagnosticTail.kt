package dev.screencopy.sender

import dev.redrain.cast.diagnostics.SenderTelemetrySession
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Retired-control ownership, independent of the media/session teardown thread. */
internal class SenderDiagnosticTail(
    private val link: ReceiverLink,
    private val session: Long,
    private val telemetry: SenderTelemetrySession,
    private val finished: () -> Unit,
    private val timeoutMs: Long = 10_000,
    private val frameAccepted: () -> Unit = {}
) {
    companion object {
        private val workers = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(1),
            { action -> Thread(action, "sender-live-tail").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy())
        private val deadlines = java.util.concurrent.ScheduledThreadPoolExecutor(1) {
            Thread(it, "sender-live-tail-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }

    private val open = AtomicBoolean(true)
    @Volatile private var deadline: java.util.concurrent.ScheduledFuture<*>? = null
    fun current(): Boolean = open.get() && telemetry.liveDiagnosticsCurrent()

    fun start(): Boolean {
        if (!current()) return false
        deadline = deadlines.schedule({ close("TAIL_TIMEOUT") }, timeoutMs, TimeUnit.MILLISECONDS)
        return try {
            workers.execute {
                try {
                    while (current()) {
                        val message = link.receive()
                        if (!current()) break
                        if (message.session != session || message.type != Wire.STATUS ||
                            message.json().optString("state") != "session-live-diagnostic")
                            throw java.io.IOException("Invalid live diagnostic tail frame")
                        if (telemetry.acceptLiveDiagnostics(message.json())) frameAccepted()
                    }
                } catch (_: Exception) {
                    if (open.get()) telemetry.liveTailFailed("TAIL_TRANSPORT_FAILED")
                } finally {
                    close()
                    try { link.close() } catch (_: Exception) { }
                }
            }
            true
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            close("TAIL_TRUNCATED")
            false
        }
    }

    fun send(frame: JSONObject) {
        if (!current()) throw java.io.IOException("Live tail retired")
        try {
            link.send(Wire.control(Wire.STATUS, session, frame))
            if (!current()) throw java.io.IOException("Live tail retired")
        } catch (error: Exception) {
            close("TAIL_TRANSPORT_FAILED")
            throw error
        }
    }

    fun close(reason: String? = null) {
        if (!open.compareAndSet(true, false)) return
        if (reason != null) telemetry.liveTailFailed(reason)
        deadline?.cancel(false)
        try { link.liveControlSocket.close() } catch (_: Exception) { }
        finished()
    }
}
