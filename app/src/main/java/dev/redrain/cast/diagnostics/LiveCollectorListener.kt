package dev.redrain.cast.diagnostics

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Dedicated live listener consuming only privately issued, already-bound native handles. */
internal class LiveCollectorListener(
    private val bindings: List<ReadyLiveListener>,
    private val permitted: () -> Boolean,
    private val protocol: (Long, () -> Boolean) -> LiveCollectorProtocol,
    private val onReady: () -> Unit = {},
    private val onUnavailable: () -> Unit = {}
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val accepting = AtomicBoolean()
    private val readyNotified = AtomicBoolean()
    private val unavailableNotified = AtomicBoolean()
    private val peer = AtomicReference<LiveNativeDuplex?>()
    private val listeners = ArrayList<LiveNativeListener>()
    private val ownedBindings = ArrayList<ReadyLiveListener>()
    private val bindingOwner = Any()
    private val consumers = ArrayList<LiveListenerConsumer>()
    private val timer = ScheduledThreadPoolExecutor(1).apply {
        removeOnCancelPolicy = true
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
    }
    val port: Int get() = consumers.firstOrNull()?.current(bindingOwner, System.nanoTime())?.port ?: 0
    val ready: Boolean get() = accepting.get() && bindingCurrent()

    private fun bindingCurrent(): Boolean = !closed.get() && LiveSummaryFeature.available && permitted() &&
        listeners.isNotEmpty() && ownedBindings.indices.all { index ->
            val nowNs = System.nanoTime()
            val snapshot = ownedBindings[index].productionSnapshot(nowNs)
            val claimed = consumers[index].current(bindingOwner, nowNs)
            val listener = listeners[index]
            snapshot != null && claimed != null && listener.isOpen() &&
                snapshot.role == LiveListenerRole.SENDER_COLLECTOR &&
                snapshot.listener === listener && claimed.listener === listener &&
                listener.identity === listener
        }

    init {
        try {
            check(LiveSummaryFeature.available && permitted()) { LiveSummaryFeature.unavailableReason }
            require(bindings.size in 1..4)
            val snapshots = bindings.map { binding ->
                val snapshot = checkNotNull(binding.productionSnapshot(System.nanoTime()))
                require(snapshot.role == LiveListenerRole.SENDER_COLLECTOR)
                val listener = snapshot.listener as? LiveNativeListener
                    ?: throw IllegalArgumentException("Native listener required")
                require(listener.isOpen() && listener.identity === listener)
                snapshot
            }
            require(snapshots.map { it.listener }.distinct().size == snapshots.size)
            require(snapshots.map { it.localAddress }.distinct().size == snapshots.size)
            require(snapshots.map { it.port }.distinct().size == 1)
            bindings.forEachIndexed { index, binding ->
                val consumer = checkNotNull(binding.claimConsumer(bindingOwner, System.nanoTime()))
                ownedBindings.add(binding)
                consumers.add(consumer)
                listeners.add(snapshots[index].listener as LiveNativeListener)
            }
            check(bindingCurrent())
            Thread({ accept() }, "live-collector").apply { isDaemon = true; start() }
        } catch (error: Exception) {
            close()
            notifyUnavailable()
            throw error
        }
    }

    private fun accept() {
        try {
            accepting.set(true)
            if (!ready) return
            // The callback can precede constructor return; its owner must fence late publication.
            if (readyNotified.compareAndSet(false, true) && ready) onReady()
            var index = 0
            while (ready) {
                val listener = listeners[index]
                index = (index + 1) % listeners.size
                val socket = try {
                    listener.accept(Math.addExact(System.nanoTime(), 100_000_000L)) { ready }
                } catch (_: InterruptedIOException) {
                    if (!ready) break
                    continue
                } ?: continue
                val acceptedNs = System.nanoTime()
                if (!ready || socket.listenerIdentity !== listener.identity ||
                    !peer.compareAndSet(null, socket)) {
                    socket.close()
                    continue
                }
                // One worker owns both accept admission and serial serving: at most one child globally.
                serve(socket, acceptedNs)
            }
        } catch (_: Exception) {
            if (!closed.get()) android.util.Log.e("RemoteDiagnostics", "Live collector accept failed")
        } finally {
            val unavailable = !closed.get()
            accepting.set(false)
            close()
            if (unavailable) notifyUnavailable()
        }
    }

    private fun notifyUnavailable() {
        if (!unavailableNotified.compareAndSet(false, true)) return
        try { onUnavailable() }
        catch (_: Exception) { android.util.Log.e("RemoteDiagnostics", "Live collector unavailable observer failed") }
    }

    private fun serve(socket: LiveNativeDuplex, acceptedNs: Long) {
        val alive = AtomicBoolean(true)
        val helloPending = AtomicBoolean(true)
        val generation = AtomicLong()
        var watchdog: ScheduledFuture<*>? = null
        var initialWatchdog: ScheduledFuture<*>? = null
        fun closePeer() {
            alive.set(false)
            try { socket.close() }
            catch (_: Exception) { android.util.Log.e("RemoteDiagnostics", "Live collector close failed") }
        }
        fun deadline(at: Long) {
            val version = generation.incrementAndGet()
            watchdog?.cancel(false)
            val remaining = liveQueueAgeNs(at, System.nanoTime())
            if (remaining == null || remaining == 0L) {
                closePeer()
                return
            }
            watchdog = timer.schedule({
                if (generation.get() == version) closePeer()
            }, remaining, TimeUnit.NANOSECONDS)
        }
        try {
            val initialDeadline = Math.addExact(acceptedNs, 5_000_000_000L)
            val remaining = liveQueueAgeNs(initialDeadline, System.nanoTime())
            if (remaining == null || remaining == 0L) return
            initialWatchdog = timer.schedule({
                if (helloPending.compareAndSet(true, false)) closePeer()
            }, remaining, TimeUnit.NANOSECONDS)
            val connectionValid = {
                alive.get() && ready && peer.get() === socket && socket.isOpen()
            }
            val engine = protocol(acceptedNs, connectionValid)
            LiveCollectorNativeSession(socket, engine, connectionValid, System::nanoTime,
                ::deadline, {
                    helloPending.set(false)
                    initialWatchdog?.cancel(false)
                }).run()
        } catch (_: IOException) {
            android.util.Log.i("RemoteDiagnostics", "Live collector transport ended")
        } catch (_: IllegalArgumentException) {
            android.util.Log.w("RemoteDiagnostics", "Live collector frame rejected")
        } catch (_: Exception) {
            android.util.Log.e("RemoteDiagnostics", "Live collector operation failed")
        } finally {
            generation.incrementAndGet()
            helloPending.set(false)
            initialWatchdog?.cancel(false)
            watchdog?.cancel(false)
            closePeer()
            peer.compareAndSet(socket, null)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        accepting.set(false)
        consumers.forEach { it.retire(bindingOwner) }
        ownedBindings.forEach { it.retire() }
        peer.getAndSet(null)?.let {
            try { it.close() }
            catch (_: Exception) { android.util.Log.e("RemoteDiagnostics", "Live collector close failed") }
        }
        listeners.forEach {
            try { it.close() }
            catch (_: Exception) { android.util.Log.e("RemoteDiagnostics", "Live listener close failed") }
        }
        timer.shutdownNow()
    }
}

/** Pure framing adapter; supplied I/O owns the descriptor and original bounded-operation deadline. */
internal class LiveCollectorNativeSession(
    private val socket: LiveNativeDuplex,
    private val engine: LiveCollectorProtocol,
    private val connectionValid: () -> Boolean,
    private val clock: () -> Long,
    private val armDeadline: (Long) -> Unit,
    private val helloCompleted: () -> Unit
) {
    private var lastNow = clock()
    private fun checkDeadline(deadlineNs: Long) {
        val now = clock()
        if (!connectionValid() || !socket.isOpen() || liveQueueAgeNs(now, lastNow) == null || now >= deadlineNs)
            throw InterruptedIOException("Live collector fenced")
        lastNow = now
    }
    private fun readByte(deadlineNs: Long): Int {
        val byte = ByteArray(1)
        while (true) {
            checkDeadline(deadlineNs)
            val count = socket.read(byte, 0, 1, deadlineNs, connectionValid)
            checkDeadline(deadlineNs)
            require(count in -1..1)
            if (count < 0) return -1
            if (count == 1) return byte[0].toInt() and 255
        }
    }

    fun run() {
        try {
            engine.onConnectionClose { socket.close() }
            engine.onOperationDeadline(armDeadline)
            while (connectionValid() && socket.isOpen() && !engine.closing) {
                val idleDeadline = engine.readDeadlineNs()
                armDeadline(idleDeadline)
                var value = readByte(idleDeadline)
                if (value < 0) break
                val frameDeadline = minOf(idleDeadline, Math.addExact(clock(), 5_000_000_000L))
                armDeadline(frameDeadline)
                val buffer = ByteArrayOutputStream(16_384)
                while (value != 10) {
                    require(value >= 0 && buffer.size() < 16_384) { "Invalid live frame" }
                    buffer.write(value)
                    value = readByte(frameDeadline)
                }
                require(buffer.size() in 1..16_384)
                checkDeadline(frameDeadline)
                armDeadline(Math.addExact(clock(), 5_000_000_000L))
                val response = engine.handle(buffer.toByteArray())
                val writeDeadline = minOf(response.deadlineNs, Math.addExact(clock(), 2_000_000_000L))
                armDeadline(writeDeadline)
                if (!engine.beforeWrite(response)) break
                var offset = 0
                while (offset < response.bytes.size) {
                    checkDeadline(writeDeadline)
                    val count = socket.write(response.bytes, offset, response.bytes.size - offset,
                        writeDeadline, connectionValid)
                    checkDeadline(writeDeadline)
                    require(count in 0..(response.bytes.size - offset))
                    offset += count
                }
                if (!engine.completed(response, fullyWritten = true)) break
                if (response.hello) helloCompleted()
            }
        } finally {
            try { engine.close() } finally { socket.close() }
        }
    }
}
