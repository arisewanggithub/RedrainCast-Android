package org.screencopy.receiver.net

import org.json.JSONObject
import org.screencopy.receiver.media.AudioPlayer
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal class ReceiverAudioIsolation(
    private val session: Long,
    private val current: () -> Boolean,
    private val audio: () -> AudioPlayer?,
    private val workerCurrent: (AudioPlayer, Long) -> Boolean,
    private val epoch: () -> Long,
    private val supported: () -> Boolean,
    private val normalReady: () -> Boolean,
    private val recover: (AudioPlayer, Long, Long) -> Boolean,
    private val recovered: (Long, Long) -> Boolean,
    private val timer: ScheduledThreadPoolExecutor = timers
) {
    private data class State(
        val sequence: Long = 0, val track: Int = 0, val cut: String = "",
        val commandResult: String = "accepted", val detail: String? = null,
        val result: String = "idle", val effective: String = "NORMAL",
        val target: String = "NORMAL", val pending: Boolean = false,
        val obligation: Boolean = false, val applying: Boolean = false,
        val recoveryRequested: Boolean = false, val transition: Long = 0,
        val experiment: Long? = null, val experimentTransition: Long? = null,
        val owner: AudioPlayer? = null, val generation: Long = 0, val epoch: Long = 0,
        val deadlineNs: Long? = null
    )
    companion object {
        private val timers = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "receiver-audio-isolation-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        private const val TRANSITION_NS = 5_000_000_000L
        private const val LEASE_NS = 30_000_000_000L
    }
    private val state = AtomicReference(State())
    private val transitions = AtomicLong()
    private val timeout = AtomicReference<Pair<Long, java.util.concurrent.ScheduledFuture<*>>?>()
    private val lease = AtomicReference<Pair<Long, java.util.concurrent.ScheduledFuture<*>>?>()

    fun setMode(command: JSONObject): JSONObject {
        if (command.opt("session") !is String) return error("INVALID_ARGUMENT")
        if (command.optString("session") != session.toString() || !current()) return error("SESSION_ENDED")
        if (command.keys().asSequence().toSet() != setOf("session", "sequence", "track", "cut"))
            return error("INVALID_ARGUMENT")
        val seq = (command.opt("sequence") as? String)?.toLongOrNull()?.takeIf { it > 0 }
            ?: return error("INVALID_ARGUMENT")
        val track = command.opt("track") as? Int ?: return error("INVALID_ARGUMENT")
        val cut = command.opt("cut") as? String ?: return error("INVALID_ARGUMENT")
        while (true) {
            val before = state.get()
            if (seq == before.sequence) {
                if (before.track != track || before.cut != cut) return error("STALE_SEQUENCE", next(before.sequence))
                return result(before)
            }
            if (seq < before.sequence) return error("STALE_SEQUENCE", next(before.sequence))
            if (before.pending || before.obligation) return error("BUSY")
            val owner = if (cut != "NORMAL") audio() else before.owner
            val detail = when {
                track != 2 -> "not an audio track"
                cut !in setOf("NORMAL", "RECEIVE_DROP", "QUEUE_DROP", "DECODE_DROP") -> "unknown audio cut"
                cut != "NORMAL" && !supported() -> "negotiated audio stream recovery is required"
                cut != "NORMAL" && !normalReady() -> "audio recovery is not complete"
                cut == "DECODE_DROP" && owner?.supportsCompressedIsolation() != true ->
                    "PCM has no compressed decoder"
                cut != "NORMAL" && (before.effective != "NORMAL" || before.experiment != null) ->
                    "only NORMAL to one cut to NORMAL is supported"
                else -> null
            }
            val id = transitions.incrementAndGet()
            val changes = detail == null && cut != before.effective
            val ownerEpoch = if (detail == null && cut != "NORMAL") epoch() else before.epoch
            val generation = if (detail == null && cut != "NORMAL")
                owner?.diagnosticGeneration?.toLong() ?: 0 else before.generation
            val accepted = before.copy(sequence = seq, track = track, cut = cut,
                detail = detail, commandResult = if (detail == null) "accepted" else "unsupported",
                result = if (detail == null) "accepted" else "unsupported",
                target = if (detail == null) cut else before.target, pending = changes,
                obligation = changes && cut == "NORMAL", recoveryRequested = false,
                transition = if (changes) id else before.transition,
                experiment = if (detail == null && cut != "NORMAL") seq else before.experiment,
                experimentTransition = if (detail == null && cut != "NORMAL") id else before.experimentTransition,
                owner = if (detail == null) owner else before.owner,
                generation = generation, epoch = ownerEpoch, deadlineNs = if (changes) null else before.deadlineNs)
            if (!state.compareAndSet(before, accepted)) continue
            if (!changes) return result(accepted)
            if (cut == "NORMAL") cancelOlder(lease, id)
            armTimeout(id)
            if (owner == null || generation <= 0 || ownerEpoch <= 0) {
                fail(id, "audio owner unavailable")
                return result(state.get())
            }
            if (cut == "NORMAL") armHandoff(id, owner)
            if (cut == "NORMAL" && owner.workerRetirementStarted) return result(state.get())
            val queued = owner.requestIsolationMode(AudioPlayer.IsolationMode.valueOf(cut),
                current = { requestCurrent(id, owner, generation, ownerEpoch, cut == "NORMAL") },
                order = id, applied = { applied -> transitionApplied(id, cut, applied) })
            if (!queued && cut != "NORMAL") fail(id, "audio worker unavailable")
            return result(state.get())
        }
    }

    private fun requestCurrent(id: Long, owner: AudioPlayer, generation: Long, epoch: Long,
                               restoring: Boolean): Boolean {
        if (!restoring && !workerCurrent(owner, epoch) || owner.diagnosticGeneration.toLong() != generation) return false
        while (true) {
            val s = state.get()
            if (s.transition != id || !(s.pending || restoring && s.obligation) || s.applying ||
                s.owner !== owner || s.epoch != epoch || s.generation != generation) return false
            if (state.compareAndSet(s, s.copy(applying = true))) return true
        }
    }
    private fun transitionApplied(id: Long, cut: String, applied: Boolean) {
        while (true) {
            val s = state.get()
            if (s.transition != id || !(s.pending || cut == "NORMAL" && s.obligation) ||
                applied && !s.applying) return
            if (applied && cut == "NORMAL" && s.owner?.isolationActive() == true) return
            val knownNormal = s.effective == "NORMAL" && !s.applying
            val now = System.nanoTime()
            val deadline = if (applied && cut != "NORMAL")
                if (now > Long.MAX_VALUE - LEASE_NS) Long.MAX_VALUE else now + LEASE_NS else null
            val clear = applied && cut == "NORMAL" || !applied && knownNormal
            if (state.compareAndSet(s, s.copy(result = if (applied && s.result != "BLOCKED") "effective" else "BLOCKED",
                    effective = if (applied) cut else if (knownNormal) "NORMAL" else "UNKNOWN",
                    pending = false, obligation = false, applying = false,
                    experiment = if (clear) null else s.experiment,
                    experimentTransition = if (clear) null else s.experimentTransition,
                    owner = if (clear) null else s.owner, deadlineNs = deadline))) return
        }
    }
    fun restore(expectedExperiment: Long? = null) {
        val id = transitions.incrementAndGet()
        var target: State
        while (true) {
            val s = state.get()
            if (expectedExperiment != null && s.experiment != expectedExperiment) return
            if (s.experiment == null || s.transition >= id || s.obligation) return
            target = s.copy(result = "restoring", pending = true, obligation = true, applying = false,
                recoveryRequested = false, target = "NORMAL", transition = id, deadlineNs = null)
            if (state.compareAndSet(s, target)) break
        }
        cancelOlder(lease, id)
        val owner = target.owner ?: run { fail(id, "audio owner unavailable"); return }
        armTimeout(id)
        armHandoff(id, owner)
        if (!owner.workerRetirementStarted) owner.requestIsolationMode(AudioPlayer.IsolationMode.NORMAL,
            current = { requestCurrent(id, owner, target.generation, target.epoch, true) },
            order = id, applied = { transitionApplied(id, "NORMAL", it) })
    }
    private fun fail(id: Long, detail: String) {
        while (true) {
            val s = state.get()
            if (s.transition != id || !(s.pending || s.obligation)) return
            val known = s.effective == "NORMAL" && !s.applying
            if (state.compareAndSet(s, s.copy(result = "BLOCKED", detail = detail, pending = false,
                    obligation = false, applying = false, effective = if (known) "NORMAL" else "UNKNOWN",
                    experiment = if (known) null else s.experiment,
                    experimentTransition = if (known) null else s.experimentTransition,
                    owner = if (known) null else s.owner, deadlineNs = null))) {
                cancel(timeout, id)
                return
            }
        }
    }
    private fun armTimeout(id: Long) {
        install(timeout, id, TRANSITION_NS, { transitionTimedOut(id) }) {
            state.get().let { it.transition == id && it.pending }
        }
    }
    private fun transitionTimedOut(id: Long) {
        while (true) {
            val s = state.get()
            if (s.transition != id) return
            if (!s.pending) {
                cancel(timeout, id)
                val deadline = s.deadlineNs
                if (deadline != null && s.effective != "NORMAL")
                    install(lease, id, (deadline - System.nanoTime()).coerceAtLeast(0),
                        { leaseExpired(id, deadline) }) {
                        state.get().let { it.transition == id && it.deadlineNs == deadline }
                    }
                return
            }
            if (!state.compareAndSet(s, s.copy(result = "BLOCKED", pending = false,
                    applying = if (s.target == "NORMAL") s.applying else false,
                    effective = "UNKNOWN", deadlineNs = null))) continue
            cancel(timeout, id)
            if (s.target != "NORMAL") restore(s.experiment)
            return
        }
    }
    private fun leaseExpired(id: Long, deadline: Long) {
        val s = state.get()
        if (s.transition != id || s.deadlineNs != deadline || s.effective == "NORMAL") return
        cancel(lease, id)
        restore(s.experiment)
    }
    private fun armHandoff(id: Long, owner: AudioPlayer) {
        timer.schedule({
            val s = state.get()
            if (s.transition != id || !s.obligation || s.target != "NORMAL" || !current() ||
                s.owner !== owner || s.generation != owner.diagnosticGeneration.toLong()) return@schedule
            if (owner.isolationWorkerFaulted) { fail(id, "audio worker failed during restoration"); return@schedule }
            val proof = try { recovered(s.generation, s.epoch) }
                catch (error: Exception) { fail(id, "audio recovery proof failed: ${error.javaClass.simpleName}"); return@schedule }
            if (proof) {
                if (!state.compareAndSet(s, s.copy(result = if (s.result == "BLOCKED") "BLOCKED" else "effective",
                    effective = "NORMAL", pending = false, obligation = false, applying = false,
                    recoveryRequested = false, experiment = null, experimentTransition = null, owner = null)))
                    armHandoff(id, owner)
                return@schedule
            }
            if (!s.recoveryRequested && owner.workerRetirementComplete && audio() === owner && epoch() == s.epoch) {
                if (state.compareAndSet(s, s.copy(recoveryRequested = true))) {
                    val requested = try { recover(owner, s.generation, s.epoch) }
                        catch (error: Exception) { fail(id, "audio recovery failed: ${error.javaClass.simpleName}"); return@schedule }
                    if (!requested) { fail(id, "audio owner is no longer eligible for recovery"); return@schedule }
                }
            }
            val value = state.get()
            if (value.transition == id && value.obligation) armHandoff(id, owner)
        }, 50, TimeUnit.MILLISECONDS)
    }
    private fun install(slot: AtomicReference<Pair<Long, java.util.concurrent.ScheduledFuture<*>>?>,
                        id: Long, delay: Long, action: () -> Unit, current: () -> Boolean) {
        val future = timer.schedule(action, delay, TimeUnit.NANOSECONDS)
        while (true) {
            val old = slot.get()
            if (!current() || old != null && old.first > id) { future.cancel(false); return }
            if (slot.compareAndSet(old, id to future)) {
                old?.second?.cancel(false)
                if (!current()) cancel(slot, id)
                return
            }
        }
    }
    private fun cancel(slot: AtomicReference<Pair<Long, java.util.concurrent.ScheduledFuture<*>>?>, id: Long) {
        while (true) {
            val old = slot.get() ?: return
            if (old.first != id) return
            if (slot.compareAndSet(old, null)) { old.second.cancel(false); return }
        }
    }
    private fun cancelOlder(slot: AtomicReference<Pair<Long, java.util.concurrent.ScheduledFuture<*>>?>, id: Long) {
        while (true) {
            val old = slot.get() ?: return
            if (old.first > id) return
            if (slot.compareAndSet(old, null)) { old.second.cancel(false); return }
        }
    }
    fun status(): JSONObject {
        val s = state.get()
        val owner = s.owner
        val snapshot = owner?.isolationSnapshot()?.takeIf { it.epoch == s.experimentTransition }
        val ingressOwner = owner?.isolationIngress?.takeIf { it.epoch == s.experimentTransition }
        val ingress = ingressOwner?.snapshot()
        val ownerLost = s.experiment != null && (!current() || owner == null ||
            !s.recoveryRequested && (audio() !== owner || epoch() != s.epoch))
        val faulted = s.experiment != null && owner?.isolationWorkerFaulted == true
        val normal = s.effective == "NORMAL" && !s.pending && !s.obligation && normalReady()
        val covered = !ownerLost && !faulted && !s.pending &&
            s.effective in setOf("RECEIVE_DROP", "QUEUE_DROP") &&
            snapshot != null && ingress != null && ingressOwner?.hasOverlap() == false &&
            !snapshot.boundaryHeld && snapshot.boundaryQueue == 0 &&
            (s.effective != "RECEIVE_DROP" || ingress.admitted == 0L && snapshot.dequeued == 0L)
        val predecode = snapshot?.takeIf { it.mode == "RECEIVE_DROP" || it.mode == "QUEUE_DROP" }
        val decoded = snapshot?.takeIf { it.mode == "DECODE_DROP" }
        val aac = decoded?.takeIf { owner?.isolationCodec == "aac" }
        return JSONObject().put("session", session.toString())
            .put("state", if (ownerLost) "BLOCKED:OWNER_CHANGED" else if (faulted) "BLOCKED:WORKER_FAILED" else s.result)
            .put("effectiveMode", if (ownerLost || faulted || s.effective == "NORMAL" && !normal) "UNKNOWN" else s.effective)
            .put("targetMode", s.target).put("normalRecoveryConfirmed", normal).put("pending", s.pending)
            .put("sequence", s.sequence.toString()).put("failureDetail", s.detail ?: JSONObject.NULL)
            .put("coverage", if (!covered) "unknown" else when (s.effective) {
                "RECEIVE_DROP" -> "audio_timing_validated_receive"
                "QUEUE_DROP" -> "audio_timing_validated_receive_queue"
                else -> "audio_decoder_output"
            })
            .put("experimentSequence", s.experiment?.toString() ?: JSONObject.NULL)
            .put("modeEpoch", s.experimentTransition?.toString() ?: JSONObject.NULL)
            .put("leaseDeadlineNs", s.deadlineNs?.toString() ?: JSONObject.NULL)
            .put("audioGeneration", if (owner != null) s.generation else JSONObject.NULL)
            .put("audioEpoch", if (owner != null) s.epoch else JSONObject.NULL)
            .put("validatedUnits", ingress?.units ?: JSONObject.NULL).put("validatedBytes", ingress?.bytes ?: JSONObject.NULL)
            .put("firstValidatedSourcePtsUs", ingress?.firstPtsUs?.toString() ?: JSONObject.NULL)
            .put("lastValidatedSourcePtsUs", ingress?.lastPtsUs?.toString() ?: JSONObject.NULL)
            .put("lastValidatedLocalProgressAtNs", ingress?.lastProgressNs?.toString() ?: JSONObject.NULL)
            .put("maxValidatedLocalProgressGapNs", ingress?.maxProgressGapNs?.toString() ?: JSONObject.NULL)
            .put("receiveSnapshotAtNs", ingress?.atNs?.toString() ?: JSONObject.NULL)
            .put("receiveIntentionalDisposals", ingress?.disposed ?: JSONObject.NULL)
            .put("queueAdmissions", ingress?.admitted ?: JSONObject.NULL).put("queueRejections", ingress?.rejected ?: JSONObject.NULL)
            .put("receiveStaleUnits", ingress?.stale ?: JSONObject.NULL).put("receivePathErrors", ingress?.errors ?: JSONObject.NULL)
            .put("receiveTransitionOverlap", ingressOwner?.hasOverlap() ?: JSONObject.NULL)
            .put("pendingQueueOffers", JSONObject.NULL)
            .put("queueDequeuedUnits", predecode?.dequeued ?: JSONObject.NULL)
            .put("queueDequeuedBytes", predecode?.dequeuedBytes ?: JSONObject.NULL)
            .put("queueIntentionalDisposals", predecode?.dequeued ?: if (decoded != null) 0L else JSONObject.NULL)
            .put("firstDequeuedSourcePtsUs", predecode?.firstDequeuedPtsUs?.toString() ?: JSONObject.NULL)
            .put("lastDequeuedSourcePtsUs", predecode?.lastDequeuedPtsUs?.toString() ?: JSONObject.NULL)
            .put("lastDequeueLocalProgressAtNs", predecode?.lastDequeueNs?.toString() ?: JSONObject.NULL)
            .put("maxDequeueLocalProgressGapNs", predecode?.maxDequeueGapNs?.toString() ?: JSONObject.NULL)
            .put("decodedBuffers", decoded?.decoded ?: JSONObject.NULL)
            .put("decodedPcmBytes", decoded?.decodedBytes ?: JSONObject.NULL)
            .put("decodedDiscardAttempts", decoded?.decoded ?: JSONObject.NULL)
            .put("aacOutputBuffers", aac?.aacOutputs ?: JSONObject.NULL)
            .put("aacConfigurationBuffers", aac?.aacConfiguration ?: JSONObject.NULL)
            .put("aacEmptyBuffers", aac?.aacEmpty ?: JSONObject.NULL)
            .put("aacReleaseAttempts", aac?.aacReleaseAttempts ?: JSONObject.NULL)
            .put("aacReleaseSuccesses", aac?.aacReleaseSuccesses ?: JSONObject.NULL)
            .put("aacReleaseFailures", aac?.aacReleaseFailures ?: JSONObject.NULL)
            .put("firstDecodedSourcePtsUs", decoded?.firstDecodedPtsUs?.toString() ?: JSONObject.NULL)
            .put("lastDecodedSourcePtsUs", decoded?.lastDecodedPtsUs?.toString() ?: JSONObject.NULL)
            .put("lastDecodedLocalProgressAtNs", decoded?.lastDecodedNs?.toString() ?: JSONObject.NULL)
            .put("maxDecodedLocalProgressGapNs", decoded?.maxDecodedGapNs?.toString() ?: JSONObject.NULL)
            .put("snapshotAtNs", snapshot?.atNs?.toString() ?: JSONObject.NULL)
            .put("boundaryQueuedUnits", snapshot?.boundaryQueue ?: JSONObject.NULL)
            .put("boundaryHeldWork", snapshot?.boundaryHeld ?: JSONObject.NULL)
            .put("pendingQueueUnits", snapshot?.pendingQueue ?: JSONObject.NULL)
            .put("receiveQueueWindowAlignment", "unknown")
    }
    private fun result(s: State): JSONObject {
        val metrics = status()
        return JSONObject().put("status", s.commandResult).put("session", session.toString())
            .put("sequence", s.sequence.toString()).put("track", s.track).put("cut", s.cut)
            .put("effectiveMode", metrics.getString("effectiveMode")).put("pending", metrics.getBoolean("pending"))
            .put("metrics", metrics).apply { s.detail?.let { put("detail", it) } }
    }
    private fun error(code: String, next: Long? = null) = JSONObject().put("status", "error").put("code", code)
        .apply { next?.let { put("nextSequence", it.toString()) } }
    private fun next(sequence: Long): Long? = if (sequence == Long.MAX_VALUE) null else sequence + 1
}
