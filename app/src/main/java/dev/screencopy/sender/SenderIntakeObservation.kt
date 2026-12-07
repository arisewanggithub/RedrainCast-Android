package dev.screencopy.sender

import dev.redrain.cast.diagnostics.SenderTelemetrySession
import org.screencopy.receiver.net.ReceiverControlObservation
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Local admission only: the actual reader and outer run must both settle before retirement. */
internal class SenderIntakeObservation(
    private val capacity: Int = 256,
    private val clock: () -> Long = System::nanoTime
) {
    data class Record(val ordinal: Long, val localAtNs: Long, val controlType: String,
                      val status: ReceiverControlObservation.Status? = null,
                      val terminal: ReceiverControlObservation.Terminal? = null)
    private data class Binding(val socket: Socket, val helper: SenderTelemetrySession?, val selected: Boolean, val session: Long)
    private val binding = AtomicReference<Binding?>()
    private val producerStarted = AtomicBoolean()
    private val readerReserved = AtomicBoolean()
    private val readerEntered = AtomicBoolean()
    private val producerSealed = AtomicBoolean()
    private val retired = AtomicBoolean()
    private val failure = AtomicBoolean()
    private val dropped = AtomicLong()
    private val invalid = AtomicLong()
    private val rejected = AtomicLong()
    private val saturated = AtomicBoolean()
    private val count = AtomicInteger()
    private val queue = ConcurrentLinkedQueue<Record>()
    private val readerDone = CompletableFuture<Void>()
    private val producerDone = CompletableFuture<Void>()
    val readerSettlement: CompletableFuture<Void> get() = readerDone.thenApply<Void> { null }
    val producerSettlement: CompletableFuture<Void> get() = producerDone.thenApply<Void> { null }
    val selected: Boolean? get() = binding.get()?.selected
    val connectionOrdinal: Long? get() = binding.get()?.let { 1L }
    val selectionValidated: Boolean get() = binding.get() != null
    val helperBound: Boolean get() = binding.get()?.helper != null
    val failed: Boolean get() = failure.get()
    val sealed: Boolean get() = producerSealed.get()
    val droppedCount: Long get() = dropped.get()
    val invalidObservationCount: Long get() = invalid.get()
    val rejectedAfterRetireCount: Long get() = rejected.get()
    val countSaturated: Boolean get() = saturated.get()
    val retiredAndDrained: Boolean get() = retired.get() && count.get() == 0
    val readerSettlementSucceeded: Boolean get() = readerReserved.get() && readerEntered.get() &&
        readerDone.isDone && !readerDone.isCompletedExceptionally
    val producerCompleted: Boolean get() = producerStarted.get() && sealed &&
        producerDone.isDone && !producerDone.isCompletedExceptionally

    init { require(capacity in 1..4096) }
    fun fail() { failure.set(true) }
    private fun increment(counter: AtomicLong) {
        while (true) {
            val old = counter.get()
            if (old == Long.MAX_VALUE) { saturated.set(true); fail(); return }
            if (counter.compareAndSet(old, old + 1)) return
        }
    }
    private fun lose(counter: AtomicLong? = null) {
        fail()
        increment(dropped)
        counter?.let(::increment)
    }
    fun startProducer() {
        if (!producerStarted.compareAndSet(false, true) || sealed) lose(invalid)
    }
    fun bind(socket: Socket, helper: SenderTelemetrySession?, selected: Boolean, session: Long, accepted: Boolean) {
        if (!producerStarted.get() || sealed || !accepted || !socket.isConnected || socket.isClosed ||
            session <= 0 || selected && helper == null) {
            lose(invalid)
            return
        }
        if (!binding.compareAndSet(null, Binding(socket, helper, selected, session))) lose(invalid)
    }
    fun reserveReader() {
        if (!producerStarted.get() || sealed || !readerReserved.compareAndSet(false, true)) lose(invalid)
    }
    fun enterReader(socket: Socket, helper: SenderTelemetrySession?) {
        if (!readerReserved.get() || !readerEntered.compareAndSet(false, true) || !matches(socket, helper)) lose(invalid)
    }
    fun endReader(returnedNormally: Boolean, clean: Boolean = returnedNormally) {
        if (!readerReserved.get() || !readerEntered.get() || !clean || !returnedNormally) fail()
        if (returnedNormally) readerDone.complete(null)
        else readerDone.completeExceptionally(IllegalStateException("Sender intake reader failed"))
    }
    fun endProducer(returnedNormally: Boolean, clean: Boolean = returnedNormally) {
        if (!producerStarted.get() || !clean || !returnedNormally) fail()
        producerSealed.set(true)
        if (returnedNormally) producerDone.complete(null)
        else producerDone.completeExceptionally(IllegalStateException("Sender intake producer failed"))
    }
    fun retire(): Boolean {
        if (!readerSettlementSucceeded || !producerCompleted) { fail(); return false }
        retired.set(true)
        return true
    }
    fun poll(): Record? = queue.poll()?.also { count.decrementAndGet() }
    private fun matches(socket: Socket, helper: SenderTelemetrySession?): Boolean =
        binding.get()?.let { it.socket === socket && it.helper === helper } == true

    private fun admit(socket: Socket, helper: SenderTelemetrySession?, message: Wire.Message, terminal: Boolean,
                      action: () -> Boolean): Boolean {
        val bound = binding.get()
        val validBinding = matches(socket, helper) && bound?.session == message.session && readerEntered.get()
        if (!validBinding) lose(invalid)
        // Snapshot only bounded metadata, never make admission depend on observation state.
        val payload = if (message.payload.size <= 8192) message.payload.copyOf() else null
        val accepted = try { action() } catch (error: Throwable) { fail(); throw error }
        if (retired.get() || producerCompleted || readerDone.isDone) { lose(rejected); return accepted }
        if (!validBinding) return accepted
        if (bound?.selected == false) {
            if (!terminal || accepted) lose(invalid)
            return accepted
        }
        if (!accepted) { fail(); return false }
        try {
            require(payload != null && bound?.selected == true)
            val at = clock()
            require(at >= 0)
            val type = when (message.type) {
                Wire.STATUS -> "status"
                Wire.SESSION_END -> "sessionEnd"
                Wire.STOP -> "stop"
                Wire.ERROR -> "error"
                else -> throw IllegalArgumentException("Invalid intake type")
            }
            val status = if (terminal) null else ReceiverControlObservation.status(payload)
            val metadata = if (terminal) {
                val json = Wire.parseJson(payload)
                require(message.type != Wire.ERROR || json.opt("fatal") == true)
                ReceiverControlObservation.terminal(json)
            } else null
            require(terminal == (message.type != Wire.STATUS))
            val record = Record(1, at, type, status, metadata)
            if (count.incrementAndGet() > capacity) {
                count.decrementAndGet()
                lose()
            } else queue.offer(record)
        } catch (_: Exception) { lose(invalid) }
        return accepted
    }
    fun status(socket: Socket, helper: SenderTelemetrySession?, message: Wire.Message, action: () -> Boolean): Boolean =
        admit(socket, helper, message, false, action)
    fun terminal(socket: Socket, helper: SenderTelemetrySession?, message: Wire.Message, action: () -> Boolean): Boolean =
        admit(socket, helper, message, true, action)
}
