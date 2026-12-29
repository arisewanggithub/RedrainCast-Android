package dev.screencopy.sender

import android.content.Context
import dev.redrain.cast.diagnostics.*
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import org.screencopy.receiver.protocol.ProtocolException
import org.screencopy.receiver.protocol.StreamRecoveryProtocol

internal object SenderVideoTraceWriter {
    private val pending = AtomicReference<(() -> Unit)?>(null)
    val dropped = AtomicLong()
    private val worker = Thread({
        while (true) {
            val job = pending.getAndSet(null)
            if (job == null) LockSupport.park()
            else try { job() } catch (_: Exception) { dropped.incrementAndGet() }
        }
    }, "sender-diagnostic-publication").apply { isDaemon = true; start() }

    fun submit(job: () -> Unit): Boolean {
        if (!pending.compareAndSet(null, job)) {
            dropped.incrementAndGet()
            return false
        }
        LockSupport.unpark(worker)
        return true
    }
}

/** V4 media assembly; its caller must already own an accepted v4 control session. */
internal class SenderV4Tracks(
    private val session: Long,
    target: ReceiverTarget,
    token: String,
    private val budget: MediaBudget,
    withVideo: Boolean,
    withAudio: Boolean,
    private val requestKeyFrame: () -> Unit,
    timeoutMillis: Long = 10_000,
    private val onFailure: (Exception) -> Unit = { throw it },
    initialIncarnations: Map<Int, Int> = emptyMap(),
    private val onLaneExhausted: (Int) -> Unit = {},
    private val onTrackUnavailable: (String) -> Unit = { System.err.println(it) },
    private val diagnostic: ((String) -> Unit)? = null,
    private val now: () -> Long = System::nanoTime,
    private val attachAdmission: SenderV4Lane.AttachAdmission = SenderV4Lane.AttachAdmission()
) : java.io.Closeable, ScrcpyAdapter.Sink {
    private class Track(track: Int, val transport: SenderV4Lane) {
        val identity = AtomicReference<org.screencopy.receiver.protocol.LaneV4?>()
        val sourceGate = Any()
        var nativeEpoch = 0L
        var nativeFailed = false
        @Volatile var nativeUnavailable = false
        @Volatile var initializingFirstSource = false
        @Volatile var exhausted = false
        val wake = Semaphore(0)
        val deadline = Executors.newSingleThreadScheduledExecutor { action ->
            Thread(action, "sender-v4-deadline-$track").apply { isDaemon = true }
        }
        @Volatile var writer: Thread? = null
    }
    private val closed = AtomicBoolean()
    private val started = AtomicBoolean()
    private val failureReported = AtomicBoolean()
    private val availabilityLock = Any()
    private val capture = AtomicReference<ProjectionCapture?>()
    private val tracks = listOfNotNull(1.takeIf { withVideo }, 2.takeIf { withAudio }).associateWith {
        Track(it, SenderV4Lane(target, session, it, token, timeoutMillis,
            initialIncarnation = initialIncarnations[it] ?: 0, attachAdmission = attachAdmission))
    }
    private val recovery = StreamRecoverySenderV4(session, budget, now, withVideo = withVideo, withAudio = withAudio,
        retireLane = { track, incarnation, reason ->
            val state = tracks.getValue(track)
            if (reason.startsWith("AUDIO_FAILED:") || reason.startsWith("TIMEOUT:")) {
                terminalAudio(reason.substringBefore(':'), reason.substringAfter(": "))
            } else state.transport.retire(incarnation, IOException("Track retired: $reason"))
        }, diagnostic = diagnostic)

    fun start() {
        check(!closed.get() && started.compareAndSet(false, true))
        for ((track, state) in tracks) {
            state.writer = Thread({ write(track, state) }, "sender-v4-write-$track").apply { start() }
            state.transport.start(onAttached = { identity ->
                if (!closed.get() && !attachAdmission.stopped) {
                    val usable = synchronized(state.sourceGate) {
                        if (closed.get() || attachAdmission.stopped || state.nativeUnavailable && !state.initializingFirstSource ||
                            state.exhausted) false else {
                            state.identity.set(identity)
                            true
                        }
                    }
                    if (!usable) {
                        state.transport.retire(identity.incarnation, IOException("Native source unavailable"))
                        retire(track, state, identity.incarnation)
                    }
                    else {
                        recovery.attached(track, identity.incarnation)
                        state.wake.release()
                    }
                }
            }, onRetired = { incarnation, error ->
                retire(track, state, incarnation)
                if (track == 2 && error is IOException && error !is SenderV4Lane.AudioUnavailable &&
                    !closed.get()) recovery.audioFailureTriggered()
                when {
                    error is SenderV4Lane.AudioUnavailable -> terminalAudio(error.code,
                        error.message?.substringAfter(": ") ?: "Peer rejected audio", peerOrigin = true)
                    isV4ProtocolFailure(error) -> fail(error)
                    error is SenderV4Lane.Exhausted -> {
                        val allUnavailable = exhaust(state)
                        if (track == 2) capture.get()?.stopAudio()
                        onLaneExhausted(track)
                        if (allUnavailable) fail(IOException("CAPTURE_FAILED: all enabled media lanes exhausted", error))
                    }
                    error !is IOException -> fail(error)
                }
            }, canAttach = { !closed.get() && !attachAdmission.stopped &&
                (!state.nativeUnavailable || state.initializingFirstSource) && !state.exhausted })
            try { state.deadline.scheduleWithFixedDelay({
                if (!closed.get()) try {
                    checkDeadline(track)
                } catch (_: SessionCancelledException) {
                    // Orderly Stop drains the selected write under its transport deadline.
                } catch (error: Exception) {
                    state.identity.get()?.let {
                        state.transport.retire(it.incarnation, error)
                        retire(track, state, it.incarnation)
                    }
                }
            }, 500, 500, TimeUnit.MILLISECONDS) }
            catch (error: java.util.concurrent.RejectedExecutionException) {
                if (!closed.get()) throw error
            }
        }
    }

    fun stopAttachments() {
        attachAdmission.stop()
        tracks.values.forEach { it.transport.stopAttachments() }
    }

    override fun config(track: Int, generation: Int, config: JSONObject) {
        if (closed.get()) throw SessionCancelledException()
        if (tracks.getValue(track).exhausted) return
        if (tracks.getValue(track).nativeUnavailable) throw IOException("CAPTURE_FAILED: native source unavailable")
        recovery.config(track, generation, config)
    }

    override fun packet(packet: Wire.Message) {
        if (!closed.get() && !tracks.getValue(packet.track).nativeUnavailable &&
            !tracks.getValue(packet.track).exhausted) recovery.packet(packet)
    }

    fun createCapture(context: Context, owner: ProjectionOwner, fail: (Exception) -> Unit,
                      frameTrace: VideoFrameTrace? = null): ProjectionCapture {
        if (closed.get()) throw SessionCancelledException()
        val created = ProjectionCapture(context, owner, fail, frameTrace,
            trackStarting = { track, epoch -> sourceStarting(track, epoch) },
            trackStarted = { track, epoch -> sourceStarted(track, epoch) },
            trackFailed = { track, epoch, error -> sourceFailed(track, epoch, error) })
        ownCapture(created)
        return created
    }

    fun ownCapture(created: ProjectionCapture) {
        check(capture.compareAndSet(null, created)) { "Capture already owned" }
        if (closed.get()) created.cancel()
        else if (tracks[2]?.exhausted == true) created.stopAudio()
    }

    fun sourceStarting(track: Int, epoch: Long): Boolean {
        require(epoch > 0)
        val state = tracks.getValue(track)
        val identity = synchronized(state.sourceGate) {
            if (closed.get() || state.exhausted || epoch <= state.nativeEpoch) return false
            state.initializingFirstSource = state.nativeEpoch == 0L
            state.nativeEpoch = epoch
            state.nativeFailed = false
            state.nativeUnavailable = true
            if (state.initializingFirstSource) null else state.identity.get()
        }
        identity?.let {
            state.transport.retire(it.incarnation, IOException("Native source is being replaced"))
            retire(track, state, it.incarnation)
        }
        return true
    }

    fun sourceStarted(track: Int, epoch: Long): Boolean {
        val state = tracks.getValue(track)
        return synchronized(state.sourceGate) {
            if (closed.get() || state.exhausted || epoch <= 0 || epoch != state.nativeEpoch || state.nativeFailed) false
            else {
                state.nativeUnavailable = false
                state.initializingFirstSource = false
                true
            }
        }
    }

    fun sourceFailed(track: Int, epoch: Long, error: Exception): Boolean {
        val state = tracks.getValue(track)
        val identity = synchronized(state.sourceGate) {
            if (closed.get() || state.exhausted || epoch != state.nativeEpoch) return false
            state.nativeFailed = true
            state.initializingFirstSource = false
            state.nativeUnavailable = true
            state.identity.get()
        }
        identity?.let {
            state.transport.retire(it.incarnation, error)
            retire(track, state, it.incarnation)
        }
        if (track == 2) recovery.audioFailureTriggered()
        return true
    }

    override fun awaitVideoDrain() {
        if (closed.get()) throw SessionCancelledException()
        val state = tracks[1] ?: return
        state.identity.get()?.let {
            state.transport.retire(it.incarnation, IOException("Video source is being replaced"))
            retire(1, state, it.incarnation)
        }
    }

    fun ready(message: Wire.Message): Boolean {
        val state = tracks[message.track] ?: throw IOException("PROTOCOL: disabled media track")
        if (state.nativeUnavailable) return false
        val json = message.json()
        if (message.track == 2 && json.has("readyNonce"))
            org.screencopy.receiver.protocol.AudioRecoveryCommit.requireReady(json)
        if (!state.transport.ready(message)) return false
        val incarnation = Json.integer(json, "incarnation")
        val accepted = recovery.ready(message.track, incarnation, message.generation,
            if (json.has("readyNonce"))
                org.screencopy.receiver.protocol.AudioRecoveryCommit.requireNonce(json) else null)
        if (accepted && message.track == 1 && recovery.needsKeyFrame(incarnation)) requestKeyFrame()
        return accepted
    }

    fun status(message: Wire.Message): Boolean {
        if (message.type != Wire.STATUS || message.session != session)
            throw IOException("PROTOCOL: lane status does not belong to this session")
        val json = message.json()
        val track = StreamRecoveryProtocol.track(json)
        if (track !in tracks) throw IOException("PROTOCOL: disabled media track")
        val incarnation = Json.integer(json, "incarnation")
        val generation = Json.integer(json, "generation")
        if (incarnation <= 0 || generation <= 0) throw IOException("PROTOCOL: invalid lane proof identity")
        return when (Json.string(json, "state")) {
            StreamRecoveryProtocol.REQUEST -> recovery.request(track, incarnation, generation,
                StreamRecoveryProtocol.requestCause(json))
            StreamRecoveryProtocol.KEY -> {
                if (track != 1) throw IOException("PROTOCOL: audio cannot prove a video key")
                recovery.keyProved(incarnation, generation, StreamRecoveryProtocol.timestamp(json, "keyPtsUs"))
            }

            StreamRecoveryProtocol.COMPLETE -> {
                if (track == 2 && json.has("readyNonce") &&
                    (json.keys().asSequence().toSet() != setOf("state", "message", "track", "generation",
                        "incarnation", "audioPtsUs", "readyNonce") ||
                        json.opt("message") != "Independent track recovery"))
                    throw IOException("PROTOCOL: invalid compressed audio COMPLETE fields")
                val pts = StreamRecoveryProtocol.timestamp(json, if (track == 1) "keyPtsUs" else "audioPtsUs")
                if (json.has("audioOrigin") || json.has("audioOriginEpoch"))
                    throw IOException("PROTOCOL: retired audio origin fields")
                recovery.completed(track, incarnation, generation, pts,
                    if (json.has("readyNonce"))
                        org.screencopy.receiver.protocol.AudioRecoveryCommit.requireNonce(json) else null)
            }
            else -> throw IOException("PROTOCOL: unexpected lane recovery status")
        }
    }

    fun isolationKeyFrame(incarnation: Int, generation: Int) {
        val state = tracks[1] ?: return
        if (recovery.sourceGeneration(1) != generation) return
        val current = synchronized(state.sourceGate) {
            !closed.get() && !state.nativeUnavailable && state.identity.get()?.incarnation == incarnation
        }
        if (current) requestKeyFrame()
    }

    fun checkDeadline(track: Int): Boolean {
        val expired = recovery.checkDeadline(track)
        if (track == 1) tracks.getValue(track).identity.get()?.let {
            if (recovery.needsKeyFrame(it.incarnation)) requestKeyFrame()
        }
        return expired
    }

    fun unavailable(message: Wire.Message): Boolean {
        if (message.type != Wire.ERROR || message.session != session)
            throw IOException("PROTOCOL: invalid track-local audio failure")
        val failure = org.screencopy.receiver.protocol.AudioTrackFailure.parse(
            org.screencopy.receiver.protocol.Message(org.screencopy.receiver.protocol.Type.ERROR, message.session, message.track,
                message.generation.toLong(), message.pts, message.flags, message.payload))
        return terminalAudio(failure.code, failure.detail, peerOrigin = true, peer = failure)
    }

    private fun terminalAudio(code: String, detail: String, peerOrigin: Boolean = false,
                              peer: org.screencopy.receiver.protocol.AudioTrackFailure? = null): Boolean {
        val state = tracks[2] ?: throw IOException("PROTOCOL: audio failure for disabled track")
        val (result, allUnavailable) = synchronized(state.sourceGate) {
            val terminal = state.transport.terminateAudio(SenderV4Lane.AudioUnavailable(code, detail), peer)
            var all = false
            if (terminal.changed) {
                all = exhaust(state)
                state.identity.set(null)
            }
            terminal to all
        }
        if (!result.changed) return false
        recovery.stopAudio()
        state.wake.release()
        capture.get()?.stopAudio()
        onTrackUnavailable("Audio unavailable: $code: $detail")
        val identity = result.identity
        if (!peerOrigin && identity != null && !closed.get()) {
            try {
                state.deadline.execute {
                    try {
                        val error = org.screencopy.receiver.protocol.AudioTrackFailure(code, detail,
                            identity.first, identity.second).message(session)
                        budget.offer(Wire.Message(Wire.ERROR, 0, session, 0, 0, -1, error.payload))
                    } catch (failure: IOException) {
                        onTrackUnavailable("Audio unavailable: $code; terminal notification failed: ${failure.javaClass.simpleName}")
                    } catch (failure: ProtocolException) {
                        onTrackUnavailable("Audio unavailable: $code; invalid terminal notification: ${failure.message}")
                    }
                }
            } catch (failure: java.util.concurrent.RejectedExecutionException) {
                onTrackUnavailable("Audio unavailable: $code; terminal notification rejected: ${failure.javaClass.simpleName}")
            }
        }
        if (allUnavailable) fail(IOException("CAPTURE_FAILED: all enabled media lanes exhausted"))
        return true
    }

    private fun exhaust(state: Track): Boolean = synchronized(availabilityLock) {
        state.exhausted = true
        tracks.values.all { it.exhausted }
    }

    fun isActive(track: Int) = !tracks.getValue(track).nativeUnavailable &&
        !tracks.getValue(track).exhausted && recovery.isActive(track)

    fun audioCommitCurrent(message: Wire.Message): Boolean =
        !closed.get() && recovery.audioCommitCurrent(message)

    fun audioCommitWritten(message: Wire.Message): Boolean =
        audioCommitCurrent(message) && recovery.audioCommitWritten(message)

    private fun fail(error: Exception) {
        if ((!closed.get() || isV4ProtocolFailure(error)) && failureReported.compareAndSet(false, true)) {
            val classified = if (error is ProtocolException) IOException("${error.code}: ${error.message}", error) else error
            onFailure(classified)
        }
    }

    private fun retire(track: Int, state: Track, incarnation: Int) {
        val identity = state.identity.get()
        recovery.retired(track, incarnation)
        if (identity?.incarnation == incarnation) state.identity.compareAndSet(identity, null)
        state.wake.release()
    }

    private fun write(track: Int, state: Track) {
        try {
            while (!closed.get()) {
                val identity = state.identity.get()
                if (identity == null) {
                    state.wake.acquire()
                    continue
                }
                val message = budget.pollV4(track, identity.incarnation, 1000) ?: continue
                if (!budget.beginWriteV4(track, identity.incarnation, message)) continue
                try {
                    val receipt = state.transport.send(identity.incarnation, message)
                    val currentWrite = budget.markForwardedV4(receipt.track, receipt.incarnation, message)
                    if (currentWrite) recovery.written(receipt.track, receipt.incarnation, message)
                    state.transport.pendingReady()?.let { ready(it) }
                } catch (error: Exception) {
                    state.transport.retire(identity.incarnation, error)
                    retire(track, state, identity.incarnation)
                    if (isV4ProtocolFailure(error) || error !is IOException) fail(error)
                } finally {
                    budget.endWriteV4(track, identity.incarnation, message)
                }
            }
        } catch (_: SessionCancelledException) {
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        capture.get()?.cancel()
        val deadline = System.nanoTime() + 2_000_000_000L
        var failure: IOException? = null
        for ((track, state) in tracks) {
            state.deadline.shutdownNow()
            try { state.transport.close(deadline) } catch (error: IOException) {
                if (failure == null) failure = error else failure?.addSuppressed(error)
            }
            state.identity.get()?.let { retire(track, state, it.incarnation) }
            state.wake.release()
            state.writer?.interrupt()
        }
        for (state in tracks.values) state.writer?.let { writer ->
            if (writer !== Thread.currentThread()) {
                val remaining = deadline - System.nanoTime()
                if (remaining > 0) writer.join(maxOf(1, remaining / 1_000_000))
                if (writer.isAlive) {
                    val error = IOException("V4 lane writer did not stop; ownership retained")
                    if (failure == null) failure = error else failure?.addSuppressed(error)
                }
            }
        }
        failure?.let { throw it }
    }
}

internal fun setupFailure(error: Exception, setupTimedOut: Boolean): DiagnosticArmRegistry.SetupFailure {
    val cause = (error as? DiagnosticProxySetupException)?.cause as? Exception ?: error
    val remote = cause as? ReceiverReportedFailure
    val timeout = cause is java.net.SocketTimeoutException || SessionOutcome.errorCode(cause) == "TIMEOUT" ||
        (setupTimedOut && cause is java.net.SocketException)
    val code = if (remote != null) remote.code else if (timeout) "TIMEOUT" else SessionOutcome.errorCode(cause)
    val reason = when {
        remote != null -> DiagnosticArmRegistry.SetupReason.receiver_reported
        timeout -> DiagnosticArmRegistry.SetupReason.timeout
        cause is java.io.EOFException -> DiagnosticArmRegistry.SetupReason.eof
        cause is java.net.ConnectException || cause is java.net.NoRouteToHostException ||
            cause is java.net.UnknownHostException -> DiagnosticArmRegistry.SetupReason.connect
        else -> DiagnosticArmRegistry.SetupReason.setup
    }
    return DiagnosticArmRegistry.SetupFailure(DiagnosticArmRegistry.SetupCode.valueOf(code),
        if (remote != null) DiagnosticArmRegistry.SetupProvenance.receiver_control
        else DiagnosticArmRegistry.SetupProvenance.sender_local, reason)
}

internal fun finishSenderDiagnostic(
    recorder: DiagnosticRecorder, arms: DiagnosticArmRegistry, claim: DiagnosticArmRegistry.Claim?,
    session: Long, failed: Boolean, retire: () -> Unit, dispatch: (() -> Unit) -> Unit,
    failureCode: String? = null
) {
    recorder.observe("sender", session, DiagnosticKind.SESSION,
        if (failed) DiagnosticStage.FAILED else DiagnosticStage.ENDED,
        reason = if (failed) DiagnosticReason.FAILURE else DiagnosticReason.STOPPED,
        metadata = if (failed) DiagnosticTerminalFailure(IncidentEvidence.cause(failureCode ?: ""), null) else null)
    if (recorder.liveSenderCollecting(session)) TelemetryRegistry.endLiveSender(recorder, session)
    else recorder.sessionEnded("sender", session)
    if (claim != null) {
        claim.senderFinished.set(true)
        retire()
        dispatch {
            try { arms.senderEnded(claim) }
            catch (_: DiagnosticError) { /* Revocation already fenced this arm. */ }
        }
    }
}

/**
 * One consent-backed cast. Assign [projectionOwner] before running on a worker thread.
 * The service owns that projection across size switches and closes it after [finished].
 * Capture requires an explicitly advertised videoRotation capability; it never falls back
 * to a display-relative encoder raster for older receivers.
 * The public runtime uses mandatory v4 and never negotiates a v3 cast.
 */
class SenderSession internal constructor(
    private val context: Context, settings: Settings, private val receiver: ReceiverTarget,
    private val status: (String) -> Unit, private val finished: () -> Unit, private val diagnostic: (String) -> Unit,
    private val diagnosticSetupTimeoutNs: Long = 5_000_000_000L,
    private val diagnosticBeforeReadyCommit: () -> Unit = {},
    private val diagnosticAfterReadyCheck: () -> Unit = {},
    private val liveHelloGateFactory: ((ReceiverTarget, Any) -> LiveCastHelloGate?)? = null,
    private val mandatoryV4: Boolean = true,
    private val captureFactory: ((Context, ProjectionOwner, (Exception) -> Unit, VideoFrameTrace?) -> ProjectionCapture)? = null,
    private val intakeObservation: SenderIntakeObservation? = null,
    private val onConnected: (ReceiverTarget) -> Unit = {},
    private val connectionCandidates: List<ReceiverTarget> = listOf(receiver)
) : Runnable, ScrcpyAdapter.Sink {
    init {
        require(mandatoryV4) { "Only protocol V4 is supported" }
        require(connectionCandidates.isNotEmpty() && connectionCandidates.size <= 16) {
            "Receiver connection candidates are unavailable or exceed the supported limit."
        }
    }
    constructor(context: Context, settings: Settings, receiver: ReceiverTarget,
                status: (String) -> Unit, finished: () -> Unit,
                onConnected: (ReceiverTarget) -> Unit = {},
                connectionCandidates: List<ReceiverTarget> = listOf(receiver)) :
        this(context, settings, receiver, status, finished, {
            android.util.Log.i("ScreenCopySender", it)
            try { SenderFailureStore.enqueue(context, it) }
            catch (e: Exception) { android.util.Log.w("ScreenCopySender", "diagnostic_store=${e.javaClass.simpleName}") }
        }, mandatoryV4 = true, onConnected = onConnected, connectionCandidates = connectionCandidates)
    private var settings = Settings.from(settings.saved(), validate = false)
    private val requestedStatistics = settings.showPlaybackStatistics
    private var statisticsUnavailable = false
    private val primaryTrack get() = if (settings.video) 1 else 2
    private fun streamingStatus(value: String) = status(if (statisticsUnavailable)
        "$value - Playback statistics unavailable on this receiver" else value)
    private fun recoveryStateChanged(line: String) {
        if (line.startsWith("event=STREAM_RECOVERY_BEGIN")) {
            synchronized(streamingPublication) {
                if (recovery?.isStreaming() != true) {
                    playing = false
                    // Completion may have skipped publication while playing was still true.
                    // Once cleared, later completion publishers must enter this monitor.
                    if (recovery?.isStreaming() == true) publishStreaming()
                    else if (!stopping && !closing && outcome.failure == null) status("Recovering stream")
                }
            }
        }
        if (line.startsWith("event=STREAM_RECOVERY_COMPLETE") && recovery?.isStreaming() == true)
            publishStreaming()
    }
    private val session = (SecureRandom().nextLong() and Long.MAX_VALUE) or 1
    private val mux = MediaBudget(settings.video, settings.audio)
    private val outcome = SessionOutcome()
    private val outcomePublication = Any()
    private val streamingPublication = Any()
    private val trace = SessionStopTrace(diagnostic)
    private var frameTrace: VideoFrameTrace? = null
    private val videoTraceQueued = AtomicBoolean()
    private val videoTraceForce = AtomicBoolean()
    private val terminalQueued = AtomicBoolean()
    @Volatile private var stopDrainMedia = false
    private val threads = mutableListOf<Thread>()
    private val terminalSent = CountDownLatch(1)
    private val sessionStopped = CountDownLatch(1)
    private val receiverReleased = CountDownLatch(1)
    private val receiverTerminal = AtomicBoolean()
    private val sizeSwitch = SizeSwitchAuthorization()
    private val captureCleanup = Any()
    private val captureAbortStarted = AtomicBoolean()
    @Volatile private var linkClosed = false
    @Volatile private var startupTransportAborted = false
    @Volatile private var playing = false
    @Volatile private var established = false
    @Volatile private var cleanupComplete = false
    @Volatile private var cleanupSucceeded = true
    val cleanSizeSwitch get() = cleanupComplete &&
        sizeSwitch.permitsRestart(cleanupSucceeded && outcome.failure == null)
    private val timer = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var link: ReceiverLink? = null
    private var liveProductionGateFactory: ((ReceiverTarget, Any, LiveCastSocketOwner) -> LiveCastHelloGate?)? = null
    private var liveSessions: LiveSenderSessions? = null
    private var livePolicyGeneration: (() -> Long)? = null
    private var liveProbeOptIn: (() -> Boolean)? = null
    private var livePermitted: (() -> Boolean)? = null
    @Volatile private var liveCancellation: AtomicBoolean? = null
    @Volatile private var liveStartupChecks = false
    @Volatile private var liveRunStarted = false
    @Volatile private var backend: ProjectionCapture? = null
    @Volatile private var recovery: StreamRecoverySender? = null
    @Volatile private var v4Tracks: SenderV4Tracks? = null
    private val v4AttachAdmission = SenderV4Lane.AttachAdmission()
    @Volatile private var telemetryNegotiated = false
    @Volatile private var telemetry: SenderTelemetrySession? = null
    @Volatile private var liveTailNegotiated = false
    @Volatile private var diagnosticTail: SenderDiagnosticTail? = null
    @Volatile private var proxyClaim: DiagnosticArmRegistry.Claim? = null
    @Volatile private var proxyClient: DiagnosticProxyClient? = null
    @Volatile private var proxyEstablished = false
    @Volatile var projectionOwner: ProjectionOwner? = null
        set(value) {
            if (liveCancellation == null) {
                field = value
                return
            }
            val replaced = synchronized(outcomePublication) {
                val changed = liveRunStarted && field !== value
                field = value
                if (changed) liveCancellation?.set(true)
                changed
            }
            if (replaced) liveSessions?.retireOwner(this)
        }
    private val stopping get() = outcome.stopping
    @Volatile private var requestSent = false
    @Volatile private var acceptedSession = false
    val receiverOptionalFeatures: Set<String>
        get() = if (acceptedSession && !stopping && !closing && !linkClosed)
            link?.sessionOptionalFeatures ?: emptySet() else emptySet()
    private var receiverReaderStarted = false
    @Volatile private var remoteStop = false
    @Volatile private var closing = false
    @Volatile private var mediaRetiring = false
    @Volatile private var terminalWriting = false
    @Volatile private var lastIncoming = 0L
    @Volatile private var writeStarted = 0L
    @Volatile private var phaseDeadline = 0L
    @Volatile private var terminalWrittenAt: Long? = null
    @Volatile private var fatalTeardown = false

    @Synchronized internal fun configureLive(
        sessions: LiveSenderSessions,
        gateFactory: (ReceiverTarget, Any, LiveCastSocketOwner) -> LiveCastHelloGate?,
        policyGeneration: () -> Long,
        probeOptIn: () -> Boolean = { false },
        permitted: () -> Boolean = { false }
    ) {
        if (!LiveSummaryFeature.available) return
        check(!liveRunStarted && link == null && liveHelloGateFactory == null && liveSessions == null)
        liveSessions = sessions
        liveProductionGateFactory = gateFactory
        livePolicyGeneration = policyGeneration
        liveProbeOptIn = probeOptIn
        livePermitted = permitted
        liveCancellation = AtomicBoolean()
    }

    private fun phase(value: String, stage: SessionStopTrace.Phase) {
        trace.phase(stage)
        check(); status(value); phaseDeadline = now() + 10_000_000_000L
    }
    private fun check() {
        if (closing) throw SessionCancelledException()
        outcome.checkRunning()
        if (liveStartupChecks && liveCancellation?.get() == true) throw SessionCancelledException()
    }
    @Synchronized fun stop() {
        sizeSwitch.cancel()
        requestStop()
    }
    @Synchronized fun stopForSizeSwitch(): Boolean {
        if (stopping || closing || !sizeSwitch.request(settings.videoCodec, playing && acceptedSession, outcome.failure != null))
            return false
        requestStop()
        return true
    }
    @Synchronized private fun requestStop() {
        val committed = synchronized(streamingPublication) {
            synchronized(outcomePublication) {
                outcome.requestStop {
                    v4AttachAdmission.stop()
                    v4Tracks?.stopAttachments()
                    stopDrainMedia = orderlyTeardown
                    proxyClaim?.commitTerminal(now())
                }
            }.also { if (it) status("Stopping") }
        }
        if (!committed) return
        backend?.cancel()
        sessionStopped.countDown()
        liveCancellation?.set(true)
        liveSessions?.retireOwner(this)
        if (!proxyEstablished) {
            val client = proxyClient
            if (client != null) try { timer.execute { client.cancel("startup_cancelled") } }
            catch (_: java.util.concurrent.RejectedExecutionException) { }
        }
        trace.mark(SessionStopTrace.Stage.REQUESTED)
        queueTerminal()
        val orderlyRemoteStop = remoteStop && acceptedSession && link?.streamRecovery == true && link?.mediaAttached == true
        if (!established) startCaptureAbort {
            trace.mark(SessionStopTrace.Stage.STARTUP_CANCEL)
            if (!established && !orderlyRemoteStop) {
                if (requestSent) try { terminalSent.await(500, TimeUnit.MILLISECONDS) }
                catch (e: InterruptedException) { Thread.currentThread().interrupt(); fail(e, SessionOutcome.Origin.CLEANUP) }
                startupTransportAborted = true
                closeLink()
            }
        }
    }
    private fun fail(error: Exception, origin: SessionOutcome.Origin) {
        if (origin == SessionOutcome.Origin.CLEANUP) cleanupSucceeded = false
        val atFailure = trace.currentPhase()
        val classified = if (origin == SessionOutcome.Origin.CAPTURE && error !is SenderProtocolException &&
            SessionOutcome.errorCode(error) == "PROTOCOL") SenderProtocolException(CaptureProtocolFailure.unknown(error), error) else error
        val retained = synchronized(outcomePublication) {
            outcome.record(classified, origin, closing, commit = {
                if (origin != SessionOutcome.Origin.RECEIVER_READ)
                    proxyClaim?.commitTerminal(now())
            }).also { accepted ->
                if (accepted) {
                    TelemetryRegistry.event("sender", session, DiagnosticKind.SESSION.ordinal + 1,
                        DiagnosticStage.FAILED.ordinal, (classified as? RecoveryDeadlineException)?.track ?: 0,
                        (classified as? RecoveryDeadlineException)?.generation ?: 0,
                        IncidentEvidence.cause(SessionOutcome.errorCode(classified)),
                        listOf(atFailure.ordinal.toLong(), origin.ordinal.toLong()), failure = true)
                    TelemetryRegistry.state("sender", session, 60, DiagnosticKind.SESSION.ordinal + 1,
                        DiagnosticStage.SETTLED.ordinal, (classified as? RecoveryDeadlineException)?.track ?: 0,
                        (classified as? RecoveryDeadlineException)?.generation ?: 0,
                        IncidentEvidence.cause(SessionOutcome.errorCode(classified)),
                        listOf(atFailure.ordinal.toLong(), origin.ordinal.toLong()))
                }
            }
        }
        if (retained) {
            backend?.cancel()
            sessionStopped.countDown()
            liveCancellation?.set(true)
            liveSessions?.retireOwner(this)
            sizeSwitch.cancel()
        }
        if (origin == SessionOutcome.Origin.CLEANUP) TelemetryRegistry.state("sender", session, 63,
            DiagnosticKind.SESSION.ordinal + 1, DiagnosticStage.FAILED.ordinal, 0, 0,
            IncidentEvidence.cause(SessionOutcome.errorCode(classified)),
            listOf(atFailure.ordinal.toLong(), origin.ordinal.toLong()))
        if (retained) trace.firstFailure(classified, atFailure, origin, session, settings,
            lastReceiveAgeMs = lastIncoming.takeIf { it > 0 }?.let { ((now() - it) / 1_000_000).coerceAtLeast(0) },
            writeElapsedMs = writeStarted.takeIf { it > 0 }?.let { ((now() - it) / 1_000_000).coerceAtLeast(0) })
        trace.cause(origin, classified, retained, atFailure)
        if (retained && classified is SenderCongestionException) trace.congestion(classified.snapshot, atFailure)
        if (retained && classified is CaptureStreamEof) trace.startup(classified, atFailure,
            captureFormat(settings.videoCodec), captureFormat(settings.audioCodec), settings.audio, settings)
        if (retained && classified is VideoGeometryException) trace.geometry(classified, captureFormat(settings.videoCodec), atFailure)
        if (retained && classified is SenderProtocolException) {
            val evidence = classified.evidence
            val codec = when (evidence.track) {
                CaptureTrack.VIDEO -> settings.videoCodec
                CaptureTrack.AUDIO -> settings.audioCodec
                else -> ""
            }
            val format = when (codec) {
                "h264" -> CaptureFormat.H264; "h265" -> CaptureFormat.H265; "av1" -> CaptureFormat.AV1
                "opus" -> CaptureFormat.OPUS; "aac" -> CaptureFormat.AAC; "raw" -> CaptureFormat.PCM
                else -> CaptureFormat.UNKNOWN
            }
            trace.captureProtocol(evidence, format, atFailure, origin)
        }
    }
    fun captureFailed(error: Exception) = fail(error, SessionOutcome.Origin.CAPTURE)
    internal fun recordMediaFailure(error: Exception, origin: SessionOutcome.Origin) {
        if (origin == SessionOutcome.Origin.RECEIVER_READ && error is java.io.EOFException &&
            terminalWriting && link?.streamRecovery == true) {
            try {
                if (!terminalSent.await(22, TimeUnit.SECONDS)) {
                    fail(IOException("TIMEOUT: terminal write did not finish after media EOF", error), origin)
                    closeLink()
                    return
                }
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                fail(IOException("Media EOF classification interrupted", interrupted), origin)
                closeLink()
                return
            }
        }
        if ((stopping || closing) && !linkClosed && !mediaRetiring && orderlyTeardown &&
            error is IOException) {
            fail(IOException("${if (error is java.net.SocketTimeoutException) "TIMEOUT" else "PROTOCOL"}: " +
                "media transport failed during orderly Stop", error), origin)
            closeLink()
            return
        }
        val transport = error is java.io.EOFException || error is java.net.SocketException ||
            error is java.io.InterruptedIOException
        fail(if (transport && error is IOException) MediaConnectionFailure(error) else error, origin)
    }
    fun validateSizeSwitch(requested: Settings): Settings {
        check()
        val capture = backend ?: throw IOException("CAPTURE_FAILED: receiver capture mode is not negotiated")
        val resolved = capture.validate(requested)
        check()
        return resolved
    }
    internal fun terminalMessage(): Wire.Message = outcome.terminal(session, remoteStop)
    private fun queueTerminal() {
        if (requestSent && terminalQueued.compareAndSet(false, true)) {
            mux.finish(terminalMessage(), drainStartedMedia = stopDrainMedia || orderlyTeardown)
            trace.mark(SessionStopTrace.Stage.TERMINAL_QUEUED)
        }
    }

    override fun run() {
        intakeObservation?.startProducer()
        var returned = false
        try {
            runSession()
            returned = true
        } catch (error: Throwable) {
            intakeObservation?.fail()
            throw error
        } finally {
            intakeObservation?.endProducer(returned, cleanupComplete && cleanupSucceeded && outcome.failure == null)
        }
    }

    private fun runSession() {
        if (LiveSummaryFeature.available) synchronized(this) { liveRunStarted = true }
        mux.diagnosticSession = session
        var setupStage = "hello"
        val setupTimedOut = AtomicBoolean()
        try {
            TelemetryRegistry.fenceForNewSender()
            val armed = DiagnosticAccess.arms.claim(session)
            proxyClaim = armed
            if (armed == null) RemoteDiagnostics.recorder.sessionStarted("sender", session)
            trace.sessionStarted(session)
            if (dev.redrain.cast.BuildConfig.DEBUG &&
                android.util.Log.isLoggable("RedrainVideoTrace", android.util.Log.DEBUG)) {
                val longWindow = android.util.Log.isLoggable("RedrainVideoTraceLong", android.util.Log.DEBUG)
                val durationNs = if (longWindow) VideoFrameTrace.LONG_DURATION_NS else 30_000_000_000L
                val capacity = if (longWindow) VideoFrameTrace.LONG_CAPACITY else 16_384
                frameTrace = VideoFrameTrace(true, session, capacity = capacity, durationNs = durationNs)
                diagnostic("event=VIDEO_FRAME_TRACE_ENABLED session=$session duration_ms=${durationNs / 1_000_000} capacity=$capacity")
            }
            settings.validate()
            startWatchdog()
            phase("Checking screen-sharing permission", SessionStopTrace.Phase.ACCESS)
            val owner = projectionOwner ?: throw IOException("CAPTURE_FAILED: screen-sharing consent is required")
            phase("ConnectingReceiver", SessionStopTrace.Phase.CONNECTING)
            val liveHelloGate = if (!LiveSummaryFeature.available) null else {
                val factory = liveProductionGateFactory
                if (factory == null) liveHelloGateFactory?.invoke(receiver, this)
                else factory(receiver, this, object : LiveCastSocketOwner {
                    override fun construction(): LiveCastConstructionState =
                        synchronized(outcomePublication) {
                            val cancellation = checkNotNull(liveCancellation)
                            val ownerViable = !closing && !stopping && outcome.failure == null &&
                                projectionOwner === owner
                            if (!ownerViable) cancellation.set(true)
                            LiveCastConstructionState(this@SenderSession, session,
                                checkNotNull(livePolicyGeneration).invoke(),
                                if (cancellation.get()) 1L else 0L,
                                ownerViable && !cancellation.get() && (armed == null || armed.valid.get()),
                                if (armed != null) minOf(phaseDeadline, armed.expiresNs) else phaseDeadline,
                                checkNotNull(liveProbeOptIn).invoke(), checkNotNull(livePermitted).invoke())
                        }
                    override fun current(connection: Socket): LiveCastSocketState? =
                        synchronized(outcomePublication) {
                            val current = link ?: return@synchronized null
                            if (current.liveControlSocket !== connection) return@synchronized null
                            val cancellation = checkNotNull(liveCancellation)
                            val ownerViable = !closing && !stopping && outcome.failure == null &&
                                projectionOwner === owner
                            if (!ownerViable) cancellation.set(true)
                            val admitted = current.liveAdmittedCast()?.session
                            val deadline = if (admitted != null) null else
                                if (armed != null) minOf(phaseDeadline, armed.expiresNs) else phaseDeadline
                            LiveCastSocketState(connection, this@SenderSession, session,
                                checkNotNull(livePolicyGeneration).invoke(),
                                if (cancellation.get()) 1L else 0L,
                                ownerViable && !cancellation.get() && !connection.isClosed && connection.isConnected &&
                                    (admitted != null || armed == null || armed.valid.get()),
                                current.liveNoHelloBytes, deadline, admitted)
                        }
                })
            }
            liveStartupChecks = liveHelloGate != null
            val beforeHello = {
                check()
                if (projectionOwner !== owner) throw SessionCancelledException()
                if (now() >= phaseDeadline)
                    throw java.net.SocketTimeoutException("TIMEOUT: sender setup exceeded its deadline")
                if (armed != null && (!armed.valid.get() || now() >= armed.expiresNs))
                    throw java.net.SocketTimeoutException("TIMEOUT: diagnostic arm expired")
            }
            val connected = if (mandatoryV4)
                ReceiverLink.v4Control(receiver, settings.video, liveHelloGate, liveSessions != null, beforeHello,
                    startupStopped = { stopping })
            else if (liveHelloGate == null && liveSessions == null)
                ReceiverLink(receiver, settings.video, null, checkCastBeforeHelloWrite = {},
                    startupStopped = { stopping })
            else ReceiverLink(receiver, settings.video, liveHelloGate,
                recordLiveAdmission = liveSessions != null, checkCastBeforeHelloWrite = beforeHello,
                startupStopped = { stopping })
            connected.setConnectionCandidates(connectionCandidates)
            connected.watchCandidateNetworks(context)
            connected.diagnosticPrearm = RemoteDiagnostics.recorder.senderPrearm(session)
            link = connected
            if (armed != null) timer.scheduleWithFixedDelay({
                if (!armed.valid.get()) {
                    proxyClient?.cancel("capture_ended")
                    if (!armed.bootstrapAccepted.get()) connected.close()
                }
            }, 0, 100, TimeUnit.MILLISECONDS)
            check()
            if (armed == null) connected.connect()
            else connected.connectArmed(10_000, armed) { DiagnosticAccess.arms.remainingMs(armed) }
            check()
            onConnected(connected.connectedTarget.copy(host = connected.connectedHost))
            lastIncoming = now()
            trace.phase(SessionStopTrace.Phase.CAPABILITIES)
            connected.requireVideoClock(settings)
            if (mandatoryV4 && !connected.streamRecovery)
                throw IOException("UNSUPPORTED_CONFIG: v4 requires per-track stream recovery")
            connected.requireQueueLimits(settings)
            if (settings.video) {
                connected.requireVideoRotation()
                connected.requireFpsSupport(settings.maxFps)
            }
            if (connected.streamRecovery && !mandatoryV4)
                recovery = StreamRecoverySender(session, mux, diagnostic = diagnostic,
                    stateChanged = ::recoveryStateChanged,
                    withAudio = settings.audio, withVideo = settings.video, trackLocalStartup = connected.videoClock)
            diagnostic("event=STREAM_RECOVERY_NEGOTIATED enabled=${connected.streamRecovery}")
            val capture = (captureFactory?.invoke(context, owner, ::captureFailed, frameTrace)
                ?: ProjectionCapture(context, owner, ::captureFailed, frameTrace,
                    trackStarting = if (mandatoryV4) ({ track, epoch ->
                        checkNotNull(v4Tracks).sourceStarting(track, epoch)
                        if (track == primaryTrack) playing = false
                    }) else null,
                    trackStarted = if (mandatoryV4) ({ track, epoch ->
                        checkNotNull(v4Tracks).sourceStarted(track, epoch)
                    }) else null,
                    trackFailed = if (mandatoryV4) ({ track, epoch, error ->
                        if (checkNotNull(v4Tracks).sourceFailed(track, epoch, error) && track == primaryTrack)
                            playing = false
                    }) else null)).also { backend = it }
            settings = capture.validate(settings)
            if (settings.audio && settings.audioCodec == "raw")
                status(context.getString(dev.redrain.cast.R.string.rc_raw_hint))
            diagnostic("event=VIDEO_ROTATION_NEGOTIATED fixed_natural=${connected.videoRotation}")
            phase("Negotiating", SessionStopTrace.Phase.NEGOTIATING)
            val options = connected.receiverOptions.select(requestedStatistics)
            statisticsUnavailable = requestedStatistics && !options.playbackStats
            if (statisticsUnavailable)
                diagnostic("event=RECEIVER_OPTION_UNAVAILABLE option=playbackStats nonfatal=true")
            val request = settings.request()
            connected.selectReceiverOptions(request, settings, options.playbackStats)
            val estimatedAudioLed = connected.selectVideoClock(request, settings)
            connected.selectSessionTelemetry(request)
            if (armed != null) connected.selectDiagnosticProxy(request, armed)
            val proxyDeadline = if (armed != null) minOf(now() + diagnosticSetupTimeoutNs, phaseDeadline, armed.expiresNs) else 0
            setupStage = "request"
            val setupTimeout = if (armed != null) timer.schedule({
                val expired = synchronized(outcomePublication) {
                    if (armed.bootstrapAccepted.get()) false else {
                        setupTimedOut.set(true)
                        true
                    }
                }
                if (expired) {
                    proxyClient?.cancel("setup_timeout")
                    connected.close()
                }
            }, (proxyDeadline - now()).coerceAtLeast(0), TimeUnit.NANOSECONDS) else null
            connected.send(Wire.control(Wire.SESSION_REQUEST, session, request))
            worker("receiver-control-write") { writeLoop(0) }
            requestSent = true
            if (stopping) queueTerminal()
            val accepted = connected.receive()
            lastIncoming = now()
            if (accepted.session != session) throw IOException("PROTOCOL: negotiation session mismatch")
            if (accepted.type == Wire.REJECT || accepted.type == Wire.ERROR)
                throw ReceiverReportedFailure(Json.string(accepted.json(), "code"), Json.string(accepted.json(), "message"))
            val acceptedJson = org.screencopy.receiver.protocol.StrictJson.decode(accepted.payload)
            telemetryNegotiated = connected.acceptedSessionTelemetry(acceptedJson)
            liveTailNegotiated = connected.liveDiagnosticTail &&
                acceptedJson.opt("liveDiagnosticTail") is Int && acceptedJson.optInt("liveDiagnosticTail") == 1
            val requestedPrearm = connected.requestedDiagnosticPrearm
            val armResult = acceptedJson.optJSONObject("liveDiagnosticArm")
            val receiverStartCoverage = when {
                connected.diagnosticPrearm == null -> "late"
                requestedPrearm != null && armResult?.optString("id") == requestedPrearm.id &&
                    armResult.optString("state") == "armed" -> "prearmed"
                else -> "unavailable"
            }
            try {
                telemetry = SenderTelemetrySession(telemetryNegotiated, IncidentStore(context),
                    java.util.UUID.randomUUID().toString().replace("-", ""),
                    { error -> android.util.Log.w("SessionTelemetry", "telemetry_failed=${error.javaClass.simpleName}") })
                val liveSend: ((JSONObject) -> Unit)? =
                    if (connected.liveDiagnostics && acceptedJson.opt("liveDiagnostics") is Int &&
                        acceptedJson.optInt("liveDiagnostics") == 1) { frame ->
                        if (!stopping && !closing && acceptedSession)
                            mux.offer(Wire.control(Wire.STATUS, session, frame))
                        else diagnosticTail?.send(frame)
                    } else null
                telemetry?.configureLiveDiagnostics(
                    liveSend,
                    LiveTrackApplicability(if (settings.video) "enabled" else "disabled",
                        if (settings.audio) "enabled" else "disabled"),
                    startCoverage = receiverStartCoverage,
                    optionalFeatures = { receiverOptionalFeatures },
                    queues = mux::liveQueueSource)
                connected.diagnosticPrearm?.let { telemetry?.bindLivePrearm(it) }
                telemetry?.let { TelemetryRegistry.beginSender(session, it) }
                TelemetryRegistry.sessionConfiguration("sender", session, settings.videoCodec.takeIf { settings.video },
                    settings.audioCodec.takeIf { settings.audio }, settings.maxFps.takeIf { settings.video } ?: -1,
                    settings.videoBitrate.takeIf { settings.video } ?: -1,
                    settings.audioBitrate.takeIf { settings.audio && settings.audioCodec != "raw" })
            } catch (e: Exception) {
                intakeObservation?.fail()
                android.util.Log.w("SessionTelemetry", "telemetry_start_failed=${e.javaClass.simpleName}")
            }
            check()
            acceptedSession = true
            intakeObservation?.bind(connected.liveControlSocket, telemetry, telemetryNegotiated, session,
                accepted.type == Wire.SESSION_ACCEPT)
            try {
                telemetry?.primeLivePrearm()
            } catch (_: Exception) {
                android.util.Log.w("RemoteDiagnostics", "live_prearm_bridge_unavailable")
            }
            connected.requestedDiagnosticPrearm?.takeIf { receiverStartCoverage == "prearmed" }?.let { prearm ->
                try {
                    prearm.onCancel {
                        telemetry?.fenceLiveTail()
                        val scheduled = dev.redrain.cast.diagnostics.LiveSenderPrearm.dispatchCancellation {
                            if (!stopping && !closing && acceptedSession)
                                mux.offer(Wire.control(Wire.STATUS, session, JSONObject()
                                    .put("state", "live-diagnostic-cancel-arm")
                                    .put("message", "metadata").put("id", prearm.id)))
                        }
                        if (!scheduled)
                            android.util.Log.w("RemoteDiagnostics", "live_prearm_cancellation_queue_full")
                    }
                } catch (_: Exception) {
                    android.util.Log.w("RemoteDiagnostics", "live_prearm_cancellation_unavailable")
                }
            }
            if (armed != null) {
                startReceiverReader()
                setupStage = "lane"
                val selection = connected.acceptedDiagnosticProxy(acceptedJson, armed)
                check()
                val client = DiagnosticProxyClient(connected.connectedTarget, DiagnosticAccess.arms, armed, timer,
                    beforeReadyCommit = diagnosticBeforeReadyCommit, startupStopped = { outcome.stopping },
                    v4Control = connected.usesV4)
                proxyClient = client
                check()
                client.start(selection, proxyDeadline, commitReady = { commit ->
                    synchronized(outcomePublication) {
                        if (setupTimedOut.get()) throw java.net.SocketTimeoutException("TIMEOUT: diagnostic setup expired")
                        check()
                        diagnosticAfterReadyCheck()
                        commit()
                        DiagnosticAccess.arms.beginMedia(armed)
                        proxyEstablished = true
                    }
                }) { DiagnosticAccess.arms.remainingMs(armed) }
                check()
                setupTimeout?.cancel(false)
                check()
            }
            attachReceiver(connected, accepted)
            check()
            liveSessions?.let { registry ->
                val admitted = connected.liveAdmittedCast()
                val address = admitted?.connection?.inetAddress as? Inet4Address
                if (admitted == null || address == null) {
                    diagnostic("event=LIVE_SUMMARY_ADMISSION_UNAVAILABLE code=STATE_UNAVAILABLE nonfatal=true")
                } else try {
                    registry.registerAdmitted(this, admitted.connection, admitted.session, admitted.mediaOwnerToken,
                        address, connected.liveRemoteCapability,
                        LiveSenderSessions.TrackEvidence.validated(settings.video, settings.audio, admitted.acceptedTracks),
                        mux::liveQueueSource) {
                            !closing && !stopping && outcome.failure == null && projectionOwner === owner &&
                                link === connected && connected.liveAdmittedCast() === admitted
                        }
                } catch (error: DiagnosticError) {
                    diagnostic("event=LIVE_SUMMARY_ADMISSION_UNAVAILABLE code=${error.code} nonfatal=true")
                }
            }
            if (!mandatoryV4) for (track in 1..2) {
                worker("receiver-media-write-$track") { writeLoop(track) }
                worker("receiver-media-read-$track") {
                    try { connected.watchMedia(track) }
                    catch (e: Exception) { recordMediaFailure(e, SessionOutcome.Origin.RECEIVER_READ) }
                }
            }
            phase("StartingCapture", SessionStopTrace.Phase.CAPTURE_START)
            if (mandatoryV4) {
                phaseDeadline = 0
                checkNotNull(v4Tracks).start()
            }
            if (estimatedAudioLed) capture.start(settings, session, this, estimatedAudioLed = true)
            else capture.start(settings, session, this)
            while (!stopping && outcome.failure == null) {
                sessionStopped.await()
            }
        } catch (e: Exception) {
            synchronized(outcomePublication) {
                fail(e, SessionOutcome.Origin.STARTUP)
                proxyClaim?.let { claim ->
                    if (!proxyEstablished) {
                        val stage = (e as? DiagnosticProxySetupException)?.stage
                            ?: if (e.message?.contains("UNSUPPORTED_CONFIG") == true) "unsupported" else setupStage
                        val failure = outcome.failure
                        if (failure != null) RemoteDiagnostics.recorder.observe("sender", session,
                            DiagnosticKind.SESSION, DiagnosticStage.FAILED, reason = DiagnosticReason.FAILURE)
                        try {
                            DiagnosticAccess.arms.setupFailed(claim, stage,
                                failure?.let { setupFailure(it, setupTimedOut.get() && it === e) })
                        } catch (_: DiagnosticError) { /* Revocation already fenced this arm. */ }
                    }
                }
            }
            if (e is InterruptedException) Thread.currentThread().interrupt()
        } finally {
            retireTransport()
            timer.shutdownNow()
            threads.forEach(Thread::interrupt)
            for (thread in threads) if (thread != Thread.currentThread()) {
                try {
                    thread.join(1000)
                    if (thread.isAlive) fail(IOException("Session reader did not stop"), SessionOutcome.Origin.CLEANUP)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    fail(IOException("Session reader cleanup interrupted", e), SessionOutcome.Origin.CLEANUP)
                }
            }
            trace.mark(SessionStopTrace.Stage.READERS_JOINED)
            dumpVideoTrace(force = true)
            status(outcome.failure?.let { "Error: ${SessionOutcome.safeMessage(it)}" } ?: "Idle")
            trace.mark(SessionStopTrace.Stage.FINISHED)
            cleanupComplete = true
            finishSenderDiagnostic(RemoteDiagnostics.recorder, DiagnosticAccess.arms, proxyClaim, session,
                outcome.failure != null, { proxyClient?.retire() }, DiagnosticAccess::dispatch,
                outcome.failure?.let { SessionOutcome.errorCode(it) })
            TelemetryRegistry.end("sender", telemetry)
            if (telemetry?.finish(cleanupSucceeded) == false) intakeObservation?.fail()
            finished()
        }
    }

    internal fun attachReceiver(connected: ReceiverLink, accepted: Wire.Message) {
        if (connected.usesV4) {
            val tracks = connected.prepareV4Media(session, accepted, settings, mux,
                onFailure = { fail(it, SessionOutcome.Origin.RECEIVER_WRITE) },
                onTrackUnavailable = { message ->
                    diagnostic(message)
                    if (!stopping && !closing) status(message)
                }, diagnostic = diagnostic, attachAdmission = v4AttachAdmission) {
                if (!stopping && !closing) backend?.requestKeyFrame()
            }
            v4Tracks = tracks
            if (v4AttachAdmission.stopped) tracks.stopAttachments()
            tracks.ownCapture(checkNotNull(backend))
            startReceiverReader()
            return
        }
        connected.attachTracks(session, accepted, settings.video, settings.audio,
            onFailure = { fail(it, SessionOutcome.Origin.STARTUP) },
            onValidated = { startReceiverReader() })
    }

    private fun startReceiverReader() = synchronized(this) {
        if (!closing && !receiverReaderStarted) {
            worker("receiver-read", ::readLoop)
            receiverReaderStarted = true
        }
    }

    internal fun retireTransport() {
        liveCancellation?.set(true)
        liveSessions?.retireOwner(this)
        trace.phase(SessionStopTrace.Phase.CLEANUP)
        val orderly = orderlyTeardown
        val fatal = negotiatedFatalCleanup && terminalMessage().type == Wire.ERROR
        val timeoutNanos = when {
            orderly -> 22_000_000_000L
            fatal -> TelemetryTerminalBudget.CONTROL_FRAME_NS
            else -> 2_000_000_000L
        }
        synchronized(this) {
            fatalTeardown = fatal
            phaseDeadline = if (orderly && !remoteStop && terminalWrittenAt != null)
                checkNotNull(terminalWrittenAt) + 2_000_000_000L else now() + timeoutNanos
            proxyClaim?.capTerminalDeadline(phaseDeadline)
            closing = true
        }
        status("Stopping")
        trace.mark(SessionStopTrace.Stage.CLOSING)
        queueTerminal()
        closeCapture()
        try {
            if (requestSent) {
                val delivered = terminalSent.await(
                    if (orderly || fatal) (retirementDeadline() - now()).coerceAtLeast(0) else minOf(500_000_000L,
                        (phaseDeadline - now()).coerceAtLeast(0)), TimeUnit.NANOSECONDS)
                if ((orderly || fatal) && !delivered)
                    fail(IOException(if (fatal) "TIMEOUT: fatal terminal frame did not finish within 10 seconds"
                        else "TIMEOUT: orderly terminal frame did not finish within 22 seconds"),
                        SessionOutcome.Origin.CLEANUP)
            }
            if (orderly && !remoteStop) terminalWrittenAt?.let { phaseDeadline = it + 2_000_000_000L }
            mediaRetiring = true
            try { link?.closeMedia() } catch (error: IOException) { fail(error, SessionOutcome.Origin.CLEANUP) }
            if (receiverReaderStarted) {
                val drained = receiverReleased.await((retirementDeadline() - now()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                if (!drained) fail(IOException(if (fatal)
                    "TIMEOUT: receiver fatal terminal response exceeded its negotiated cleanup budget"
                    else "TIMEOUT: receiver terminal response did not arrive within two seconds"),
                    SessionOutcome.Origin.CLEANUP)
                else if (!receiverTerminal.get() && !startupTransportAborted && outcome.failure == null)
                    fail(IOException("PROTOCOL: receiver closed control before terminal acknowledgement"),
                        SessionOutcome.Origin.CLEANUP)
                if (sizeSwitch.requested && !sizeSwitch.receiverClosed)
                    fail(IOException("TIMEOUT: size change receiver cleanup was not acknowledged"),
                        SessionOutcome.Origin.CLEANUP)
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            fail(IOException("Control teardown interrupted", error), SessionOutcome.Origin.CLEANUP)
        } finally {
            trace.mark(SessionStopTrace.Stage.RECEIVER_DRAIN_DONE)
            if (!handoffDiagnosticTail()) {
                telemetry?.liveTailFailed("TAIL_TRUNCATED")
                closeLink()
            }
        }
    }

    private fun handoffDiagnosticTail(): Boolean {
        val connected = link ?: return false
        val owner = telemetry ?: return false
        if (!liveTailNegotiated || !receiverTerminal.get() || outcome.failure != null || linkClosed ||
            !owner.liveDiagnosticsCurrent()) return false
        lateinit var tail: SenderDiagnosticTail
        lateinit var close: () -> Unit
        close = { tail.close() }
        tail = SenderDiagnosticTail(connected, session, owner, {
            owner.clearLiveTail(close)
            if (diagnosticTail === tail) diagnosticTail = null
        })
        diagnosticTail = tail
        if (!owner.installLiveTail(close)) {
            diagnosticTail = null
            return false
        }
        if (tail.start()) return true
        owner.clearLiveTail(close)
        diagnosticTail = null
        return false
    }

    private val orderlyTeardown: Boolean get() =
        link?.streamRecovery == true && (established || remoteStop && link?.mediaAttached == true) &&
            acceptedSession && outcome.failure == null

    private val negotiatedFatalCleanup: Boolean get() =
        telemetryNegotiated && acceptedSession && outcome.failure != null && !receiverTerminal.get() && !linkClosed

    private fun retirementDeadline(): Long {
        val writtenAt = terminalWrittenAt
        return if (fatalTeardown && writtenAt != null)
            writtenAt + TelemetryTerminalBudget.FATAL_RESPONSE_NS else phaseDeadline
    }

    internal fun startWatchdog() {
        timer.scheduleWithFixedDelay(::watchdog, 500, 500, TimeUnit.MILLISECONDS)
    }

    private fun watchdog() {
        dumpVideoTrace()
        val current = now()
        if (closing) {
            // Bound terminal TCP delivery without interrupting independently bounded codec cleanup.
            val frameStarted = writeStarted
            val frameExpired = fatalTeardown && frameStarted > 0 &&
                current - frameStarted > TelemetryTerminalBudget.CONTROL_FRAME_NS
            if (current > retirementDeadline() || frameExpired) {
                if ((orderlyTeardown || fatalTeardown) && (terminalSent.count != 0L || !receiverTerminal.get()))
                    fail(IOException(if (fatalTeardown) {
                        if (terminalWrittenAt == null || frameExpired)
                            "TIMEOUT: fatal terminal frame did not finish within 10 seconds"
                        else "TIMEOUT: receiver fatal terminal response exceeded its negotiated cleanup budget"
                    } else if (terminalSent.count != 0L)
                        "TIMEOUT: orderly terminal frame did not finish within 22 seconds"
                        else "TIMEOUT: receiver terminal response did not arrive within two seconds"), SessionOutcome.Origin.CLEANUP)
                if (sizeSwitch.requested && !sizeSwitch.receiverClosed)
                    fail(IOException("TIMEOUT: size change receiver cleanup was not acknowledged"), SessionOutcome.Origin.CLEANUP)
                closeLink()
            }
            return
        }
        if (stopping) return
        if (v4Tracks != null) publishStreaming()
        try {
            recovery?.checkDeadline()
            if (recovery?.retryKeyFrame() == true) checkNotNull(backend).requestKeyFrame()
        } catch (error: IOException) {
            fail(error, SessionOutcome.Origin.WATCHDOG)
            if (!negotiatedFatalCleanup) closeLink()
            startCaptureAbort(); return
        }
        if (phaseDeadline > 0 && current > phaseDeadline || lastIncoming > 0 && current - lastIncoming > 10_000_000_000L ||
            writeStarted > 0 && current - writeStarted > 10_000_000_000L) {
            fail(IOException("TIMEOUT: receiver/capture did not make progress within 10 seconds"), SessionOutcome.Origin.WATCHDOG)
            closeLink(); startCaptureAbort(); return
        }
        if (v4Tracks == null) mux.expiredTrack()?.let { track ->
            fail(IOException("TIMEOUT: receiver did not initialize track $track"), SessionOutcome.Origin.WATCHDOG); closeLink(); startCaptureAbort()
        }
    }
    private fun dumpVideoTrace(force: Boolean = false) {
        if (frameTrace == null) return
        if (force) videoTraceForce.set(true)
        if (!videoTraceQueued.compareAndSet(false, true)) return
        val accepted = SenderVideoTraceWriter.submit {
            try { dumpVideoTraceNow(videoTraceForce.getAndSet(false)) }
            finally {
                videoTraceQueued.set(false)
                if (videoTraceForce.get()) dumpVideoTrace()
            }
        }
        if (!accepted) videoTraceQueued.set(false)
    }
    private fun dumpVideoTraceNow(force: Boolean) {
        val snapshot = frameTrace?.takeCompleted(force) ?: return
        val file = java.io.File(context.filesDir, "video-frame-$session.jsonl")
        try {
            file.bufferedWriter(Charsets.UTF_8).use(snapshot::writeTo)
            diagnostic("event=VIDEO_FRAME_TRACE_SAVED session=$session file=${file.name}" +
                " events=${snapshot.events.size} reason=${snapshot.reason} dropped=${snapshot.dropped}" +
                " dump_queue_drops=${SenderVideoTraceWriter.dropped.get()}")
        } catch (error: IOException) {
            android.util.Log.e("ScreenCopySender", "event=VIDEO_FRAME_TRACE_WRITE_FAILED session=$session", error)
        } catch (error: SecurityException) {
            android.util.Log.e("ScreenCopySender", "event=VIDEO_FRAME_TRACE_WRITE_FAILED session=$session", error)
        }
    }
    private fun startCaptureAbort(beforeAbort: () -> Unit = {}) {
        if (!captureAbortStarted.compareAndSet(false, true)) return
        try {
            Thread({
                try { beforeAbort() }
                finally { abortCapture() }
            }, "cancel-capture-startup").start()
        } catch (error: Exception) {
            fail(IOException("Capture abort could not be started", error), SessionOutcome.Origin.CLEANUP)
            closeLink()
        }
    }

    private fun abortCapture() {
        trace.mark(SessionStopTrace.Stage.STARTUP_BRIDGE_CLOSE_BEGIN)
        try { closeCapture() }
        finally { trace.mark(SessionStopTrace.Stage.STARTUP_BRIDGE_CLOSE_END) }
    }
    private fun closeCapture() = synchronized(captureCleanup) {
        try { backend?.close() } catch (e: Exception) { fail(e, SessionOutcome.Origin.CLEANUP) }
    }
    private fun closeLink() {
        linkClosed = true
        try { link?.close() } catch (e: IOException) { fail(e, SessionOutcome.Origin.CLEANUP) }
        trace.mark(SessionStopTrace.Stage.LINK_CLOSED)
    }
    private fun recordReceiverTerminal(json: JSONObject): Boolean {
        if (!telemetryNegotiated) return false
        val rawSequence = json.opt("finalSeq")
        val sequence = if (rawSequence == null || rawSequence === JSONObject.NULL) null
            else SessionTelemetryProtocol.number(rawSequence).also {
                if (it <= 0) throw IOException("PROTOCOL: invalid final telemetry sequence")
            }
        val cleanup = json.opt("cleanupSucceeded")
        if (cleanup != null && cleanup !is Boolean)
            throw IOException("PROTOCOL: invalid receiver cleanup outcome")
        if (sequence != null && cleanup == null)
            throw IOException("PROTOCOL: missing receiver cleanup outcome")
        val rawSkip = json.opt("finalSkipReason")
        val skip = if (rawSkip == null) null else {
            if (rawSkip !is String) throw IOException("PROTOCOL: invalid final telemetry skip reason")
            ReceiverTelemetrySession.FinalSkipReason.entries.firstOrNull { it.name == rawSkip }
                ?: throw IOException("PROTOCOL: unknown final telemetry skip reason")
        }
        if (sequence != null && skip != null)
            throw IOException("PROTOCOL: final telemetry cannot be both sent and skipped")
        val rawPreparation = json.opt("preparationTimeout")
        val preparation = if (rawPreparation == null) null else {
            if (skip != ReceiverTelemetrySession.FinalSkipReason.PREPARATION_TIMEOUT ||
                rawPreparation !is JSONObject || rawPreparation.keys().asSequence().toSet() !=
                setOf("phase", "elapsedNs", "activeProducers"))
                throw IOException("PROTOCOL: invalid final preparation details")
            val phase = ReceiverTelemetrySession.PreparationPhase.entries.firstOrNull {
                it.name == rawPreparation.opt("phase")
            } ?: throw IOException("PROTOCOL: invalid final preparation phase")
            val elapsed = SessionTelemetryProtocol.number(rawPreparation.opt("elapsedNs"))
            val producers = rawPreparation.opt("activeProducers") as? Int
                ?: throw IOException("PROTOCOL: invalid producer count")
            if (elapsed < 0 || producers < 0) throw IOException("PROTOCOL: invalid preparation duration")
            DiagnosticPreparationTimeout(phase, elapsed, producers)
        }
        val admitted = telemetry?.terminal(sequence, cleanup == true, skipReason = skip) == true
        RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.SESSION, DiagnosticStage.SAMPLE,
            metadata = DiagnosticTerminalCoverage(sequence, cleanup as Boolean?, skip, preparation))
        return admitted
    }
    private fun worker(name: String, action: () -> Unit) {
        val reader = name == "receiver-read"
        if (reader) intakeObservation?.reserveReader()
        val thread = Thread({
            var returned = false
            try { action(); returned = true }
            finally { if (reader) intakeObservation?.endReader(returned, outcome.failure == null) }
        }, name)
        try { threads.add(thread.also { it.start() }) }
        catch (error: Throwable) {
            if (reader) { intakeObservation?.fail(); intakeObservation?.endReader(false) }
            throw error
        }
    }
    private fun admitReceiverTerminal(connected: ReceiverLink, message: Wire.Message, action: () -> Boolean): Boolean =
        intakeObservation?.terminal(connected.liveControlSocket, telemetry, message, action) ?: action()

    private fun readLoop() {
        try {
            val connected = checkNotNull(link) { "Receiver connection missing" }
            intakeObservation?.enterReader(connected.liveControlSocket, telemetry)
            while (!linkClosed) {
                val message = connected.receive()
                lastIncoming = now()
                if (message.session != session) throw IOException("PROTOCOL: wrong session")
                val json = message.json()
                val telemetryStatus = message.type == Wire.STATUS && json.optString("state") == "session-telemetry"
                if ((stopping || closing) && !telemetryStatus &&
                    message.type !in setOf(Wire.ERROR, Wire.STOP, Wire.SESSION_END)) continue
                when (message.type) {
                    Wire.STREAM_READY -> {
                        val tracks = v4Tracks
                        if (tracks != null) {
                            if (tracks.ready(message)) TelemetryRegistry.evidence("sender", session,
                                message.track, message.generation, IncidentEvidence.Stage.READY_PROCESSED)
                            continue
                        }
                        if (!Json.bool(json, "ok")) throw IOException("DECODER_FAILED: track not ready")
                        mux.ready(message.track, message.generation)
                        if (recovery?.ready() == true) checkNotNull(backend).requestKeyFrame()
                        TelemetryRegistry.evidence("sender", session, message.track, message.generation,
                            IncidentEvidence.Stage.READY_PROCESSED)
                        if (mux.allReady() && !stopping && !closing && outcome.failure == null) {
                            if (recovery == null && mux.allForwarding()) publishStreaming()
                            else synchronized(streamingPublication) {
                                if (!playing && !stopping && !closing && outcome.failure == null)
                                    status(if (recovery != null) "Resynchronizing stream" else "Starting stream")
                            }
                        }
                    }
                    Wire.PING -> {
                        val nonce = Json.integer(json, "nonce")
                        if (!stopping && !closing) try {
                            mux.offer(Wire.control(Wire.PONG, session, Wire.obj("nonce" to nonce)))
                        } catch (e: SessionCancelledException) {
                            if (!stopping && !closing) throw e
                        }
                    }
                    Wire.PONG -> Json.integer(json, "nonce")
                    Wire.STATUS -> {
                        if (json.opt("state") != "session-live-diagnostic" &&
                            json.has("run") && json.has("requestId")) {
                            telemetry?.let { owner ->
                                if (!SenderVideoTraceWriter.submit { owner.acceptLiveDiagnostics(json, message.payload.size) })
                                    owner.liveTailFailed("RESPONSE_DROPPED")
                            }
                        }
                        val state = Json.string(json, "state")
                        if (state.length > 80)
                            throw IOException("PROTOCOL: oversized STATUS fields")
                        if (telemetryStatus) {
                            if (telemetryNegotiated) {
                                val owner = telemetry
                                val observation = intakeObservation
                                if (observation == null) owner?.acceptPeer(message.payload)
                                else observation.status(connected.liveControlSocket, owner, message) {
                                    owner?.acceptPeer(message.payload) == true
                                }
                            }
                            continue
                        }
                        if (state == "session-live-diagnostic") {
                            telemetry?.let { owner ->
                                if (!SenderVideoTraceWriter.submit { owner.acceptLiveDiagnostics(json, message.payload.size) })
                                    owner.liveTailFailed("RESPONSE_DROPPED")
                            }
                            continue
                        }
                        if (state == "diagnostic-video-key-request") {
                            if ("diagnostic.video.decodeDrop.v1" !in receiverOptionalFeatures ||
                                org.screencopy.receiver.protocol.OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_KEY_REQUEST !in
                                    receiverOptionalFeatures ||
                                json.keys().asSequence().toSet() !=
                                setOf("state", "message", "track", "generation", "incarnation") ||
                                Json.string(json, "message") != "Isolation decoder flush" ||
                                Json.integer(json, "track") != 1)
                                throw IOException("PROTOCOL: invalid isolation key request")
                            val generation = Json.integer(json, "generation")
                            val incarnation = Json.integer(json, "incarnation")
                            if (generation <= 0 || incarnation <= 0)
                                throw IOException("PROTOCOL: invalid isolation key identity")
                            v4Tracks?.isolationKeyFrame(incarnation, generation)
                            continue
                        }
                        if (state in setOf(StreamRecoveryProtocol.REQUEST, StreamRecoveryProtocol.KEY,
                            StreamRecoveryProtocol.COMPLETE)) {
                            val track = StreamRecoveryProtocol.track(json)
                            val generation = Json.integer(json, "generation")
                            if (track == 2 && !settings.audio || track == 1 && json.has("audioPtsUs") ||
                                track == 2 && json.has("keyPtsUs"))
                                throw IOException("PROTOCOL: recovery proof does not match its track")
                            val tracks = v4Tracks
                            if (tracks != null) {
                                if (tracks.status(message)) {
                                    if (state == StreamRecoveryProtocol.REQUEST && track == primaryTrack)
                                        playing = false
                                    publishStreaming()
                                }
                                continue
                            }
                            val current = recovery ?: throw IOException("PROTOCOL: stream recovery was not negotiated")
                            when (state) {
                                StreamRecoveryProtocol.REQUEST -> current.request(track, generation)
                                StreamRecoveryProtocol.KEY -> {
                                    if (track != 1) throw IOException("PROTOCOL: audio cannot acknowledge a video key")
                                    current.keyProved(generation, StreamRecoveryProtocol.timestamp(json, "keyPtsUs"))
                                }
                                StreamRecoveryProtocol.COMPLETE -> current.completed(track, generation,
                                    StreamRecoveryProtocol.timestamp(json, if (track == 1) "keyPtsUs" else "audioPtsUs"))
                            }
                            continue
                        }
                        val detail = Json.string(json, "message")
                        if (detail.length > 2048) throw IOException("PROTOCOL: oversized STATUS fields")
                    }
                    Wire.ERROR -> {
                        val code = Json.string(json, "code"); val text = Json.string(json, "message")
                        val error = ReceiverReportedFailure(code, text)
                        val fatal = Json.bool(json, "fatal")
                        if (connected.usesV4 && (json.has("track") || json.has("generation") ||
                                json.has("incarnation") || !fatal && code in setOf("AUDIO_FAILED", "TIMEOUT"))) {
                            val media = v4Tracks ?: throw IOException("PROTOCOL: audio failure before media initialization")
                            media.unavailable(message)
                            status("Receiver warning: $code: $text")
                            continue
                        }
                        if (fatal) {
                            admitReceiverTerminal(connected, message) {
                                val admitted = recordReceiverTerminal(json)
                                proxyClaim?.commitTerminal(now())
                                receiverTerminal.set(true)
                                diagnostic("receiver_session_error ${Wire.obj("code" to code, "fatal" to true)}")
                                admitted
                            }
                            throw error
                        }
                        status("Receiver warning: $code: $text")
                    }
                    Wire.SESSION_END -> {
                        Json.string(json, "reason")
                        var end = false
                        admitReceiverTerminal(connected, message) {
                            val admitted = recordReceiverTerminal(json)
                            proxyClaim?.commitTerminal(now())
                            receiverTerminal.set(true)
                            if (sizeSwitch.requested) sizeSwitch.acknowledge()
                            else { remoteStop = true; stop(); end = true }
                            admitted
                        }
                        if (end) return
                    }
                    Wire.STOP -> {
                        Json.string(json, "reason")
                        admitReceiverTerminal(connected, message) {
                            val admitted = recordReceiverTerminal(json)
                            proxyClaim?.commitTerminal(now())
                            receiverTerminal.set(true); remoteStop = true; stop()
                            admitted
                        }
                        return
                    }
                    else -> throw IOException("PROTOCOL: unexpected receiver message ${message.type}")
                }
            }
        } catch (error: Exception) {
            val e = if (error is ProtocolException) IOException("${error.code}: ${error.message}", error) else error
            if (sizeSwitch.requested && !linkClosed) {
                if (e is java.io.EOFException && sizeSwitch.acknowledged) sizeSwitch.peerClosed()
                else fail(IOException("Size change lost receiver before confirmed cleanup", e), SessionOutcome.Origin.RECEIVER_READ)
            } else if ((stopping || closing) && !linkClosed && link?.streamRecovery == true &&
                e is IOException && e !is ReceiverReportedFailure) {
                fail(IOException("${if (e is java.net.SocketTimeoutException) "TIMEOUT" else "PROTOCOL"}: " +
                    "control transport failed during orderly Stop", e),
                    SessionOutcome.Origin.RECEIVER_READ)
                closeLink()
            } else fail(e, SessionOutcome.Origin.RECEIVER_READ)
        } finally { receiverReleased.countDown() }
    }
    private fun writeCompleted(message: Wire.Message) {
        if (stopping || closing) return
        v4Tracks?.let {
            if (message.type == Wire.AUDIO_RECOVERY_COMMIT) it.audioCommitWritten(message)
            publishStreaming()
            return
        }
        mux.markForwarded(message)
        recovery?.written(message)
        if (mux.allReady() && mux.allForwarding()) phaseDeadline = 0
        val current = recovery
        if (current == null) publishStreaming() else current.whenStreaming { publishStreaming() }
    }

    private fun publishStreaming() {
        if (playing) return
        synchronized(streamingPublication) {
            val tracks = v4Tracks
            val active = if (tracks != null) tracks.isActive(primaryTrack)
                else mux.allReady() && mux.allForwarding() && (recovery == null || recovery?.isStreaming() == true)
            if (!playing && !stopping && !closing && outcome.failure == null &&
                active) {
                playing = true
                established = true
                // UI/startup progress only, never a future qualified-profile proof deadline.
                phaseDeadline = 0
                trace.phase(SessionStopTrace.Phase.STREAMING)
                streamingStatus("Streaming")
            }
        }
    }

    private fun writeFailed(lane: Int, error: Exception) {
        if (lane == 0) {
            if ((stopping || closing) && !linkClosed && link?.streamRecovery == true && error is IOException)
                fail(IOException("${if (error is java.net.SocketTimeoutException) "TIMEOUT" else "PROTOCOL"}: " +
                    "control write failed during orderly Stop", error), SessionOutcome.Origin.RECEIVER_WRITE)
            else fail(error, SessionOutcome.Origin.RECEIVER_WRITE)
            if (outcome.failure != null) closeLink()
            terminalSent.countDown()
        } else {
            val orderly = orderlyTeardown && (stopping || closing) && !linkClosed && !mediaRetiring
            recordMediaFailure(error, SessionOutcome.Origin.RECEIVER_WRITE)
            if (orderly && outcome.failure != null && !linkClosed) closeLink()
        }
    }

    private fun isSessionTerminal(message: Wire.Message): Boolean {
        if (message.type != Wire.ERROR) return message.type in setOf(Wire.STOP, Wire.SESSION_END)
        val json = message.json()
        if (Json.bool(json, "fatal")) return true
        if (json.has("track") || json.has("generation") || json.has("incarnation") ||
            Json.string(json, "code") in setOf("AUDIO_FAILED", "TIMEOUT")) {
            if (message.session != session) throw IOException("PROTOCOL: invalid track-local audio failure session")
            org.screencopy.receiver.protocol.AudioTrackFailure.parse(
                org.screencopy.receiver.protocol.Message(org.screencopy.receiver.protocol.Type.ERROR,
                    message.session, message.track, message.generation.toLong(), message.pts, message.flags, message.payload))
            return false
        }
        return true
    }

    private fun writeLoop(lane: Int) {
        var ping = 0L
        try {
            val connected = checkNotNull(link) { "Receiver connection missing" }
            while (!Thread.currentThread().isInterrupted) {
                val time = now()
                val message = if (lane == 0 && time - ping > 2_000_000_000L && !closing && !stopping && acceptedSession) {
                    ping = time
                    Wire.control(Wire.PING, session, Wire.obj("nonce" to (time and 0x7fffffff).toInt()))
                } else mux.pollLane(lane, 100)
                if (message != null) {
                    if (lane == 0) writeStarted = now()
                    mux.beginWrite(message)
                    if (message.type == Wire.AUDIO_RECOVERY_COMMIT &&
                        v4Tracks?.audioCommitCurrent(message) != true) {
                        mux.endWrite(message)
                        continue
                    }
                    val sessionTerminal: Boolean
                    try {
                        sessionTerminal = isSessionTerminal(message)
                        if (sessionTerminal) terminalWriting = true
                        if (message.type == Wire.VIDEO_FRAME) RemoteDiagnostics.recorder.video(
                            "sender", session, message.generation, DiagnosticVideoStage.WRITE_STARTED, message.pts,
                            message.payload.size.toLong(), keyFrame = message.flags and 1 != 0)
                        val operations = RemoteDiagnostics.recorder.transportOperations("sender", session, lane == 2)
                        if (lane == 2) RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.AUDIO_TRANSPORT,
                            DiagnosticStage.BEGIN, lane, message.generation, operations.audio, message.pts,
                            bytes = message.payload.size.toLong(), point = DiagnosticPoint.WRITE)
                        RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.TRANSPORT_HEALTH,
                            DiagnosticStage.BEGIN, lane, message.generation, operations.health, message.pts,
                            bytes = message.payload.size.toLong(), point = DiagnosticPoint.WRITE)
                        if (message.type == Wire.VIDEO_FRAME)
                            frameTrace?.record(VideoFrameStage.WRITE_BEGIN, message.pts, message.generation)
                        try {
                            connected.send(message)
                        } catch (error: Exception) {
                            if (message.type == Wire.VIDEO_FRAME) RemoteDiagnostics.recorder.video(
                                "sender", session, message.generation, DiagnosticVideoStage.WRITE_FAILED, message.pts,
                                message.payload.size.toLong(), reason = DiagnosticReason.FAILURE)
                            if (lane == 2) RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.AUDIO_TRANSPORT,
                                DiagnosticStage.FAILED, lane, message.generation, operations.audio, message.pts,
                                bytes = message.payload.size.toLong(), reason = DiagnosticReason.FAILURE, point = DiagnosticPoint.WRITE)
                            RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.TRANSPORT_HEALTH,
                                DiagnosticStage.FAILED, lane, message.generation, operations.health, message.pts,
                                reason = DiagnosticReason.FAILURE, point = DiagnosticPoint.WRITE)
                            throw error
                        }
                        if (message.type == Wire.VIDEO_FRAME) RemoteDiagnostics.recorder.video(
                            "sender", session, message.generation, DiagnosticVideoStage.WRITTEN, message.pts,
                            message.payload.size.toLong(), keyFrame = message.flags and 1 != 0)
                        if (lane == 2) RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.AUDIO_TRANSPORT,
                            DiagnosticStage.COMPLETE, lane, message.generation, operations.audio, message.pts,
                            bytes = message.payload.size.toLong(), point = DiagnosticPoint.WRITE)
                        RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.TRANSPORT_HEALTH,
                            DiagnosticStage.COMPLETE, lane, message.generation, operations.health, message.pts,
                            bytes = message.payload.size.toLong(), point = DiagnosticPoint.WRITE)
                        if (message.type == Wire.VIDEO_FRAME)
                            frameTrace?.record(VideoFrameStage.WRITE_END, message.pts, message.generation)
                        writeCompleted(message)
                    } catch (error: Exception) {
                        writeFailed(lane, error)
                        return
                    } finally {
                        mux.endWrite(message)
                        if (lane == 0) writeStarted = 0
                    }
                    if (sessionTerminal) {
                        terminalWrittenAt = now()
                        if (orderlyTeardown) {
                            mediaRetiring = true
                            if (message.type == Wire.STOP) phaseDeadline = checkNotNull(terminalWrittenAt) + 2_000_000_000L
                        }
                        trace.mark(SessionStopTrace.Stage.TERMINAL_SENT); terminalSent.countDown(); return
                    }
                }
                if (closing && terminalSent.count == 0L) return
            }
        } catch (e: Exception) {
            writeFailed(lane, e)
        }
    }
    override fun config(track: Int, generation: Int, config: JSONObject) {
        check()
        val tracks = v4Tracks
        val current = recovery
        if (tracks != null) tracks.config(track, generation, config)
        else if (current == null) mux.offer(Wire.config(session, track, generation, config))
        else current.config(track, generation, config)
        TelemetryRegistry.trackConfiguration("sender", session, track, generation, config.optString("codec"),
            config.optInt("width"), config.optInt("height"), config.optInt("sampleRate"), config.optInt("channels"))
        RemoteDiagnostics.recorder.observe("sender", session, DiagnosticKind.SESSION, DiagnosticStage.CONFIG,
            track, generation, metadata = if (track == 2 && RemoteDiagnostics.recorder.enabled("sender", session, DiagnosticKind.SESSION))
                DiagnosticConfiguration(DiagnosticCodec.from(config.optString("codec")), config.optInt("sampleRate"),
                    config.optInt("channels"), when (config.optString("codec")) {
                        "raw", "pcm" -> 0; "opus" -> 80_000; else -> null
                    }) else null)
        if (tracks == null || !playing || track == primaryTrack)
            status(if (track == 1) "Preparing video" else "Preparing audio")
    }
    override fun packet(packet: Wire.Message) {
        check()
        val tracks = v4Tracks
        val current = recovery
        if (tracks != null) tracks.packet(packet)
        else if (current == null) mux.offer(packet) else current.packet(packet)
        if (packet.type == Wire.VIDEO_FRAME)
            frameTrace?.record(VideoFrameStage.SINK_RETURNED, packet.pts, packet.generation)
    }
    override fun awaitVideoDrain() {
        check()
        val tracks = v4Tracks
        if (tracks != null) tracks.awaitVideoDrain() else mux.awaitVideoDrain()
        check()
    }

    companion object {
        private fun now() = System.nanoTime()
    }
}
