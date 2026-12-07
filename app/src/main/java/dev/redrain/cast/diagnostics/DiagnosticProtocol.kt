package dev.redrain.cast.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.screencopy.receiver.protocol.StrictJson
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.UUID

internal class DiagnosticDeliveryExhausted : Exception()

/** Unauthenticated paired collector protocol, confined to its diagnostic I/O worker. */
internal class DiagnosticProtocol(
    private val recorder: DiagnosticRecorder,
    private val clock: () -> Long = System::nanoTime,
    private val acquire: () -> Boolean = { true },
    private val registry: DiagnosticArmRegistry = DiagnosticArmRegistry(recorder, clock),
    private val livePermitted: () -> Boolean = { true }
) {
    data class Ownership(val pairId: String, val generation: Long)

    private val ids = HashSet<String>()
    private val connectionId = UUID.randomUUID().toString()
    private val delivery = DiagnosticDeliveryBudget()
    private var tokens = 20.0
    private var budgetAt = clock()
    private var ownership: Ownership? = null
    private var live: TelemetryRegistry.LiveSession? = null
    private val liveRecords = java.util.concurrent.atomic.AtomicReference<SenderLiveDiagnosticBridge?>()
    private val liveInspection =
        java.util.concurrent.atomic.AtomicReference<Pair<TelemetryRegistry.LiveSession, SenderLiveDiagnosticBridge>?>()
    private val localRecords = java.util.concurrent.atomic.AtomicReference<AdmittedLiveDiagnosticSource?>()
    private val armedLive = java.util.concurrent.atomic.AtomicReference<Pair<String, LiveSenderPrearm>?>()
    private val liveClosed = java.util.concurrent.atomic.AtomicBoolean()
    var ready = false
        private set
    var closing = false
        private set

    fun ownership(): Ownership? = ownership

    fun disconnected(snapshot: Ownership?, reason: String) {
        closeLiveRecords()
        if (snapshot != null)
            registry.disconnected(connectionId, snapshot.pairId, snapshot.generation, reason)
    }

    fun closeLiveRecords() {
        liveClosed.set(true)
        liveInspection.getAndSet(null)?.let { (handle, bridge) -> handle.closeInspection(bridge) }
        val armed = armedLive.getAndSet(null)
        armed?.second?.cancel()
        releaseLiveRecords()
        armed?.let { (id, arm) ->
            recorder.retireLiveCapture(id, arm.owner)
        }
    }

    private fun releaseLiveRecords() {
        liveRecords.getAndSet(null)?.let { live?.closeRecords(it) }
        localRecords.getAndSet(null)?.cleanup()
    }

    fun handle(bytes: ByteArray): JSONObject {
        require(bytes.size <= 16_384) { "Oversized diagnostic frame" }
        val request = StrictJson.decode(bytes, maxDepth = 8, trackSizes = false)
        val id = (request.opt("id") as? String)?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) }
        val op = (request.opt("op") as? String)?.takeIf { it.length in 1..64 }
        val responseOp = op?.takeIf { it in setOf("HELLO", "START", "STATUS", "CONNECTIONS", "FETCH",
            "END", "CLEAR", "CLOCK", "PING", "LIVE_ARM", "LIVE_INSPECT", "LIVE_FETCH", "LIVE_RECORD_FETCH",
            "LIVE_SET_MODE", "LIVE_ISOLATION_INSPECT") }
        val response = JSONObject().put("v", 2).put("id", id ?: JSONObject.NULL).put("op", responseOp ?: JSONObject.NULL)
        val received = clock()
        var reserved = false
        try {
            if (request.opt("v") !is Int) invalid()
            if (request.opt("v") != 2) {
                closing = true
                throw DiagnosticError("UNSUPPORTED_VERSION")
            }
            fields(request, "v", "id", "op", "args")
            if (id == null || op == null) invalid()
            val args = request.opt("args") as? JSONObject ?: invalid()
            val now = clock()
            tokens = (tokens + (now - budgetAt).coerceAtLeast(0) * 20.0 / 1e9).coerceAtMost(20.0)
            budgetAt = now
            if (tokens < 1) throw DiagnosticError("RATE_LIMITED")
            tokens--
            if (id in ids) throw DiagnosticError("DUPLICATE_ID")
            if (ids.size >= 4096) { closing = true; throw DiagnosticError("RATE_LIMITED") }
            ids.add(id)
            if (!ready && op != "HELLO") {
                closing = true
                throw DiagnosticError("HELLO_REQUIRED")
            }
            if (op in setOf("START", "END", "CLEAR")) {
                if (!delivery.tryAcquire(clock(), 0, 8192, reserveBytes = 256, reserveSlots = 1))
                    throw DiagnosticError("RATE_LIMITED")
                reserved = true
            }
            val result = when (op) {
                "HELLO" -> {
                    fields(args)
                    if (ready) invalid()
                    if (!acquire()) { closing = true; throw DiagnosticError("BUSY") }
                    ready = true
                    JSONObject().put("access", "lan").put("clockId", recorder.clockId)
                        .put("connectionId", connectionId).put("pairedNextCast", 1)
                        .put("liveTelemetry", 1)
                        .put("liveRecordProxy", 1)
                        .put("liveIsolationInspection", 1)
                        .put("senderFlags", JSONArray(DiagnosticRecorder.capabilities.getValue("sender").sorted()))
                        .put("receiverFlags", JSONArray(DiagnosticRecorder.capabilities.getValue("receiver").sorted()))
                        .put("limits", DiagnosticRecorder.limits()).put("delivery", "fetch")
                        .put("metricAvailability", JSONObject().put("tcpKernel", false)
                            .put("transportProvenance", "application_socket_calls")
                            .put("videoPresentation", "codec_release_and_optional_render_callback")
                            .put("physicalDisplay", false))
                }
                "START" -> {
                    fields(args, "target", "senderFlags", "receiverFlags", "durationMs", "samplePeriodMs")
                    val target = args.opt("target") as? JSONObject ?: invalid()
                    fields(target, "nextSession")
                    if (target.opt("nextSession") != true) invalid()
                    val result = registry.start(connectionId, flags(args, "senderFlags"), flags(args, "receiverFlags"),
                        integer(args, "durationMs"), integer(args, "samplePeriodMs"))
                    ownership = Ownership(result.getString("pairId"), decimal(result, "armGeneration"))
                    result
                }
                "STATUS" -> {
                    if (args.length() == 0) registry.statusCurrent(connectionId)
                    else { fields(args, "pairId"); registry.status(connectionId, string(args, "pairId", 64)) }
                }
                "CONNECTIONS" -> { fields(args); registry.connections(connectionId) }
                "FETCH" -> {
                    fields(args, "pairId", "afterSenderSeq", "afterReceiverSeq", "limit")
                    registry.fetch(connectionId, string(args, "pairId", 64), decimal(args, "afterSenderSeq"),
                        decimal(args, "afterReceiverSeq"), integer(args, "limit"), id)
                }
                "END" -> { fields(args, "pairId"); registry.end(connectionId, string(args, "pairId", 64)) }
                "CLEAR" -> { fields(args, "pairId"); registry.clear(connectionId, string(args, "pairId", 64)) }
                "CLOCK" -> {
                    val role = string(args, "role", 16)
                    val sent = decimal(args, "clientSendNs")
                    when (role) {
                        "sender" -> {
                            fields(args, "role", "clientSendNs")
                            JSONObject().put("clientSendNs", sent.toString()).put("receiveNs", received.toString())
                                .put("sendNs", clock().toString()).put("clockId", recorder.clockId)
                        }
                        "receiver" -> {
                            fields(args, "role", "pairId", "clientSendNs")
                            registry.receiverClock(connectionId, string(args, "pairId", 64), sent.toString())
                        }
                        else -> invalid()
                    }
                }
                "PING" -> { fields(args); JSONObject().put("alive", true) }
                "LIVE_ARM" -> {
                    fields(args, "waitMs")
                    if (liveClosed.get() || !livePermitted()) throw DiagnosticError("PERMISSION_REQUIRED")
                    if (armedLive.get() != null) throw DiagnosticError("BUSY")
                    val arm = LiveSenderPrearm()
                    val id = recorder.armNextLiveSender(arm, integer(args, "waitMs"))
                    if (id == null) JSONObject().put("status", "current")
                    else {
                        val armed = id to arm
                        if (!armedLive.compareAndSet(null, armed) || liveClosed.get() || !livePermitted()) {
                            armedLive.compareAndSet(armed, null)
                            arm.cancel()
                            recorder.retireLiveCapture(id, arm.owner)
                            throw DiagnosticError("SESSION_ENDED")
                        }
                        JSONObject().put("status", "armed")
                    }
                }
                "LIVE_INSPECT" -> {
                    fields(args)
                    if (live != null && armedLive.get() != null) throw DiagnosticError("BUSY")
                    releaseLiveRecords()
                    val handle = TelemetryRegistry.liveSession(armedLive.get()?.second, livePermitted)
                        ?: run {
                            armedLive.get()?.let { (id, arm) ->
                                if (recorder.armedLiveSenderEnded(id, arm.owner))
                                    throw DiagnosticError("ARMED_SESSION_ENDED")
                            }
                            throw DiagnosticError("SESSION_ENDED")
                        }
                    live = handle
                    JSONObject().put("session", handle.session.toString())
                        .put("receiver", if (handle.receiverSupported) "available" else "unsupported")
                        .put("delivery", "latest")
                        .put("coverage", JSONObject().put("telemetry", true)
                            .put("liveSummaryV1", false).put("cumulativeAudio", false)
                            .put("cumulativeVideo", false).put("diagnosticLogs", false))
                }
                "LIVE_ISOLATION_INSPECT" -> {
                    fields(args)
                    if (liveClosed.get() || !livePermitted()) throw DiagnosticError("PERMISSION_REQUIRED")
                    var binding = liveInspection.get()
                    if (binding == null) {
                        val handle = TelemetryRegistry.liveSession(livePermitted) ?: throw DiagnosticError("SESSION_ENDED")
                        val bridge = handle.openInspection()
                        val opened = handle to bridge
                        if (!liveInspection.compareAndSet(null, opened) || liveClosed.get()) {
                            liveInspection.compareAndSet(opened, null)
                            handle.closeInspection(bridge)
                            throw DiagnosticError("SESSION_ENDED")
                        }
                        binding = opened
                    }
                    if (!binding.first.active()) throw DiagnosticError("SESSION_ENDED")
                    binding.second.inspect()
                }
                "LIVE_FETCH" -> {
                    fields(args, "session", "role", "afterSeq")
                    val handle = live ?: throw DiagnosticError("SESSION_ENDED")
                    if (!handle.active() || decimal(args, "session") != handle.session)
                        throw DiagnosticError("SESSION_ENDED")
                    val role = string(args, "role", 16)
                    if (role !in setOf("sender", "receiver")) invalid()
                    val after = decimal(args, "afterSeq")
                    val snapshot = handle.latest(role, after)
                    val status = when {
                        role == "receiver" && !handle.receiverSupported -> "unsupported"
                        snapshot == null -> "pending"
                        else -> "available"
                    }
                    JSONObject().put("session", handle.session.toString()).put("role", role)
                        .put("status", status).put("batch", snapshot?.let {
                            StrictJson.decode(it.payload, maxDepth = DiagnosticProxyWire.FETCH_DEPTH, trackSizes = false)
                        } ?: JSONObject.NULL)
                        .put("arrivalNs", snapshot?.arrivalNs?.toString() ?: JSONObject.NULL)
                        .put("sequenceGap", snapshot?.sequenceGap?.toString() ?: JSONObject.NULL)
                        .put("stagingDropped", snapshot?.stagingDropped?.toString() ?: JSONObject.NULL)
                }
                "LIVE_RECORD_FETCH" -> {
                    fields(args, "session", "role", "afterSeq", "sequence", "offset")
                    val handle = live ?: throw DiagnosticError("SESSION_ENDED")
                    if (handle.expired()) throw DiagnosticError("TAIL_TIMEOUT")
                    if (!handle.current() || decimal(args, "session") != handle.session)
                        throw DiagnosticError("SESSION_ENDED")
                    val role = string(args, "role", 16)
                    if (role !in setOf("sender", "receiver")) invalid()
                    val after = decimal(args, "afterSeq")
                    val sequence = if (args.isNull("sequence")) null else decimal(args, "sequence")
                    val offset = integer(args, "offset")
                    if (sequence != null && sequence <= after || offset !in 0 until LiveDiagnosticChunks.RECORD_BYTES ||
                        sequence == null && offset != 0) invalid()
                    if (role == "receiver") {
                        var bridge = liveRecords.get()
                        if (bridge == null) {
                            if (liveClosed.get()) throw DiagnosticError("SESSION_ENDED")
                            val opened = try { handle.openRecords(armedLive.get()?.second) }
                            catch (error: DiagnosticError) {
                                if (handle.retired() && error.code == "SESSION_ENDED")
                                    throw DiagnosticError("TAIL_TRUNCATED")
                                throw error
                            }
                            if (!liveRecords.compareAndSet(null, opened) || liveClosed.get()) {
                                liveRecords.compareAndSet(opened, null)
                                handle.closeRecords(opened)
                                throw DiagnosticError("SESSION_ENDED")
                            }
                            bridge = opened
                        }
                        bridge.fetch(after, sequence, offset).put("startCoverage", handle.receiverStartCoverage)
                            .also { if (handle.retired()) it.put("tailState", "draining") }
                    } else {
                        var source = localRecords.get()
                        if (source == null) {
                            if (liveClosed.get()) throw DiagnosticError("SESSION_ENDED")
                            val opened = handle.openLocalRecords(recorder, armedLive.get()?.let { it.first to it.second.owner })
                            if (!localRecords.compareAndSet(null, opened) || liveClosed.get()) {
                                localRecords.compareAndSet(opened, null)
                                opened.cleanup()
                                throw DiagnosticError("SESSION_ENDED")
                            }
                            source = opened
                        }
                        if (!handle.retired()) source.renew()
                        source.page(after, sequence, offset).also {
                            if (handle.retired()) it.put("tailState", "draining")
                        }
                    }
                }
                "LIVE_SET_MODE" -> {
                    fields(args, "session", "sequence", "track", "cut")
                    val handle = live ?: throw DiagnosticError("SESSION_ENDED")
                    if (handle.expired()) throw DiagnosticError("TAIL_TIMEOUT")
                    if (!handle.active() || decimal(args, "session") != handle.session)
                        throw DiagnosticError("SESSION_ENDED")
                    if (!handle.receiverSupported) throw DiagnosticError("UNSUPPORTED")
                    val sequence = decimal(args, "sequence")
                    val track = integer(args, "track")
                    val cut = string(args, "cut", 32)
                    if (sequence <= 0 || track !in 1..2 ||
                        cut !in setOf("NORMAL", "RECEIVE_DROP", "QUEUE_DROP", "DECODE_DROP", "OUTPUT_DROP"))
                        throw DiagnosticError("INVALID_ARGUMENT")
                    var bridge = liveRecords.get()
                    if (bridge == null) {
                        if (liveClosed.get()) throw DiagnosticError("SESSION_ENDED")
                        val opened = handle.openRecords(armedLive.get()?.second)
                        if (!liveRecords.compareAndSet(null, opened) || liveClosed.get()) {
                            liveRecords.compareAndSet(opened, null)
                            handle.closeRecords(opened)
                            throw DiagnosticError("SESSION_ENDED")
                        }
                        bridge = opened
                    }
                    bridge.setMode(sequence, track, cut)
                }
                else -> throw DiagnosticError("UNKNOWN_OPERATION")
            }
            response.put("ok", true).put("result", result)
            val output = response.toString().toByteArray(Charsets.UTF_8)
            if (output.size + 1 > DiagnosticProxyWire.FRAME_BYTES) throw DiagnosticError("RECORD_TOO_LARGE")
            StrictJson.decode(output, maxDepth = DiagnosticProxyWire.FETCH_DEPTH, trackSizes = false)
            val records = if (op == "FETCH") result.getJSONArray("records").length() else 0
            if (reserved && output.size + 1 > 8192 &&
                !delivery.tryAcquire(clock(), 0, output.size + 1 - 8192, reserveBytes = 256, reserveSlots = 1))
                throw DiagnosticError("RATE_LIMITED")
            if (!reserved && !delivery.tryAcquire(clock(), records, output.size + 1,
                    reserveBytes = 256, reserveSlots = 1))
                throw DiagnosticError("RATE_LIMITED")
        } catch (e: DiagnosticError) {
            response.remove("result")
            response.put("ok", false).put("error", JSONObject().put("code", e.code).put("message", e.code))
        } catch (e: Exception) {
            android.util.Log.e("RemoteDiagnostics", "Internal diagnostic protocol failure", e)
            disconnected(ownership, "internal_error")
            closing = true
            response.remove("result")
            response.put("ok", false).put("error", JSONObject().put("code", "INTERNAL").put("message", "INTERNAL"))
        }
        if (!response.getBoolean("ok") && !reserved) {
            val bytesOut = response.toString().toByteArray(Charsets.UTF_8).size + 1
            if (!delivery.tryAcquire(clock(), 0, bytesOut)) {
                closing = true
                throw DiagnosticDeliveryExhausted()
            }
        }
        return response
    }

    fun beforeWrite(response: JSONObject): Boolean {
        val op = response.optString("op")
        if (op == "LIVE_ARM" && response.optBoolean("ok"))
            return !liveClosed.get() && livePermitted()
        if (op == "LIVE_SET_MODE" && response.optBoolean("ok") && !liveClosed.get() &&
            live?.retired() == true && live?.active() == false) {
            response.remove("result")
            response.put("ok", false).put("error",
                JSONObject().put("code", "SESSION_ENDED").put("message", "SESSION_ENDED"))
            return true
        }
        if (op == "LIVE_ISOLATION_INSPECT" && response.optBoolean("ok"))
            return !liveClosed.get() && liveInspection.get()?.first?.active() == true
        if (op !in setOf("LIVE_INSPECT", "LIVE_FETCH", "LIVE_RECORD_FETCH", "LIVE_SET_MODE") ||
            !response.optBoolean("ok"))
            return true
        return !liveClosed.get() &&
            if (op == "LIVE_RECORD_FETCH" || op == "LIVE_INSPECT" && armedLive.get() != null)
                live?.current() == true else live?.active() == true
    }

    companion object {
        fun successBytes(id: String, op: String, result: JSONObject): Int =
            JSONObject().put("v", 2).put("id", id).put("op", op).put("ok", true).put("result", result)
                .toString().toByteArray(Charsets.UTF_8).size + 1

        fun readLine(input: InputStream): ByteArray? {
            val buffer = ByteArrayOutputStream()
            while (true) {
                val value = input.read()
                if (value == -1) {
                    require(buffer.size() == 0) { "Truncated diagnostic frame" }
                    return null
                }
                if (value == 10) return buffer.toByteArray()
                require(buffer.size() < 16_384) { "Oversized diagnostic frame" }
                buffer.write(value)
            }
        }
        private fun invalid(): Nothing = throw DiagnosticError("INVALID_ARGUMENT")
        private fun fields(value: JSONObject, vararg names: String) {
            if (value.keys().asSequence().toSet() != names.toSet()) invalid()
        }
        private fun string(value: JSONObject, name: String, max: Int): String =
            (value.opt(name) as? String)?.takeIf { it.isNotEmpty() && it.length <= max } ?: invalid()
        private fun integer(value: JSONObject, name: String): Int = value.opt(name) as? Int ?: invalid()
        private fun decimal(value: JSONObject, name: String): Long {
            val raw = string(value, name, 19)
            if (!raw.matches(Regex("0|[1-9][0-9]*"))) invalid()
            return raw.toLongOrNull() ?: invalid()
        }
        private fun flags(value: JSONObject, name: String): Set<String> {
            val array = value.opt(name) as? JSONArray ?: invalid()
            if (array.length() !in 1..16) invalid()
            val flags = HashSet<String>()
            repeat(array.length()) {
                val flag = array.opt(it) as? String ?: invalid()
                if (flag.isEmpty() || flag.length > 64 || !flags.add(flag)) invalid()
            }
            return flags
        }
    }
}
