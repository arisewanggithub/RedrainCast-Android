package org.screencopy.receiver.net

import dev.redrain.cast.diagnostics.ReceiverTelemetrySession
import dev.redrain.cast.diagnostics.SessionTelemetryProtocol
import org.json.JSONObject
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.Type
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Opt-in control-only evidence. No serialization, subscribers or waiting on producer threads.
 * The owner seals admission after server shutdown, then awaits every registered historical root
 * (including write callbacks and cancellation-safe deadlines) before retiring and draining.
 * Joined means those local producers ended, not peer consumption or native playback cleanup.
 */
internal class ReceiverControlObservation(
    private val capacity: Int = 256,
    private val clock: () -> Long = System::nanoTime
) {
    data class Field<T>(val state: String, val kind: String, val value: T?)
    data class Capability(val outcome: String, val containerKind: String, val selected: Boolean?,
                          val version: Field<Int>, val intervalMs: Field<Int>, val maxBatchBytes: Field<Int>)
    data class Status(val version: Int, val sequence: Long, val atNs: Long, val final: Boolean,
                      val dropped: Long, val coalesced: Long, val omitted: Long, val unsent: Long,
                      val currentRows: Int, val eventsRows: Int, val hasFirstPressure: Boolean,
                      val hasFirstFailure: Boolean)
    data class Terminal(val finalSequence: Field<String>, val cleanupSucceeded: Field<Boolean>,
                        val finalSkipReason: Field<String>)
    data class Record(val ordinal: Long, val localAtNs: Long, val stage: String, val phase: String,
                      val direction: String, val provenance: String, val controlType: String,
                      val validation: String = "valid", val issue: String = "none",
                      val capability: Capability? = null, val status: Status? = null, val terminal: Terminal? = null)
    private val queue = ConcurrentLinkedQueue<Record>()
    private val queued = AtomicInteger()
    private val ordinals = AtomicLong()
    private val producers = AtomicInteger()
    private val sealed = AtomicBoolean()
    private val retired = AtomicBoolean()
    private val failure = AtomicBoolean()
    private val dropped = AtomicLong()
    private val invalid = AtomicLong()
    private val rejected = AtomicLong()
    private val saturated = AtomicBoolean()
    private val joined = CompletableFuture<Void>()
    val completion: CompletableFuture<Void> get() = joined
    val producerSealed: Boolean get() = sealed.get()
    val failed: Boolean get() = failure.get()
    val droppedCount: Long get() = dropped.get()
    val invalidObservationCount: Long get() = invalid.get()
    val rejectedAfterRetireCount: Long get() = rejected.get()
    val countSaturated: Boolean get() = saturated.get()
    val retiredAndDrained: Boolean get() = retired.get() && queued.get() == 0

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

    inner class Producer internal constructor() : AutoCloseable {
        private val closed = AtomicBoolean()
        override fun close() {
            if (closed.compareAndSet(false, true) && producers.decrementAndGet() == 0 && sealed.get())
                joined.complete(null)
        }
    }

    fun producer(): Producer? {
        if (sealed.get()) { lose(rejected); return null }
        producers.incrementAndGet()
        if (sealed.get()) {
            lose(rejected)
            if (producers.decrementAndGet() == 0) joined.complete(null)
            return null
        }
        return Producer()
    }

    fun seal() {
        sealed.set(true)
        if (producers.get() == 0) joined.complete(null)
    }

    fun retire(): Boolean {
        if (!joined.isDone || joined.isCompletedExceptionally) { fail(); return false }
        retired.set(true)
        return true
    }

    fun poll(): Record? = queue.poll()?.also { queued.decrementAndGet() }

    fun connection(socket: Socket): Connection {
        val ordinal = ordinals.incrementAndGet()
        if (ordinal <= 0) lose(invalid)
        return Connection(socket, ordinal)
    }

    inner class Connection internal constructor(private val socket: Socket, val ordinal: Long) {
        fun producer(): Producer? = this@ReceiverControlObservation.producer()
        fun fail() = this@ReceiverControlObservation.fail()
        fun schedule(executor: ScheduledExecutorService, delay: Long, unit: TimeUnit, action: () -> Unit) =
            this@ReceiverControlObservation.schedule(executor, delay, unit, action)
        private fun record(project: (Long) -> Record) {
            if (retired.get() || joined.isDone) { lose(rejected); return }
            try {
                val at = clock()
                require(at >= 0 && ordinal > 0)
                val record = project(at)
                if (queued.incrementAndGet() > capacity) {
                    queued.decrementAndGet()
                    lose()
                } else queue.offer(record)
            } catch (_: Exception) { lose(invalid) }
        }
        fun handshake(stage: String, phase: String, message: Message, selected: Boolean? = null) {
            record { at ->
                require(stage in setOf("helloOffer", "sessionRequest"))
                require(message.type == if (stage == "helloOffer") Type.HELLO else Type.SESSION_REQUEST)
                require(phase in setOf("readCompleted", "validated", "accepted"))
                Record(ordinal, at, stage, phase, "senderToReceiver",
                    if (phase == "readCompleted") "uninspectedWire" else "receivedValidated",
                    if (stage == "helloOffer") "hello" else "sessionRequest",
                    validation = if (phase == "readCompleted") "uninspected" else "valid",
                    capability = if (phase == "readCompleted") null else capability(message.json(), selected))
            }
        }
        fun rejected(stage: String, type: Type) {
            fail()
            record { at -> Record(ordinal, at, stage, "validated", "senderToReceiver", "receivedValidated",
                if (type == Type.HELLO) "hello" else "sessionRequest", "invalid", "protocolRejection") }
        }
        fun written(target: Socket, message: Message) {
            try {
            if (target !== socket) { lose(invalid); return }
            val stage = when (message.type) {
                Type.HELLO -> "helloAck"
                Type.SESSION_ACCEPT -> "sessionAccept"
                Type.REJECT -> "setupReject"
                Type.STATUS -> {
                    if (message.json().optString("state") != "session-telemetry") return
                    "status"
                }
                Type.STOP, Type.SESSION_END, Type.ERROR -> "terminal"
                else -> return
            }
            record { at ->
                val body = message.json()
                if (stage == "terminal" && message.type == Type.ERROR) require(body.opt("fatal") == true)
                Record(ordinal, at, stage, "writeCompleted", "receiverToSender", "localGeneratedValidated",
                    when (message.type) {
                        Type.HELLO -> "hello"
                        Type.SESSION_ACCEPT -> "sessionAccept"
                        Type.REJECT -> "reject"
                        Type.STATUS -> "status"
                        Type.SESSION_END -> "sessionEnd"
                        Type.STOP -> "stop"
                        else -> "error"
                    }, capability = when (stage) {
                        "helloAck" -> capability(body, null)
                        "sessionAccept" -> capability(body, SessionTelemetryProtocol.supported(body))
                        else -> null
                    }, status = if (stage == "status") status(message.payload) else null,
                    terminal = if (stage == "terminal") terminal(body) else null)
            }
            } catch (_: Exception) { lose(invalid) }
        }
    }

    // Cancellation releases only a pending root; a running callback owns its lease until finally.
    fun schedule(executor: ScheduledExecutorService, delay: Long, unit: TimeUnit, action: () -> Unit): ScheduledFuture<*> {
        val lease = producer()
        val state = AtomicInteger()
        val future = try {
            executor.schedule({
                if (state.compareAndSet(0, 1)) try { action() }
                catch (error: Throwable) { fail(); throw error }
                finally { state.set(2); lease?.close() }
            }, delay, unit)
        } catch (error: Throwable) { fail(); lease?.close(); throw error }
        return object : ScheduledFuture<Any?> {
            override fun cancel(interrupt: Boolean): Boolean = future.cancel(interrupt).also { cancelled ->
                if (cancelled && state.compareAndSet(0, 2)) lease?.close()
            }
            override fun isCancelled() = future.isCancelled
            override fun isDone() = future.isDone
            override fun get(): Any? = future.get()
            override fun get(timeout: Long, unit: TimeUnit): Any? = future.get(timeout, unit)
            override fun getDelay(unit: TimeUnit) = future.getDelay(unit)
            override fun compareTo(other: java.util.concurrent.Delayed) = future.compareTo(other)
        }
    }

    companion object {
        private fun <T> absent() = Field<T>("absent", "missing", null)
        private fun unobserved() = Field<Int>("unobserved", "unobserved", null)
        private fun number(value: Int) = Field("value", "number", value.also { require(it > 0) })
        fun capability(body: JSONObject, selected: Boolean?): Capability {
            val supported = SessionTelemetryProtocol.supported(body)
            if (!body.has("sessionTelemetry"))
                return Capability("absent", "missing", selected, unobserved(), unobserved(), unobserved())
            val value = body.getJSONObject("sessionTelemetry")
            val version = number(value.getInt("version"))
            if (version.value != 2)
                return Capability("unsupportedVersion", "object", selected, version, unobserved(), unobserved())
            return Capability(if (supported) "supported" else "unsupportedParameters", "object", selected,
                version, number(value.getInt("intervalMs")), number(value.getInt("maxBatchBytes")))
        }
        fun status(payload: ByteArray): Status {
            val batch = SessionTelemetryProtocol.parse(payload, "receiver")
            require(JSONObject(String(payload, Charsets.UTF_8)).opt("version") == 2)
            return Status(2, batch.sequence, batch.atNs, batch.final, batch.dropped, batch.coalesced,
                batch.omitted, batch.unsent, batch.state.size, batch.events.size,
                batch.firstPressure != null, batch.firstFailure != null)
        }
        fun terminal(body: JSONObject): Terminal {
            val sequence = when {
                !body.has("finalSeq") -> absent()
                body.isNull("finalSeq") -> Field<String>("null", "null", null)
                else -> {
                    val raw = body.get("finalSeq")
                    val value = SessionTelemetryProtocol.number(raw)
                    require(value > 0 && raw == value.toString())
                    Field("value", "string", value.toString())
                }
            }
            val cleanup = if (!body.has("cleanupSucceeded")) absent() else {
                val raw = body.get("cleanupSucceeded")
                require(raw is Boolean)
                Field("value", "boolean", raw)
            }
            val skip = if (!body.has("finalSkipReason")) absent() else {
                val raw = body.get("finalSkipReason")
                require(raw is String && ReceiverTelemetrySession.FinalSkipReason.entries.any { it.name == raw })
                Field("value", "string", raw)
            }
            require(sequence.value == null || skip.value == null)
            return Terminal(sequence, cleanup, skip)
        }
    }
}
