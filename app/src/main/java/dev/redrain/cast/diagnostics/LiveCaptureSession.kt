package dev.redrain.cast.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

internal data class LiveTrackApplicability(val video: String, val audio: String) {
    init {
        require(video in VALUES && audio in VALUES)
    }
    fun json() = JSONObject().put("video", video).put("audio", audio)
    fun combine(other: LiveTrackApplicability): LiveTrackApplicability {
        fun combineTrack(a: String, b: String): String {
            if (a == "unknown" || b == "unknown") return "unknown"
            if (a != b) throw DiagnosticError("PROTOCOL")
            return a
        }
        return LiveTrackApplicability(combineTrack(video, other.video), combineTrack(audio, other.audio))
    }
    private companion object { val VALUES = setOf("enabled", "disabled", "unknown") }
}

/** One handle owns every lease, pin and completion; no cast socket or media callback is invoked here. */
internal class LiveCaptureSession(
    val pairId: String,
    val epoch: Long,
    val session: Long,
    private val sender: Source,
    private val receiver: Source,
    val applicability: LiveTrackApplicability,
    private val ownerValid: () -> Boolean,
    private val clock: () -> Long = System::nanoTime,
    requestDeadlineNs: Long? = null,
    private val commitSource: (Long) -> Unit = {},
    private val renewSource: (Long) -> Unit = {},
    private val stopSource: (Long, Long) -> Unit = { _, _ -> }
) {
    data class Source(val captureId: String, val clockId: String)
    enum class State { RESERVED, ACTIVE, DRAINING, STOPPED, RETIRED }
    internal class Entry(val seq: Long, val bytes: ByteArray) {
        var pins = 0
        fun record() = JSONObject(String(bytes, Charsets.UTF_8))
    }
    private class Loss {
        var count: Long? = 0
        var first: Long? = null
        var last: Long? = null
        var contiguous = true
        fun add(seq: Long?) {
            val previous = count
            count = previous?.let { try { Math.incrementExact(it) } catch (_: ArithmeticException) { null } }
            if (seq == null || previous == null || previous > 0 && last == null) {
                first = null; last = null; contiguous = false
            } else {
                if (previous == 0L) first = seq
                else if (last == Long.MAX_VALUE || seq != last!! + 1) contiguous = false
                last = seq
            }
        }
        fun json() = JSONObject().put("count", count?.toString() ?: JSONObject.NULL)
            .put("firstSeq", first?.toString() ?: JSONObject.NULL)
            .put("lastSeq", last?.toString() ?: JSONObject.NULL)
            .put("exactRange", count != null && count!! > 0 && contiguous && first != null && last != null)
    }
    private class RoleStore(val source: Source) {
        val records = ArrayDeque<Entry>()
        var bytes = 0
        var latest = 0L
        var loss: JSONArray? = null
        var precedingLoss: JSONArray? = null
        var terminal: Entry? = null
        var resolved = false
        val intake = Loss()
        val retention = Loss()
    }
    class Page internal constructor(
        internal val version: Long, internal val nextRole: Int,
        internal val pinned: List<Entry>, private val encoded: ByteArray,
        internal val responseId: String
    ) {
        val result: JSONObject get() = JSONObject(String(encoded, Charsets.UTF_8))
    }
    private val stores = arrayOf(RoleStore(sender), RoleStore(receiver))
    private val attachedAt = clock()
    private var lastNow = attachedAt
    private var attachDeadline = requestDeadlineNs ?: checkedDeadline(attachedAt, 5_000_000_000L)
    private var leaseDeadline = attachDeadline
    private var terminalDeadline: Long? = null
    private var senderStopNs: Long? = null
    private var hardExpiry: Long? = null
    private var stopEnqueued = false
    private var nextRole = 0
    private var version = 0L
    private var page: Page? = null
    @Volatile var state = State.RESERVED
        private set

    init {
        require(pairId.matches(Regex("[A-Za-z0-9_-]{1,64}")) && epoch > 0 && session > 0)
        listOf(sender, receiver).forEach {
            require(it.captureId.matches(Regex("[A-Za-z0-9_-]{1,64}")) &&
                it.clockId.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        }
    }

    private fun checkedDeadline(now: Long, duration: Long): Long = try { Math.addExact(now, duration) }
    catch (_: ArithmeticException) { throw DiagnosticError("STATE_UNAVAILABLE") }

    private fun commitDeadline(now: Long, duration: Long): Long = try { checkedDeadline(now, duration) }
    catch (error: DiagnosticError) { retireLocked(); throw error }

    private fun current(): Long {
        val now = clock()
        if (state == State.RETIRED) throw DiagnosticError("STATE_UNAVAILABLE")
        if (liveQueueAgeNs(now, lastNow) == null || !ownerValid() ||
            now >= leaseDeadline || hardExpiry?.let { now >= it } == true) {
            retireLocked()
            throw DiagnosticError("STATE_UNAVAILABLE")
        }
        lastNow = now
        if (state == State.DRAINING && terminalDeadline?.let { now >= it } == true) stopLocked()
        return now
    }

    @Synchronized fun commitAttach(): JSONObject {
        val now = current()
        if (state != State.RESERVED || now >= attachDeadline) throw DiagnosticError("ATTACH_UNCONFIRMED")
        val nextDeadline = commitDeadline(now, 60_000_000_000L)
        commitSource(now)
        leaseDeadline = nextDeadline
        state = State.ACTIVE
        return JSONObject().put("pairId", pairId).put("captureEpoch", epoch.toString()).put("state", "active")
            .put("sender", sourceJson(sender)).put("receiver", sourceJson(receiver))
            .put("trackApplicability", applicability.json()).put("leaseMs", 60_000)
    }

    private fun sourceJson(source: Source) = JSONObject().put("session", session.toString())
        .put("captureId", source.captureId).put("clockId", source.clockId)

    @Synchronized fun responseFence(attaching: Boolean = false): Boolean = try {
        val now = current()
        !attaching || now < attachDeadline
    } catch (_: DiagnosticError) { false }

    @Synchronized fun renew(): JSONObject {
        val now = current()
        if (state != State.ACTIVE && state != State.DRAINING) throw DiagnosticError("STATE_UNAVAILABLE")
        val nextDeadline = commitDeadline(now, 60_000_000_000L)
        renewSource(now)
        leaseDeadline = nextDeadline
        return JSONObject().put("pairId", pairId).put("captureEpoch", epoch.toString())
            .put("state", state.name.lowercase()).put("leaseMs", 60_000)
    }

    /** The caller performs the two bounded enqueues outside this monitor, then acknowledges them. */
    @Synchronized fun beginStop(receivedNs: Long): Boolean {
        val now = current()
        if (state == State.DRAINING) return false
        if (state != State.ACTIVE || liveQueueAgeNs(now, receivedNs) == null)
            throw DiagnosticError("STATE_UNAVAILABLE")
        val deadline = commitDeadline(receivedNs, 5_000_000_000L)
        if (now >= deadline) throw DiagnosticError("STATE_UNAVAILABLE")
        val expiry = commitDeadline(now, 120_000_000_000L)
        stopSource(now, deadline)
        senderStopNs = now
        hardExpiry = expiry
        terminalDeadline = deadline
        state = State.DRAINING
        return true
    }

    @Synchronized fun acknowledgeStopEnqueues(worker: Boolean, lane: Boolean): JSONObject {
        val now = current()
        if (!worker || !lane || state != State.DRAINING && state != State.STOPPED) {
            retireLocked()
            throw DiagnosticError("STATE_UNAVAILABLE")
        }
        if (terminalDeadline?.let { now >= it } != false) {
            retireLocked()
            throw DiagnosticError("STATE_UNAVAILABLE")
        }
        stopEnqueued = true
        return stopAcceptance()
    }

    @Synchronized fun repeatStop(): JSONObject {
        current()
        if (state != State.DRAINING || !stopEnqueued) throw DiagnosticError("STATE_UNAVAILABLE")
        return stopAcceptance()
    }

    @Synchronized fun stopResponseFence(): Boolean =
        responseFence() && stopEnqueued && terminalDeadline?.let { lastNow < it } == true

    private fun stopAcceptance() = JSONObject().put("pairId", pairId).put("captureEpoch", epoch.toString())
        .put("state", "draining").put("terminal", JSONObject.NULL).put("receiverTerminalConfirmed", JSONObject.NULL)
        .put("pendingProducers", JSONObject.NULL).put("tailTruncated", JSONObject.NULL)

    private fun admissionAllowed(): Boolean {
        current()
        return state == State.ACTIVE || state == State.DRAINING
    }

    @Synchronized fun admitLoss(role: String, watermarks: JSONArray): Boolean {
        if (!admissionAllowed()) return false
        LiveSummaryWire.validateLoss(watermarks)
        val store = stores[roleIndex(role)]
        if (store.terminal != null) return false
        store.loss = JSONArray(watermarks.toString())
        store.precedingLoss = store.loss
        return true
    }

    @Synchronized fun admitRecord(role: String, record: JSONObject): Boolean {
        if (!admissionAllowed()) return false
        val store = stores[roleIndex(role)]
        LiveSummaryWire.validateSource(record, role, session, store.source.captureId,
            applicability.video, applicability.audio)
        val seq = record.getString("seq").toLong()
        if (seq <= store.latest || store.terminal != null) throw DiagnosticError("PROTOCOL")
        val terminal = record.getString("kind") == "diagnostic_stopped"
        // Receiver timestamps use a different clock; its source fences locally on STOP.
        if (state == State.DRAINING && role == "sender" && !terminal &&
            record.getJSONObject("data").opt("final") != true &&
            record.getString("monoNs").toLong() >= checkNotNull(senderStopNs))
            return false
        val loss = store.precedingLoss
        store.precedingLoss = null
        if (terminal && (state != State.DRAINING || loss == null ||
                loss.isNull(1) || loss.getString(1).toLong() < seq ||
                loss.isNull(2) || loss.isNull(3) ||
                loss.getString(2).toLong() > seq || loss.getString(3).toLong() < seq))
            throw DiagnosticError("PROTOCOL")
        val bytes = record.toString().toByteArray(Charsets.UTF_8)
        while (store.records.size >= 4096 || store.bytes + bytes.size > 2 * 1024 * 1024) {
            val old = store.records.peekFirst() ?: break
            if (old.pins > 0 || old === store.terminal) {
                store.intake.add(seq)
                return false
            }
            store.records.removeFirst()
            store.bytes -= old.bytes.size
            store.retention.add(old.seq)
        }
        val entry = Entry(seq, bytes)
        store.records.addLast(entry)
        store.bytes += bytes.size
        store.latest = seq
        if (terminal) {
            entry.pins++
            store.terminal = entry
            store.resolved = true
            if (stores.all { it.resolved }) stopLocked()
        }
        return true
    }

    @Synchronized fun resolveUnknown(role: String) {
        current()
        if (state != State.DRAINING) return
        stores[roleIndex(role)].resolved = true
        if (stores.all { it.resolved }) stopLocked()
    }

    private fun stopLocked() {
        state = State.STOPPED
        stores.forEach { it.resolved = true; it.precedingLoss = null }
    }

    @Synchronized fun prepareFetch(afterSender: Long, afterReceiver: Long, limit: Int, responseId: String): Page {
        current()
        if (state == State.RESERVED || page != null || afterSender < 0 || afterReceiver < 0 || limit !in 1..32)
            throw DiagnosticError("INVALID_ARGUMENT")
        val cursors = longArrayOf(afterSender, afterReceiver)
        val selected = ArrayList<Entry>()
        val records = JSONArray()
        val deferred = arrayOfNulls<Entry>(2)
        var turn = nextRole
        fun result() = JSONObject().put("pairId", pairId).put("captureEpoch", epoch.toString())
            .put("state", state.name.lowercase()).put("trackApplicability", applicability.json())
            .put("roles", JSONObject().put("sender", rolePage(0, cursors[0]))
                .put("receiver", rolePage(1, cursors[1]))).put("records", records)
        while (records.length() < limit) {
            fun candidate(index: Int) = stores[index].records.firstOrNull { it.seq > cursors[index] }
            var index = turn
            var entry = candidate(index)
            if (entry == null) { index = 1 - index; entry = candidate(index) }
            if (entry == null) break
            val prior = cursors[index]
            cursors[index] = entry.seq
            records.put(JSONObject().put("role", roleName(index)).put("session", session.toString())
                .put("captureId", stores[index].source.captureId).put("clockId", stores[index].source.clockId)
                .put("record", entry.record()))
            // Bounded headroom for nullable watermark fields becoming maximal-width facts at commit.
            if (DiagnosticProtocol.successBytes(responseId, "FETCH", result()) > 16_384 - 4096) {
                records.remove(records.length() - 1)
                cursors[index] = prior
                if (records.length() == 0) throw DiagnosticError("RECORD_TOO_LARGE")
                deferred[index] = entry
                turn = index
                break
            }
            selected.add(entry)
            turn = 1 - index
        }
        val pinned = (selected + deferred.filterNotNull()).distinct()
        pinned.forEach { it.pins++ }
        return Page(version, turn, pinned, result().toString().toByteArray(Charsets.UTF_8), responseId).also { page = it }
    }

    @Synchronized fun commitFetch(candidate: Page): JSONObject {
        val now = current()
        if (page !== candidate || candidate.version != version) throw DiagnosticError("STATE_UNAVAILABLE")
        val result = candidate.result
        val oldRoles = result.getJSONObject("roles")
        result.put("state", state.name.lowercase()).put("roles", JSONObject()
            .put("sender", rolePage(0, oldRoles.getJSONObject("sender").getString("nextAfterSeq").toLong()))
            .put("receiver", rolePage(1, oldRoles.getJSONObject("receiver").getString("nextAfterSeq").toLong())))
        if (DiagnosticProtocol.successBytes(candidate.responseId, "FETCH", result) > 16_384) {
            releasePage(candidate)
            throw DiagnosticError("RECORD_TOO_LARGE")
        }
        val nextDeadline = commitDeadline(now, 60_000_000_000L)
        try { renewSource(now) }
        catch (error: Exception) { releasePage(candidate); throw error }
        leaseDeadline = nextDeadline
        return result
    }

    @Synchronized fun completeFetch(candidate: Page, fullyWritten: Boolean): Boolean {
        if (page !== candidate) return false
        val valid = fullyWritten && responseFence()
        if (valid) nextRole = candidate.nextRole else retireLocked()
        if (page === candidate) releasePage(candidate)
        return valid
    }

    private fun releasePage(candidate: Page) {
        candidate.pinned.forEach { it.pins-- }
        if (page === candidate) page = null
    }

    private fun rolePage(index: Int, cursor: Long): JSONObject {
        val store = stores[index]
        val terminal = store.terminal
        val data = terminal?.record()?.getJSONObject("data")
        return sourceJson(store.source).put("nextAfterSeq", cursor.toString())
            .put("hasMore", store.records.any { it.seq > cursor }).put("terminalConfirmed", terminal != null)
            .put("terminal", terminal?.let { JSONObject().put("seq", it.seq.toString())
                .put("kind", "diagnostic_stopped") } ?: JSONObject.NULL)
            .put("pendingProducers", data?.get("pendingProducers") ?: JSONObject.NULL)
            .put("tailTruncated", data?.get("tailTruncated") ?: JSONObject.NULL)
            .put("sourceLoss", store.loss ?: JSONObject.NULL)
            .put("proxyLoss", JSONObject().put("intake", store.intake.json())
                .put("forced", JSONObject.NULL).put("retention", store.retention.json()))
    }

    @Synchronized fun tick(): Boolean = responseFence()
    @Synchronized fun readDeadlineNs(): Long {
        current()
        return minOf(leaseDeadline, hardExpiry ?: Long.MAX_VALUE)
    }
    @Synchronized fun watchdogDeadlineNs(): Long {
        current()
        return minOf(leaseDeadline, hardExpiry ?: Long.MAX_VALUE,
            if (state == State.DRAINING) terminalDeadline ?: Long.MAX_VALUE else Long.MAX_VALUE)
    }
    @Synchronized fun retire() = retireLocked()
    private fun retireLocked() {
        if (state == State.RETIRED) return
        state = State.RETIRED
        version++
        page?.let(::releasePage)
        stores.forEach { it.records.clear(); it.bytes = 0; it.terminal = null; it.precedingLoss = null }
    }
    private fun roleIndex(role: String) = when (role) {
        "sender" -> 0
        "receiver" -> 1
        else -> throw DiagnosticError("PROTOCOL")
    }
    private fun roleName(index: Int) = if (index == 0) "sender" else "receiver"
}
