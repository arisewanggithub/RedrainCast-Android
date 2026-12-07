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
    private val timer: ScheduledThreadPoolExecutor = timers,
    private val v4Handoff: Boolean = false,
    private val cutSupported: (String) -> Boolean = { true },
    private val incarnation: (AudioPlayer) -> Int = { 0 },
    private val passiveReady: () -> Boolean = normalReady,
    private val stateChanged: () -> Unit = {}
) {
    private data class State(
        val sequence: Long = 0, val track: Int = 0, val cut: String = "",
        val commandResult: String = "accepted", val detail: String? = null,
        val result: String = "idle", val effective: String = "NORMAL",
        val target: String = "NORMAL", val pending: Boolean = false,
        val obligation: Boolean = false, val applying: Boolean = false,
        val recoveryRequested: Boolean = false, val transition: Long = 0,
        val experiment: Long? = null, val experimentTransition: Long? = null, val experimentCut: String? = null,
        val owner: AudioPlayer? = null, val generation: Long = 0, val epoch: Long = 0,
        val incarnation: Int = 0, val retirement: ReceiverV4NativeAttempts.Attempt? = null,
        val deadlineNs: Long? = null, val restored: Boolean = false,
        val restoredOwner: AudioPlayer? = null, val restoredEpoch: Long = 0,
        val terminal: IsolationExperimentTerminal? = null
    )
    companion object {
        private val timers = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "receiver-audio-isolation-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        private const val TRANSITION_NS = 5_000_000_000L
        private const val LEASE_NS = 30_000_000_000L
    }
    private val state = AtomicReference(State())
    private fun publish(before: State, after: State): Boolean =
        state.compareAndSet(before, after).also { if (it) stateChanged() }
    private val transitions = AtomicLong()
    private val timeout = AtomicReference<Pair<Long, java.util.concurrent.ScheduledFuture<*>>?>()
    private val lease = AtomicReference<Pair<Long, java.util.concurrent.ScheduledFuture<*>>?>()

    fun experimentOutcome(sequence: Long): IsolationExperimentOutcome {
        val s = state.get()
        val outcome = s.terminal?.takeIf { it.sequence == sequence }?.outcome
            ?: return IsolationExperimentOutcome.OUTSTANDING
        if (outcome == IsolationExperimentOutcome.RESTORED) {
            val owner = s.restoredOwner
            if (owner == null || !current() || audio() !== owner || epoch() != s.restoredEpoch ||
                !workerCurrent(owner, s.restoredEpoch) || state.get() !== s)
                return IsolationExperimentOutcome.OUTSTANDING
        }
        return outcome
    }

    fun setMode(command: JSONObject): JSONObject = setMode(command, null)

    fun setMode(command: JSONObject, expectedExperiment: Long?): JSONObject {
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
            if (expectedExperiment != null && before.experiment != expectedExperiment) return error("BUSY")
            if (before.pending || before.obligation || before.applying) return error("BUSY")
            val owner = if (cut != "NORMAL") audio() else before.owner
            val detail = when {
                track != 2 -> "not an audio track"
                cut !in if (v4Handoff) setOf("NORMAL", "RECEIVE_DROP", "QUEUE_DROP", "OUTPUT_DROP")
                    else setOf("NORMAL", "RECEIVE_DROP", "QUEUE_DROP", "DECODE_DROP") -> "unknown audio cut"
                cut != "NORMAL" && v4Handoff && !cutSupported(cut) -> "audio cut was not negotiated"
                cut != "NORMAL" && !supported() -> "negotiated audio stream recovery is required"
                cut != "NORMAL" && !normalReady() -> "audio recovery is not complete"
                cut != "NORMAL" && v4Handoff && owner?.isolationCodec != "pcm" ->
                    "audio recovery mapping is not qualified"
                cut != "NORMAL" && v4Handoff && owner?.supportsIsolationOutputFence() != true ->
                    "audio output cannot fence pending playback"
                cut == "DECODE_DROP" && !v4Handoff && owner?.supportsCompressedIsolation() != true ->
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
            val now = System.nanoTime()
            val cutDeadline = if (changes && cut != "NORMAL" && v4Handoff)
                if (now > Long.MAX_VALUE - LEASE_NS) Long.MAX_VALUE else now + LEASE_NS else null
            val accepted = before.copy(sequence = seq, track = track, cut = cut,
                detail = detail, commandResult = if (detail == null) "accepted" else "unsupported",
                result = if (detail == null) "accepted" else "unsupported",
                target = if (detail == null) cut else before.target, pending = changes,
                obligation = changes && cut == "NORMAL", recoveryRequested = false,
                transition = if (changes) id else before.transition,
                experiment = if (detail == null && cut != "NORMAL") seq else before.experiment,
                experimentCut = if (detail == null && cut != "NORMAL") cut else before.experimentCut,
                experimentTransition = if (detail == null && cut != "NORMAL") id else before.experimentTransition,
                owner = if (detail == null) owner else before.owner,
                generation = generation, epoch = ownerEpoch,
                incarnation = if (detail == null && cut != "NORMAL" && owner != null && v4Handoff)
                    incarnation(owner) else before.incarnation,
                retirement = if (detail == null && cut != "NORMAL") null else before.retirement,
                deadlineNs = if (changes) cutDeadline else before.deadlineNs,
                restored = if (detail == null && cut != "NORMAL") false else before.restored,
                restoredOwner = if (detail == null && cut != "NORMAL") null else before.restoredOwner,
                restoredEpoch = if (detail == null && cut != "NORMAL") 0 else before.restoredEpoch,
                terminal = if (detail == null && cut != "NORMAL") null else before.terminal)
            if (!publish(before, accepted)) continue
            if (!changes) return result(accepted)
            if (cut == "NORMAL") cancelOlder(lease, id)
            armTimeout(id)
            if (cutDeadline != null) {
                install(lease, id, (cutDeadline - System.nanoTime()).coerceAtLeast(0),
                    { leaseExpired(id, cutDeadline) }) {
                    state.get().let { it.transition == id && it.deadlineNs == cutDeadline }
                }
            }
            if (owner == null || generation <= 0 || ownerEpoch <= 0 || v4Handoff && accepted.incarnation <= 0) {
                fail(id, "audio owner unavailable", neverAppliedEligible = cut != "NORMAL")
                return result(state.get())
            }
            if (cut == "NORMAL") armHandoff(id, owner)
            if (cut == "NORMAL" && owner.workerRetirementStarted) return result(state.get())
            val queued = owner.requestIsolationMode(AudioPlayer.IsolationMode.valueOf(cut),
                current = { requestCurrent(id, owner, generation, ownerEpoch, cut == "NORMAL") },
                order = id, applied = { applied -> transitionApplied(id, cut, applied) },
                fenceBeforeCut = v4Handoff && cut != "NORMAL",
                stillCurrent = { requestStillCurrent(id, owner, generation, ownerEpoch) },
                ownerCurrent = { !v4Handoff || current() && workerCurrent(owner, ownerEpoch) },
                snapshotChanged = if (v4Handoff) stateChanged else null)
            if (!queued && cut != "NORMAL") fail(id, "audio worker unavailable", neverAppliedEligible = true)
            return result(state.get())
        }
    }

    private fun requestStillCurrent(id: Long, owner: AudioPlayer, generation: Long, epoch: Long): Boolean {
        val s = state.get()
        return current() && workerCurrent(owner, epoch) && s.transition == id && s.pending && s.applying &&
            s.owner === owner && s.generation == generation && s.epoch == epoch
    }

    private fun requestCurrent(id: Long, owner: AudioPlayer, generation: Long, epoch: Long,
                               restoring: Boolean): Boolean {
        if (!restoring && !workerCurrent(owner, epoch) || restoring && v4Handoff && !current() ||
            owner.diagnosticGeneration.toLong() != generation) return false
        while (true) {
            val s = state.get()
            if (s.transition != id || !(s.pending || restoring && s.obligation) || s.applying ||
                s.owner !== owner || s.epoch != epoch || s.generation != generation) return false
            if (publish(s, s.copy(applying = true))) return true
        }
    }
    private fun transitionApplied(id: Long, cut: String, applied: Boolean) {
        while (true) {
            val s = state.get()
            if (s.transition != id || !(s.pending || cut == "NORMAL" && s.obligation) ||
                applied && !s.applying) return
            if (applied && cut == "NORMAL" && (v4Handoff || s.owner?.isolationActive() == true)) return
            val knownNormal = s.effective == "NORMAL" && !s.applying
            val now = System.nanoTime()
            val deadline = if (applied && cut != "NORMAL")
                if (v4Handoff) s.deadlineNs
                else if (now > Long.MAX_VALUE - LEASE_NS) Long.MAX_VALUE else now + LEASE_NS else null
            val clear = applied && cut == "NORMAL" || !applied && knownNormal
            val directOwner = s.owner?.takeIf {
                applied && cut == "NORMAL" &&
                    it.diagnosticGeneration.toLong() == s.generation && current() &&
                    audio() === it && epoch() == s.epoch && workerCurrent(it, s.epoch)
            }
            val terminal = when {
                !applied && knownNormal && cut != "NORMAL" && s.experiment != null ->
                    IsolationExperimentTerminal(s.experiment, IsolationExperimentOutcome.NEVER_APPLIED)
                directOwner != null && s.experiment != null ->
                    IsolationExperimentTerminal(s.experiment, IsolationExperimentOutcome.RESTORED)
                else -> s.terminal
            }
            if (publish(s, s.copy(result = if (applied && s.result != "BLOCKED") "effective" else "BLOCKED",
                    effective = if (applied) cut else if (knownNormal) "NORMAL" else "UNKNOWN",
                    pending = false, obligation = false, applying = false,
                    experiment = if (clear) null else s.experiment,
                    experimentTransition = if (clear) null else s.experimentTransition,
                    owner = if (clear) null else s.owner, deadlineNs = deadline, terminal = terminal,
                    restored = directOwner != null || s.restored,
                    restoredOwner = directOwner ?: s.restoredOwner,
                    restoredEpoch = if (directOwner != null) s.epoch else s.restoredEpoch))) {
                if (v4Handoff && !applied && !knownNormal) restore(s.experiment)
                return
            }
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
            if (publish(s, target)) break
        }
        cancelOlder(lease, id)
        val owner = target.owner ?: run { fail(id, "audio owner unavailable"); return }
        armTimeout(id)
        armHandoff(id, owner)
        if (!owner.workerRetirementStarted) owner.requestIsolationMode(AudioPlayer.IsolationMode.NORMAL,
            current = { requestCurrent(id, owner, target.generation, target.epoch, true) },
            order = id, applied = { transitionApplied(id, "NORMAL", it) })
    }
    private fun fail(id: Long, detail: String, neverAppliedEligible: Boolean = false) {
        while (true) {
            val s = state.get()
            if (s.transition != id || !(s.pending || s.obligation)) return
            val known = s.effective == "NORMAL" && !s.applying
            val terminal = if (neverAppliedEligible && known && s.target != "NORMAL" && s.experiment != null)
                IsolationExperimentTerminal(s.experiment, IsolationExperimentOutcome.NEVER_APPLIED)
            else s.terminal
            if (publish(s, s.copy(result = "BLOCKED", detail = detail, pending = false,
                    obligation = false, applying = false, effective = if (known) "NORMAL" else "UNKNOWN",
                    experiment = if (known) null else s.experiment,
                    experimentTransition = if (known) null else s.experimentTransition,
                    owner = if (known) null else s.owner, deadlineNs = null, terminal = terminal))) {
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
            if (!publish(s, s.copy(result = "BLOCKED", pending = false,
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
            val proof = try { !v4Handoff && recovered(s.generation, s.epoch) }
                catch (error: Exception) { fail(id, "audio recovery proof failed: ${error.javaClass.simpleName}"); return@schedule }
            if (proof) {
                val restored = audio()
                val restoredEpoch = epoch()
                if (restored == null || !workerCurrent(restored, restoredEpoch)) {
                    armHandoff(id, owner)
                    return@schedule
                }
                if (!publish(s, s.copy(result = if (s.result == "BLOCKED") "BLOCKED" else "effective",
                    effective = "NORMAL", pending = false, obligation = false, applying = false,
                    recoveryRequested = false, experiment = null, experimentTransition = null, owner = null,
                    restored = true, restoredOwner = restored, restoredEpoch = restoredEpoch,
                    terminal = s.experiment?.let {
                        IsolationExperimentTerminal(it, IsolationExperimentOutcome.RESTORED)
                    })))
                    armHandoff(id, owner)
                return@schedule
            }

            if (!s.recoveryRequested && owner.workerRetirementComplete && audio() === owner && epoch() == s.epoch) {
                if (publish(s, s.copy(recoveryRequested = true))) {
                    val requested = try { recover(owner, s.generation, s.epoch) }
                        catch (error: Exception) { fail(id, "audio recovery failed: ${error.javaClass.simpleName}"); return@schedule }
                    if (!requested) { fail(id, "audio owner is no longer eligible for recovery"); return@schedule }
                }
            }
            val value = state.get()
            if (value.transition == id && value.obligation) armHandoff(id, owner)
        }, 50, TimeUnit.MILLISECONDS)
    }

    fun v4OwnerRetired(owner: AudioPlayer, attempt: ReceiverV4NativeAttempts.Attempt?) {
        if (!v4Handoff) return
        while (true) {
            val s = state.get()
            if (s.owner !== owner || s.experiment == null) return
            if (attempt == null || owner.isolationWorkerFaulted) {
                fail(s.transition, "audio native owner is unavailable")
                return
            }
            val id = if (s.obligation) s.transition else transitions.incrementAndGet()
            val next = s.copy(result = if (s.obligation) s.result else "restoring",
                target = "NORMAL", pending = true, obligation = true, applying = false,
                recoveryRequested = true, transition = id, retirement = attempt, deadlineNs = null)
            if (!publish(s, next)) continue
            if (!s.obligation) {
                cancelOlder(lease, id)
                armTimeout(id)
            }
            return
        }
    }

    fun v4RetirementFailed(owner: AudioPlayer) {
        if (!v4Handoff) return
        val s = state.get()
        if (s.owner === owner && s.experiment != null) fail(s.transition, "audio native retirement failed")
    }

    fun v4ProofEpoch(): Long? = state.get().let {
        it.transition.takeIf { _ -> v4Handoff && it.obligation && it.experiment != null && it.result != "BLOCKED" }
    }

    fun v4ProofWritten(worker: AudioPlayer, proofEpoch: Long, newIncarnation: Int, newEpoch: Long) {
        if (!v4Handoff) return
        while (true) {
            val s = state.get()
            if (s.transition != proofEpoch || s.result == "BLOCKED" || !s.obligation ||
                s.experiment == null || s.owner === worker || s.retirement?.succeeded() != true ||
                newIncarnation <= s.incarnation || newEpoch <= s.epoch ||
                worker.diagnosticGeneration.toLong() < s.generation || !current() ||
                audio() !== worker || !workerCurrent(worker, newEpoch)) return
            if (publish(s, s.copy(result = "effective", effective = "NORMAL",
                    pending = false, obligation = false, applying = false, recoveryRequested = false,
                    experiment = null, experimentTransition = null, owner = null, retirement = null,
                    restored = true, restoredOwner = worker, restoredEpoch = newEpoch,
                    terminal = IsolationExperimentTerminal(s.experiment, IsolationExperimentOutcome.RESTORED)))) {
                cancel(timeout, proofEpoch)
                return
            }
        }
    }

    fun passiveStatus(): Pair<JSONObject, () -> Boolean> {
        val s = state.get()
        val owner = audio()
        val valid = current() && (owner == null || workerCurrent(owner, epoch()))
        val normal = valid && s.experiment == null && s.effective == "NORMAL" && passiveReady()
        val stable = !s.pending && !s.obligation && !s.applying && s.result != "BLOCKED"
        val mode = if (!valid || !stable || s.effective == "NORMAL" && !normal) "UNKNOWN" else s.effective
        val deadline = s.deadlineNs
        val remaining = deadline?.let { ((it - System.nanoTime()).coerceAtLeast(0) / 1_000_000) }
        val observedSnapshot = s.owner?.publishedIsolationSnapshot()
        val snapshot = observedSnapshot?.takeIf { it.epoch == s.experimentTransition }
        val ingressOwner = s.owner?.isolationIngress?.takeIf { it.epoch == s.experimentTransition }
        val ingress = ingressOwner?.publishedSnapshot()
        val overlap = ingressOwner?.hasOverlap()
        val covered = mode != "UNKNOWN" && snapshot != null && ingress != null && ingressOwner != null &&
            overlap == false && !snapshot.boundaryHeld && snapshot.boundaryQueue == 0
        val coverage = if (!covered || snapshot == null || ingress == null) "unknown" else when (s.effective) {
            "RECEIVE_DROP" -> if (ingress.disposed > 0 && ingress.admitted == 0L && snapshot.dequeued == 0L)
                "audio_timing_validated_receive" else "unknown"
            "QUEUE_DROP" -> if (snapshot.dequeued > 0) "audio_timing_validated_receive_queue" else "unknown"
            "OUTPUT_DROP" -> if (snapshot.rawPcmOutputDiscardedFrames > 0) "audio_raw_pcm_prepared_output"
                else if (snapshot.codecOutputDiscardedFrames > 0) "audio_codec_decoded_output" else "unknown"
            else -> "unknown"
        }
        val noOwner = owner == null && s.experiment == null
        val result = JSONObject().put("mode", mode).put("targetMode", if (noOwner) "UNKNOWN" else s.target)
            .put("transition", if (noOwner) "unavailable"
                else if (!stable) if (s.result == "BLOCKED") "blocked" else "pending" else "idle")
            .put("experimentSequence", s.experiment?.toString() ?: JSONObject.NULL)
            .put("experimentCut", if (s.experiment != null) s.experimentCut ?: JSONObject.NULL else JSONObject.NULL)
            .put("leaseDeadlineNs", deadline?.toString() ?: JSONObject.NULL)
            .put("leaseRemainingMs", remaining?.toString() ?: JSONObject.NULL)
            .put("normalRecoveryConfirmed", normal && s.restored && s.restoredOwner === owner &&
                s.restoredEpoch == epoch())
            .put("coverage", coverage)
            .put("coverageEpoch", snapshot?.epoch?.toString() ?: JSONObject.NULL)
            .put("rawPcmPreparedUnits", snapshot?.rawPcmPreparedUnits?.toString() ?: JSONObject.NULL)
            .put("rawPcmOutputDiscardedFrames", snapshot?.rawPcmOutputDiscardedFrames?.toString() ?: JSONObject.NULL)
            .put("codecDecodedUnits", snapshot?.codecDecodedUnits?.toString() ?: JSONObject.NULL)
            .put("codecOutputDiscardedFrames", snapshot?.codecOutputDiscardedFrames?.toString() ?: JSONObject.NULL)
        return result to { state.get() === s && current() && audio() === owner &&
            (owner == null || workerCurrent(owner, epoch())) &&
            s.owner?.publishedIsolationSnapshot() === observedSnapshot &&
            (ingressOwner == null || s.owner?.isolationIngress === ingressOwner &&
                ingressOwner.publishedSnapshot() === ingress && ingressOwner.hasOverlap() == overlap) }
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
            s.effective in setOf("RECEIVE_DROP", "QUEUE_DROP", "OUTPUT_DROP") &&
            snapshot != null && ingress != null && ingressOwner?.hasOverlap() == false &&
            !snapshot.boundaryHeld && snapshot.boundaryQueue == 0 &&
            (s.effective != "RECEIVE_DROP" || ingress.admitted == 0L && snapshot.dequeued == 0L) &&
            (!v4Handoff || s.effective != "RECEIVE_DROP" || ingress.disposed > 0) &&
            (!v4Handoff || s.effective != "QUEUE_DROP" || snapshot.dequeued > 0) &&
            (s.effective != "OUTPUT_DROP" ||
                snapshot.rawPcmOutputDiscardedFrames > 0 || snapshot.codecOutputDiscardedFrames > 0)
        val predecode = snapshot?.takeIf { it.mode == "RECEIVE_DROP" || it.mode == "QUEUE_DROP" }
        val decoded = snapshot?.takeIf { it.mode == "DECODE_DROP" || it.mode == "OUTPUT_DROP" }
        val aac = decoded?.takeIf { owner?.isolationCodec == "aac" }
        return JSONObject().put("session", session.toString())
            .put("state", if (ownerLost) "BLOCKED:OWNER_CHANGED" else if (faulted) "BLOCKED:WORKER_FAILED" else s.result)
            .put("effectiveMode", if (ownerLost || faulted || s.effective == "NORMAL" && !normal) "UNKNOWN" else s.effective)
            .put("targetMode", s.target)
            .put("normalOutputReady", normal)
            .put("normalRecoveryConfirmed", normal && s.restored && s.restoredOwner != null &&
                s.restoredOwner === audio() && s.restoredEpoch == epoch() && current() &&
                workerCurrent(s.restoredOwner, s.restoredEpoch))
            .put("pending", s.pending)
            .put("sequence", s.sequence.toString()).put("failureDetail", s.detail ?: JSONObject.NULL)
            .put("coverage", if (!covered) "unknown" else when (s.effective) {
                "RECEIVE_DROP" -> "audio_timing_validated_receive"
                "QUEUE_DROP" -> "audio_timing_validated_receive_queue"
                "OUTPUT_DROP" -> if (owner?.isolationCodec == "pcm") "audio_raw_pcm_prepared_output"
                    else "audio_codec_decoded_output"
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
            .put("decodedBuffers", if (v4Handoff && owner?.isolationCodec == "pcm" && decoded != null) 0L
                else decoded?.decoded ?: JSONObject.NULL)
            .put("decodedPcmBytes", decoded?.decodedBytes ?: JSONObject.NULL)
            .put("rawPcmPreparedUnits", decoded?.rawPcmPreparedUnits ?: JSONObject.NULL)
            .put("rawPcmOutputDiscardedFrames", decoded?.rawPcmOutputDiscardedFrames ?: JSONObject.NULL)
            .put("codecDecodedUnits", decoded?.codecDecodedUnits ?: JSONObject.NULL)
            .put("codecOutputDiscardedFrames", decoded?.codecOutputDiscardedFrames ?: JSONObject.NULL)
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
