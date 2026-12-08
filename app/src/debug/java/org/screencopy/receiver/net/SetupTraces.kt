package org.screencopy.receiver.net

import dev.redrain.cast.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.ProtocolException
import org.screencopy.receiver.protocol.Type
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray

internal object SetupTraces {
    const val CONNECTIONS = 8
    const val RECORDS = 96
    private val next = AtomicLong()
    private val retained = AtomicReferenceArray<Connection>(CONNECTIONS)
    // Locally generated incarnation, not an OS, device, network or protocol identity.
    private val incarnation = java.util.UUID.randomUUID().toString()

    fun open(acceptedNs: Long): SetupTrace {
        val ordinal = next.incrementAndGet()
        val connection = Connection(ordinal, acceptedNs)
        val slot = ((ordinal - 1) % CONNECTIONS).toInt()
        while (true) {
            val previous = retained.get(slot)
            if (previous != null && previous.ordinal > ordinal) {
                connection.finish(SetupTrace.Terminal.EVICTED)
                break
            }
            if (retained.compareAndSet(slot, previous, connection)) {
                previous?.finish(SetupTrace.Terminal.EVICTED)
                break
            }
        }
        return connection
    }

    fun snapshot(): JSONObject = JSONObject()
        .put("schema", 1)
        .put("build", BuildConfig.VERSION_NAME)
        .put("versionCode", BuildConfig.VERSION_CODE)
        .put("debug", true)
        .put("snapshotConsistency", "NON_ATOMIC")
        .put("processIncarnation", incarnation)
        .put("connectionsOpened", next.get())
        .put("connectionLimit", CONNECTIONS)
        .put("recordLimit", RECORDS)
        .put("connections", JSONArray((0 until CONNECTIONS).mapNotNull { retained.get(it) }
            .sortedBy { it.ordinal }.map { it.json() }))

    internal class Connection(val ordinal: Long, private val origin: Long) : SetupTrace {
        private data class Event(val sequence: Long, val us: Long, val frame: Long,
                                 val type: Type?, val session: Long?, val direction: String,
                                 val stage: String, val failure: String?)
        private data class End(val classification: SetupTrace.Terminal, val us: Long)
        private val frames = AtomicLong()
        private val count = AtomicLong()
        private val records = AtomicReferenceArray<Event>(RECORDS)
        private val request = AtomicReference<Long?>()
        private val terminal = AtomicReference<End?>()

        private fun micros() = ((System.nanoTime() - origin) / 1000).coerceAtLeast(0)
        private fun failure(error: Throwable): String = when (error) {
            is SocketTimeoutException -> "TIMEOUT"
            is EOFException -> "EOF_OR_TRUNCATED"
            is ProtocolException -> "PROTOCOL"
            is IOException -> "IO"
            else -> "INTERNAL"
        }
        private fun record(frame: Long, message: Message?, direction: String, stage: String,
                           failure: String? = null) {
            if (terminal.get() != null) return
            val us = micros()
            val sequence = count.incrementAndGet()
            if (sequence <= RECORDS) records.set((sequence - 1).toInt(),
                Event(sequence, us, frame, message?.type, message?.session, direction, stage, failure))
        }
        override fun enqueue(message: Message): Long {
            if (terminal.get() != null) return 0
            val frame = frames.incrementAndGet()
            record(frame, message, "OUT", "ENQUEUE_BEGIN")
            return frame
        }
        override fun queued(frame: Long, message: Message, success: Boolean) {
            if (frame == 0L) return
            record(frame, message, "OUT", if (success) "ENQUEUE_COMPLETE" else "ENQUEUE_FAILED")
        }
        override fun cancelled(frame: Long, message: Message) {
            if (frame != 0L) record(frame, message, "OUT", "CANCELLED")
        }
        override fun writing(frame: Long, message: Message): Long {
            if (terminal.get() != null) return 0
            val correlation = if (frame == 0L) frames.incrementAndGet() else frame
            if (frame == 0L) record(correlation, message, "OUT", "DIRECT_WRITE")
            record(correlation, message, "OUT", "WIRE_BEGIN")
            return correlation
        }
        override fun writeCompleted(frame: Long, message: Message) {
            if (frame == 0L) return
            record(frame, message, "OUT", "WIRE_COMPLETE")
            when (message.type) {
                Type.SESSION_ACCEPT -> finish(SetupTrace.Terminal.ACCEPT_WRITTEN)
                Type.REJECT -> finish(SetupTrace.Terminal.REJECT_WRITTEN)
                Type.ERROR -> finish(SetupTrace.Terminal.ERROR_WRITTEN)
                else -> Unit
            }
        }
        override fun writeFailed(frame: Long, message: Message, error: Throwable) {
            if (frame == 0L) return
            record(frame, message, "OUT", "WIRE_FAILED", failure(error))
            finish(SetupTrace.Terminal.WRITE_FAILED)
        }
        override fun received(message: Message) {
            if (terminal.get() != null) return
            if (message.type == Type.SESSION_REQUEST) request.compareAndSet(null, message.session)
            record(frames.incrementAndGet(), message, "IN", "READ_COMPLETE")
        }
        override fun readFailed(error: Throwable) {
            record(0, null, "IN", "READ_FAILED", failure(error))
        }
        override fun setupFailed(error: Throwable) {
            record(0, null, "LOCAL", "SETUP_FAILED", failure(error))
        }
        override fun finish(classification: SetupTrace.Terminal) {
            terminal.compareAndSet(null, End(classification, micros()))
        }
        fun json(): JSONObject {
            val knownRequest = request.get()
            val attempted = count.get()
            val events = (0 until minOf(attempted, RECORDS.toLong()).toInt()).mapNotNull { records.get(it) }
            val end = terminal.get()
            return JSONObject().put("connection", ordinal)
                .put("requestKnown", knownRequest != null)
                .put("inProgress", end == null)
                .put("terminal", end?.classification?.name ?: "OPEN")
                .put("terminalUs", end?.us ?: JSONObject.NULL)
                .put("truncated", attempted > RECORDS)
                .put("droppedRecords", (attempted - RECORDS).coerceAtLeast(0))
                .put("pendingRecords", minOf(attempted, RECORDS.toLong()) - events.size)
                .put("records", JSONArray(events.map { event ->
                    JSONObject().put("sequence", event.sequence).put("us", event.us)
                        .put("frame", event.frame).put("type", event.type?.number ?: JSONObject.NULL)
                        .put("direction", event.direction).put("stage", event.stage)
                        .put("sessionIsZero", event.session?.let { it == 0L } ?: JSONObject.NULL)
                        .put("sessionMatchesRequest", if (knownRequest == null || event.session == null)
                            JSONObject.NULL else event.session == knownRequest)
                        .put("failure", event.failure ?: JSONObject.NULL)
                }))
                .put("snapshotConcurrent", count.get() != attempted || request.get() != knownRequest ||
                    terminal.get() !== end)
        }
    }
}
