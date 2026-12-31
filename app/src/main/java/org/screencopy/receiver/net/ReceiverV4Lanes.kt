package org.screencopy.receiver.net

import org.json.JSONArray
import org.json.JSONObject
import org.screencopy.receiver.protocol.LaneV4
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.ProtocolException
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.Wire
import org.screencopy.receiver.protocol.integer
import org.screencopy.receiver.protocol.protocolRequire
import org.screencopy.receiver.protocol.string
import org.screencopy.receiver.protocol.AudioRecoveryCommit
import org.screencopy.receiver.protocol.WindowsCodedAudioTiming
import org.screencopy.receiver.media.AudioFormat
import org.screencopy.receiver.media.AudioPlayer
import org.screencopy.receiver.media.PlaybackException
import org.screencopy.receiver.protocol.AudioTrackFailure
import org.screencopy.receiver.protocol.StreamRecoveryProtocol
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated v4 ownership foundation, not advertised by ReceiverServer.
 * Caller owns sockets/workers: fence first, then cancel/retire outside these short track locks.
 * Factories, output, clock observation, diagnostics and wire writes must never run in a lane lock.
 */
internal class ReceiverV4Lanes(
    private val session: Long,
    private val token: String,
    enabledTracks: Set<Int>,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    val presentation: org.screencopy.receiver.media.AudioLedPresentation? = null,
    private val windowsEstimatedAudioLed: Boolean = false
) {
    class Lease internal constructor(val identity: LaneV4)
    data class Retirement(val lease: Lease, val sourceGeneration: Long, val worker: Any?)
    data class Claim(val lease: Lease, val replaced: Retirement?)
    data class ConfigurationChange(val replaced: Retirement?)
    class PreparedConfiguration internal constructor(
        internal val lease: Lease, internal val message: Message,
        internal val canonical: String, internal val compressedAudio: Boolean,
        internal val deferredAudio: Boolean, internal val audioFormat: List<Any?>,
        internal val windowsTiming: WindowsCodedAudioTiming?
    )
    class PreparedReady internal constructor(
        internal val lease: Lease, internal val generation: Long,
        internal val deferred: Boolean, internal val nonce: String?, internal val message: Message
    )
    data class Failure(val track: Int, val generation: Long, val incarnation: Int, val retirement: Retirement?)
    internal sealed class VideoWriteState {
        object Pending : VideoWriteState()
        object Consumed : VideoWriteState()
        object Expired : VideoWriteState()
        class Written(val prepared: PreparedVideoWrite, val at: Long) : VideoWriteState()
        class Settled(val prepared: PreparedVideoWrite) : VideoWriteState()
    }
    class PreparedVideoWrite internal constructor(
        internal val lease: Lease, internal val generation: Long, internal val worker: Any,
        internal val keyPts: Long, internal val gate: AtomicReference<VideoWriteState>
    )
    internal sealed class AudioWriteState {
        object Pending : AudioWriteState()
        object Consumed : AudioWriteState()
        object Expired : AudioWriteState()
        class Written(val prepared: PreparedAudioWrite, val at: Long) : AudioWriteState()
        class Settled(val prepared: PreparedAudioWrite) : AudioWriteState()
    }
    class PreparedAudioWrite internal constructor(
        internal val lease: Lease, internal val generation: Long, internal val worker: Any,
        internal val pts: Long, internal val nonce: String?,
        internal val gate: AtomicReference<AudioWriteState>
    )
    private data class AudioReadyReceipt(val incarnation: Int, val generation: Long, val nonce: String)
    enum class Proof { KEY, COMPLETE }
    data class ProofReceipt(val session: Long, val track: Int, val incarnation: Int,
                            val sourceGeneration: Long, val proof: Proof, val ptsUs: Long,
                            val readyNonce: String? = null) {
        fun message(): Message {
            return Message.json(Type.STATUS, JSONObject()
                .put("state", if (proof == Proof.KEY) StreamRecoveryProtocol.KEY else StreamRecoveryProtocol.COMPLETE)
                .put("message", "Independent track recovery")
                .put("track", track).put("generation", sourceGeneration).put("incarnation", incarnation)
                .put(if (track == 1) "keyPtsUs" else "audioPtsUs", ptsUs.toString()).also {
                    if (readyNonce != null) it.put("readyNonce", readyNonce)
                }, session)
        }
    }
    private enum class Phase { ACK, CONFIG, CONSTRUCT, INSTALLED, READY, ACTIVE }
    private data class State(
        val lease: Lease, val phase: Phase, val deadline: Long,
        val recoveryDeadline: Long? = null,
        val recoveryEpoch: Long = 0,
        val configuration: Message? = null, val worker: Any? = null,
        val deferredAudio: Boolean = false,
        val windowsTiming: WindowsCodedAudioTiming? = null,
        val keyPts: Long? = null, val protectedPts: Long? = null,
        val presentedPts: Long? = null, val completed: Boolean = false,
        val readyNonce: String? = null,
        val readyWrite: CompletableFuture<Boolean> = CompletableFuture(),
        // Reserve the winner under the slot lock before running any inline future continuations.
        val readyWriteReserved: Boolean = false,
        val pendingCommit: AudioRecoveryCommit.Commit? = null,
        val commitValidated: Boolean = false,
        val commitCutoffUs: Long? = null,
        val firstAudioPtsUs: Long? = null,
        val videoWrite: AtomicReference<VideoWriteState> = AtomicReference(VideoWriteState.Pending),
        val audioWrite: AtomicReference<AudioWriteState> = AtomicReference(AudioWriteState.Pending)
    )
    private class Slot(val enabled: Boolean) {
        val lock = Any()
        @Volatile var current: State? = null
        @Volatile var disabled = false
        @Volatile var lastIncarnation = 0
        @Volatile var lastSourceGeneration = 0L
        var sourceConfiguration: String? = null
        var audioFormat: List<Any?>? = null
        var unresolvedAt: Long? = null
        var recoveryEpoch = 0L
        var terminalCode: String? = null
        var attemptedGeneration = 0L
        var lastAcknowledgedIncarnation = 0
        var lastAudioReady: AudioReadyReceipt? = null
    }
    private val slots = Array(2) { Slot(it + 1 in enabledTracks) }
    @Volatile private var stopped = false
    val audioUnavailable: Boolean get() = slots[1].disabled

    init {
        require(enabledTracks.isNotEmpty() && enabledTracks.all { it in 1..2 })
        LaneV4(session, 1, token, 1)
    }

    fun prepareClaim(hello: Message): LaneV4 {
        val json = hello.json()
        val track = when (json.string("channel", 16)) {
            "video" -> 1
            "audio" -> 2
            else -> throw ProtocolException("PROTOCOL", "Invalid media channel")
        }
        val identity = LaneV4(session, track, token, json.integer("incarnation"))
        identity.requireHello(hello)
        return identity
    }

    fun claim(hello: Message): Claim = claim(prepareClaim(hello))

    fun claim(identity: LaneV4, completions: MutableList<CompletableFuture<Boolean>>? = null): Claim {
        protocolRequire(identity.session == session && identity.token == token, "Media identity mismatch")
        val track = identity.track
        val slot = slot(track)
        protocolRequire(slot.enabled, "Media track is not enabled")
        val lease = Lease(identity)
        val deadline = deadline(clock(), 2000)
        val (claim, cancelled) = synchronized(slot.lock) {
            protocolRequire(!stopped && !slot.disabled, "Media track has stopped",
                slot.terminalCode ?: "PROTOCOL")
            protocolRequire(identity.incarnation > slot.lastIncarnation, "Media incarnation must advance")
            val replaced = slot.current?.retirement()
            presentation?.retire(track, replaced?.worker)
            val cancelled = slot.current?.takeUnless { it.readyWriteReserved }?.readyWrite
            if (track == 2 && slot.lastIncarnation > 0 && slot.unresolvedAt == null)
                slot.unresolvedAt = clock()
            slot.lastIncarnation = identity.incarnation
            slot.attemptedGeneration = 0
            slot.current = State(lease, Phase.ACK, deadline)
            Claim(lease, replaced) to cancelled
        }
        cancelReady(cancelled, completions)
        return claim
    }

    fun acknowledgement(lease: Lease): Message? {
        val identity = lease.identity
        val message = Message.json(Type.HELLO, JSONObject()
            .put("channel", if (identity.track == 1) "video" else "audio")
            .put("incarnation", identity.incarnation), session)
        return message.takeIf { state(lease)?.phase == Phase.ACK }
    }

    /** Commit only after the socket owner has actually written the acknowledgement. */
    fun acknowledged(lease: Lease): Boolean {
        val deadline = deadline(clock(), 10_000)
        val slot = slot(lease.identity.track)
        return synchronized(slot.lock) {
            val current = state(lease) ?: return false
            if (current.phase != Phase.ACK) return false
            if (windowsAudio(lease)) requireAudioDeadline(slot, current)
            slot.lastAcknowledgedIncarnation = lease.identity.incarnation
            slot.current = current.copy(phase = Phase.CONFIG, deadline = deadline)
            true
        }
    }

    fun configure(lease: Lease, message: Message): Boolean = configureGeneration(lease, message) != null

    fun prepareConfiguration(lease: Lease, message: Message,
                             audioFormat: AudioFormat? = null): PreparedConfiguration {
        val configuration = message.copy(payload = message.payload.copyOf())
        lease.identity.requireConfig(configuration)
        val json = configuration.json()
        val deferred = AudioRecoveryCommit.deferred(json)
        val windowsAudio = windowsAudio(lease)
        protocolRequire(json.opt("codec") !in setOf("aac", "opus") || !json.has("recoveryPtsUs"),
            "Compressed V4 CONFIG cannot commit an audio cutoff")
        val source = JSONObject(json.toString()).also {
            it.remove("incarnation"); it.remove("recoveryPtsUs"); it.remove("audioRecovery")
            if (!windowsAudio) {
                it.remove("recoveryOrigin"); it.remove("recoveryCauseName")
            }
        }
        val windowsTiming = if (windowsAudio && deferred) WindowsCodedAudioTiming(checkNotNull(audioFormat)) else null
        return PreparedConfiguration(lease, configuration, canonical(source),
            json.opt("codec") in setOf("aac", "opus"), deferred,
            listOf("codec", "sampleRate", "channels").map { source.opt(it) }, windowsTiming)
    }

    fun configureGeneration(lease: Lease, message: Message): ConfigurationChange? =
        configureGeneration(lease, prepareConfiguration(lease, message))

    fun configureGeneration(lease: Lease, prepared: PreparedConfiguration,
                            completions: MutableList<CompletableFuture<Boolean>>? = null): ConfigurationChange? {
        protocolRequire(prepared.lease === lease, "CONFIG preparation belongs to a different lane")
        val configuration = prepared.message
        val message = configuration
        val canonical = prepared.canonical
        val deadline = deadline(clock(), 10_000)
        val slot = slot(lease.identity.track)
        val (change, cancelled) = synchronized(slot.lock) {
            val current = state(lease) ?: return null
            val windowsAudio = windowsAudio(lease)
            if (windowsAudio) {
                requireAudioDeadline(slot, current)
                protocolRequire(slot.lastSourceGeneration == 0L || message.generation == slot.lastSourceGeneration,
                    "Windows audio source restarts require a new cast", "UNSUPPORTED_CONFIG")
            }
            val advancingVideo = lease.identity.track == 1 &&
                current.phase in setOf(Phase.READY, Phase.ACTIVE) &&
                message.generation > checkNotNull(current.configuration).generation
            protocolRequire(current.phase == Phase.CONFIG || advancingVideo,
                "CONFIG requires an unconfigured lane or an advancing ready video generation")
            if (lease.identity.track == 2 && prepared.compressedAudio) {
                protocolRequire(prepared.deferredAudio, "Compressed V4 audio requires deferred-v1")
                if (slot.unresolvedAt == null) slot.unresolvedAt = clock()
            } else protocolRequire(!prepared.deferredAudio, "Deferred recovery requires compressed audio")
            protocolRequire(message.generation >= slot.lastSourceGeneration, "Source generation regressed")
            protocolRequire(message.generation != slot.lastSourceGeneration ||
                canonical == slot.sourceConfiguration, "Source configuration changed without a new generation")
            if (lease.identity.track == 2 && slot.audioFormat != null) {
                protocolRequire(slot.audioFormat == prepared.audioFormat,
                    "Audio format changes require a new session", "UNSUPPORTED_CONFIG")
            }
            slot.lastSourceGeneration = message.generation
            slot.attemptedGeneration = message.generation
            slot.sourceConfiguration = canonical
            if (lease.identity.track == 2) slot.audioFormat = prepared.audioFormat
            val replaced = current.retirement().takeIf { advancingVideo }
            presentation?.retire(lease.identity.track, replaced?.worker)
            slot.current = State(lease, Phase.CONSTRUCT,
                if (windowsAudio || advancingVideo && current.phase != Phase.ACTIVE) current.deadline else deadline,
                recoveryEpoch = slot.recoveryEpoch,
                recoveryDeadline = if (advancingVideo && current.phase != Phase.ACTIVE)
                    current.recoveryDeadline ?: current.deadline else null,
                configuration = configuration, deferredAudio = prepared.deferredAudio, windowsTiming = prepared.windowsTiming)
            ConfigurationChange(replaced) to current.readyWrite.takeUnless { current.readyWriteReserved }
        }
        cancelReady(cancelled, completions)
        return change
    }

    /** Construct outside the registry, then install only the exact still-current attempt. */
    fun install(lease: Lease, sourceGeneration: Long, worker: Any): Boolean {
        val slot = slot(lease.identity.track)
        return synchronized(slot.lock) {
            val current = state(lease, sourceGeneration) ?: return false
            if (current.phase != Phase.CONSTRUCT) return false
            slot.current = current.copy(phase = Phase.INSTALLED, worker = worker)
            presentation?.install(lease.identity.track, worker,
                supportsAndroidInterpolation = (worker as? AudioPlayer)?.supportsAndroidInterpolation == true)
            true
        }
    }

    fun prepareReady(lease: Lease, sourceGeneration: Long, deferred: Boolean): PreparedReady {
        val nonce = AudioRecoveryCommit.nonce().takeIf { deferred }
        val json = JSONObject().put("ok", true).put("incarnation", lease.identity.incarnation)
        if (nonce != null) json.put("readyNonce", nonce)
        return PreparedReady(lease, sourceGeneration, deferred, nonce,
            Message.json(Type.STREAM_READY, json, session, lease.identity.track, sourceGeneration))
    }

    fun ready(lease: Lease, sourceGeneration: Long, worker: Any): Message? {
        val observed = state(lease, sourceGeneration, worker) ?: return null
        if (observed.phase != Phase.INSTALLED) return null
        return ready(lease, sourceGeneration, worker,
            prepareReady(lease, sourceGeneration, observed.deferredAudio))
    }

    fun ready(lease: Lease, sourceGeneration: Long, worker: Any, prepared: PreparedReady): Message? {
        require(prepared.lease === lease && prepared.generation == sourceGeneration)
        val deadline = deadline(clock(), 10_000)
        val slot = slot(lease.identity.track)
        return synchronized(slot.lock) {
            val current = state(lease, sourceGeneration, worker) ?: return null
            if (current.phase != Phase.INSTALLED || current.deferredAudio != prepared.deferred) return null
            if (windowsAudio(lease)) requireAudioDeadline(slot, current)
            slot.current = current.copy(phase = Phase.READY,
                deadline = if (windowsAudio(lease)) current.deadline else minOf(deadline, current.recoveryDeadline ?: deadline),
                readyNonce = prepared.nonce)
            if (prepared.nonce != null)
                slot.lastAudioReady = AudioReadyReceipt(lease.identity.incarnation, sourceGeneration, prepared.nonce)
            prepared.message
        }
    }

    fun retiredAudioCommit(message: Message, commit: AudioRecoveryCommit.Commit): Boolean {
        val slot = slot(2)
        return synchronized(slot.lock) {
            protocolRequire(slot.enabled && message.session == session, "Audio COMMIT for a disabled track or session")
            protocolRequire(commit.incarnation <= slot.lastIncarnation &&
                message.generation <= slot.lastSourceGeneration, "Audio COMMIT names a future attempt")
            val receipt = slot.lastAudioReady
            if (receipt?.incarnation == commit.incarnation)
                protocolRequire(receipt.generation == message.generation && receipt.nonce == commit.readyNonce,
                    "Audio COMMIT does not match issued READY")
            if (commit.incarnation < slot.lastIncarnation) return@synchronized true
            if (slot.current == null || slot.disabled || stopped) {
                protocolRequire(receipt?.incarnation == commit.incarnation,
                    "Audio COMMIT preceded READY")
                return@synchronized true
            }
            false
        }
    }

    /** Called by the control writer only after the actual ordered write succeeds. */
    fun readyWritten(message: Message): Boolean {
        val json = message.json()
        val slot = slot(message.track)
        val readyWrite = synchronized(slot.lock) {
            val current = slot.current ?: return false
            if (stopped || slot.disabled || message.session != session ||
                message.generation != current.configuration?.generation ||
                json.opt("incarnation") != current.lease.identity.incarnation ||
                json.opt("readyNonce") != current.readyNonce) return false
            if (current.readyWriteReserved) return false
            slot.current = current.copy(readyWriteReserved = true)
            current.readyWrite
        }
        return readyWrite.complete(true)
    }

    /** Reserve without waiting; the caller must observe settlement and release only the current owner. */
    fun validateCommit(lease: Lease, message: Message, worker: Any,
                       accepted: () -> Unit): CompletableFuture<Void>? {
        val commit = AudioRecoveryCommit.parse(message)
        val slot = slot(2)
        val readyWrite = synchronized(slot.lock) {
            val current = state(lease, message.generation, worker) ?: return null
            protocolRequire(message.session == session &&
                commit.incarnation == lease.identity.incarnation && current.phase == Phase.READY &&
                current.readyNonce != null && current.readyNonce == commit.readyNonce &&
                !current.commitValidated && current.pendingCommit == null,
                "Unexpected or mismatched audio recovery COMMIT")
            val now = clock()
            protocolRequire(now < current.deadline &&
                slot.unresolvedAt?.let { now - it < 10_000 } != false,
                "Audio recovery READY write deadline expired", "TIMEOUT")
            current.windowsTiming?.let { timing ->
                val frame = timing.sourceFrame(commit.recoveryPtsUs)
                protocolRequire(frame != null &&
                    (frame == timing.sourceFrameForAuZero) == (commit.bootstrap == AudioRecoveryCommit.Bootstrap.INITIAL),
                    "Windows audio COMMIT does not identify a valid bootstrap AU", "AUDIO_FAILED")
            }
            protocolRequire(current.firstAudioPtsUs == null || current.firstAudioPtsUs == commit.recoveryPtsUs,
                "First audio access unit does not match COMMIT")
            slot.current = current.copy(pendingCommit = commit)
            current.readyWrite
        }
        return readyWrite.thenAccept { written ->
            if (!written) return@thenAccept
            val currentCommit = synchronized(slot.lock) {
                val current = state(lease, message.generation, worker) ?: return@synchronized false
                if (current.pendingCommit !== commit) return@synchronized false
                protocolRequire(current.phase == Phase.READY && !current.commitValidated &&
                    current.readyNonce == commit.readyNonce, "Duplicate or mismatched audio recovery COMMIT")
                protocolRequire(clock() < current.deadline &&
                    slot.unresolvedAt?.let { clock() - it < 10_000 } != false,
                    "Audio recovery aggregate deadline expired", "TIMEOUT")
                protocolRequire(current.firstAudioPtsUs == null || current.firstAudioPtsUs == commit.recoveryPtsUs,
                    "First audio access unit does not match COMMIT")
                slot.current = current.copy(pendingCommit = null,
                    commitValidated = true, commitCutoffUs = commit.recoveryPtsUs)
                true
            }
            if (currentCommit) accepted()
        }
    }

    fun remainingAudioBudgetMs(lease: Lease): Long {
        val slot = slot(2)
        return synchronized(slot.lock) {
            val current = state(lease) ?: return 0
            val now = clock()
            minOf(current.deadline - now, slot.unresolvedAt?.let { 10_000 - (now - it) } ?: 10_000)
        }
    }

    fun recoveryStarted(lease: Lease, generation: Long? = null, worker: Any? = null): Boolean {
        val slot = slot(lease.identity.track)
        return synchronized(slot.lock) {
            val current = state(lease, generation, worker)
            if (current == null) false else {
                if (slot.unresolvedAt == null &&
                    (lease.identity.track != 1 || current.phase == Phase.ACTIVE)) {
                    if (lease.identity.track == 2) slot.recoveryEpoch++
                    slot.unresolvedAt = clock()
                }
                true
            }
        }
    }

    /** Atomically fence an expired active-video recovery against a matching COMPLETE write. */
    fun expiredVideo(now: Long): Boolean {
        val slot = slot(1)
        return synchronized(slot.lock) {
            if (stopped || slot.disabled || slot.unresolvedAt?.let { now - it >= 10_000 } != true)
                return@synchronized false
            val current = slot.current
            if (current != null && settlePublishedWrite(slot, current)) return@synchronized false
            presentation?.retire(1, current?.worker)
            slot.disabled = true
            slot.terminalCode = "TIMEOUT"
            true
        }
    }

    fun disableTrack(track: Int, code: String = "TIMEOUT", peer: AudioTrackFailure? = null,
                     completions: MutableList<CompletableFuture<Boolean>>? = null): Failure? =
        disableTrackIf(track, code, peer, completions = completions)

    private fun disableTrackIf(track: Int, code: String, peer: AudioTrackFailure? = null,
                               expiredAt: Long? = null,
                               completions: MutableList<CompletableFuture<Boolean>>? = null): Failure? {
        val slot = slot(track)
        val (failure, cancelled) = synchronized(slot.lock) {
            if (expiredAt != null && slot.unresolvedAt?.let { expiredAt - it >= 10_000 } != true)
                return null
            if (expiredAt != null && slot.current?.let { settlePublishedWrite(slot, it) } == true &&
                slot.unresolvedAt == null)
                return null
            if (peer != null) {
                protocolRequire(track == 2 && slot.enabled, "Audio ERROR for a disabled track")
                if (peer.incarnation < slot.lastIncarnation) return null
                protocolRequire(peer.incarnation == slot.lastIncarnation, "Audio ERROR for an unaccepted incarnation")
                if (peer.generation < slot.attemptedGeneration) return null
                protocolRequire(peer.generation.toLong() == slot.attemptedGeneration &&
                    slot.attemptedGeneration > 0, "Audio ERROR for an unaccepted CONFIG")
            }
            if (slot.disabled || stopped) return null
            presentation?.retire(track, slot.current?.worker)
            slot.disabled = true
            slot.terminalCode = code
            val previous = slot.current
            slot.current = null
            Failure(track, slot.attemptedGeneration,
                slot.lastIncarnation.takeIf { it == slot.lastAcknowledgedIncarnation } ?: 0,
                previous?.retirement()) to previous?.takeUnless { it.readyWriteReserved }?.readyWrite
        }
        cancelReady(cancelled, completions)
        return failure
    }

    fun expiredAudio(now: Long, completions: MutableList<CompletableFuture<Boolean>>? = null): Failure? =
        disableTrackIf(2, "TIMEOUT", expiredAt = now, completions = completions)

    fun current(lease: Lease, sourceGeneration: Long, worker: Any? = null): Boolean =
        state(lease, sourceGeneration, worker) != null

    fun current(lease: Lease): Boolean = state(lease) != null

    /** Serialize only short in-memory owner-state updates with lane replacement. */
    fun <T : Any> withCurrent(lease: Lease, sourceGeneration: Long,
                              worker: Any? = null, update: () -> T): T? {
        val slot = slot(lease.identity.track)
        return synchronized(slot.lock) {
            if (state(lease, sourceGeneration, worker) == null) null else update()
        }
    }

    fun configuration(lease: Lease): Message? = state(lease)?.configuration?.let {
        it.copy(payload = it.payload.copyOf())
    }

    fun accepts(lease: Lease, message: Message, worker: Any): Boolean {
        Wire.validateMessage(message)
        protocolRequire(message.type == if (lease.identity.track == 1) Type.VIDEO_FRAME else Type.AUDIO_PACKET,
            "Media message is on the wrong lane")
        protocolRequire(message.session == session && message.track == lease.identity.track,
            "Media message identity mismatch")
        val slot = slot(lease.identity.track)
        return synchronized(slot.lock) {
            val current = state(lease, message.generation, worker) ?: return false
            if (current.phase != Phase.READY && current.phase != Phase.ACTIVE) return false
            if (windowsAudio(lease)) checkAudioAdmissionDeadline(slot, current)
            if (message.track == 2 && current.firstAudioPtsUs == null) {
                protocolRequire(!current.commitValidated || message.ptsUs == current.commitCutoffUs,
                    "First audio access unit does not match COMMIT")
                slot.current = current.copy(firstAudioPtsUs = message.ptsUs)
            }
            true
        }
    }

    private fun windowsAudio(lease: Lease) = windowsEstimatedAudioLed && lease.identity.track == 2

    /** Called at the encoded queue boundary, before making the packet visible to the worker. */
    fun admitWindowsAudio(lease: Lease, generation: Long, worker: Any, enqueue: () -> Unit): Boolean {
        require(windowsAudio(lease))
        val slot = slot(2)
        return synchronized(slot.lock) {
            val current = state(lease, generation, worker) ?: return false
            if (current.phase != Phase.READY && current.phase != Phase.ACTIVE) return false
            checkAudioAdmissionDeadline(slot, current)
            enqueue()
            true
        }
    }

    private fun checkAudioAdmissionDeadline(slot: Slot, current: State) {
        val now = clock()
        if ((current.phase == Phase.READY && audioDeadlineReached(slot, current, now) &&
                !settlePublishedWrite(slot, current)) ||
            slot.unresolvedAt?.let { now - it >= 10_000 } == true)
            throw PlaybackException("Windows audio lane deadline expired", "TIMEOUT")
    }

    private fun audioDeadlineReached(slot: Slot, current: State, now: Long) =
        now >= current.deadline || slot.unresolvedAt?.let { now - it >= 10_000 } == true

    private fun requireAudioDeadline(slot: Slot, current: State) {
        if (audioDeadlineReached(slot, current, clock()))
            throw PlaybackException("Windows audio lane deadline expired", "TIMEOUT")
    }

    /** Call only after real decoding and successful protection of the usable recovery picture. */
    fun decodedRecoveryKey(lease: Lease, sourceGeneration: Long, worker: Any,
                           keyPtsUs: Long, decodedPtsUs: Long, protected: Boolean): List<ProofReceipt> {
        require(lease.identity.track == 1 && keyPtsUs >= 0 && decodedPtsUs >= keyPtsUs)
        if (!protected) return emptyList()
        return proof(lease, sourceGeneration, worker) { current ->
            if (current.keyPts != null) current to emptyList() else {
                val complete = current.presentedPts?.let { it >= decodedPtsUs } == true
                current.copy(keyPts = keyPtsUs, protectedPts = decodedPtsUs,
                    completed = complete) to listOfNotNull(receipt(lease, sourceGeneration, Proof.KEY, keyPtsUs),
                    if (complete) receipt(lease, sourceGeneration, Proof.COMPLETE, keyPtsUs) else null)
            }
        }
    }

    /** Real presentation is not a substitute for the protected decoded-key proof. */
    fun presented(lease: Lease, sourceGeneration: Long, worker: Any, ptsUs: Long): List<ProofReceipt> {
        require(lease.identity.track == 1 && ptsUs >= 0)
        return proof(lease, sourceGeneration, worker) { current ->
            val complete = !current.completed && current.protectedPts?.let { ptsUs >= it } == true
            current.copy(presentedPts = maxOf(current.presentedPts ?: -1, ptsUs),
                completed = current.completed || complete) to
                if (complete) listOf(receipt(lease, sourceGeneration, Proof.COMPLETE, checkNotNull(current.keyPts)))
                else emptyList()
        }
    }

    /** Positive decoded-PCM output is lifecycle progress, not acoustic or source proof. */
    fun audiblySubmitted(lease: Lease, sourceGeneration: Long, worker: Any, ptsUs: Long): List<ProofReceipt> {
        require(lease.identity.track == 2 && ptsUs >= 0)
        return proof(lease, sourceGeneration, worker) { current ->
            if (current.completed || current.readyNonce != null &&
                (!current.commitValidated || current.firstAudioPtsUs == null)) current to emptyList()
            else {
                val marker = current.commitCutoffUs ?: ptsUs
                current.copy(completed = true, presentedPts = marker) to listOf(
                    ProofReceipt(session, 2, lease.identity.incarnation, sourceGeneration,
                        Proof.COMPLETE, marker, current.readyNonce))
            }
        }
    }

    fun audioProofWritten(message: Message): Lease? {
        val json = message.json()
        val slot = slot(2)
        return synchronized(slot.lock) {
            val current = slot.current ?: return null
            if (stopped || slot.disabled || !matchesAudioMessage(current, message, json)) return null
            val result = current.audioWrite.get()
            if (current.phase == Phase.ACTIVE && result is AudioWriteState.Settled &&
                validAudioIdentity(current, result.prepared)) {
                current.audioWrite.set(AudioWriteState.Consumed)
                return current.lease
            }
            val at = if (result is AudioWriteState.Written && validAudioWrite(current, result.prepared))
                result.at else clock()
            if (current.phase != Phase.READY || !current.completed ||
                result === AudioWriteState.Expired || at >= current.deadline ||
                slot.unresolvedAt?.let { at - it >= 10_000 } == true) return null
            current.audioWrite.set(AudioWriteState.Consumed)
            slot.current = current.copy(phase = Phase.ACTIVE)
            if (current.recoveryEpoch == slot.recoveryEpoch) slot.unresolvedAt = null
            current.lease
        }
    }

    fun prepareAudioWrite(lease: Lease, generation: Long, worker: Any, message: Message): PreparedAudioWrite? {
        val json = message.json()
        val slot = slot(2)
        return synchronized(slot.lock) {
            val current = state(lease, generation, worker) ?: return null
            if (!matchesAudioMessage(current, message, json) || current.phase != Phase.READY ||
                !current.completed || current.audioWrite.get() !== AudioWriteState.Pending) return null
            PreparedAudioWrite(lease, generation, worker, checkNotNull(current.presentedPts),
                current.readyNonce, current.audioWrite)
        }
    }

    fun audioWriteCompleted(prepared: PreparedAudioWrite, at: Long) {
        prepared.gate.compareAndSet(AudioWriteState.Pending, AudioWriteState.Written(prepared, at))
    }

    fun claimWindowsAudioWrite(prepared: PreparedAudioWrite, claim: () -> Boolean): Boolean {
        require(windowsAudio(prepared.lease))
        val slot = slot(2)
        return synchronized(slot.lock) {
            val current = state(prepared.lease, prepared.generation, prepared.worker) ?: return false
            validAudioWrite(current, prepared) &&
                prepared.gate.get() === AudioWriteState.Pending &&
                !audioDeadlineReached(slot, current, clock()) && claim()
        }
    }

    fun claimWindowsAudioReady(lease: Lease, generation: Long, worker: Any, claim: () -> Boolean): Boolean {
        require(windowsAudio(lease))
        val slot = slot(2)
        return synchronized(slot.lock) {
            val current = state(lease, generation, worker) ?: return false
            current.phase == Phase.READY && !audioDeadlineReached(slot, current, clock()) && claim()
        }
    }

    private fun matchesAudioMessage(current: State, message: Message, json: JSONObject): Boolean =
        message.type == Type.STATUS && message.session == session && message.track == 0 &&
            message.generation == 0L && message.ptsUs == -1L && message.flags == 0 &&
            json.opt("state") == StreamRecoveryProtocol.COMPLETE && json.opt("track") == 2 &&
            json.opt("readyNonce") == current.readyNonce &&
            (current.readyNonce == null || current.commitValidated) &&
            !json.has("audioOrigin") && !json.has("audioOriginEpoch") &&
            json.opt("incarnation") == current.lease.identity.incarnation &&
            json.opt("generation") == current.configuration?.generation?.toInt() &&
            json.opt("audioPtsUs") == current.presentedPts?.toString()

    private fun validAudioWrite(current: State, prepared: PreparedAudioWrite): Boolean =
        current.phase == Phase.READY && current.completed && validAudioIdentity(current, prepared)

    private fun validAudioIdentity(current: State, prepared: PreparedAudioWrite): Boolean =
        current.lease === prepared.lease && current.configuration?.generation == prepared.generation &&
            current.worker === prepared.worker && current.presentedPts == prepared.pts &&
            current.readyNonce == prepared.nonce && current.audioWrite === prepared.gate

    fun prepareVideoWrite(lease: Lease, generation: Long, worker: Any, message: Message): PreparedVideoWrite? {
        val json = message.json()
        val slot = slot(1)
        return synchronized(slot.lock) {
            val current = state(lease, generation, worker) ?: return null
            if (!matchesVideoMessage(current, message, json) || current.phase != Phase.READY ||
                !current.completed || current.videoWrite.get() !== VideoWriteState.Pending) return null
            PreparedVideoWrite(lease, generation, worker, checkNotNull(current.keyPts), current.videoWrite)
        }
    }

    fun videoWriteCompleted(prepared: PreparedVideoWrite, at: Long) {
        prepared.gate.compareAndSet(VideoWriteState.Pending, VideoWriteState.Written(prepared, at))
    }

    fun videoProofWritten(message: Message): Lease? {
        val json = message.json()
        val slot = slot(1)
        return synchronized(slot.lock) {
            val current = slot.current ?: return null
            if (stopped || slot.disabled || !matchesVideoMessage(current, message, json)) return null
            val result = current.videoWrite.get()
            if (current.phase == Phase.ACTIVE && result is VideoWriteState.Settled &&
                validVideoIdentity(current, result.prepared)) {
                current.videoWrite.set(VideoWriteState.Consumed)
                return current.lease
            }
            val at = if (result is VideoWriteState.Written && validVideoWrite(current, result.prepared))
                result.at else clock()
            if (current.phase != Phase.READY || !current.completed ||
                at >= current.deadline || slot.unresolvedAt?.let { at - it >= 10_000 } == true) return null
            current.videoWrite.set(VideoWriteState.Consumed)
            slot.current = current.copy(phase = Phase.ACTIVE)
            slot.unresolvedAt = null
            current.lease
        }
    }

    private fun matchesVideoMessage(current: State, message: Message, json: JSONObject): Boolean =
        message.type == Type.STATUS && message.session == session && message.track == 0 &&
            message.generation == 0L && message.ptsUs == -1L && message.flags == 0 &&
            json.opt("state") == StreamRecoveryProtocol.COMPLETE &&
            json.opt("track") == 1 && json.opt("incarnation") == current.lease.identity.incarnation &&
            json.opt("generation") == current.configuration?.generation?.toInt() &&
            json.opt("keyPtsUs") == current.keyPts?.toString()

    private fun validVideoWrite(current: State, prepared: PreparedVideoWrite): Boolean =
        current.phase == Phase.READY && current.completed && validVideoIdentity(current, prepared)

    private fun validVideoIdentity(current: State, prepared: PreparedVideoWrite): Boolean =
        current.lease === prepared.lease &&
            current.configuration?.generation == prepared.generation && current.worker === prepared.worker &&
            current.keyPts == prepared.keyPts && current.videoWrite === prepared.gate

    // The lane lock validates ownership; only the CAS arbitrates with the lock-free writer publication.
    private fun settlePublishedWrite(slot: Slot, current: State): Boolean {
        if (current.lease.identity.track == 1) {
            val gate = current.videoWrite
            var result = gate.get()
            if (result === VideoWriteState.Pending) {
                if (gate.compareAndSet(result, VideoWriteState.Expired)) result = VideoWriteState.Expired
                else result = gate.get()
            }
            if (result !is VideoWriteState.Written || !validVideoWrite(current, result.prepared) ||
                result.at >= current.deadline ||
                slot.unresolvedAt?.let { result.at - it >= 10_000 } == true) return false
            gate.set(VideoWriteState.Settled(result.prepared))
        } else {
            val gate = current.audioWrite
            var result = gate.get()
            if (result === AudioWriteState.Pending) {
                if (gate.compareAndSet(result, AudioWriteState.Expired)) result = AudioWriteState.Expired
                else result = gate.get()
            }
            if (result !is AudioWriteState.Written || !validAudioWrite(current, result.prepared) ||
                result.at >= current.deadline ||
                slot.unresolvedAt?.let { result.at - it >= 10_000 } == true) return false
            gate.set(AudioWriteState.Settled(result.prepared))
        }
        slot.current = current.copy(phase = Phase.ACTIVE)
        if (current.lease.identity.track == 1 || current.recoveryEpoch == slot.recoveryEpoch)
            slot.unresolvedAt = null
        return true
    }

    fun retire(lease: Lease, completions: MutableList<CompletableFuture<Boolean>>? = null): Retirement? =
        remove(lease, disable = false, completions = completions)
    fun disable(lease: Lease, completions: MutableList<CompletableFuture<Boolean>>? = null): Retirement? =
        remove(lease, disable = true, completions = completions)
    fun exhausted(track: Int): Boolean = slot(track).lastIncarnation == Int.MAX_VALUE
    fun sourceGeneration(track: Int): Long = slot(track).lastSourceGeneration

    fun expire(now: Long, completions: MutableList<CompletableFuture<Boolean>>? = null): List<Retirement> {
        val removed = slots.mapNotNull { slot ->
            synchronized(slot.lock) {
                val current = slot.current ?: return@mapNotNull null
                if (current.phase == Phase.ACTIVE || now < current.deadline ||
                    settlePublishedWrite(slot, current)) null
                else {
                    presentation?.retire(current.lease.identity.track, current.worker)
                    if (current.lease.identity.track == 2 && slot.unresolvedAt == null) slot.unresolvedAt = now
                    slot.current = null
                    current.retirement() to current.readyWrite.takeUnless { current.readyWriteReserved }
                }
            }
        }
        removed.forEach { cancelReady(it.second, completions) }
        return removed.map { it.first }
    }

    fun stop(completions: MutableList<CompletableFuture<Boolean>>? = null): List<Retirement> {
        presentation?.stop()
        stopped = true
        val removed = slots.mapNotNull { slot ->
            synchronized(slot.lock) {
                val current = slot.current ?: return@mapNotNull null
                slot.current = null
                current.retirement() to current.readyWrite.takeUnless { current.readyWriteReserved }
            }
        }
        removed.forEach { cancelReady(it.second, completions) }
        return removed.map { it.first }
    }

    private fun remove(lease: Lease, disable: Boolean,
                       completions: MutableList<CompletableFuture<Boolean>>?): Retirement? {
        val slot = slot(lease.identity.track)
        val (retirement, cancelled) = synchronized(slot.lock) {
            val current = state(lease) ?: return null
            presentation?.retire(lease.identity.track, current.worker)
            if (disable) slot.disabled = true
            if (lease.identity.track == 2 && slot.unresolvedAt == null) slot.unresolvedAt = clock()
            slot.current = null
            current.retirement() to current.readyWrite.takeUnless { current.readyWriteReserved }
        }
        cancelReady(cancelled, completions)
        return retirement
    }

    private fun cancelReady(future: CompletableFuture<Boolean>?,
                            completions: MutableList<CompletableFuture<Boolean>>?) {
        if (future == null) return
        if (completions == null) future.complete(false) else completions.add(future)
    }

    private fun proof(lease: Lease, generation: Long, worker: Any,
                      update: (State) -> Pair<State, List<ProofReceipt>>): List<ProofReceipt> {
        val slot = slot(lease.identity.track)
        return synchronized(slot.lock) {
            val current = state(lease, generation, worker) ?: return emptyList()
            if (lease.identity.track == 2 && slot.unresolvedAt?.let { clock() - it >= 10_000 } == true)
                return emptyList()
            if (current.phase != Phase.READY && current.phase != Phase.ACTIVE) return emptyList()
            val (next, receipts) = update(current)
            slot.current = next
            receipts
        }
    }

    private fun state(lease: Lease, generation: Long? = null, worker: Any? = null): State? {
        if (stopped) return null
        val slot = slot(lease.identity.track)
        val current = slot.current ?: return null
        return current.takeIf { it.lease === lease && !slot.disabled && !stopped &&
            (generation == null || it.configuration?.generation == generation) &&
            (worker == null || it.worker === worker) }
    }

    private fun receipt(lease: Lease, generation: Long, proof: Proof, pts: Long) =
        ProofReceipt(session, lease.identity.track, lease.identity.incarnation, generation, proof, pts)
    private fun State.retirement() = Retirement(lease, configuration?.generation ?: 0, worker)
    private fun slot(track: Int): Slot { require(track in 1..2); return slots[track - 1] }
    private fun deadline(now: Long, delay: Long) = if (now > Long.MAX_VALUE - delay) Long.MAX_VALUE else now + delay
    private fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") {
            JSONObject.quote(it) + ":" + canonical(value.get(it))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        null, JSONObject.NULL -> "null"
        else -> value.toString()
    }
}
