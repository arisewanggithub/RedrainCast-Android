package org.screencopy.receiver.net

import org.json.JSONObject
import org.screencopy.receiver.media.VideoPlayer
import org.screencopy.receiver.media.VideoIsolationIngress
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal class ReceiverVideoIsolation(
    private val session: Long,
    private val current: () -> Boolean,
    private val video: () -> VideoPlayer?,
    private val workerCurrent: (VideoPlayer) -> Boolean,
    private val timer: ScheduledThreadPoolExecutor = timers,
    private val recover: (VideoPlayer) -> Boolean = { false },
    private val recovered: (Long) -> Boolean = { false },
    private val predecodeSupported: () -> Boolean = { true },
    private val normalReady: () -> Boolean = { true },
    private val reportFailure: (String) -> Unit = {}
) {
    private data class State(
        val sequence: Long = 0,
        val track: Int = 0,
        val cut: String = "",
        val detail: String? = null,
        val commandResult: String = "accepted",
        val result: String = "idle",
        val effective: String = "NORMAL",
        val targetMode: String = "NORMAL",
        val pending: Boolean = false,
        val restorationObligation: Boolean = false,
        val applying: Boolean = false,
        val recoveryRequested: Boolean = false,
        val transition: Long = 0,
        val experiment: Long? = null,
        val experimentTransition: Long? = null,
        val owner: VideoPlayer? = null,
        val ownerGeneration: Long? = null,
        val deadlineNs: Long? = null
    )

    companion object {
        private val timers = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "receiver-video-isolation-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        private const val TRANSITION_TIMEOUT_NS = 5_000_000_000L
        private const val EFFECTIVE_LEASE_NS = 30_000_000_000L
    }

    private val state = AtomicReference(State())
    private val transitions = AtomicLong()
    private val open = AtomicReference(true)
    private val transitionTimeout = AtomicReference<Pair<Long, java.util.concurrent.ScheduledFuture<*>>?>()
    private val lease = AtomicReference<Pair<Long, java.util.concurrent.ScheduledFuture<*>>?>()
    private val overlapIngress = AtomicReference<VideoIsolationIngress?>()

    fun ingressOverlap(ingress: VideoIsolationIngress) {
        ingress.overlap()
        overlapIngress.set(ingress)
    }

    fun setMode(command: JSONObject): JSONObject {
        val commandSession = command.opt("session") as? String
            ?: return error("INVALID_ARGUMENT")
        if (commandSession != session.toString() || !open.get() || !current()) return error("SESSION_ENDED")
        val sequence = command.opt("sequence") as? String
            ?: return error("INVALID_ARGUMENT")
        val track = command.opt("track") as? Int ?: return error("INVALID_ARGUMENT")
        val cut = command.opt("cut") as? String ?: return error("INVALID_ARGUMENT")
        val seq = sequence.toLongOrNull()?.takeIf { it > 0 } ?: return error("INVALID_ARGUMENT")
        if (command.keys().asSequence().toSet() != setOf("session", "sequence", "track", "cut"))
            return error("INVALID_ARGUMENT")
        val requested = cut
        while (true) {
            val before = state.get()
            if (seq == before.sequence) {
                if (before.track != track || before.cut != requested)
                    return error("STALE_SEQUENCE", next(before.sequence))
                return result(before)
            }
            if (seq < before.sequence) return error("STALE_SEQUENCE", next(before.sequence))
            if (before.pending) return error("BUSY")
            val unsupported = when {
                track != 1 -> "audio stages are unsupported or unverified"
                requested in setOf("RECEIVE_DROP", "QUEUE_DROP") && !predecodeSupported() ->
                    "negotiated video stream recovery is required"
                requested !in setOf("NORMAL", "RECEIVE_DROP", "QUEUE_DROP", "DECODE_DROP") -> "unknown video cut"
                requested != "NORMAL" && !normalReady() -> "video recovery is not complete"
                requested != "NORMAL" && (before.effective != "NORMAL" || before.experiment != null) ->
                    "only NORMAL to one cut to NORMAL is supported"
                requested == "NORMAL" && before.effective == "NORMAL" && before.experiment != null ->
                    "transition state is inconsistent"
                requested == "NORMAL" && before.effective == "DECODE_DROP" && before.experiment == null ->
                    "no active experiment"
                else -> null
            }
            val id = transitions.incrementAndGet()
            val changesMode = unsupported == null && requested != before.effective
            val owner = if (requested != "NORMAL" && unsupported == null) video()
                else before.owner
            val accepted = before.copy(sequence = seq, track = track, cut = requested,
                detail = unsupported,
                commandResult = if (unsupported == null) "accepted" else "unsupported",
                result = if (unsupported == null) "accepted" else "unsupported",
                targetMode = if (unsupported == null) requested else before.targetMode,
                pending = changesMode,
                restorationObligation = changesMode && requested == "NORMAL",
                recoveryRequested = false,
                transition = if (changesMode) id else before.transition,
                experiment = if (unsupported == null && requested != "NORMAL") seq
                    else before.experiment,
                experimentTransition = if (unsupported == null && requested != "NORMAL") id
                    else before.experimentTransition,
                owner = if (unsupported == null) owner else before.owner,
                ownerGeneration = if (unsupported == null && owner != null) owner.generation
                    else before.ownerGeneration,
                deadlineNs = if (changesMode) null else before.deadlineNs)
            if (!state.compareAndSet(before, accepted)) continue
            if (unsupported != null) return result(accepted)
            if (!accepted.pending) return result(accepted)
            val target = accepted.owner?.takeIf { it.generation == accepted.ownerGeneration }
            if (requested == "NORMAL") cancelOlderTimers(lease, id)
            armTransitionTimeout(id)
            if (requested == "NORMAL" && target != null) armHandoff(id, target)
            if (requested == "NORMAL" && target?.workerRetirementStarted == true) return result(state.get())
            if (target == null || !target.requestIsolationMode(
                    VideoPlayer.IsolationMode.valueOf(requested),
                    current = { requestCurrent(id, target, accepted.ownerGeneration, allowInactive = requested == "NORMAL") },
                    replacePending = true, order = id,
                    applied = { applied -> transitionApplied(id, requested, applied) }) &&
                    requested != "NORMAL") {
                transitionFailed(id, "BLOCKED")
                return result(checkNotNull(state.get()))
            }
            return result(checkNotNull(state.get()))
        }
    }

    fun status(): JSONObject {
        val current = state.get()
        val owner = current.owner?.takeIf { it.generation == current.ownerGeneration }
        val snapshot = owner?.isolationSnapshot()?.takeIf {
            it.epoch == current.experimentTransition &&
                (it.mode.name == current.effective || current.effective == "UNKNOWN")
        }
        val ingressOwner = owner?.isolationIngress?.takeIf { it.epoch == current.experimentTransition }
        val ingress = ingressOwner?.snapshot()
        val receiveProgress = ingress?.takeIf { it.units > 0 }
        val ownerLost = current.experiment != null && (owner == null || !this.current() || video() !== owner)
        val ownerFaulted = current.experiment != null && owner?.isolationWorkerFaulted == true
        val normalOwner = if (current.effective == "NORMAL") video() else null
        val normalConfirmed = current.effective == "NORMAL" && !current.pending &&
            normalOwner != null && normalReady() && video() === normalOwner
        val recovering = current.effective == "NORMAL" && !normalConfirmed
        val covered = !ownerLost && !ownerFaulted && !current.pending &&
            current.effective != "NORMAL" && snapshot != null &&
                ingress?.transitionOverlap != true && overlapIngress.get() !== ingressOwner &&
                snapshot.boundaryHeldPictures == 0L && snapshot.boundaryWaitingDiscards == 0L &&
                (current.effective == "DECODE_DROP" || snapshot.boundaryQueuedUnits == 0) &&
                (current.effective != "RECEIVE_DROP" ||
                    ingress?.admitted == 0L && snapshot.dequeuedUnits == 0L) &&
                (current.effective == "DECODE_DROP" || ingress != null)
        return JSONObject().put("session", session.toString())
        .put("state", if (ownerLost) "BLOCKED:OWNER_CHANGED" else if (ownerFaulted) "BLOCKED:WORKER_FAILED" else current.result)
        .put("effectiveMode", if (ownerLost || ownerFaulted || recovering) "UNKNOWN" else current.effective).put("targetMode", current.targetMode)
        .put("normalRecoveryConfirmed", normalConfirmed)
        .put("normalVideoGeneration", if (normalConfirmed) normalOwner?.generation else JSONObject.NULL)
        .put("pending", current.pending)
            .put("sequence", current.sequence.toString())
            .put("coverage", if (!covered) "unknown" else when (current.effective) {
                "RECEIVE_DROP" -> "video_validated_receive"
                "QUEUE_DROP" -> "video_validated_receive_queue"
                else -> "video_decode_input_output"
            })
            .put("snapshotConsistency", if (snapshot == null) "unknown" else "writer_boundary")
            .put("snapshotMode", snapshot?.mode?.name ?: JSONObject.NULL)
            .put("failureDetail", current.detail ?: JSONObject.NULL)
            .put("experimentSequence", current.experiment?.toString() ?: JSONObject.NULL)
            .put("modeEpoch", current.experimentTransition?.toString() ?: JSONObject.NULL)
            .put("leaseDeadlineNs", current.deadlineNs?.toString() ?: JSONObject.NULL)
            .put("videoGeneration", owner?.generation ?: JSONObject.NULL)
            .put("snapshotAtNs", snapshot?.capturedAtNs?.toString() ?: JSONObject.NULL)
            .put("codecInputByteUnit", "encoded_access_unit_bytes")
            .put("codecInputBuffers", snapshot?.inputBuffers ?: JSONObject.NULL)
            .put("codecInputBytes", snapshot?.inputBytes ?: JSONObject.NULL)
            .put("maxCodecInputBytes", snapshot?.maxInputBytes ?: JSONObject.NULL)
            .put("codecInputKeyFrames", snapshot?.inputKeyFrames ?: JSONObject.NULL)
            .put("firstInputSourcePtsUs", snapshot?.firstInputPtsUs?.toString() ?: JSONObject.NULL)
            .put("lastInputSourcePtsUs", snapshot?.lastInputPtsUs?.toString() ?: JSONObject.NULL)
            .put("maxInputSourcePtsGapUs", snapshot?.maxInputPtsGapUs ?: JSONObject.NULL)
            .put("lastInputLocalProgressAtNs", snapshot?.lastInputProgressAtNs?.toString() ?: JSONObject.NULL)
            .put("maxInputLocalProgressGapNs", snapshot?.maxInputProgressGapNs?.toString() ?: JSONObject.NULL)
            .put("outputBuffers", snapshot?.outputBuffers ?: JSONObject.NULL)
            .put("decodedPictures", snapshot?.pictures ?: JSONObject.NULL)
            .put("configurationBuffers", snapshot?.configBuffers ?: JSONObject.NULL)
            .put("emptyBuffers", snapshot?.emptyBuffers ?: JSONObject.NULL)
            .put("intentionalDiscards", snapshot?.discardedPictures ?: JSONObject.NULL)
            .put("outputBytes", snapshot?.outputBytes ?: JSONObject.NULL)
            .put("outputByteUnit", "codec_reported_nonnegative_buffer_bytes")
            .put("maxOutputBufferBytes", snapshot?.maxOutputBytes ?: JSONObject.NULL)
            .put("firstSourcePtsUs", snapshot?.firstPtsUs?.toString() ?: JSONObject.NULL)
            .put("lastSourcePtsUs", snapshot?.lastPtsUs?.toString() ?: JSONObject.NULL)
            .put("maxSourcePtsGapUs", snapshot?.maxPtsGapUs ?: JSONObject.NULL)
            .put("lastLocalProgressAtNs", snapshot?.lastProgressAtNs?.toString() ?: JSONObject.NULL)
            .put("maxOutputLocalProgressGapNs", snapshot?.maxOutputProgressGapNs?.toString() ?: JSONObject.NULL)
            .put("nonRenderReleaseAttempts", snapshot?.nonRenderReleaseAttempts ?: JSONObject.NULL)
            .put("nonRenderReleaseSuccesses", snapshot?.nonRenderReleaseSuccesses ?: JSONObject.NULL)
            .put("releaseFailures", snapshot?.releaseFailures ?: JSONObject.NULL)
            .put("invalidOutputs", snapshot?.invalidOutputs ?: JSONObject.NULL)
            .put("staleOutputs", snapshot?.staleOutputs ?: JSONObject.NULL)
            .put("boundaryHeldPictures", snapshot?.boundaryHeldPictures ?: JSONObject.NULL)
            .put("validatedUnits", ingress?.units ?: JSONObject.NULL)
            .put("validatedBytes", ingress?.bytes ?: JSONObject.NULL)
            .put("validatedByteUnit", "encoded_access_unit_bytes")
            .put("receiveSnapshotAtNs", ingress?.atNs?.toString() ?: JSONObject.NULL)
            .put("firstValidatedSourcePtsUs", receiveProgress?.firstPtsUs?.toString() ?: JSONObject.NULL)
            .put("lastValidatedSourcePtsUs", receiveProgress?.lastPtsUs?.toString() ?: JSONObject.NULL)
            .put("maxValidatedSourcePtsGapUs", ingress?.maxPtsGapUs ?: JSONObject.NULL)
            .put("lastValidatedLocalProgressAtNs", receiveProgress?.lastProgressNs?.toString() ?: JSONObject.NULL)
            .put("maxValidatedLocalProgressGapNs", ingress?.maxProgressGapNs?.toString() ?: JSONObject.NULL)
            .put("receiveIntentionalDisposals", ingress?.disposed ?: JSONObject.NULL)
            .put("queueAdmissions", ingress?.admitted ?: JSONObject.NULL)
            .put("queueRejections", ingress?.rejected ?: JSONObject.NULL)
            .put("queueDequeuedUnits", snapshot?.dequeuedUnits ?: JSONObject.NULL)
            .put("queueDequeuedBytes", snapshot?.dequeuedBytes ?: JSONObject.NULL)
            .put("queueIntentionalDisposals", snapshot?.predecodeDiscards ?: JSONObject.NULL)
            .put("boundaryWaitingDisposals", snapshot?.boundaryWaitingDiscards ?: JSONObject.NULL)
            .put("boundaryQueuedUnits", snapshot?.boundaryQueuedUnits ?: JSONObject.NULL)
            .put("receiveTransitionOverlap", if (ingressOwner != null && overlapIngress.get() === ingressOwner)
                true else ingress?.transitionOverlap ?: JSONObject.NULL)
            .put("firstDequeuedSourcePtsUs", snapshot?.firstDequeuedPtsUs?.toString() ?: JSONObject.NULL)
            .put("lastDequeuedSourcePtsUs", snapshot?.lastDequeuedPtsUs?.toString() ?: JSONObject.NULL)
            .put("maxDequeuedSourcePtsGapUs", snapshot?.maxDequeuedPtsGapUs ?: JSONObject.NULL)
            .put("lastDequeueLocalProgressAtNs", snapshot?.lastDequeuedAtNs?.toString() ?: JSONObject.NULL)
            .put("maxDequeueLocalProgressGapNs", snapshot?.maxDequeueGapNs?.toString() ?: JSONObject.NULL)
            .put("receiveQueueWindowAlignment", "unknown")
            .put("receiveStaleUnits", ingress?.staleUnits ?: JSONObject.NULL)
            .put("receivePathErrors", ingress?.validationErrors ?: JSONObject.NULL)
            .put("pendingQueueOffers", JSONObject.NULL)
            .put("pendingQueueUnits", snapshot?.pendingQueueUnits ?: JSONObject.NULL)
            .put("waitingAccessUnits", snapshot?.waitingAccessUnits ?: JSONObject.NULL)
            .put("pendingCodecBuffers", JSONObject.NULL)
            .put("inFlightBuffers", JSONObject.NULL)
            .put("queuePurges", JSONObject.NULL)
    }

    fun restore(expectedExperiment: Long? = null) {
        requestRestore("restoring", expectedExperiment)
    }

    private fun requestCurrent(id: Long, owner: VideoPlayer, generation: Long?, allowInactive: Boolean): Boolean {
        if (!open.get() || !allowInactive && !workerCurrent(owner) ||
            generation == null || owner.generation != generation) return false
        while (true) {
            val before = state.get()
            if (before.transition != id || !(before.pending || allowInactive && before.restorationObligation) ||
                before.applying || before.owner !== owner || before.ownerGeneration != generation) return false
            if (state.compareAndSet(before, before.copy(applying = true))) return true
        }
    }

    private fun transitionApplied(id: Long, requested: String, applied: Boolean) {
        while (true) {
            val before = state.get()
            if (before.transition != id || !(before.pending || requested == "NORMAL" && before.restorationObligation) ||
                applied && !before.applying) return
            if (applied && requested == "NORMAL" && before.owner?.predecodeIsolation() == true) return
            val knownNormal = before.effective == "NORMAL" && !before.applying
            val deadline = if (applied && requested != "NORMAL")
                saturatingAdd(System.nanoTime(), EFFECTIVE_LEASE_NS) else null
            val after = before.copy(result = if (applied && before.result != "BLOCKED") "effective" else "BLOCKED",
                effective = if (applied) requested else if (knownNormal) "NORMAL" else "UNKNOWN",
                pending = false, applying = false, restorationObligation = false,
                experiment = if (applied && requested == "NORMAL" || !applied && knownNormal) null else before.experiment,
                experimentTransition = if (applied && requested == "NORMAL" || !applied && knownNormal)
                    null else before.experimentTransition,
                owner = if (applied && requested == "NORMAL" || !applied && knownNormal) null else before.owner,
                ownerGeneration = if (applied && requested == "NORMAL" || !applied && knownNormal)
                    null else before.ownerGeneration,
                deadlineNs = deadline)
            if (state.compareAndSet(before, after)) return
        }
    }

    private fun transitionFailed(id: Long, result: String, detail: String? = null): Boolean {
        while (true) {
            val before = state.get()
            if (before.transition != id || !(before.pending || before.restorationObligation)) return false
            val knownNormal = before.effective == "NORMAL" && !before.applying
            if (state.compareAndSet(before, before.copy(result = result, detail = detail ?: before.detail,
                    pending = false, applying = false, restorationObligation = false,
                    effective = if (knownNormal) "NORMAL" else "UNKNOWN",
                    experiment = if (knownNormal) null else before.experiment,
                    experimentTransition = if (knownNormal) null else before.experimentTransition,
                    owner = if (knownNormal) null else before.owner,
                    ownerGeneration = if (knownNormal) null else before.ownerGeneration,
                    deadlineNs = null))) {
                cancelTimer(transitionTimeout, id)
                return true
            }
        }
    }

    private fun transitionTimedOut(id: Long) {
        while (true) {
            val before = state.get()
            if (before.transition != id) return
            if (!before.pending) {
                // The pre-armed deadline task installs the lease off the video worker.
                cancelTimer(transitionTimeout, id)
                val deadline = before.deadlineNs
                if (deadline != null && before.effective != "NORMAL") {
                    val remaining = (deadline - System.nanoTime()).coerceAtLeast(0)
                    installTimer(lease, id, remaining, { leaseExpired(id, deadline) }) {
                        val value = state.get()
                        value.transition == id && value.deadlineNs == deadline
                    }
                }
                return
            }
            if (!state.compareAndSet(before, before.copy(result = "BLOCKED", pending = false,
                    applying = if (before.targetMode == "NORMAL") before.applying else false,
                    effective = "UNKNOWN", experiment = before.experiment,
                    deadlineNs = null))) continue
            cancelTimer(transitionTimeout, id)
            if (before.targetMode != "NORMAL") requestRestore("restoring", before.experiment)
            return
        }
    }

    private fun leaseExpired(id: Long, deadline: Long) {
        val before = state.get()
        if (before.transition != id || before.deadlineNs != deadline || before.effective == "NORMAL") return
        cancelTimer(lease, id)
        requestRestore("lease_expired", before.experiment)
    }

    private fun requestRestore(reason: String, expectedExperiment: Long? = null) {
        val id = transitions.incrementAndGet()
        while (true) {
            val before = state.get()
            if (expectedExperiment != null && before.experiment != expectedExperiment) return
            if (before.experiment == null) return
            if (before.transition >= id || before.restorationObligation) return
            val restoring = before.copy(result = reason, pending = true, applying = false, restorationObligation = true,
                recoveryRequested = false,
                targetMode = "NORMAL", transition = id,
                deadlineNs = null)
            if (state.compareAndSet(before, restoring)) break
        }
        cancelOlderTimers(lease, id)
        val restoring = state.get()
        val target = restoring.owner?.takeIf { it.generation == restoring.ownerGeneration }
        if (target == null) {
            transitionFailed(id, "BLOCKED")
            return
        }
        armTransitionTimeout(id)
        armHandoff(id, target)
        if (target.workerRetirementStarted) return
        target.requestIsolationMode(VideoPlayer.IsolationMode.NORMAL,
                current = { requestCurrent(id, target, restoring.ownerGeneration, allowInactive = true) },
                replacePending = true, order = id,
                applied = { applied -> transitionApplied(id, "NORMAL", applied) })

    }

    private fun armHandoff(id: Long, owner: VideoPlayer) {
        timer.schedule({
            val before = state.get()
            if (before.transition != id || !before.restorationObligation || before.targetMode != "NORMAL" ||
                !current() || before.owner !== owner || before.ownerGeneration != owner.generation ||
                !before.recoveryRequested && video() !== owner) return@schedule
            if (owner.isolationWorkerFaulted) {
                transitionFailed(id, "BLOCKED", "video owner failed during restoration")
                return@schedule
            }
            val proof = try { recovered(checkNotNull(before.ownerGeneration)) }
                catch (error: Exception) { handoffFailed(id, error); return@schedule }
            if (proof) {
                if (!state.compareAndSet(before, before.copy(result = if (before.result == "BLOCKED") "BLOCKED" else "effective", effective = "NORMAL",
                    pending = false, applying = false, restorationObligation = false, recoveryRequested = false, experiment = null,
                    experimentTransition = null, owner = null, ownerGeneration = null))) armHandoff(id, owner)
                return@schedule
            }
            if (!before.recoveryRequested && owner.workerRetirementComplete && video() === owner) {
                if (state.compareAndSet(before, before.copy(recoveryRequested = true))) {
                    val requested = try { recover(owner) }
                        catch (error: Exception) { handoffFailed(id, error); return@schedule }
                    if (!requested) {
                        transitionFailed(id, "BLOCKED", "video owner is no longer eligible for recovery")
                        return@schedule
                    }
                }
            }
            val value = state.get()
            if (value.transition != id || !value.restorationObligation ||
                !value.pending && !owner.predecodeIsolation() && !owner.workerRetirementStarted) return@schedule
            armHandoff(id, owner)
        }, 50, TimeUnit.MILLISECONDS)
    }

    private fun handoffFailed(id: Long, error: Exception) {
        val type = error.javaClass.simpleName
        if (transitionFailed(id, "BLOCKED", "video recovery failed: $type"))
            reportFailure("event=VIDEO_ISOLATION_RECOVERY_FAILED session=$session transition=$id exception=$type")
    }

    private fun armTransitionTimeout(id: Long) {
        installTimer(transitionTimeout, id, TRANSITION_TIMEOUT_NS, { transitionTimedOut(id) }) {
            val value = state.get()
            value.transition == id && value.pending
        }
    }

    private fun installTimer(slot: AtomicReference<Pair<Long, java.util.concurrent.ScheduledFuture<*>>?>,
                             id: Long, delay: Long, task: () -> Unit, current: () -> Boolean) {
        val future = timer.schedule(task, delay, TimeUnit.NANOSECONDS)
        while (true) {
            val old = slot.get()
            if (!current() || old != null && old.first > id) {
                future.cancel(false)
                return
            }
            if (slot.compareAndSet(old, id to future)) {
                old?.second?.cancel(false)
                if (!current()) cancelTimer(slot, id)
                return
            }
        }
    }

    private fun cancelTimer(slot: AtomicReference<Pair<Long, java.util.concurrent.ScheduledFuture<*>>?>, id: Long) {
        while (true) {
            val old = slot.get() ?: return
            if (old.first != id) return
            if (slot.compareAndSet(old, null)) { old.second.cancel(false); return }
        }
    }

    private fun cancelOlderTimers(slot: AtomicReference<Pair<Long, java.util.concurrent.ScheduledFuture<*>>?>, id: Long) {
        while (true) {
            val old = slot.get() ?: return
            if (old.first > id) return
            if (slot.compareAndSet(old, null)) { old.second.cancel(false); return }
        }
    }

    private fun result(value: State): JSONObject {
        val metrics = status()
        return JSONObject().put("status", value.commandResult)
        .put("session", session.toString()).put("sequence", value.sequence.toString())
        .put("track", value.track).put("cut", value.cut)
        .put("effectiveMode", metrics.getString("effectiveMode"))
        .put("pending", metrics.getBoolean("pending")).put("metrics", metrics).apply {
            value.detail?.let { put("detail", it) }
        }
    }

    private fun error(code: String, nextSequence: Long? = null) =
        JSONObject().put("status", "error").put("code", code).apply {
            nextSequence?.let { put("nextSequence", it.toString()) }
        }

    private fun next(sequence: Long): Long? = if (sequence == Long.MAX_VALUE) null else sequence + 1

    private fun saturatingAdd(value: Long, duration: Long): Long =
        if (value > Long.MAX_VALUE - duration) Long.MAX_VALUE else value + duration
}
