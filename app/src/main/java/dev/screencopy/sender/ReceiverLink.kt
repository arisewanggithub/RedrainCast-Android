package dev.screencopy.sender

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import org.json.JSONArray
import java.io.Closeable
import java.io.IOException
import java.io.EOFException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.screencopy.receiver.protocol.LaneV4
import org.screencopy.receiver.protocol.ProtocolException
import org.screencopy.receiver.protocol.WireV4
import org.screencopy.receiver.protocol.Message as V4Message
import org.screencopy.receiver.protocol.Type as V4Type
import org.screencopy.receiver.protocol.StreamRecoveryProtocol
import org.screencopy.receiver.protocol.ReceiverOptionProtocol
import org.screencopy.receiver.protocol.ReceiverOptionCapabilities
import org.screencopy.receiver.protocol.OptionalFeatureProtocol
import dev.redrain.cast.diagnostics.SessionTelemetryProtocol
import dev.redrain.cast.diagnostics.DiagnosticArmRegistry
import org.screencopy.receiver.protocol.DiagnosticProxyNegotiation
import org.screencopy.receiver.protocol.VideoClockProtocol
import org.json.JSONObject
import dev.redrain.cast.diagnostics.LiveHelloAdmission
import dev.redrain.cast.diagnostics.LiveSummaryFeature
import dev.redrain.cast.diagnostics.LiveRemoteCapability

internal interface LiveCastHelloGate {
    fun createControlConnection(deadlineNs: Long, candidate: ReceiverTarget): Socket? = null
    fun prepareHello(connection: Socket)
    fun admitHello(connection: Socket): LiveHelloAdmission
    fun finishHello(connection: Socket, payload: ByteArray, validatedHello: JSONObject): LiveRemoteCapability? = null
    fun retireConnection(connection: Socket)
}

internal fun isV4ProtocolFailure(error: Exception): Boolean = when (error) {
    is ProtocolException -> true
    is IOException -> error.message?.let { it.startsWith("PROTOCOL:") || it.startsWith("VERSION:") } == true
    else -> false
}

internal class CandidateAttemptFence {
    internal class Attempt(val target: ReceiverTarget, val socket: Socket)

    private val lock = Any()
    private val availableNetworks = mutableSetOf<Network>()
    private var current: Attempt? = null

    fun networkAvailable(network: Network) {
        synchronized(lock) { availableNetworks.add(network) }
    }

    fun setAvailability(network: Network, available: Boolean) {
        synchronized(lock) {
            if (available) availableNetworks.add(network) else availableNetworks.remove(network)
        }
    }

    fun begin(
        target: ReceiverTarget,
        socket: Socket,
        checkAdmission: () -> Unit = {},
        networkIsAvailable: (Network) -> Boolean
    ): Attempt? = synchronized(lock) {
        val network = target.network
        if (network != null && (network !in availableNetworks || !networkIsAvailable(network))) {
            availableNetworks.remove(network)
            return@synchronized null
        }
        checkAdmission()
        Attempt(target, socket).also { current = it }
    }

    fun networkLost(network: Network): Attempt? = synchronized(lock) {
        availableNetworks.remove(network)
        current?.takeIf { it.target.network == network }
    }

    fun isAvailable(network: Network): Boolean = synchronized(lock) {
        network in availableNetworks
    }

    fun finish(attempt: Attempt) {
        synchronized(lock) {
            if (current === attempt) current = null
        }
    }
}

/**
 * Transport foundation for a single v4 lane, not an advertised session endpoint.
 * The session/core must supply config replay and audio preroll before adopting it.
 */
