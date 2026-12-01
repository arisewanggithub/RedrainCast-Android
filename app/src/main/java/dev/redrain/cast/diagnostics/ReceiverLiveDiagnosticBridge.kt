package dev.redrain.cast.diagnostics

import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Invoked by an admitted control reader; recorder and output work runs on a bounded worker. */
internal class ReceiverLiveDiagnosticBridge(
    private val current: () -> Boolean,
    private val create: () -> AdmittedLiveDiagnosticSource,
    private val send: (JSONObject, () -> Boolean) -> Unit,
    private val initialFence: () -> Unit = {},
    private val initialCleanup: () -> Unit = {},
    private val prearmed: Boolean = false,
    private val setVideoMode: (JSONObject) -> JSONObject = {
        JSONObject().put("status", "error").put("code", "UNSUPPORTED")
    },
    private val restoreVideoMode: () -> Unit = {}
) {
    companion object {
        private val deadlines = java.util.concurrent.ScheduledThreadPoolExecutor(1) {
            Thread(it, "live-diagnostic-expiry").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
    private val open = AtomicBoolean(true)
    private val leaseGeneration = AtomicLong()
    @Volatile private var lease: java.util.concurrent.ScheduledFuture<*>? = null
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(1),
        { task -> Thread(task, "live-diagnostic-source").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy())
    @Volatile private var source: AdmittedLiveDiagnosticSource? = null
    @Volatile private var run: String? = null
    @Volatile private var tail = false
    @Volatile private var tailError: String? = null

    fun request(command: JSONObject): Boolean {
        if (!open.get() || !current() || command.toString().length > 2048) return false
        val runId = (command.opt("run") as? String)?.takeIf { it.matches(Regex("[0-9a-f]{32}")) } ?: return false
        val id = (command.opt("requestId") as? String)?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) }
            ?: return false
        val after = try { LiveSummaryWire.count(command.opt("after")) ?: return false }
            catch (_: IllegalArgumentException) { return false }
        val expected = try {
            if (command.isNull("sequence")) null else LiveSummaryWire.positive(command.opt("sequence"))
        } catch (_: IllegalArgumentException) { return false }
        val offset = command.opt("offset") as? Int ?: return false
        if (offset !in 0 until LiveDiagnosticChunks.RECORD_BYTES || expected == null && offset != 0) return false
        val mode = command.opt("setMode") as? JSONObject
        val expectedKeys = setOf("state", "message", "run", "requestId", "after", "sequence", "offset") +
            if (mode != null) setOf("setMode") else emptySet()
        if (command.keys().asSequence().toSet() != expectedKeys) return false
        synchronized(this) {
            if (!open.get() || run != null && run != runId) return false
            run = runId
        }
        try {
            worker.execute {
                try {
                    if (!open.get() || !current()) return@execute
                    val active = source ?: create().also {
                        source = it
                        if (!open.get() || !current()) { it.fence(); return@execute }
                    }
                    val failure = tailError
                    if (failure != null) respond(runId, id, JSONObject().put("status", "error").put("code", failure))
                    else if (mode != null) respond(runId, id, setVideoMode(mode))
                    else {
                        if (!tail) {
                            active.renew()
                            armExpiry()
                        }
                        respond(runId, id, active.page(after, expected, offset))
                    }
                } catch (error: Exception) {
                    val code = (error as? DiagnosticError)?.code ?: "INTERNAL"
                    respond(runId, id, JSONObject().put("status", "error").put("code", code))
                } finally {
                    if (!open.get() || !current()) cleanup()
                }
            }
            return true
        } catch (_: RejectedExecutionException) {
            return false
        }
    }

    fun matchesRun(value: String): Boolean = open.get() && run == value
    fun isOpen(): Boolean = open.get()
    fun beginTail(): Boolean {
        if (!open.get() || !current() || !prearmed && (run == null || source == null)) return false
        tail = true
        return try {
            worker.execute {
                try {
                    if (!open.get() || !current()) throw DiagnosticError("SESSION_ENDED")
                    val active = source ?: create().also { source = it }
                    active.finishReceiverTail()
                } catch (_: Exception) { tailError = "TAIL_TRUNCATED" }
            }
            true
        } catch (_: RejectedExecutionException) {
            tail = false
            false
        }
    }
    fun startInitialLease() {
        try { worker.execute { armExpiry() } }
        catch (_: RejectedExecutionException) { close() }
    }

    @Synchronized private fun armExpiry() {
        if (!open.get()) return
        val generation = leaseGeneration.incrementAndGet()
        lease?.cancel(false)
        lease = deadlines.schedule({ expire(generation) }, 60, TimeUnit.SECONDS)
    }

    private fun expire(generation: Long) {
        close(generation)
    }

    private fun respond(run: String, requestId: String, result: JSONObject) {
        if (!open.get() || !current()) return
        val message = JSONObject().put("state", "session-live-diagnostic").put("message", "metadata")
            .put("run", run).put("requestId", requestId).put("result", result)
        try {
            send(message) { open.get() && current() &&
                (result.opt("status") == "error" || source?.current() == true) }
        }
        catch (_: Exception) { }
    }

    fun close() {
        close(null)
    }

    private fun close(expectedLease: Long?) {
        synchronized(this) {
            if (expectedLease != null && leaseGeneration.get() != expectedLease) return
            if (!open.compareAndSet(true, false)) return
            leaseGeneration.incrementAndGet()
            lease?.cancel(false)
            lease = null
        }
        initialFence()
        source?.fence()
        try { restoreVideoMode() }
        catch (error: Exception) {
            android.util.Log.w("LiveDiagnosticBridge", "Scoped receiver restoration failed", error)
        }
        try { worker.execute { cleanup() } }
        catch (_: RejectedExecutionException) { }
        worker.shutdown()
    }

    private fun cleanup() {
        source?.let { it.cleanup(); source = null }
        initialCleanup()
    }
}
