package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.screencopy.receiver.protocol.StrictJson

internal interface LiveCastAttachment {
    fun inspect(): LiveCastIdentity = throw DiagnosticError("STATE_UNAVAILABLE")
    fun attach(deadlineNs: Long, expected: LiveCastIdentity): LiveCaptureSession
    fun attached(capture: LiveCaptureSession) {}
    fun enqueueFinalSample(capture: LiveCaptureSession): Boolean
    fun enqueueReceiverStop(capture: LiveCaptureSession): Boolean
    fun detached(capture: LiveCaptureSession)
}

/** Separate live-only LF protocol; a response must complete before the next request is dispatched. */
internal class LiveCollectorProtocol(
    private val clockId: String,
    private val attachment: LiveCastAttachment,
    private val connectionValid: () -> Boolean,
    private val clock: () -> Long = System::nanoTime,
    private val acceptedAt: Long = clock()
) {
    class Response internal constructor(
        val bytes: ByteArray, internal val deadlineNs: Long,
        internal val hello: Boolean = false, internal val stop: Boolean = false,
        internal val fetch: LiveCaptureSession.Page? = null, internal val closeAfter: Boolean = false
    )
    private var lastNow = acceptedAt
    private val helloDeadline = deadline(acceptedAt, 5_000_000_000L)
    private var idleDeadline: Long? = null
    private var ready = false
    @Volatile private var closed = false
    @Volatile private var connectionCloser: (() -> Unit)? = null
    private var operationDeadline: ((Long) -> Unit)? = null
    private var inFlight: Response? = null
    private var capture: LiveCaptureSession? = null
    private val ids = LiveRequestIds()
    private var tokens = 20L
    private var refillAt = acceptedAt
    val closing: Boolean get() = closed

    private fun deadline(now: Long, duration: Long) = try { Math.addExact(now, duration) }
    catch (_: ArithmeticException) { throw DiagnosticError("STATE_UNAVAILABLE") }

    private fun now(): Long {
        val now = clock()
        if (closed || !connectionValid() || liveQueueAgeNs(now, lastNow) == null) {
            close()
            throw DiagnosticError("STATE_UNAVAILABLE")
        }
        lastNow = now
        return now
    }

    fun readDeadlineNs(): Long {
        val now = now()
        val limit = if (!ready) helloDeadline else idleDeadline ?: capture?.readDeadlineNs()
            ?: throw DiagnosticError("STATE_UNAVAILABLE")
        if (now >= limit || capture?.responseFence() == false) {
            close()
            throw DiagnosticError("STATE_UNAVAILABLE")
        }
        return limit
    }

    fun handle(bytes: ByteArray): Response {
        check(inFlight == null) { "Previous live response not completed" }
        require(bytes.size <= 16_384)
        val request = StrictJson.decode(bytes, maxDepth = 11, trackSizes = false)
        val received = now()
        if (received >= if (!ready) helloDeadline else idleDeadline ?: Long.MAX_VALUE) {
            close()
            throw DiagnosticError("STATE_UNAVAILABLE")
        }
        val outputReservation = ByteArray(16_384)
        var responseId: Any = JSONObject.NULL
        val rawOp = request.opt("op") as? String
        val op = rawOp?.takeIf { it in OPERATIONS }
        val response = JSONObject().put("v", 2).put("op", op ?: JSONObject.NULL)
        var closeAfter = false
        var hello = false
        val stopping = op == "STOP"
        var page: LiveCaptureSession.Page? = null
        var committed = false
        val responseDeadline = minOf(deadline(received, 5_000_000_000L),
            if (!ready) helloDeadline else if (op == "ATTACH") Long.MAX_VALUE else idleDeadline ?: Long.MAX_VALUE)
        operationDeadline?.invoke(responseDeadline)
        try {
            if (!ready) {
                responseId = (request.opt("id") as? String)?.takeIf {
                    it.matches(Regex("[A-Za-z0-9_-]{1,64}"))
                } ?: JSONObject.NULL
            } else {
                val rawId = request.opt("id") as? String
                when (rawId?.let(ids::consume) ?: LiveRequestIds.Result.INVALID) {
                    LiveRequestIds.Result.INVALID -> throw DiagnosticError("INVALID_ARGUMENT")
                    LiveRequestIds.Result.STALE -> {
                        responseId = checkNotNull(rawId)
                        throw DiagnosticError("DUPLICATE_ID")
                    }
                    LiveRequestIds.Result.EXHAUSTED -> {
                        close()
                        throw DiagnosticError("STATE_UNAVAILABLE")
                    }
                    LiveRequestIds.Result.ACCEPTED_LAST -> { responseId = checkNotNull(rawId); closeAfter = true }
                    LiveRequestIds.Result.ACCEPTED -> responseId = checkNotNull(rawId)
                }
            }
            if (request.opt("v") !is Int || request.opt("v") != 2) {
                closeAfter = true
                throw DiagnosticError("UNSUPPORTED_VERSION")
            }
            fields(request, "v", "id", "op", "args")
            if (responseId === JSONObject.NULL) throw DiagnosticError("INVALID_ARGUMENT")
            if (!ready && op != "HELLO") {
                closeAfter = true
                throw DiagnosticError("HELLO_REQUIRED")
            }
            consumeRate(received)
            if (op == null) throw DiagnosticError("UNKNOWN_OPERATION")
            val args = request.opt("args") as? JSONObject ?: throw DiagnosticError("INVALID_ARGUMENT")
            val result = when (op) {
                "HELLO" -> {
                    fields(args, "liveSummary")
                    if (ready || args.opt("liveSummary") != true) throw DiagnosticError("INVALID_ARGUMENT")
                    hello = true
                    JSONObject().put("access", "lan").put("clockId", clockId).put("liveSummary", 1)
                        .put("delivery", "fetch").put("testIdentity", 1)
                }
                "PING" -> { fields(args); JSONObject().put("alive", true) }
                "INSPECT" -> {
                    fields(args)
                    if (capture != null) throw DiagnosticError("BUSY")
                    attachment.inspect().json()
                }
                "ATTACH" -> {
                    fields(args, "expected")
                    val expected = try { LiveCastIdentity.parse(args.opt("expected")) }
                    catch (_: IllegalArgumentException) { throw DiagnosticError("INVALID_ARGUMENT") }
                    if (capture != null) throw DiagnosticError("BUSY")
                    val bound = attachment.attach(deadline(received, 5_000_000_000L), expected)
                    val admitted = synchronized(this) {
                        if (closed) false else { capture = bound; true }
                    }
                    if (!admitted) {
                        bound.retire()
                        attachment.detached(bound)
                        throw DiagnosticError("STATE_UNAVAILABLE")
                    }
                    val result = bound.commitAttach().put("identity", expected.json())
                    committed = true
                    attachment.attached(bound)
                    result
                }
                "RENEW", "STATUS" -> {
                    val bound = bound(args)
                    val result = bound.renew()
                    committed = true
                    result
                }
                "FETCH" -> {
                    fields(args, "pairId", "captureEpoch", "afterSenderSeq", "afterReceiverSeq", "limit")
                    val bound = bound(args, exact = false)
                    val afterSender = unsigned(args, "afterSenderSeq", positive = false)
                    val afterReceiver = unsigned(args, "afterReceiverSeq", positive = false)
                    val limit = args.opt("limit") as? Int ?: throw DiagnosticError("INVALID_ARGUMENT")
                    if (limit !in 1..32) throw DiagnosticError("INVALID_ARGUMENT")
                    page = bound.prepareFetch(afterSender, afterReceiver, limit, responseId.toString())
                    val result = bound.commitFetch(checkNotNull(page))
                    committed = true
                    result
                }
                "STOP" -> {
                    val bound = bound(args)
                    if (bound.beginStop(received)) {
                        committed = true
                        val worker = attachment.enqueueFinalSample(bound)
                        val lane = attachment.enqueueReceiverStop(bound)
                        bound.acknowledgeStopEnqueues(worker, lane)
                    } else bound.repeatStop()
                }
                else -> throw DiagnosticError("UNKNOWN_OPERATION")
            }
            response.put("id", responseId).put("ok", true).put("result", result)
        } catch (error: DiagnosticError) {
            if (committed) {
                close()
                throw error
            }
            if (stopping || op == "HELLO") closeAfter = true
            response.put("id", responseId).put("ok", false).put("error",
                JSONObject().put("code", error.code).put("message", error.code))
        } catch (error: Exception) {
            android.util.Log.e("RemoteDiagnostics", "Live diagnostic operation failed")
            close()
            throw error
        }
        val encoded = (response.toString() + "\n").toByteArray(Charsets.UTF_8)
        if (encoded.size > outputReservation.size || now() >= responseDeadline) {
            close()
            throw DiagnosticError("STATE_UNAVAILABLE")
        }
        return Response(encoded, responseDeadline, hello, stopping, page, closeAfter).also { inFlight = it }
    }

    fun beforeWrite(response: Response): Boolean {
        if (inFlight !== response) return false
        val now = try { now() } catch (_: DiagnosticError) { return false }
        if (now >= response.deadlineNs ||
            capture?.responseFence(attaching = !ready || idleDeadline != null) == false ||
            response.stop && capture?.stopResponseFence() == false) {
            close()
            return false
        }
        return true
    }

    fun completed(response: Response, fullyWritten: Boolean): Boolean {
        if (inFlight !== response) return false
        if (!fullyWritten || !beforeWrite(response)) { close(); return false }
        if (response.fetch != null && capture?.completeFetch(response.fetch, true) != true) {
            close()
            return false
        }
        if (response.hello) {
            ready = true
            idleDeadline = deadline(lastNow, 60_000_000_000L)
        }
        if (capture != null) idleDeadline = null
        inFlight = null
        if (response.closeAfter) { close(); return false }
        return true
    }

    fun onConnectionClose(closeConnection: () -> Unit) {
        connectionCloser = closeConnection
        if (closed) closeConnection()
    }
    fun onOperationDeadline(armDeadline: (Long) -> Unit) { operationDeadline = armDeadline }

    fun close() {
        val old = synchronized(this) {
            closed = true
            inFlight = null
            capture.also { capture = null }
        }
        old?.let { it.retire(); attachment.detached(it) }
        connectionCloser?.invoke()
    }

    private fun bound(args: JSONObject, exact: Boolean = true): LiveCaptureSession {
        if (exact) fields(args, "pairId", "captureEpoch")
        val bound = capture ?: throw DiagnosticError("STATE_UNAVAILABLE")
        if (args.opt("pairId") != bound.pairId || unsigned(args, "captureEpoch", true) != bound.epoch)
            throw DiagnosticError("STATE_UNAVAILABLE")
        return bound
    }

    private fun consumeRate(now: Long) {
        val elapsed = liveQueueAgeNs(now, refillAt) ?: throw DiagnosticError("STATE_UNAVAILABLE")
        val added = elapsed / 50_000_000L
        tokens = minOf(20L, tokens + minOf(20L, added))
        if (added > 0) refillAt = now - elapsed % 50_000_000L
        if (tokens == 0L) throw DiagnosticError("RATE_LIMITED")
        tokens--
    }

    private fun unsigned(args: JSONObject, key: String, positive: Boolean): Long {
        val raw = args.opt(key) as? String ?: throw DiagnosticError("INVALID_ARGUMENT")
        if (!raw.matches(Regex(if (positive) "[1-9][0-9]{0,18}" else "0|[1-9][0-9]{0,18}")))
            throw DiagnosticError("INVALID_ARGUMENT")
        return raw.toLongOrNull() ?: throw DiagnosticError("INVALID_ARGUMENT")
    }
    private fun fields(value: JSONObject, vararg keys: String) {
        if (value.keys().asSequence().toSet() != keys.toSet()) throw DiagnosticError("INVALID_ARGUMENT")
    }
    private companion object { val OPERATIONS = setOf("HELLO", "INSPECT", "ATTACH", "RENEW", "STATUS", "FETCH", "STOP", "PING") }
}
