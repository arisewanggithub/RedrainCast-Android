package org.screencopy.receiver.net

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

internal class IsolationInspectionPublication(
    private val sample: () -> Pair<JSONObject, () -> Boolean>?,
    private val onPublished: (Long) -> Unit = {}
) : AutoCloseable {
    private data class Snapshot(val json: String, val current: () -> Boolean)
    private val signal = AtomicLong()
    private val open = AtomicBoolean(true)
    private val published = AtomicReference<Snapshot?>()
    private val worker = AtomicReference<Thread?>()

    fun start() {
        val thread = Thread({
            var revision = 0L
            var seen = -1L
            while (open.get()) {
                val next = signal.get()
                if (next == seen) {
                    LockSupport.park(this)
                    continue
                }
                seen = next
                val candidate = try {
                    sample()
                } catch (error: org.json.JSONException) {
                    published.set(null)
                    android.util.Log.e("IsolationInspection", "Snapshot publication failed", error)
                    null
                } ?: continue
                if (signal.get() != seen || !candidate.second()) continue
                if (revision == Long.MAX_VALUE) {
                    published.set(null)
                    open.set(false)
                    break
                }
                val value = candidate.first
                val id = (++revision).toString()
                value.put("revision", id)
                val tracks = value.getJSONArray("tracks")
                for (i in 0 until tracks.length())
                    tracks.getJSONObject(i).put("revision", id).put("coverageRevision", id)
                published.set(Snapshot(value.toString(), candidate.second))
                onPublished(revision)
            }
        }, "receiver-isolation-publication").apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
                open.set(false)
                published.set(null)
                android.util.Log.e("IsolationInspection", "Snapshot publication terminated", error)
            }
        }
        if (worker.compareAndSet(null, thread)) thread.start()
    }

    fun changed() {
        if (!open.get()) return
        signal.incrementAndGet()
        worker.get()?.let(LockSupport::unpark)
    }

    fun read(): Pair<JSONObject, () -> Boolean>? {
        val snapshot = published.get() ?: return null
        val current = { open.get() && published.get() === snapshot && snapshot.current() }
        if (!current()) return null
        val result = JSONObject(snapshot.json)
        val tracks = result.getJSONArray("tracks")
        for (i in 0 until tracks.length()) {
            val track = tracks.getJSONObject(i)
            if (!track.isNull("leaseDeadlineNs")) {
                val deadline = track.getString("leaseDeadlineNs").toLong()
                val now = System.nanoTime()
                val remaining = if (deadline <= now) 0L
                    else if (now < 0 && deadline > Long.MAX_VALUE + now) Long.MAX_VALUE
                    else deadline - now
                track.put("leaseRemainingMs", (remaining / 1_000_000).coerceAtMost(30_000).toString())
            }
        }
        if (!result.isNull("experiment")) {
            val experiment = result.getJSONObject("experiment")
            experiment.put("leaseRemainingMs",
                tracks.getJSONObject(experiment.getInt("track") - 1).get("leaseRemainingMs"))
        }
        return if (current()) result to current else null
    }

    override fun close() {
        open.set(false)
        published.set(null)
        worker.get()?.let(LockSupport::unpark)
    }
}

internal enum class IsolationExperimentOutcome { OUTSTANDING, NEVER_APPLIED, RESTORED }
internal data class IsolationExperimentTerminal(val sequence: Long, val outcome: IsolationExperimentOutcome)

/** Commands share one sequence and one experiment even though the media workers are independent. */
internal class ReceiverIsolationCoordinator(
    private val session: Long,
    private val current: () -> Boolean,
    private val setVideo: (JSONObject, Long?) -> JSONObject,
    private val videoStatus: () -> JSONObject,
    private val restoreVideo: (Long) -> Unit,
    private val setAudio: (JSONObject, Long?) -> JSONObject,
    private val audioStatus: () -> JSONObject,
    private val restoreAudio: (Long) -> Unit,
    private val videoOutcome: (Long) -> IsolationExperimentOutcome,
    private val audioOutcome: (Long) -> IsolationExperimentOutcome,
    private val stateChanged: () -> Unit = {}
) {
    private var sequence = 0L
    private var lastTrack = 0
    private var lastCut = ""
    private var activeTrack = 0
    private var activeExperiment = 0L
    private var activeCut = ""
    internal data class Published(val sequence: Long, val track: Int, val cut: String, val experiment: Long)
    @Volatile private var published = Published(0, 0, "", 0)

    @Synchronized fun setMode(command: JSONObject): JSONObject {
        val commandSession = command.opt("session") as? String ?: return error("INVALID_ARGUMENT")
        if (commandSession != session.toString() || !current()) return error("SESSION_ENDED")
        if (command.keys().asSequence().toSet() != setOf("session", "sequence", "track", "cut"))
            return error("INVALID_ARGUMENT")
        val seq = (command.opt("sequence") as? String)?.toLongOrNull()?.takeIf { it > 0 }
            ?: return error("INVALID_ARGUMENT")
        val track = (command.opt("track") as? Int)?.takeIf { it in 1..2 } ?: return error("INVALID_ARGUMENT")
        val cut = command.opt("cut") as? String ?: return error("INVALID_ARGUMENT")
        if (seq < sequence || seq == sequence && (track != lastTrack || cut != lastCut))
            return error("STALE_SEQUENCE", if (sequence == Long.MAX_VALUE) null else sequence + 1)
        if (activeTrack != 0 && seq > sequence) {
            val outcome = if (activeTrack == 1) videoOutcome(activeExperiment) else audioOutcome(activeExperiment)
            val completed = when (outcome) {
                IsolationExperimentOutcome.NEVER_APPLIED -> true
                IsolationExperimentOutcome.RESTORED -> {
                    val status = if (activeTrack == 1) videoStatus() else audioStatus()
                    !status.optBoolean("pending", true) && status.optString("effectiveMode") == "NORMAL" &&
                        status.optBoolean("normalRecoveryConfirmed", false)
                }
                IsolationExperimentOutcome.OUTSTANDING -> false
            }
            if (completed) {
                activeTrack = 0
                activeExperiment = 0
                activeCut = ""
                published = Published(sequence, activeTrack, activeCut, activeExperiment)
                stateChanged()
            } else if (activeTrack != track) return error("BUSY")
        }
        val expectedExperiment = activeExperiment.takeIf { activeTrack == track }
        val result = if (track == 1) setVideo(command, expectedExperiment) else setAudio(command, expectedExperiment)
        if (seq > sequence && result.optString("status") in setOf("accepted", "unsupported")) {
            sequence = seq
            lastTrack = track
            lastCut = cut
            if (result.optString("status") == "accepted" && cut != "NORMAL") {
                activeTrack = track
                activeExperiment = seq
                activeCut = cut
            }
        }
        published = Published(sequence, activeTrack, activeCut, activeExperiment)
        stateChanged()
        return result
    }

    fun passiveStatus(): Pair<Published, () -> Boolean> {
        val snapshot = published
        return snapshot to { published === snapshot && current() }
    }

    fun restore(track: Int, experiment: Long) {
        val selected = synchronized(this) { activeTrack == track && activeExperiment == experiment }
        if (!selected || experiment <= 0) return
        if (track == 1) restoreVideo(experiment)
        else if (track == 2) restoreAudio(experiment)
    }
    private fun error(code: String, next: Long? = null) =
        JSONObject().put("status", "error").put("code", code).apply {
            next?.let { put("nextSequence", it.toString()) }
        }
}
