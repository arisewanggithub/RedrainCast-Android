package dev.redrain.cast.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/** One diagnostic worker owns this state. Producer calls and byte I/O never hold owner locks. */
internal class LiveReceiverSession(
    private val registry: LiveReceiverAdmissionRegistry,
    val reservation: LiveReceiverAdmissionRegistry.Reservation,
    private val source: LiveReceiverAdmissionRegistry.Source,
    private val clock: () -> Long?
) {
    enum class State { READY_PENDING, ACTIVE, DRAINING, STOPPED, RETIRED }
    class Write internal constructor(
        val bytes: ByteArray, internal val seq: Long? = null,
        internal val ready: Boolean = false, internal val terminal: Boolean = false
    )
    private val owner = registry.admitted(reservation)
    private val mask = LiveSummaryWire.TrackApplicability(owner.applicability.video, owner.applicability.audio)
    val binding = LiveSummaryWire.Binding(reservation.pairId, reservation.epoch, reservation.session,
        source.captureId, source.clockId, "receiver")
    private val pending = ArrayDeque<Write>()
    private var pendingBytes = 0
    private var cursor = 0L
    private var lastNs: Long? = null
    private var leaseDeadlineNs = reservation.initialLeaseDeadlineNs
    private var stopDeadlineNs: Long? = null
    private var hardExpiryNs: Long? = null
    private var nextSampleNs: Long? = null
    private var finishRequested = false
    private var inFlight: Write? = null
    private var inFlightDeadlineNs: Long? = null
    internal var deadlineChanged: (Long) -> Unit = {}
    var state = State.READY_PENDING
        private set

    private fun time(): Long {
        val now = clock()
        if (now == null || lastNs?.let { LiveSummaryWire.elapsed(it, now) == null } == true) {
            retire()
            throw LiveReceiverAdmissionRegistry.Rejection("PROTOCOL")
        }
        lastNs = now
        return now
    }
    private fun current(): Long {
        val now = time()
        if (state == State.RETIRED || now >= leaseDeadlineNs ||
            hardExpiryNs?.let { now >= it } == true ||
            !registry.valid(reservation, leaseDeadlineNs)) {
            retire()
            throw LiveReceiverAdmissionRegistry.Rejection("SESSION_ENDED")
        }
        return now
    }
    private fun add(time: Long, duration: Long): Long =
        try { LiveReceiverAdmissionRegistry.deadline(time, duration) }
        catch (error: Exception) { retire(); throw error }

    fun prepareReady(): Write {
        check(state == State.READY_PENDING && pending.isEmpty() && inFlight == null)
        val now = current()
        if (now >= reservation.attachDeadlineNs) {
            retire()
            throw LiveReceiverAdmissionRegistry.Rejection("SESSION_ENDED")
        }
        val remaining = LiveSummaryWire.elapsed(now, leaseDeadlineNs)?.div(1_000_000L)
            ?: throw LiveReceiverAdmissionRegistry.Rejection("PROTOCOL")
        if (remaining !in 1..60000) {
            retire()
            throw LiveReceiverAdmissionRegistry.Rejection("SESSION_ENDED")
        }
        val generations = owner.generations()
        val tracks = if (generations == null) JSONObject.NULL else JSONArray().also { array ->
            require(generations.size <= 2 && generations.map { it.track }.distinct().size == generations.size)
            generations.forEach { array.put(JSONObject().put("track", it.track).put("generation", it.generation)) }
        }
        val ready = common("READY").put("clockId", binding.clockId).put("leaseMs", remaining.toInt())
            .put("bootstrap", JSONObject().put("kind", "late_attach").put("attachedNs", source.attachedNs.toString())
                .put("tracks", tracks).put("trackApplicability", mask.json()))
        LiveSummaryWire.validateReady(ready, binding)
        return Write(LiveSummaryWire.encodeLengthFrame(ready), ready = true).also { enqueue(it) }
    }

    fun receive(frame: JSONObject, frameDeadlineNs: Long? = null) {
        var now = current()
        if (frameDeadlineNs != null && now >= frameDeadlineNs) {
            retire()
            throw LiveReceiverAdmissionRegistry.Rejection("PROTOCOL")
        }
        if (state == State.READY_PENDING || inFlight != null || pending.isNotEmpty()) {
            retire()
            throw LiveReceiverAdmissionRegistry.Rejection("PROTOCOL")
        }
        val type = frame.opt("type")
        if (type != "HEARTBEAT" && type != "STOP") {
            retire()
            throw LiveReceiverAdmissionRegistry.Rejection("PROTOCOL")
        }
        LiveSummaryWire.validateLane(frame, binding, mask)
        now = current()
        if (frameDeadlineNs != null && now >= frameDeadlineNs) {
            retire()
            throw LiveReceiverAdmissionRegistry.Rejection("PROTOCOL")
        }
        if (type == "HEARTBEAT") {
            val renewed = add(now, 60_000_000_000L)
            source.renew(now)
            if (!registry.valid(reservation, leaseDeadlineNs)) {
                retire()
                throw LiveReceiverAdmissionRegistry.Rejection("SESSION_ENDED")
            }
            leaseDeadlineNs = renewed
            deadlineChanged(readDeadlineNs())
            return
        }
        if (state == State.DRAINING || state == State.STOPPED) return
        check(state == State.ACTIVE)
        stopDeadlineNs = add(now, 5_000_000_000L)
        hardExpiryNs = add(now, 120_000_000_000L)
        state = State.DRAINING
        deadlineChanged(readDeadlineNs())
        // Exactly one bounded producer request; never block playback waiting for the final sample.
        source.requestStop(now, checkNotNull(stopDeadlineNs))
    }

    /** At most 32 actual retained records per cycle; no cadence-derived samples, IDs or loss. */
    fun pump() {
        val now = current()
        if (inFlight != null || pending.isNotEmpty() || state == State.READY_PENDING || state == State.STOPPED) return
        if (state == State.DRAINING) {
            val until = checkNotNull(stopDeadlineNs)
            if (now >= until) {
                // No late final/terminal admission, even if the watchdog callback was delayed.
                retire()
                return
            }
            if (!finishRequested) {
                if (!source.stopReady()) return
                finishRequested = true
                source.finish("requested")
            }
        } else {
            val next = nextSampleNs
            if (next != null && now < next) return
            nextSampleNs = add(now, 5_000_000_000L)
        }
        val snapshot = source.snapshot(cursor, 32)
        val afterRead = current()
        if (stopDeadlineNs?.let { afterRead >= it } == true) {
            retire()
            return
        }
        require(snapshot.records.size <= 32)
        LiveSummaryWire.validateLoss(snapshot.watermarks)
        val loss = LiveSummaryWire.encodeLengthFrame(common("LOSS").put("watermarks", snapshot.watermarks))
        var previous = cursor
        var terminalSeen = false
        val prepared = ArrayList<Write>()
        prepared.add(Write(loss))
        for (raw in snapshot.records) {
            require(!terminalSeen)
            val record = LiveSummaryWire.decodeObject(raw, LiveSummaryWire.SOURCE_BYTES, LiveSummaryWire.SOURCE_DEPTH)
            val validated = LiveSummaryWire.validateSource(record, binding, mask)
            require(validated.seq > previous)
            previous = validated.seq
            if (validated.terminal != null) {
                require(snapshot.terminalPinned) { "Unpinned source terminal" }
                LiveSummaryWire.validateTerminalLink(snapshot.watermarks, validated)
                // The real retained terminal follows its actual LOSS immediately on the lane.
                if (prepared.size > 1) prepared.add(Write(loss.copyOf()))
                terminalSeen = true
                if (hardExpiryNs == null) hardExpiryNs = add(afterRead, 120_000_000_000L)
            }
            prepared.add(Write(LiveSummaryWire.encodeLengthFrame(common("RECORD").put("record", record)),
                validated.seq, terminal = validated.terminal != null))
        }
        if (prepared.size > 64 || prepared.sumOf { it.bytes.size } > 256 * 1024) {
            retire()
            throw LiveReceiverAdmissionRegistry.Rejection("PROTOCOL")
        }
        prepared.forEach(::enqueue)
    }

    private fun common(type: String): JSONObject = JSONObject().put("v", 1).put("type", type)
        .put("session", binding.session.toString()).put("pairId", binding.pairId)
        .put("captureEpoch", binding.captureEpoch.toString()).put("captureId", binding.captureId)

    private fun enqueue(write: Write) {
        require(pending.size < 64 && pendingBytes <= 256 * 1024 - write.bytes.size)
        pending.addLast(write)
        pendingBytes += write.bytes.size
    }

    fun nextWrite(): Write? {
        check(inFlight == null)
        val now = current()
        val write = pending.pollFirst() ?: return null
        pendingBytes -= write.bytes.size
        var deadline = minOf(add(now, 2_000_000_000L), leaseDeadlineNs)
        if (write.ready) deadline = minOf(deadline, reservation.attachDeadlineNs)
        stopDeadlineNs?.let { deadline = minOf(deadline, it) }
        hardExpiryNs?.let { deadline = minOf(deadline, it) }
        if (now >= deadline) {
            retire()
            return null
        }
        inFlight = write
        inFlightDeadlineNs = deadline
        return write
    }

    fun writeDeadlineNs(): Long = checkNotNull(inFlightDeadlineNs)

    fun completeWrite(write: Write, fullyWritten: Boolean): Boolean {
        if (inFlight !== write || !fullyWritten) {
            retire()
            return false
        }
        val deadline = checkNotNull(inFlightDeadlineNs)
        val now = try { current() } catch (_: Exception) { return false }
        if (now >= deadline || !registry.valid(reservation, deadline)) {
            retire()
            return false
        }
        inFlight = null
        inFlightDeadlineNs = null
        write.seq?.let { cursor = it }
        if (write.ready) {
            check(state == State.READY_PENDING)
            state = State.ACTIVE
            deadlineChanged(readDeadlineNs())
        }
        if (write.terminal) state = State.STOPPED
        return true
    }

    fun readDeadlineNs(): Long {
        current()
        var until = leaseDeadlineNs
        stopDeadlineNs?.let { if (state != State.STOPPED) until = minOf(until, it) }
        hardExpiryNs?.let { until = minOf(until, it) }
        return until
    }

    fun retire() {
        if (state == State.RETIRED) return
        state = State.RETIRED
        pending.clear()
        pendingBytes = 0
        inFlight = null
        inFlightDeadlineNs = null
        registry.release(reservation)
    }
}
