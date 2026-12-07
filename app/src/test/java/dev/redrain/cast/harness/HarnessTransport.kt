package dev.redrain.cast.harness

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal class HarnessFailure(val code: String) : Exception(code)

internal data class HarnessIdentity(val run: String, val scenario: String, val id: String) {
    fun event(name: String) = JSONObject().put("run", run).put("scenario", scenario)
        .put("id", id).put("event", name).put("mode", "modeled")

    companion object {
        fun from(json: JSONObject): HarnessIdentity {
            fun field(name: String): String {
                val value = json.opt(name) as? String ?: throw HarnessFailure("INVALID_COMMAND")
                if (!value.matches(Regex("[A-Za-z0-9._-]{1,80}")))
                    throw HarnessFailure("INVALID_COMMAND")
                return value
            }
            return HarnessIdentity(field("run"), field("scenario"), field("id"))
        }
    }
}

internal class HarnessCommands(private val input: InputStream) {
    private var lines = 0
    private var bytes = 0

    fun next(): JSONObject? {
        val line = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) {
                if (line.size() == 0) return null
                throw HarnessFailure("TRUNCATED_COMMAND")
            }
            if (++bytes > MAX_INPUT_BYTES) throw HarnessFailure("INPUT_OVERFLOW")
            if (value == 10) break
            if (line.size() == MAX_LINE_BYTES) throw HarnessFailure("LINE_OVERFLOW")
            line.write(value)
        }
        if (++lines > MAX_COMMANDS) throw HarnessFailure("COMMAND_OVERFLOW")
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(line.toByteArray())).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw HarnessFailure("INVALID_UTF8")
        }
        return try {
            dev.screencopy.sender.Wire.parseJson(text.toByteArray(Charsets.UTF_8))
        } catch (_: java.io.IOException) {
            throw HarnessFailure("INVALID_COMMAND")
        }
    }

    companion object {
        const val MAX_LINE_BYTES = 16_384
        const val MAX_COMMANDS = 64
        const val MAX_INPUT_BYTES = 1_048_576
    }
}

/** Playback callbacks only enqueue; the process owner performs serialization and pipe writes. */
internal class HarnessEvents(private val output: OutputStream, private val capacity: Int = 256,
                             private val wake: () -> Unit = {}) {
    private val pending = ConcurrentLinkedQueue<JSONObject>()
    private val queued = AtomicInteger()
    val failure = AtomicReference<String?>()
    private var events = 0
    private var bytes = 0
    private var terminal = false

    fun offer(event: JSONObject) {
        if (queued.incrementAndGet() > capacity) {
            queued.decrementAndGet()
            failure.compareAndSet(null, "EVENT_QUEUE_OVERFLOW")
        } else pending.offer(event)
        wake()
    }

    fun drain() {
        while (true) {
            val event = pending.poll() ?: break
            queued.decrementAndGet()
            write(event, false)
        }
    }

    fun terminal(identity: HarnessIdentity, ok: Boolean, code: String) {
        if (terminal) return
        terminal = true
        // A failed queue is not drained: reserve one bounded best-effort terminal record.
        write(identity.event("terminal").put("ok", ok).put("code", code)
            .put("recovery", "untested"), true)
    }

    private fun write(event: JSONObject, terminal: Boolean) {
        val encoded = (event.toString() + "\n").toByteArray(Charsets.UTF_8)
        if (!terminal && (encoded.size > HarnessCommands.MAX_LINE_BYTES ||
                ++events > MAX_EVENTS || bytes + encoded.size > MAX_OUTPUT_BYTES - HarnessCommands.MAX_LINE_BYTES)) {
            failure.compareAndSet(null, "EVENT_OUTPUT_OVERFLOW")
            return
        }
        bytes += encoded.size
        output.write(encoded)
        output.flush()
    }

    companion object {
        const val MAX_EVENTS = 4096
        const val MAX_OUTPUT_BYTES = 1_048_576
    }
}
