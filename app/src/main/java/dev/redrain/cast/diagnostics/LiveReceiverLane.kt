package dev.redrain.cast.diagnostics

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor

/**
 * Dedicated receiver diagnostic TCP only. The platform owner supplies an already-bound verified
 * raw-FD listener. Kernel I/O and exact FD-generation ownership belong exclusively to LiveNativeIo.
 */
internal class LiveReceiverLane(
    private val registry: LiveReceiverAdmissionRegistry,
    private val featureAvailable: () -> Boolean = { LiveSummaryFeature.available },
    private val clock: () -> Long?
) : AutoCloseable {
    sealed class Read {
        class Frame(val bytes: ByteArray, val deadlineNs: Long? = null) : Read()
        object Idle : Read()
        object Eof : Read()
    }
    interface Io : AutoCloseable {
        val identity: Any
        fun handshake(deadlineNs: Long, current: () -> Boolean): ByteArray?
        /** Idle preserves the one bounded partial frame and its original first-byte deadline. */
        fun frame(deadlineNs: Long, current: () -> Boolean): Read
        fun write(bytes: ByteArray, deadlineNs: Long, current: () -> Boolean): Boolean
        fun watchdog(deadlineNs: Long) {}
        fun onClosed(fence: () -> Unit) {}
    }

    private val connectionFence = Any()
    private val connections = HashSet<Io>()
    private var provisional: Io? = null
    private var active: Io? = null
    private var listener: LiveNativeListener? = null
    private var proof: LiveReceiverAdmissionRegistry.ListenerProof? = null
    private var acceptWorker: java.util.concurrent.ExecutorService? = null
    private var workers: ThreadPoolExecutor? = null
    private var watchdogs: ScheduledThreadPoolExecutor? = null
    private var starting = false
    @Volatile private var closed = false
    val readyProof: LiveReceiverAdmissionRegistry.ListenerProof?
        get() = synchronized(connectionFence) { if (closed) null else proof }

    class BoundListener(val listener: LiveNativeListener, val ready: ReadyLiveListener)

    /** The verified platform factory owns interface/network/exclusive binding and proof issuance. */
    fun start(bindVerified: () -> BoundListener?): Boolean {
        if (!featureAvailable() || closed) return false
        val bound = try { bindVerified() } catch (_: Exception) { null } ?: return false
        val proof = LiveReceiverAdmissionRegistry.listenerProof(bound.ready)
        val started = start(bound.listener, proof)
        if (!started) {
            try { proof.retire() } finally { bound.listener.close() }
        }
        return started
    }

    /** A verified listener is still required when the feature is available. */
    fun start(native: LiveNativeListener, ready: LiveReceiverAdmissionRegistry.ListenerProof): Boolean {
        if (!featureAvailable() || closed) return false
        if (!LiveReceiverAdmissionRegistry.issuedListener(ready)) return false
        val mayStart = synchronized(connectionFence) {
            if (closed || listener != null || starting) false else { starting = true; true }
        }
        if (!mayStart) return false
        try {
            try {
                val now = clock() ?: return false
                val snapshot = ready.snapshot(now) ?: return false
                if (!native.isOpen() || snapshot.listener !== native.identity || snapshot.port !in 1..65535 ||
                    !liveUnicastIpv4(snapshot.localAddress) || snapshot.interfaceIndex <= 0) return false
                if (!LiveReceiverAdmissionRegistry.claimListener(ready, this, now)) return false
            } catch (_: Exception) { return false }
            var pool: ThreadPoolExecutor? = null
            var timers: ScheduledThreadPoolExecutor? = null
            var accept: java.util.concurrent.ExecutorService? = null
            try {
                val createdPool = ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                    ArrayBlockingQueue<Runnable>(2))
                pool = createdPool
                val createdTimers = ScheduledThreadPoolExecutor(1)
                timers = createdTimers
                createdTimers.removeOnCancelPolicy = true
                val createdAccept = Executors.newSingleThreadExecutor()
                accept = createdAccept
                val accepted = synchronized(connectionFence) {
                    if (listener != null || closed) false
                    else {
                        listener = native
                        proof = ready
                        workers = createdPool
                        watchdogs = createdTimers
                        acceptWorker = createdAccept
                        true
                    }
                }
                if (!accepted) {
                    createdAccept.shutdownNow()
                    createdPool.shutdownNow()
                    createdTimers.shutdownNow()
                    try { ready.retire() } finally { native.close() }
                    return false
                }
                createdAccept.execute { acceptLoop(native, ready, createdPool, createdTimers) }
                return true
            } catch (_: Exception) {
                accept?.shutdownNow()
                pool?.shutdownNow()
                timers?.shutdownNow()
                try { ready.retire() } finally { native.close() }
                close()
                return false
            }
        } finally {
            synchronized(connectionFence) { starting = false }
        }
    }

    private fun acceptLoop(
        native: LiveNativeListener, ready: LiveReceiverAdmissionRegistry.ListenerProof,
        pool: ThreadPoolExecutor, timers: ScheduledThreadPoolExecutor
    ) {
        try {
            var previousNs: Long? = null
            while (!closed && native.isOpen()) {
                val now = clock() ?: break
                if (previousNs?.let { LiveSummaryWire.elapsed(it, now) == null } == true) break
                previousNs = now
                if (ready.snapshot(now)?.listener !== native.identity) break
                val acceptDeadline = LiveReceiverAdmissionRegistry.deadline(now, 100_000_000L)
                val accepted = native.accept(acceptDeadline) {
                    val time = clock()
                    time != null && !closed && time < acceptDeadline &&
                        LiveSummaryWire.elapsed(now, time) != null &&
                        ready.snapshot(time)?.listener === native.identity
                } ?: continue
                val completedNs = clock()
                if (completedNs == null || LiveSummaryWire.elapsed(now, completedNs) == null) {
                    accepted.close(); break
                }
                if (accepted.listenerIdentity !== native.identity) { accepted.close(); continue }
                if (!registry.claimConnection(accepted.identity)) { accepted.close(); continue }
                val io = try {
                    DuplexIo(accepted, clock, timers,
                        LiveReceiverAdmissionRegistry.deadline(now, 5_000_000_000L))
                } catch (_: Exception) {
                    registry.releaseConnection(accepted.identity)
                    accepted.close()
                    continue
                }
                val allowed = synchronized(connectionFence) {
                    if (closed || provisional != null || connections.size >= 2) false
                    else { provisional = io; connections.add(io); true }
                }
                if (!allowed) {
                    registry.releaseConnection(io.identity)
                    io.close()
                    continue
                }
                try {
                    pool.execute {
                        try {
                            // A pre-accept sample is conservative; delayed callbacks cannot gain extra time.
                            serve(io, ready, now) {
                                synchronized(connectionFence) {
                                    if (closed || provisional !== io || active != null) false
                                    else { provisional = null; active = io; true }
                                }
                            }
                        } finally {
                            synchronized(connectionFence) {
                                connections.remove(io)
                                if (provisional === io) provisional = null
                                if (active === io) active = null
                            }
                            registry.releaseConnection(io.identity)
                            io.close()
                        }
                    }
                } catch (_: Exception) {
                    synchronized(connectionFence) {
                        connections.remove(io)
                        if (provisional === io) provisional = null
                    }
                    registry.releaseConnection(io.identity)
                    io.close()
                }
            }
        } catch (_: Exception) {
            // Diagnostic-only retirement; no cast or media socket is owned here.
        } finally { close() }
    }

    /** Injectable complete-byte transport for deterministic tests; no listener or socket is created. */
    internal fun serve(
        io: Io, ready: LiveReceiverAdmissionRegistry.ListenerProof, acceptedNs: Long,
        reserved: () -> Boolean = { true }
    ) {
        var reservation: LiveReceiverAdmissionRegistry.Reservation? = null
        var session: LiveReceiverSession? = null
        var previousNs = acceptedNs
        fun current(deadline: Long): Boolean {
            val now = clock() ?: return false
            if (LiveSummaryWire.elapsed(previousNs, now) == null || now >= deadline) return false
            previousNs = now
            return !closed && ready.snapshot(now)?.listener != null
        }
        try {
            if (!registry.claimConnection(io.identity)) return
            val initialDeadline = LiveReceiverAdmissionRegistry.deadline(acceptedNs, 5_000_000_000L)
            val bytes = io.handshake(initialDeadline) { current(initialDeadline) } ?: return
            if (!current(initialDeadline) || bytes.size < 40) return
            val sessionId = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).getLong(16)
            if (sessionId <= 0) return
            val handshake = LiveSummaryWire.decodeHandshake(bytes, sessionId)
            try {
                reservation = registry.reserve(handshake, io.identity, ready, acceptedNs)
            } catch (error: LiveReceiverAdmissionRegistry.Rejection) {
                val now = clock() ?: return
                val deadline = minOf(initialDeadline, LiveReceiverAdmissionRegistry.deadline(now, 2_000_000_000L))
                val rejection = JSONObject().put("code", error.code).put("message", "diagnostic unavailable")
                io.write(LiveSummaryWire.encodeHandshake(5, sessionId, rejection), deadline) { current(deadline) }
                return
            }
            val handle = checkNotNull(reservation)
            io.onClosed { registry.fence(handle) }
            if (!reserved()) return
            val ackNs = clock() ?: return
            val ackDeadline = minOf(initialDeadline, handle.attachDeadlineNs,
                LiveReceiverAdmissionRegistry.deadline(ackNs, 2_000_000_000L))
            if (!io.write(LiveSummaryWire.encodeHandshake(1, sessionId, handle.ack()), ackDeadline) {
                    current(ackDeadline) && registry.valid(handle, ackDeadline)
                } || !current(ackDeadline) || !registry.valid(handle, ackDeadline)) return
            var attach: JSONObject? = null
            while (attach == null && current(handle.attachDeadlineNs)) {
                when (val read = io.frame(handle.attachDeadlineNs) {
                    current(handle.attachDeadlineNs) && registry.valid(handle, handle.attachDeadlineNs)
                }) {
                    is Read.Frame -> attach = LiveSummaryWire.decodeLengthFrame(read.bytes)
                    Read.Idle -> Unit
                    Read.Eof -> return
                }
            }
            if (attach == null) return
            val live = registry.commitAttach(handle, attach)
            session = live
            live.deadlineChanged = io::watchdog
            live.prepareReady()
            while (live.state != LiveReceiverSession.State.RETIRED) {
                live.pump()
                var write = live.nextWrite()
                while (write != null) {
                    val output = write
                    val deadline = live.writeDeadlineNs()
                    val full = io.write(output.bytes, deadline) {
                        current(deadline) && registry.valid(handle, deadline)
                    }
                    if (!live.completeWrite(output, full)) return
                    write = live.nextWrite()
                }
                val deadline = live.readDeadlineNs()
                when (val read = io.frame(deadline) { current(deadline) && registry.valid(handle, deadline) }) {
                    is Read.Frame -> live.receive(LiveSummaryWire.decodeLengthFrame(read.bytes), read.deadlineNs)
                    Read.Idle -> Unit
                    Read.Eof -> return
                }
            }
        } catch (_: Exception) {
            // Malformed, partial, late or ambiguous outcomes close; never emit a postcommit rejection.
        } finally {
            try { session?.retire() ?: reservation?.let(registry::release) }
            finally {
                registry.releaseConnection(io.identity)
                io.close()
            }
        }
    }

    override fun close() {
        val captured = synchronized(connectionFence) {
            if (closed) return
            closed = true
            connections.toList()
        }
        try { proof?.retire() } catch (_: Exception) {}
        captured.forEach {
            registry.releaseConnection(it.identity)
            try { it.close() } catch (_: Exception) {}
        }
        try { listener?.close() } catch (_: Exception) {}
        acceptWorker?.shutdownNow()
        workers?.shutdownNow()
        watchdogs?.shutdownNow()
    }

    /** Bounded in-memory framing only; the shared native capability owns every kernel operation. */
    private class DuplexIo(
        private val duplex: LiveNativeDuplex, private val clock: () -> Long?,
        private val timers: ScheduledThreadPoolExecutor, initialDeadlineNs: Long
    ) : Io {
        override val identity: Any get() = duplex.identity
        private var partial: ByteBuffer? = null
        private var prefixBytes = 0
        private var frameDeadlineNs: Long? = null
        private var lastNs: Long? = null
        @Volatile private var closed = false
        @Volatile private var closedFence: (() -> Unit)? = null
        private class Watch {
            var generation = 0L
            var future: ScheduledFuture<*>? = null
        }
        private val watchFence = Any()
        private val connectionWatch = Watch()
        private val writeWatch = Watch()

        init {
            watchdog(initialDeadlineNs)
        }
        @Synchronized private fun now(): Long {
            val value = clock() ?: throw IllegalArgumentException("Unavailable clock")
            require(lastNs?.let { LiveSummaryWire.elapsed(it, value) != null } != false)
            lastNs = value
            return value
        }
        override fun handshake(deadlineNs: Long, current: () -> Boolean): ByteArray? {
            while (true) when (val read = read(40, deadlineNs, current)) {
                is Read.Frame -> return read.bytes
                Read.Idle -> Unit
                Read.Eof -> return null
            }
        }
        override fun frame(deadlineNs: Long, current: () -> Boolean): Read = read(4, deadlineNs, current)

        private fun read(prefix: Int, externalDeadline: Long, current: () -> Boolean): Read {
            require(prefix == 4 || prefix == 40)
            if (partial == null) {
                partial = ByteBuffer.allocate(prefix).order(ByteOrder.BIG_ENDIAN)
                prefixBytes = prefix
            }
            require(prefixBytes == prefix)
            var buffer = checkNotNull(partial)
            var until = minOf(externalDeadline, frameDeadlineNs ?: externalDeadline)
            watchdog(until)
            val started = now()
            require(!closed && started < until && current())
            val beforeRead = now()
            val position = buffer.position()
            val count = duplex.read(buffer.array(), position, buffer.remaining(),
                minOf(until, LiveReceiverAdmissionRegistry.deadline(beforeRead, 100_000_000L))) {
                !closed && now() < until && current()
            }
            require(count in -1..buffer.remaining())
            if (count < 0) {
                require(buffer.position() == 0 && frameDeadlineNs == null) { "Partial EOF" }
                return Read.Eof
            }
            if (count == 0) return Read.Idle
            buffer.position(position + count)
            if (frameDeadlineNs == null) frameDeadlineNs =
                LiveReceiverAdmissionRegistry.deadline(beforeRead, 5_000_000_000L)
            until = minOf(until, checkNotNull(frameDeadlineNs))
            watchdog(until)
            require(now() < until && current())
            if (buffer.hasRemaining()) return Read.Idle
            if (buffer.capacity() == prefix) {
                val length = (if (prefix == 40) buffer.getInt(8) else buffer.getInt(0)).toLong() and 0xffffffffL
                require(length in 1..LiveSummaryWire.FRAME_BYTES.toLong())
                val expanded = ByteBuffer.allocate(prefix + length.toInt()).order(ByteOrder.BIG_ENDIAN)
                buffer.flip()
                expanded.put(buffer)
                partial = expanded
                buffer = expanded
                return Read.Idle
            }
            val bytes = buffer.array()
            partial = null
            frameDeadlineNs = null
            watchdog(externalDeadline)
            return Read.Frame(bytes, until)
        }

        override fun write(bytes: ByteArray, deadlineNs: Long, current: () -> Boolean): Boolean {
            require(bytes.size in 1..LiveSummaryWire.FRAME_BYTES + 40)
            val buffer = ByteBuffer.wrap(bytes)
            arm(writeWatch, deadlineNs)
            try {
                while (buffer.hasRemaining()) {
                    val time = now()
                    if (closed || time >= deadlineNs || !current()) return false
                    val count = duplex.write(buffer.array(), buffer.position(), buffer.remaining(),
                        minOf(deadlineNs, LiveReceiverAdmissionRegistry.deadline(time, 100_000_000L))) {
                        !closed && now() < deadlineNs && current()
                    }
                    require(count in 0..buffer.remaining())
                    buffer.position(buffer.position() + count)
                }
                return now() < deadlineNs && current() && !closed
            } finally {
                synchronized(watchFence) {
                    writeWatch.generation = Math.addExact(writeWatch.generation, 1)
                    writeWatch.future?.cancel(false)
                    writeWatch.future = null
                }
            }
        }
        override fun watchdog(deadlineNs: Long) = arm(connectionWatch, deadlineNs)
        override fun onClosed(fence: () -> Unit) {
            closedFence = fence
            if (closed) fence()
        }
        private fun arm(watch: Watch, deadlineNs: Long) {
            val remaining = LiveSummaryWire.elapsed(now(), deadlineNs)
            if (remaining == null || remaining == 0L) { close(); return }
            synchronized(watchFence) {
                if (closed) return
                watch.future?.cancel(false)
                watch.generation = Math.addExact(watch.generation, 1)
                val generation = watch.generation
                watch.future = timers.schedule({ expire(watch, generation, deadlineNs) },
                    remaining, TimeUnit.NANOSECONDS)
            }
        }
        private fun expire(watch: Watch, generation: Long, deadlineNs: Long) {
            val time = try { now() } catch (_: Exception) { close(); return }
            var expired = false
            synchronized(watchFence) {
                if (closed || watch.generation != generation) return
                val remaining = LiveSummaryWire.elapsed(time, deadlineNs)
                if (remaining == null || remaining == 0L) expired = true
                else watch.future = timers.schedule({ expire(watch, generation, deadlineNs) },
                    remaining, TimeUnit.NANOSECONDS)
            }
            if (expired) close()
        }
        override fun close() {
            synchronized(watchFence) {
                if (closed) return
                closed = true
                connectionWatch.future?.cancel(false)
                writeWatch.future?.cancel(false)
            }
            try { closedFence?.invoke() }
            finally { duplex.close() }
        }
    }
}