internal class SenderV4Lane(
    private val target: ReceiverTarget,
    private val session: Long,
    private val track: Int,
    private val token: String,
    private val timeoutMillis: Long = 10_000,
    private val retryMinMillis: Long = 100,
    private val retryMaxMillis: Long = 2000,
    initialIncarnation: Int = 0,
    private val writeFrame: (java.io.OutputStream, V4Message) -> Unit = WireV4::write,
    private val attachAdmission: AttachAdmission = AttachAdmission()
) : Closeable {
    internal class AttachAdmission {
        val lock = Any()
        @Volatile var stopped = false
            private set
        fun stop() = synchronized(lock) { stopped = true }
    }
    internal class StopCancelled(cause: Exception? = null) : IOException("Stop cancelled media attachment", cause)
    private class AttachAttempt(val thread: Thread) {
        val done = CountDownLatch(1)
    }
    internal class Exhausted(cause: Exception) : IOException("Media lane incarnation exhausted", cause)
    internal class AudioUnavailable(val code: String, detail: String) : IOException("$code: $detail")
    internal data class WriteReceipt(val track: Int, val incarnation: Int, val sourceGeneration: Int)
    internal data class TerminalResult(val changed: Boolean, val identity: Pair<Int, Int>?)
    private data class Configuration(
        val generation: Int, val deferred: Boolean, val written: Boolean = false,
        val ready: Boolean = false, val pendingReady: Wire.Message? = null
    )
    private class Connection(val identity: LaneV4, val socket: Socket) {
        val configuration = AtomicReference<Configuration?>()
        val acknowledged = AtomicBoolean()
        val readyTimeout = AtomicReference<ScheduledFuture<*>?>()
        val retirementCause = AtomicReference<Exception?>()
        val keyWritten = AtomicBoolean()
        var stopCancelled = false
        var frameWriting = false
        var closeAfterFrame = false
    }
    private val current = AtomicReference<Connection?>()
    private val lifecycle = Any()
    private var lastConfiguration: Pair<Int, Int>? = null
    private val terminalAudio = AtomicReference<AudioUnavailable?>()
    private val incarnation = AtomicInteger(initialIncarnation)
    private val closed = AtomicBoolean()
    private val attaching = AtomicBoolean()
    private val attachAttempt = AtomicReference<AttachAttempt?>()
    private val attachmentCleanupFailure = AtomicReference<IOException?>()
    private val attachmentCancellationScheduled = AtomicBoolean()
    private val attachmentCancellationDone = CountDownLatch(1)
    private val managed = AtomicBoolean()
    private val retryDelay = AtomicLong(retryMinMillis)
    private val writes = Any()
    private val timer = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val ownerThread = AtomicReference<Thread?>()
    private val owner = Executors.newSingleThreadExecutor { action ->
        Thread(action, "sender-v4-attach-$track").also { ownerThread.set(it) }
    }
    internal val activeIncarnation: Int? get() = current.get()?.identity?.incarnation

    init {
        LaneV4(session, track, token, 1)
        require(timeoutMillis > 0)
        require(retryMinMillis > 0 && retryMaxMillis >= retryMinMillis)
        require(initialIncarnation >= 0)
    }

    /** Core callbacks enqueue lane work; native capture never runs on this transport owner. */
    internal fun start(
        onAttached: (LaneV4) -> Unit,
        onRetired: (Int, Exception) -> Unit,
        canAttach: () -> Boolean = { true }
    ) {
        check(managed.compareAndSet(false, true)) { "Lane retry owner already started" }
        fun schedule(delay: Long) {
            if (closed.get() || attachAdmission.stopped || terminalAudio.get() != null) return
            try {
                timer.schedule(task@{
                    if (closed.get() || attachAdmission.stopped || terminalAudio.get() != null) return@task
                    val allowed = try { canAttach() } catch (_: Exception) { false }
                    if (!allowed) {
                        schedule(retryDelay.get())
                        return@task
                    }
                    if (!closed.get() && !attachAdmission.stopped) try {
                        owner.execute {
                            var identity: LaneV4? = null
                            var observed: Connection? = null
                            try {
                                val stillAllowed = try { canAttach() } catch (_: Exception) { false }
                                if (!stillAllowed) {
                                    schedule(retryDelay.get())
                                    return@execute
                                }
                                identity = attach()
                                val connection = current.get() ?: throw SessionCancelledException()
                                observed = connection
                                onAttached(identity)
                                requireCurrent(connection)
                                val reply = connection.socket.inputStream.read()
                                connection.retirementCause.get()?.let { throw it }
                                if (reply < 0) throw EOFException("Receiver closed media track $track")
                                throw ProtocolException("PROTOCOL", "Unexpected media track reply")
                            } catch (error: Exception) {
                                val failure = if (isV4ProtocolFailure(error)) error
                                    else observed?.retirementCause?.get() ?: error
                                val failed = identity?.incarnation ?: incarnation.get()
                                if (failed > 0) retire(failed, failure)
                                if ((!closed.get() || isV4ProtocolFailure(failure)) && failure !is StopCancelled) {
                                    val fatal = isV4ProtocolFailure(failure) || failure !is IOException
                                    val exhausted = !fatal && incarnation.get() == Int.MAX_VALUE
                                    onRetired(failed, if (exhausted) Exhausted(failure) else failure)
                                    if (!fatal && !exhausted) {
                                        val backoff = retryDelay.get()
                                        retryDelay.set(if (backoff >= retryMaxMillis / 2)
                                            retryMaxMillis else backoff * 2)
                                        schedule(backoff)
                                    }
                                }
                            }
                        }
                    } catch (_: java.util.concurrent.RejectedExecutionException) { }
                }, delay, TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.RejectedExecutionException) { }
        }
        schedule(0)
    }

    internal fun attach(): LaneV4 {
        val attempt = synchronized(attachAdmission.lock) {
            if (attachAdmission.stopped) throw StopCancelled()
            if (closed.get()) throw SessionCancelledException()
            check(attaching.compareAndSet(false, true)) { "Lane attachment already in progress" }
            AttachAttempt(Thread.currentThread()).also { attachAttempt.set(it) }
        }
        var connection: Connection? = null
        try {
            check(current.get() == null) { "Retire the previous lane before attaching" }
            val created = synchronized(attachAdmission.lock) {
                if (attachAdmission.stopped) throw StopCancelled()
                synchronized(lifecycle) {
                    terminalAudio.get()?.let { throw it }
                    val next = incarnation.updateAndGet {
                        if (it == Int.MAX_VALUE) throw Exhausted(IOException("No remaining lane incarnation"))
                        it + 1
                    }
                    Connection(LaneV4(session, track, token, next), Socket()).also {
                        check(current.compareAndSet(null, it))
                    }
                }
            }
            val next = created.identity.incarnation
            connection = created
            if (closed.get()) throw SessionCancelledException()
            bounded(created) {
                val socket = created.socket
                socket.tcpNoDelay = true
                socket.soTimeout = minOf(timeoutMillis, Int.MAX_VALUE.toLong()).toInt()
                target.network?.bindSocket(socket)
                socket.connect(target.socketAddress(), socket.soTimeout)
                writeCurrentFrame(created, V4Message.json(V4Type.HELLO,
                    Wire.obj("role" to "media", "channel" to if (track == 1) "video" else "audio",
                        "token" to token, "incarnation" to next), session))
                val acknowledgement = WireV4.read(socket.inputStream)
                if (track == 2 && acknowledgement.session == session &&
                    acknowledgement.type in setOf(V4Type.ERROR, V4Type.REJECT)) {
                    val rejection = acknowledgement.json()
                    val code = rejection.optString("code")
                    if (code in setOf("AUDIO_FAILED", "TIMEOUT"))
                        throw AudioUnavailable(code, rejection.getString("message"))
                }
                if (next > 1 && acknowledgement.session == session && acknowledgement.type == V4Type.ERROR) {
                    val rejection = acknowledgement.json()
                    val detail = rejection.opt("message")
                    if (rejection.keys().asSequence().toSet() == setOf("code", "message", "fatal") &&
                        rejection.opt("code") == "PROTOCOL" && rejection.opt("fatal") == true &&
                        detail is String && detail.length <= 2048) {
                        // A replacement may be rejected before the session's fatal control terminal arrives.
                        throw MediaAdmissionRejection(detail)
                    }
                }
                created.identity.requireAcknowledgement(acknowledgement)
                socket.soTimeout = 0
            }
            synchronized(attachAdmission.lock) {
                if (attachAdmission.stopped) throw StopCancelled()
                requireCurrent(created)
                created.acknowledged.set(true)
            }
            return created.identity
        } catch (error: Exception) {
            val cancelled = connection?.let {
                synchronized(lifecycle) { it.stopCancelled }
            } == true
            connection?.let {
                try { retire(it) } catch (cleanup: IOException) {
                    attachmentCleanupFailure.compareAndSet(null, cleanup)
                    error.addSuppressed(cleanup)
                }
            }
            val closedSocket = connection?.socket?.isClosed == true && error is java.net.SocketException &&
                error.message in setOf("Socket closed", "Socket is closed")
            if (cancelled && (error is SessionCancelledException || closedSocket))
                throw StopCancelled(error)
            throw error
        } finally {
            attaching.set(false)
            attempt.done.countDown()
        }
    }

    /** Only the fence runs on the Stop publisher; socket retirement runs off that lock. */
    internal fun stopAttachments() {
        attachAdmission.stop()
        if (!attachmentCancellationScheduled.compareAndSet(false, true)) return
        try {
            timer.execute {
                try { cancelPendingAttachment() } catch (error: IOException) {
                    attachmentCleanupFailure.compareAndSet(null, error)
                } finally { attachmentCancellationDone.countDown() }
            }
        } catch (error: RejectedExecutionException) {
            attachmentCancellationDone.countDown()
            if (!closed.get()) throw error
        }
    }

    private fun cancelPendingAttachment() {
        val connection = synchronized(lifecycle) {
            current.get()?.takeIf { !it.acknowledged.get() }?.also { it.stopCancelled = true }
        }
        connection?.let { retire(it) }
    }

    internal fun configure(generation: Int, config: JSONObject) {
        require(generation > 0)
        val connection = current.get() ?: throw IOException("Lane is not attached")
        configure(connection, generation, config)
    }

    private fun configure(connection: Connection, generation: Int, config: JSONObject) {
        if (!connection.acknowledged.get()) throw IOException("Lane acknowledgement is still pending")
        val payload = JSONObject(config.toString()).put("incarnation", connection.identity.incarnation)
        val message = V4Message.json(V4Type.STREAM_CONFIG, payload, session, track, generation.toLong())
        connection.identity.requireConfig(message)
        synchronized(writes) {
            requireCurrent(connection)
            if (connection.configuration.get() != null)
                throw IOException("PROTOCOL: source configuration requires a new lane incarnation")
            val pending = Configuration(generation,
                org.screencopy.receiver.protocol.AudioRecoveryCommit.deferred(payload))
            connection.readyTimeout.getAndSet(null)?.cancel(false)
            synchronized(lifecycle) {
                requireCurrent(connection)
                connection.configuration.set(pending)
                lastConfiguration = connection.identity.incarnation to generation
            }
            try { bounded(connection) { writeCurrentFrame(connection, message) } }
            catch (error: Exception) { retire(connection); throw error }
            requireCurrent(connection)
            connection.configuration.updateAndGet { it?.copy(written = true) }
            val timeout = timer.schedule({
                if (connection.configuration.get()?.ready == false) retire(connection,
                    SocketTimeoutException("TIMEOUT: track $track incarnation ${connection.identity.incarnation} source $generation READY"))
            }, timeoutMillis, TimeUnit.MILLISECONDS)
            connection.readyTimeout.set(timeout)
            if (connection.configuration.get()?.ready != false) timeout.cancel(false)
        }
    }

    internal fun send(expectedIncarnation: Int, message: Wire.Message): WriteReceipt {
        val connection = current.get() ?: throw IOException("Lane is not attached")
        if (connection.identity.incarnation != expectedIncarnation) throw SessionCancelledException()
        if (message.session != session || message.track != track)
            throw IOException("PROTOCOL: media message does not belong to this lane")
        Wire.validate(message.type, message.flags, message.session, message.track,
            message.generation, message.pts, message.payload.size)
        if (message.type == Wire.STREAM_CONFIG) {
            connection.identity.requireConfig(adapt(message))
            configure(connection, message.generation, message.json())
        } else {
            if (message.type != if (track == 1) Wire.VIDEO_FRAME else Wire.AUDIO_PACKET)
                throw IOException("PROTOCOL: unexpected media message")
            synchronized(writes) {
                requireCurrent(connection)
                val config = connection.configuration.get()
                if (config == null || !config.ready || config.generation != message.generation)
                    throw IOException("PROTOCOL: media preceded exact lane READY")
                val key = track == 1 && message.flags and 1 != 0
                if (track == 1 && !connection.keyWritten.get() && !key)
                    throw IOException("PROTOCOL: video lane requires a fresh keyframe")
                try {
                    bounded(connection) { writeCurrentFrame(connection, adapt(message)) }
                    if (key) connection.keyWritten.set(true)
                } catch (error: Exception) { retire(connection, error); throw error }
            }
        }
        return WriteReceipt(track, connection.identity.incarnation, message.generation)
    }

    private fun adapt(message: Wire.Message) = V4Message(
        V4Type.entries.first { it.number == message.type }, message.session, message.track,
        message.generation.toLong(), message.pts, message.flags, message.payload)

    /** Stale READY is ignored; only the exact installed lane/config can open its gate. */
    internal fun ready(message: Wire.Message): Boolean {
        Wire.validate(message.type, message.flags, message.session, message.track,
            message.generation, message.pts, message.payload.size)
        if (message.type != Wire.STREAM_READY || message.session != session || message.track != track)
            throw IOException("PROTOCOL: READY does not belong to this lane")
        val connection = current.get() ?: return false
        val value = message.json().opt("incarnation")
        if (value !is Int || value <= 0) throw IOException("PROTOCOL: invalid READY incarnation")
        if (value < connection.identity.incarnation) return false
        while (true) {
            val config = connection.configuration.get() ?: return false
            if (message.generation < config.generation) return false
            connection.identity.requireReady(adapt(message), config.generation.toLong())
            if (config.deferred) {
                org.screencopy.receiver.protocol.AudioRecoveryCommit.requireReady(message.json())
                config.pendingReady?.let {
                    if (!it.payload.contentEquals(message.payload))
                        throw IOException("PROTOCOL: conflicting deferred READY")
                }
            } else if (message.json().has("readyNonce")) {
                throw IOException("PROTOCOL: unsolicited recovery nonce")
            }
            if (config.ready) return false
            val next = if (config.written) config.copy(ready = true, pendingReady = null)
                else config.copy(pendingReady = message.copy(payload = message.payload.copyOf()))
            if (!connection.configuration.compareAndSet(config, next)) continue
            val accepted = config.written && current.get() === connection && !closed.get()
            if (accepted) {
                connection.readyTimeout.getAndSet(null)?.cancel(false)
                retryDelay.set(retryMinMillis)
            }
            return accepted
        }
    }

    internal fun pendingReady(): Wire.Message? = current.get()?.configuration?.get()?.let {
        it.pendingReady.takeIf { _ -> it.written && !it.ready }
    }

    /** Fence the latest attempt, including an attach/config/write already in flight. */
    internal fun terminateAudio(cause: AudioUnavailable,
                                peer: org.screencopy.receiver.protocol.AudioTrackFailure? = null): TerminalResult {
        require(track == 2)
        var detached: Connection? = null
        val result = synchronized(lifecycle) {
            if (peer != null) {
                val latest = incarnation.get()
                if (peer.incarnation < latest) return TerminalResult(false, null)
                if (peer.incarnation > latest)
                    throw IOException("PROTOCOL: audio failure refers to an unissued incarnation")
                val issued = lastConfiguration?.takeIf { it.first == latest }?.second
                    ?: throw IOException("PROTOCOL: audio failure preceded attempted CONFIG")
                if (peer.generation < issued) return TerminalResult(false, null)
                if (peer.generation > issued)
                    throw IOException("PROTOCOL: audio failure refers to an unissued generation")
            }
            if (!terminalAudio.compareAndSet(null, cause)) return TerminalResult(false, null)
            detached = current.getAndSet(null)
            val connection = detached
            val identity = connection?.takeIf { it.acknowledged.get() }?.let {
                it.configuration.get()?.takeIf { config -> config.ready }?.let { config ->
                    config.generation to connection.identity.incarnation
                }
            }
            TerminalResult(true, identity)
        }
        detached?.let { retire(it, cause) }
        return result
    }

    internal fun isReady(generation: Int): Boolean = current.get()?.let { connection ->
        connection.configuration.get()?.let { it.generation == generation && it.ready } == true &&
            current.get() === connection && !closed.get()
    } == true

    internal fun retire(expectedIncarnation: Int, cause: Exception? = null): Boolean {
        val connection = current.get() ?: return false
        if (connection.identity.incarnation != expectedIncarnation) return false
        return retire(connection, cause)
    }

    private fun retire(connection: Connection, cause: Exception? = null, force: Boolean = false): Boolean {
        if (cause != null) connection.retirementCause.compareAndSet(null, cause)
        val retired = current.compareAndSet(connection, null)
        connection.readyTimeout.getAndSet(null)?.cancel(false)
        val close = synchronized(lifecycle) {
            if (connection.frameWriting && !force) {
                connection.closeAfterFrame = true
                false
            } else true
        }
        if (close) connection.socket.close()
        return retired
    }

    private fun writeCurrentFrame(connection: Connection, message: V4Message) {
        synchronized(attachAdmission.lock) {
            if (message.type == V4Type.HELLO && attachAdmission.stopped) throw StopCancelled()
            synchronized(lifecycle) {
                requireCurrent(connection)
                check(!connection.frameWriting)
                connection.frameWriting = true
            }
        }
        try {
            writeFrame(connection.socket.outputStream, message)
        } finally {
            val close = synchronized(lifecycle) {
                connection.frameWriting = false
                connection.closeAfterFrame
            }
            if (close) connection.socket.close()
        }
    }

    private fun requireCurrent(connection: Connection) {
        if (closed.get() || current.get() !== connection || terminalAudio.get() != null)
            throw SessionCancelledException()
    }

    private fun bounded(connection: Connection, action: () -> Unit) {
        requireCurrent(connection)
        val state = AtomicInteger(0)
        val deadline = try {
            timer.schedule({
                if (state.compareAndSet(0, 2)) retire(connection,
                    SocketTimeoutException("TIMEOUT: media lane write deadline"), force = true)
            }, timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (error: RejectedExecutionException) {
            if (closed.get()) throw SessionCancelledException(error)
            throw error
        }
        try {
            action()
            if (!state.compareAndSet(0, 1)) throw SocketTimeoutException("TIMEOUT: media lane deadline")
            requireCurrent(connection)
        } catch (error: Exception) {
            if (isV4ProtocolFailure(error)) throw error
            if (state.get() == 2 && error !is SocketTimeoutException)
                throw SocketTimeoutException("TIMEOUT: media lane deadline").apply { initCause(error) }
            throw error
        } finally {
            state.compareAndSet(0, 1)
            deadline.cancel(false)
        }
    }

    override fun close() {
        close(System.nanoTime() + 2_000_000_000L)
    }

    internal fun close(deadlineNs: Long) {
        attachAdmission.stop()
        closed.set(true)
        try { cancelPendingAttachment() } catch (error: IOException) {
            attachmentCleanupFailure.compareAndSet(null, error)
        }
        current.get()?.let {
            try { retire(it) } catch (error: IOException) {
                attachmentCleanupFailure.compareAndSet(null, error)
            }
        }
        owner.shutdown()
        // Retired started frames keep their original forced-write deadline.
        timer.shutdown()
        try {
            val attempt = attachAttempt.get()
            if (attempt != null && attempt.thread !== Thread.currentThread() &&
                !attempt.done.await((deadlineNs - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS))
                throw IOException("V4 attachment did not stop; ownership retained")
            if (ownerThread.get() === Thread.currentThread() ||
                !owner.awaitTermination((deadlineNs - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS))
                throw IOException("V4 attachment owner did not stop; ownership retained")
            if (attachmentCancellationScheduled.get() &&
                !attachmentCancellationDone.await((deadlineNs - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS))
                throw IOException("V4 attachment cancellation did not stop; ownership retained")
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("V4 attachment cleanup interrupted; ownership retained", error)
        }
        attachmentCleanupFailure.get()?.let { throw it }
    }
}

internal class LiveAdmittedCast(
    val connection: Socket,
    val session: Long,
    val mediaOwnerToken: String,
    val acceptedTracks: Set<Int>
)

internal fun writeCastHello(
    connection: Any,
    ordinaryFields: JSONObject,
    checkCast: () -> Unit,
    admit: () -> LiveHelloAdmission,
    write: (Wire.Message) -> Unit
) {
    val connectionFields = JSONObject(ordinaryFields.toString()).apply { remove("liveSummary") }
    checkCast()
    when (val admission = admit()) {
        LiveHelloAdmission.CastNotViable -> throw SessionCancelledException()
        LiveHelloAdmission.Ordinary -> Unit
        is LiveHelloAdmission.Offered -> admission.takeNonce(connection)?.let { nonce ->
            connectionFields.put("liveSummary", dev.redrain.cast.diagnostics.LiveUdpCodec.offer(nonce,
                dev.redrain.cast.diagnostics.RemoteDiagnostics.recorder.clockId))
        }
    }
    write(Wire.control(Wire.HELLO, 0, connectionFields))
}

/** Three plain TCP connections on a trusted LAN; the media token binds them to one session. */
class ReceiverLink internal constructor(
    private val target: ReceiverTarget, private val senderVideoEnabled: Boolean,
    offeredHelloGate: LiveCastHelloGate?, recordLiveAdmission: Boolean = false,
    private val checkCastBeforeHelloWrite: () -> Unit,
    private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
    private val startupStopped: () -> Boolean = { false }
) : Closeable {
    constructor(target: ReceiverTarget, senderVideoEnabled: Boolean = true) :
        this(target, senderVideoEnabled, null, checkCastBeforeHelloWrite = {})

    private val v4Control = true
    internal val usesV4 get() = v4Control
    internal companion object {
        private const val RECEIVER_QUEUE_LIMIT_MS = 2000

        /** Constructs the V4 endpoint with optional internal diagnostic hooks. */
        fun v4Control(target: ReceiverTarget, senderVideoEnabled: Boolean = true,
                      helloGate: LiveCastHelloGate? = null, recordLiveAdmission: Boolean = false,
                      checkBeforeHello: () -> Unit = {}, startupStopped: () -> Boolean = { false }) =
            ReceiverLink(target, senderVideoEnabled, helloGate, recordLiveAdmission, checkBeforeHello,
                startupStopped = startupStopped)
    }

    private val liveHelloGate = if (LiveSummaryFeature.available) offeredHelloGate else null
    private val cacheLiveAdmission = LiveSummaryFeature.available && (recordLiveAdmission || liveHelloGate != null)
    private val sockets = Array(3) { Socket() }
    @Volatile private var controlSocket = sockets[0]
    @Volatile private var selectedTarget = target
    @Volatile private var connectionCandidates: List<ReceiverTarget> = listOf(target)
    private val candidateAttemptFence = CandidateAttemptFence()
    @Volatile private var networkManager: ConnectivityManager? = null
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val controlLifecycle = Any()
    private val controlConnectionPrepared = AtomicBoolean()
    private val gates = Array(3) { Any() }
    private val closed = AtomicBoolean()
    private val mediaClosed = AtomicBoolean()
    @Volatile private var controlHelloStarted = false
    @Volatile private var liveAdmission: LiveAdmittedCast? = null
    @Volatile private var remoteCapability: LiveRemoteCapability? = null
    internal val liveRemoteCapability: LiveRemoteCapability?
        get() = remoteCapability?.takeIf { !closed.get() }
    @Volatile private var attached = false
    internal val mediaAttached get() = attached
    @Volatile private var activeSession = 0L
    @Volatile private var v4Media: SenderV4Tracks? = null
    var videoRotation: Boolean = false
        private set
    var streamRecovery: Boolean = false
        private set
    internal var videoClock: Boolean = false
    internal var estimatedAudioLedNegotiated = false
        private set
    var uncappedFps: Boolean = false
        private set
    var audioOnlyVersion: Int? = null
        private set
    var receiverOptions = ReceiverOptionCapabilities()
        private set
    @Volatile private var optionalFeatureOffer = emptySet<String>()
    @Volatile private var acceptedOptionalFeatures = emptySet<String>()
    internal val negotiatedOptionalFeatures: Set<String>
        get() = if (!closed.get()) optionalFeatureOffer else emptySet()
    internal val sessionOptionalFeatures: Set<String>
        get() = if (!closed.get() && !mediaClosed.get() && attached) acceptedOptionalFeatures else emptySet()
    internal var selectedReceiverOptions: org.screencopy.receiver.protocol.ReceiverOptions? = null
        private set
    internal var sessionTelemetry = false
        private set
    internal var liveDiagnostics = false
        private set
    internal var liveDiagnosticTail = false
        private set
    internal var diagnosticPrearm: dev.redrain.cast.diagnostics.LiveSenderPrearm? = null
    private var diagnosticPrearmSupported = false
    internal var requestedDiagnosticPrearm: dev.redrain.cast.diagnostics.LiveSenderPrearm? = null
        private set
    val connectedHost: String get() = checkNotNull(controlSocket.inetAddress?.hostAddress)
    internal val connectedTarget: ReceiverTarget get() = selectedTarget
    internal val liveControlSocket: Socket
        get() = controlSocket
    internal val liveNoHelloBytes: Boolean get() = !controlHelloStarted
    internal fun liveAdmittedCast(): LiveAdmittedCast? = liveAdmission?.takeIf {
        !closed.get() && attached && activeSession == it.session &&
            controlSocket === it.connection && !it.connection.isClosed
    }

    internal fun setConnectionCandidates(candidates: List<ReceiverTarget>) {
        check(!closed.get() && !controlSocket.isConnected && !controlHelloStarted)
        require(candidates.isNotEmpty() && candidates.size <= 16)
        connectionCandidates = candidates.toList()
    }

    internal fun watchCandidateNetworks(context: Context) {
        val networks = connectionCandidates.mapNotNull { it.network }.distinct()
        if (networks.isEmpty()) return
        val manager = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        var callback: ConnectivityManager.NetworkCallback? = null
        var registered = false
        fun cleanup(error: Exception) {
            if (registered) try { manager.unregisterNetworkCallback(checkNotNull(callback)) }
            catch (cleanup: Exception) { error.addSuppressed(cleanup) }
            if (networkCallback === callback) {
                networkManager = null
                networkCallback = null
            }
        }
        try {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val newCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (network in networks) candidateAttemptFence.networkAvailable(network)
                }

                override fun onLost(network: Network) {
                    val attempt = candidateAttemptFence.networkLost(network)
                    if (attempt != null) {
                        try { attempt.socket.close() }
                        catch (error: IOException) {
                            android.util.Log.w("ScreenCopySender", "event=CONNECT_NETWORK_RETIRE_CLOSE_FAILED", error)
                        }
                    }
                }
            }
            callback = newCallback
            manager.registerNetworkCallback(request, newCallback)
            registered = true
            networkManager = manager
            networkCallback = newCallback
            networks.forEach { network ->
                candidateAttemptFence.setAvailability(network, manager.getNetworkCapabilities(network) != null)
            }
        } catch (error: SecurityException) {
            cleanup(error)
            throw IOException("Could not monitor the selected local network.", error)
        } catch (error: IllegalArgumentException) {
            cleanup(error)
            throw IOException("Could not monitor the selected local network.", error)
        }
    }

    private fun checkConnectionCancellation(cause: Throwable? = null) {
        if (closed.get() || startupStopped()) throw SessionCancelledException(cause)
    }

    private fun connectSocket(socket: Socket, candidate: ReceiverTarget, timeoutMillis: Int,
                              checkAdmission: () -> Unit = {}) {
        if (closed.get()) throw SessionCancelledException()
        socket.tcpNoDelay = true
        socket.soTimeout = timeoutMillis
        socket.sendBufferSize = 64 * 1024
        socket.receiveBufferSize = 64 * 1024
        checkAdmission()
        if (candidate.network != null && socket.localPort == -1)
            candidate.network.bindSocket(socket)
        checkAdmission()
        socket.connect(candidate.socketAddress(), timeoutMillis)
    }

    private fun connectSocket(socket: Socket) =
        connectSocket(socket, selectedTarget, 10_000)

    private fun connectCandidates(deadlineNs: Long) {
        var failure: IOException? = null
        val candidates = connectionCandidates
        for ((index, candidate) in candidates.withIndex()) {
            checkConnectionCancellation()
            val remainingNs = deadlineNs - System.nanoTime()
            if (remainingNs <= 0) break
            val remainingMs = (remainingNs / 1_000_000L).coerceAtLeast(1)
            val remainingAttempts = candidates.size - index
            val helloReserveMs = if (target.selection is ReceiverSelection.Auto || candidates.size > 1)
                minOf(2_000L, remainingMs / 4) else 0L
            val attemptMs = if (remainingAttempts > 1)
                minOf(2_500L, (remainingMs - helloReserveMs).coerceAtLeast(1) / remainingAttempts)
            else (remainingMs - helloReserveMs).coerceAtLeast(1)
            val socket = if (index == 0 && !controlSocket.isClosed) controlSocket else Socket()
            synchronized(controlLifecycle) {
                if (closed.get()) {
                    socket.close()
                    throw SessionCancelledException()
                }
                sockets[0] = socket
                controlSocket = socket
            }
            var attempt: CandidateAttemptFence.Attempt? = null
            try {
                attempt = candidateAttemptFence.begin(candidate, socket, { checkConnectionCancellation() }) { network ->
                    networkManager?.getNetworkCapabilities(network) != null
                }
                if (attempt == null) {
                    socket.close()
                    failure = IOException("Selected receiver network is no longer available")
                    continue
                }
                connectSocket(socket, candidate, attemptMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    { checkConnectionCancellation() })
                selectedTarget = candidate
                return
            } catch (error: IOException) {
                socket.close()
                if (error is SessionCancelledException) throw error
                checkConnectionCancellation(error)
                failure = if (candidate.network != null &&
                    !candidateAttemptFence.isAvailable(candidate.network))
                    IOException("Selected receiver network is no longer available", error)
                else error
            } catch (error: SecurityException) {
                socket.close()
                checkConnectionCancellation(error)
                failure = IOException("Network access unavailable for ${candidate.host}", error)
            } finally {
                attempt?.let(candidateAttemptFence::finish)
            }
        }
        checkConnectionCancellation(failure)
        throw failure ?: SocketTimeoutException("TIMEOUT: no receiver connection attempt fit the setup deadline")
    }

    private fun prepareControlConnection(deadlineNs: Long) {
        val gate = liveHelloGate ?: return
        if (!controlConnectionPrepared.compareAndSet(false, true)) return
        val created = gate.createControlConnection(deadlineNs, connectionCandidates.first()) ?: return
        var previous: Socket? = null
        val transferred = synchronized(controlLifecycle) {
            if (closed.get()) false else {
                previous = controlSocket
                controlSocket = created
                true
            }
        }
        if (!transferred) {
            try { gate.retireConnection(created) } finally { created.close() }
            throw SessionCancelledException()
        }
        synchronized(controlLifecycle) { sockets[0] = created }
        if (previous !== created) previous?.close()
    }

    private fun <T> deadline(timeoutMillis: Long, action: () -> T): T {
        require(timeoutMillis > 0) { "Deadline must be positive" }
        if (closed.get()) throw SessionCancelledException()
        val expired = AtomicBoolean()
        val timeout = scheduleTimeout(timeoutMillis) { expired.set(true); close() }
        try {
            val result = action()
            if (expired.get()) throw SocketTimeoutException("TIMEOUT: receiver operation exceeded its deadline")
            return result
        } catch (error: IOException) {
            if (expired.get()) throw SocketTimeoutException("TIMEOUT: receiver operation exceeded its deadline").apply { initCause(error) }
            throw error
        } finally { timeout.cancel(false) }
    }

    private enum class AttachmentState { ACTIVE, COMPLETED, EXPIRED }

    private fun attachmentDeadline(timeoutMillis: Long,
                                   onTimeout: (SocketTimeoutException) -> Unit,
                                   action: () -> Unit) {
        require(timeoutMillis > 0) { "Deadline must be positive" }
        if (closed.get()) throw SessionCancelledException()
        val state = AtomicReference(AttachmentState.ACTIVE)
        val timeoutError = SocketTimeoutException("TIMEOUT: receiver operation exceeded its deadline")
        val timeout = scheduleTimeout(timeoutMillis) {
            if (state.compareAndSet(AttachmentState.ACTIVE, AttachmentState.EXPIRED)) {
                try { onTimeout(timeoutError) } finally { close() }
            }
        }
        try {
            action()
            state.compareAndSet(AttachmentState.ACTIVE, AttachmentState.COMPLETED)
            if (state.get() == AttachmentState.EXPIRED) throw timeoutError
        } catch (error: IOException) {
            state.compareAndSet(AttachmentState.ACTIVE, AttachmentState.COMPLETED)
            if (state.get() == AttachmentState.EXPIRED) {
                if (error !== timeoutError) timeoutError.initCause(error)
                throw timeoutError
            }
            throw error
        } finally {
            state.compareAndSet(AttachmentState.ACTIVE, AttachmentState.COMPLETED)
            timeout.cancel(false)
        }
    }

    private fun scheduleTimeout(delayMillis: Long, action: () -> Unit): ScheduledFuture<*> {
        if (closed.get()) throw SessionCancelledException()
        return try {
            timer.schedule(Runnable(action), delayMillis, TimeUnit.MILLISECONDS)
        } catch (error: RejectedExecutionException) {
            if (closed.get()) throw SessionCancelledException(error)
            throw error
        }
    }

    fun connect(timeoutMillis: Long = 10_000) = connectInternal(timeoutMillis, null, null)

    internal fun connectArmed(timeoutMillis: Long, claim: DiagnosticArmRegistry.Claim,
                              remainingMs: () -> Int) {
        val leaseMillis = (claim.expiresNs - System.nanoTime()) / 1_000_000L
        if (leaseMillis <= 0) throw SocketTimeoutException("TIMEOUT: diagnostic arm expired")
        connectInternal(minOf(timeoutMillis, leaseMillis), claim, remainingMs)
    }

    private fun connectInternal(timeoutMillis: Long, claim: DiagnosticArmRegistry.Claim?,
                                remainingMs: (() -> Int)?) {
        try {
            val liveHelloDeadlineNs = liveHelloGate?.let {
                Math.addExact(System.nanoTime(), Math.multiplyExact(timeoutMillis, 1_000_000L))
            }
            val connectDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            deadline(timeoutMillis) {
                if (liveHelloGate != null) {
                    val helloDeadline = checkNotNull(liveHelloDeadlineNs)
                    prepareControlConnection(helloDeadline)
                    checkCastBeforeHelloWrite()
                    if (System.nanoTime() >= helloDeadline)
                        throw SocketTimeoutException("TIMEOUT: receiver operation exceeded its deadline")
                }
                connectCandidates(connectDeadlineNs)
                val helloRemainingNs = connectDeadlineNs - System.nanoTime()
                if (helloRemainingNs <= 0)
                    throw SocketTimeoutException("TIMEOUT: receiver operation exceeded its deadline")
                controlSocket.soTimeout = ((helloRemainingNs + 999_999L) / 1_000_000L)
                    .coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
                liveHelloGate?.prepareHello(controlSocket)
                val proxy = DiagnosticProxyNegotiation.capability()
                if (claim != null) {
                    val remaining = checkNotNull(remainingMs).invoke()
                    if (remaining !in 1..180_000) throw IOException("TIMEOUT: diagnostic arm expired")
                    proxy.put("offer", JSONObject().put("session", claim.session.toString())
                        .put("pairId", claim.pairId).put("armGeneration", claim.generation.toString())
                        .put("receiverFlags", JSONArray(claim.receiverFlags.sorted()))
                        .put("durationMs", remaining).put("samplePeriodMs", claim.samplePeriodMs))
                }
                val senderHello = Wire.obj(
                    "role" to "sender", "versions" to JSONArray().put(if (v4Control) WireV4.VERSION else Wire.VERSION),
                    "name" to "RedrainCast", "videoRotation" to true, "streamRecovery" to true, "uncappedFps" to true,
                    "streamRecoveryVersion" to StreamRecoveryProtocol.VERSION,
                    "audioRecoveryCommitRevision" to org.screencopy.receiver.protocol.AudioRecoveryCommit.REVISION,
                    "receiverOptions" to ReceiverOptionProtocol.IMPLEMENTED.wireValue(),
                    "diagProxy" to proxy,
                    "sessionTelemetry" to SessionTelemetryProtocol.capability(),
                    "liveDiagnostics" to 1, "liveDiagnosticTail" to 1
                )
                OptionalFeatureProtocol.apply(senderHello, OptionalFeatureProtocol.DIAGNOSTIC_FEATURES)
                diagnosticPrearm?.takeIf { it.owner.get() }?.let {
                    senderHello.put("liveDiagnosticArm", JSONObject().put("id", it.id))
                }
                VideoClockProtocol.offer(senderHello)
                VideoClockProtocol.offerEstimatedAudioLed(senderHello)
                if (!senderVideoEnabled) senderHello.put("audioOnlyVersion", 1)
                sendHello(senderHello, liveHelloDeadlineNs)
                val hello = receive()
                reject(hello)
                if (hello.type != Wire.HELLO || hello.session != 0L)
                    throw IOException("PROTOCOL: receiver HELLO session zero required")
                val json = hello.json()
                try {
                    org.screencopy.receiver.protocol.AudioRecoveryCommit.requireRevision(
                        org.screencopy.receiver.protocol.StrictJson.decode(hello.payload))
                } catch (error: ProtocolException) {
                    throw IOException("${error.code}: ${error.message}", error)
                }
                val offeredAudioOnlyVersion = if (senderVideoEnabled) null else 1
                if (json.has("audioOnlyVersion")) {
                    if (offeredAudioOnlyVersion == null)
                        throw IOException("PROTOCOL: unsolicited audioOnlyVersion acknowledgement")
                    if (json.opt("audioOnlyVersion") !is Int)
                        throw IOException("PROTOCOL: audioOnlyVersion must be an integer")
                    audioOnlyVersion = json.getInt("audioOnlyVersion").also {
                        if (it != offeredAudioOnlyVersion)
                            throw IOException("UNSUPPORTED_CONFIG: This receiver does not support audio-only casting version $offeredAudioOnlyVersion. Update the receiver or enable video.")
                    }
                }
                if (offeredAudioOnlyVersion != null && audioOnlyVersion != offeredAudioOnlyVersion)
                    throw IOException("UNSUPPORTED_CONFIG: This receiver does not support audio-only casting. Update the receiver or enable video.")
                if (claim != null) {
                    val supported = try {
                        DiagnosticProxyNegotiation.supportsReceiver(
                            org.screencopy.receiver.protocol.StrictJson.decode(hello.payload), claim.receiverFlags)
                    } catch (error: org.screencopy.receiver.protocol.ProtocolException) {
                        throw IOException("PROTOCOL: ${error.message}", error)
                    }
                    if (!supported) throw IOException("UNSUPPORTED_CONFIG: receiver does not support requested diagnostics")
                }
                sessionTelemetry = telemetrySupported(org.screencopy.receiver.protocol.StrictJson.decode(hello.payload))
                liveDiagnostics = sessionTelemetry && json.opt("liveDiagnostics") is Int &&
                    json.optInt("liveDiagnostics") == 1
                liveDiagnosticTail = liveDiagnostics && json.opt("liveDiagnosticTail") is Int &&
                    json.optInt("liveDiagnosticTail") == 1
                diagnosticPrearmSupported = liveDiagnostics && json.opt("liveDiagnosticArm") is Int &&
                    json.optInt("liveDiagnosticArm") == 1
                receiverOptions = try {
                    val capabilities = org.screencopy.receiver.protocol.StrictJson.decode(hello.payload)
                    optionalFeatureOffer = OptionalFeatureProtocol.intersect(capabilities,
                        OptionalFeatureProtocol.DIAGNOSTIC_FEATURES)
                    ReceiverOptionProtocol.capabilities(capabilities)
                        .intersect(ReceiverOptionProtocol.IMPLEMENTED)
                } catch (error: org.screencopy.receiver.protocol.ProtocolException) {
                    throw IOException("PROTOCOL: ${error.message}", error)
                }
                val name = Json.string(json, "name")
                if (Json.string(json, "role") != "receiver" || name.isEmpty() || name.length > 80 || name.any(Char::isISOControl))
                    throw IOException("PROTOCOL: invalid receiver HELLO")
                val versions = json.getJSONArray("versions")
                if (versions.length() !in 1..16 || (0 until versions.length()).any { versions.get(it) !is Int })
                    throw IOException("PROTOCOL: invalid version list")
                val requiredVersion = if (v4Control) WireV4.VERSION else Wire.VERSION
                if (if (v4Control) versions.length() != 1 || versions.getInt(0) != requiredVersion
                    else (0 until versions.length()).none { versions.getInt(it) == requiredVersion })
                    throw IOException("VERSION: receiver must support version $requiredVersion")
                if (json.has("videoRotation") && json.opt("videoRotation") !is Boolean)
                    throw IOException("PROTOCOL: videoRotation must be boolean")
                videoRotation = json.opt("videoRotation") == true
                if (json.has("uncappedFps") && json.opt("uncappedFps") !is Boolean)
                    throw IOException("PROTOCOL: uncappedFps must be boolean")
                uncappedFps = json.opt("uncappedFps") == true
                if (json.has("streamRecovery") && json.opt("streamRecovery") !is Boolean)
                    throw IOException("PROTOCOL: streamRecovery must be boolean")
                streamRecovery = json.opt("streamRecovery") == true
                if (json.has("preparedOpusOriginVersion"))
                    throw IOException("PROTOCOL: retired prepared audio capability")
                val recoveryVersion = if (json.has("streamRecoveryVersion")) Json.integer(json, "streamRecoveryVersion") else null
                if (recoveryVersion != null && recoveryVersion <= 0)
                    throw IOException("PROTOCOL: invalid stream recovery version")
                if (streamRecovery && recoveryVersion != StreamRecoveryProtocol.VERSION)
                    throw IOException("UNSUPPORTED_CONFIG: incompatible stream recovery protocol; update the receiver")
                videoClock = try {
                    VideoClockProtocol.acknowledge(json, VideoClockProtocol.IMPLEMENTED, streamRecovery).also { clock ->
                        estimatedAudioLedNegotiated = clock && VideoClockProtocol.estimatedAudioLedSupported(json)
                    }
                } catch (error: org.screencopy.receiver.protocol.ProtocolException) {
                    throw IOException("${error.code}: ${error.message}", error)
                }
                remoteCapability = liveHelloGate?.finishHello(controlSocket, hello.payload, json)
                if (streamRecovery) controlSocket.soTimeout = 0
            }
        } catch (error: Exception) { close(); throw error }
    }

    internal fun selectSessionTelemetry(request: JSONObject) {
        if (request.optJSONObject("audio")?.has("audioOrigin") == true)
            throw IOException("UNSUPPORTED_CONFIG: retired audio origin profile")
        if (sessionTelemetry) request.put("sessionTelemetry", SessionTelemetryProtocol.capability())
        if (liveDiagnostics) request.put("liveDiagnostics", 1)
        if (liveDiagnosticTail) request.put("liveDiagnosticTail", 1)
        if (diagnosticPrearmSupported) diagnosticPrearm?.takeIf { it.owner.get() }?.let {
            requestedDiagnosticPrearm = it
            request.put("liveDiagnosticArm", JSONObject().put("id", it.id))
        }
    }

    internal fun requireVideoClock(settings: Settings): Boolean {
        val estimated = VideoClockProtocol.useEstimatedAudioLed(settings.syncVideoToAudio, estimatedAudioLedNegotiated,
            settings.video, settings.audio, settings.audioSource)
        if (settings.syncVideoToAudio && settings.video && settings.audio && !estimated)
            throw IOException("UNSUPPORTED_CONFIG: Sync video to audio is unavailable. Use playback capture and a compatible receiver, or turn off Sync video to audio.")
        try {
            VideoClockProtocol.requireSelection(videoClock, settings.video, settings.audio)
        } catch (error: org.screencopy.receiver.protocol.ProtocolException) {
            throw IOException("${error.code}: ${error.message}", error)
        }
        return estimated
    }

    internal fun selectVideoClock(request: JSONObject, settings: Settings): Boolean {
        val estimated = requireVideoClock(settings)
        VideoClockProtocol.apply(request, videoClock, settings.video, settings.audio,
            audioLed = estimated, estimated = estimated)
        return estimated
    }

    internal fun requireQueueLimits(settings: Settings) {
        if (settings.video && !receiverOptions.videoQueueLimitMs)
            throw IOException("UNSUPPORTED_CONFIG: receiver does not support video input queue limits; update the receiver")
        if (settings.audio && !receiverOptions.audioQueueLimitMs)
            throw IOException("UNSUPPORTED_CONFIG: receiver does not support audio input queue limits; update the receiver")
    }

    internal fun selectReceiverOptions(request: JSONObject, settings: Settings, playbackStats: Boolean) {
        requireQueueLimits(settings)
        val selected = org.screencopy.receiver.protocol.ReceiverOptions(
            playbackStats = receiverOptions.playbackStats && playbackStats,
            videoQueueLimitMs = RECEIVER_QUEUE_LIMIT_MS.takeIf { settings.video },
            audioQueueLimitMs = RECEIVER_QUEUE_LIMIT_MS.takeIf { settings.audio }
        )
        ReceiverOptionProtocol.apply(request, selected, settings.video, settings.audio)
        selectedReceiverOptions = selected
    }

    internal fun selectDiagnosticProxy(request: JSONObject, claim: DiagnosticArmRegistry.Claim) {
        request.put("diagProxy", JSONObject().put("version", DiagnosticProxyNegotiation.VERSION)
            .put("pairId", claim.pairId).put("armGeneration", claim.generation.toString()))
    }

    internal fun acceptedDiagnosticProxy(acceptance: JSONObject, claim: DiagnosticArmRegistry.Claim):
        DiagnosticProxyNegotiation.Accepted = try {
        DiagnosticProxyNegotiation.accepted(acceptance, DiagnosticProxyNegotiation.Offer(
            claim.session, claim.pairId, claim.generation, claim.receiverFlags, claim.expiresNs, claim.samplePeriodMs))
    } catch (error: org.screencopy.receiver.protocol.ProtocolException) {
        throw IOException("PROTOCOL: ${error.message}", error)
    }

    internal fun acceptedSessionTelemetry(acceptance: JSONObject): Boolean {
        val selected = telemetrySupported(acceptance)
        if (selected && !sessionTelemetry)
            throw IOException("PROTOCOL: unsolicited session telemetry capability")
        return selected
    }

    private fun telemetrySupported(json: JSONObject): Boolean = try {
        SessionTelemetryProtocol.supported(json)
    } catch (error: org.screencopy.receiver.protocol.ProtocolException) {
        throw IOException("PROTOCOL: ${error.message}", error)
    }

    /** Fixed-natural capture always needs presentation metadata, including future display rotations. */
    fun requireVideoRotation() {
        if (!videoRotation)
            throw IOException("UNSUPPORTED_CONFIG: receiver does not support videoRotation metadata required by fixed-natural capture")
    }

    fun requireFpsSupport(maxFps: Int) {
        if (maxFps == 0 && !uncappedFps)
            throw IOException("UNSUPPORTED_CONFIG: receiver does not support uncapped capture FPS; update the receiver or select an explicit Maximum capture FPS")
    }

    fun attach(session: Long, acceptance: Wire.Message, withAudio: Boolean, timeoutMillis: Long = 10_000,
               onFailure: (Exception) -> Unit = {}, onValidated: () -> Unit = {}) =
        attachTracks(session, acceptance, true, withAudio, timeoutMillis, onFailure, onValidated)

    internal fun attachTracks(session: Long, acceptance: Wire.Message, withVideo: Boolean, withAudio: Boolean,
               timeoutMillis: Long = 10_000, onFailure: (Exception) -> Unit = {},
               onValidated: () -> Unit = {}) {
        if (v4Control) throw IOException("PROTOCOL: v4 media requires incarnation-owned track assembly")
        val failureGate = Any()
        var failurePublished = false
        fun publishFailure(error: Exception) = synchronized(failureGate) {
            if (!failurePublished) {
                failurePublished = true
                onFailure(error)
            }
        }
        try {
            attachmentDeadline(timeoutMillis, ::publishFailure) {
                val (token, actual) = validateAcceptance(session, acceptance, withVideo, withAudio)
                activeSession = session
                onValidated()
                for (track in 1..2) {
                    val channel = if (track == 1) "video" else "audio"
                    val socket = sockets[track]
                    connectSocket(socket)
                    Wire.write(socket.outputStream, Wire.control(Wire.HELLO, session,
                        Wire.obj("role" to "media", "channel" to channel, "token" to token)))
                    val ack = Wire.read(socket.inputStream)
                    reject(ack)
                    if (ack.type != Wire.HELLO || ack.session != session || Json.string(ack.json(), "channel") != channel)
                        throw IOException("PROTOCOL: receiver did not attach $channel connection")
                    socket.soTimeout = 0
                }
                attached = true
                if (cacheLiveAdmission)
                    liveAdmission = LiveAdmittedCast(controlSocket, session, token, actual.toSet())
            }
        } catch (error: Exception) {
            // Publish the attachment failure before closing control wakes its concurrent reader.
            try { publishFailure(error) } finally { close() }
            throw error
        }
    }

    private fun validateAcceptance(session: Long, acceptance: Wire.Message, withVideo: Boolean, withAudio: Boolean):
        Pair<String, Set<Int>> {
        reject(acceptance)
        if (session <= 0 || acceptance.session != session || acceptance.type != Wire.SESSION_ACCEPT || attached)
            throw IOException("PROTOCOL: invalid SESSION_ACCEPT")
        val json = acceptance.json()
        val acceptedPayload = try {
            org.screencopy.receiver.protocol.StrictJson.decode(acceptance.payload)
        } catch (error: org.screencopy.receiver.protocol.ProtocolException) {
            throw IOException("PROTOCOL: ${error.message}", error)
        }
        if (json.has("mediaTransport")) throw IOException("PROTOCOL: media transport overrides are not supported")
        val tracks = json.getJSONArray("tracks")
        val actual = (0 until tracks.length()).map {
            if (tracks.get(it) !is Int) throw IOException("PROTOCOL: track must be an integer")
            tracks.getInt(it)
        }.sorted()
        val expected = listOfNotNull(1.takeIf { withVideo }, 2.takeIf { withAudio })
        if (actual.size != actual.toSet().size || actual != expected)
            throw IOException("PROTOCOL: receiver did not accept exactly the requested tracks")
        val selected = selectedReceiverOptions ?: throw IOException("PROTOCOL: sender did not select receiver options")
        try {
            ReceiverOptionProtocol.accepted(acceptedPayload, selected, withVideo, withAudio)
        } catch (error: org.screencopy.receiver.protocol.ProtocolException) {
            throw IOException("${error.code}: ${error.message}", error)
        }
        val token = Json.string(json, "mediaToken")
        if (!token.matches(Regex("[0-9A-Fa-f]{64}"))) throw IOException("PROTOCOL: invalid media connection token")
        acceptedOptionalFeatures = try {
            OptionalFeatureProtocol.intersect(acceptedPayload, negotiatedOptionalFeatures)
        } catch (error: ProtocolException) {
            throw IOException("${error.code}: ${error.message}", error)
        }
        return token to actual.toSet()
    }

    internal fun prepareV4Media(session: Long, acceptance: Wire.Message, settings: Settings, budget: MediaBudget,
                                onFailure: (Exception) -> Unit = { throw it },
                                onTrackUnavailable: (String) -> Unit = { System.err.println(it) },
                                diagnostic: ((String) -> Unit)? = null,
                                attachAdmission: SenderV4Lane.AttachAdmission = SenderV4Lane.AttachAdmission(),
                                requestKeyFrame: () -> Unit): SenderV4Tracks {
        check(v4Control && !closed.get() && !mediaClosed.get() && controlSocket.isConnected)
        try {
            val (token, actual) = validateAcceptance(session, acceptance, settings.video, settings.audio)
            if (acceptance.json().has("audioOrigin"))
                throw IOException("PROTOCOL: retired audio origin profile")
            activeSession = session
            val created = SenderV4Tracks(session, selectedTarget.copy(host = connectedHost), token, budget,
                settings.video, settings.audio, requestKeyFrame, onFailure = onFailure,
                onTrackUnavailable = onTrackUnavailable,
                diagnostic = diagnostic,
                attachAdmission = attachAdmission)
            val installed = synchronized(controlLifecycle) {
                if (closed.get() || mediaClosed.get() || v4Media != null) false else {
                    v4Media = created
                    attached = true
                    if (cacheLiveAdmission)
                        liveAdmission = LiveAdmittedCast(controlSocket, session, token, actual)
                    true
                }
            }
            if (!installed) {
                created.close()
                throw SessionCancelledException()
            }
            return created
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    private fun sendHello(ordinaryFields: JSONObject, liveHelloDeadlineNs: Long?) {
        val gate = liveHelloGate
        if (gate == null) {
            send(Wire.control(Wire.HELLO, 0, ordinaryFields))
            return
        }
        val connection = controlSocket
        synchronized(gates[0]) {
            deadline(10_000) {
                val output = connection.outputStream
                writeCastHello(connection, ordinaryFields, checkCast = {
                    checkConnectionCancellation()
                    checkCastBeforeHelloWrite()
                    if (closed.get() || controlHelloStarted || controlSocket !== connection ||
                        connection.isClosed || !connection.isConnected)
                        throw SessionCancelledException()
                    if (System.nanoTime() >= checkNotNull(liveHelloDeadlineNs))
                        throw SocketTimeoutException("TIMEOUT: receiver operation exceeded its deadline")
                }, admit = {
                    // Admission is synchronous after writer acquisition, not proof of kernel first-byte timing.
                    gate.admitHello(connection)
                }, write = {
                    controlHelloStarted = true
                    writeFrame(output, it)
                })
            }
        }
    }

    fun send(message: Wire.Message) {
        val media = message.type in setOf(Wire.STREAM_CONFIG, Wire.VIDEO_FRAME, Wire.AUDIO_PACKET)
        if (media && v4Control) throw IOException("PROTOCOL: v4 media requires incarnation-owned track assembly")
        val lane = if (media) message.track else 0
        if (media && (!attached || lane !in 1..2 || message.session != activeSession))
            throw IOException("PROTOCOL: media connections are not attached to this session")
        if (message.type == Wire.VIDEO_FRAME && message.flags and 6 != 0 && !videoRotation)
            throw IOException("UNSUPPORTED_CONFIG: receiver did not negotiate videoRotation")
        try {
            synchronized(gates[lane]) {
                if (closed.get()) throw SessionCancelledException()
                if (message.type == Wire.STREAM_CONFIG)
                    dev.redrain.cast.diagnostics.TelemetryRegistry.evidence("sender", message.session, message.track,
                        message.generation, dev.redrain.cast.diagnostics.IncidentEvidence.Stage.CONFIG_WRITING)
                deadline(10_000) {
                    if (message.type == Wire.HELLO) checkConnectionCancellation()
                    writeFrame((if (lane == 0) controlSocket else sockets[lane]).outputStream, message)
                }
            }
        } catch (error: Exception) {
            if (v4Control) try { close() } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
            throw error
        }
        if (message.type == Wire.STREAM_CONFIG)
            dev.redrain.cast.diagnostics.TelemetryRegistry.evidence("sender", message.session, message.track,
                message.generation, dev.redrain.cast.diagnostics.IncidentEvidence.Stage.CONFIG_WRITTEN)
    }

    fun receive(): Wire.Message = receive {}

    internal fun receive(onReadStarted: () -> Unit): Wire.Message {
        val diagnostics = dev.redrain.cast.diagnostics.RemoteDiagnostics.recorder
        val operation = diagnostics.operation("sender", activeSession,
            dev.redrain.cast.diagnostics.DiagnosticKind.TRANSPORT_HEALTH)
        diagnostics.observe("sender", activeSession, dev.redrain.cast.diagnostics.DiagnosticKind.TRANSPORT_HEALTH,
            dev.redrain.cast.diagnostics.DiagnosticStage.BEGIN, operation = operation,
            point = dev.redrain.cast.diagnostics.DiagnosticPoint.READ)
        try {
            onReadStarted()
            return readControl().also {
                diagnostics.observe("sender", activeSession, dev.redrain.cast.diagnostics.DiagnosticKind.TRANSPORT_HEALTH,
                    dev.redrain.cast.diagnostics.DiagnosticStage.COMPLETE, operation = operation,
                    bytes = it.payload.size.toLong(), point = dev.redrain.cast.diagnostics.DiagnosticPoint.READ)
            }
        } catch (error: Exception) {
            diagnostics.observe("sender", activeSession, dev.redrain.cast.diagnostics.DiagnosticKind.TRANSPORT_HEALTH,
                dev.redrain.cast.diagnostics.DiagnosticStage.FAILED, operation = operation,
                point = dev.redrain.cast.diagnostics.DiagnosticPoint.READ)
            if (v4Control) try { close() } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
            throw error
        }
    }

    private fun readControl(): Wire.Message {
        if (!streamRecovery) return readFrame(controlSocket.inputStream).also { message ->
            if (message.type == Wire.STREAM_READY)
                dev.redrain.cast.diagnostics.TelemetryRegistry.evidence("sender", message.session, message.track,
                    message.generation, dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_RECEIVED)
        }
        val expired = AtomicBoolean()
        var timeout: ScheduledFuture<*>? = null
        try {
            val message = readFrame(controlSocket.inputStream) {
                timeout = scheduleTimeout(10_000) { expired.set(true); close() }
            }
            if (expired.get()) throw SocketTimeoutException("TIMEOUT: control frame exceeded its deadline")
            if (message.type == Wire.STREAM_READY)
                dev.redrain.cast.diagnostics.TelemetryRegistry.evidence("sender", message.session, message.track,
                    message.generation, dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_RECEIVED)
            return message
        } catch (error: IOException) {
            if (expired.get()) throw SocketTimeoutException("TIMEOUT: control frame exceeded its deadline").apply { initCause(error) }
            throw error
        } finally { timeout?.cancel(false) }
    }

    private fun readFrame(input: java.io.InputStream, started: () -> Unit = {}): Wire.Message {
        if (!v4Control) return Wire.read(input, started)
        val message = WireV4.read(input, started)
        return Wire.Message(message.type.number, message.flags, message.session, message.track,
            message.generation.toInt(), message.ptsUs, message.payload)
    }

    private fun writeFrame(output: java.io.OutputStream, message: Wire.Message) {
        if (!v4Control) Wire.write(output, message)
        else WireV4.write(output, V4Message(V4Type.entries.first { it.number == message.type },
            message.session, message.track, message.generation.toLong(), message.pts, message.flags, message.payload))
    }

    internal fun watchMedia(track: Int) {
        require(track in 1..2 && attached)
        val count = sockets[track].inputStream.read()
        if (count < 0) throw EOFException("Receiver closed media track $track")
        throw IOException("PROTOCOL: unexpected media track reply")
    }

    internal fun closeMedia() {
        if (!mediaClosed.compareAndSet(false, true)) return
        acceptedOptionalFeatures = emptySet()
        var failure: IOException? = null
        try { v4Media?.close() } catch (error: IOException) { failure = error }
        for (lane in 1..2) try { sockets[lane].close() } catch (error: IOException) {
            if (failure == null) failure = error else failure?.addSuppressed(error)
        }
        failure?.let { throw it }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        optionalFeatureOffer = emptySet()
        acceptedOptionalFeatures = emptySet()
        liveAdmission = null
        remoteCapability = null
        val manager = networkManager
        val callback = networkCallback
        if (manager != null && callback != null) {
            try { manager.unregisterNetworkCallback(callback) }
            catch (error: IllegalArgumentException) {
                android.util.Log.w("ScreenCopySender", "event=CONNECT_NETWORK_CALLBACK_CLEANUP_FAILED", error)
            }
            networkManager = null
            networkCallback = null
        }
        // Join any transfer that checked closed before it was set, then close its exact socket.
        val connection = synchronized(controlLifecycle) { controlSocket }
        try { liveHelloGate?.retireConnection(connection) } finally {
            if (v4Control) {
                try { connection.close() } finally {
                    try { closeMedia() } finally { timer.shutdownNow() }
                }
            } else {
                try { closeMedia() } finally {
                    try { connection.close() } finally { timer.shutdownNow() }
                }
            }
        }
    }

    private fun reject(message: Wire.Message) {
        if (message.type == Wire.REJECT || message.type == Wire.ERROR)
            throw ReceiverReportedFailure(Json.string(message.json(), "code"), Json.string(message.json(), "message"))
    }
}
