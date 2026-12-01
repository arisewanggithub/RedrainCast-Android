package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.screencopy.receiver.protocol.StrictJson
import java.util.Base64

/** Bounded raw record chunks for an admitted-session transport, not live-summary v1 frames. */
internal object LiveDiagnosticChunks {
    const val CHUNK_BYTES = 2048
    const val RECORD_BYTES = 12_000
    private val encoder = Base64.getEncoder()
    private val decoder = Base64.getDecoder()

    data class Chunk(val session: Long, val captureId: String, val sequence: Long,
                     val offset: Int, val total: Int, val bytes: ByteArray)

    fun chunk(session: Long, captureId: String, sequence: Long, record: ByteArray, offset: Int): JSONObject {
        require(session > 0 && sequence > 0 && record.size in 1..RECORD_BYTES)
        LiveSummaryWire.identifier(captureId)
        require(offset in 0 until record.size)
        val end = minOf(offset + CHUNK_BYTES, record.size)
        return JSONObject().put("session", session.toString()).put("captureId", captureId)
            .put("seq", sequence.toString()).put("offset", offset).put("total", record.size)
            .put("data", encoder.encodeToString(record.copyOfRange(offset, end)))
    }

    fun parse(value: JSONObject): Chunk {
        require(value.keys().asSequence().toSet() ==
            setOf("session", "captureId", "seq", "offset", "total", "data"))
        val session = LiveSummaryWire.positive(value.opt("session"))
        val capture = LiveSummaryWire.identifier(value.opt("captureId"))
        val sequence = LiveSummaryWire.positive(value.opt("seq"))
        val offset = value.opt("offset") as? Int ?: throw IllegalArgumentException("Invalid offset")
        val total = value.opt("total") as? Int ?: throw IllegalArgumentException("Invalid total")
        require(total in 1..RECORD_BYTES && offset in 0 until total)
        val encoded = value.opt("data") as? String ?: throw IllegalArgumentException("Invalid chunk")
        require(encoded.length <= ((CHUNK_BYTES + 2) / 3) * 4)
        val data = decoder.decode(encoded)
        require(data.size == minOf(CHUNK_BYTES, total - offset) && encoder.encodeToString(data) == encoded)
        return Chunk(session, capture, sequence, offset, total, data)
    }

    class Assembly(private val session: Long, private val captureId: String, private val role: String = "receiver",
                   private val current: () -> Boolean) {
        private var sequence = 0L
        private var lastSequence = 0L
        private var position = 0
        private var data: ByteArray? = null

        fun accept(frame: JSONObject): ByteArray? {
            if (!current()) throw DiagnosticError("SESSION_ENDED")
            val chunk = parse(frame)
            require(chunk.session == session && chunk.captureId == captureId)
            if (data == null) {
                require(chunk.offset == 0 && chunk.sequence > lastSequence)
                sequence = chunk.sequence
                data = ByteArray(chunk.total)
                position = 0
            }
            val output = checkNotNull(data)
            require(chunk.sequence == sequence && chunk.offset == position && chunk.total == output.size)
            chunk.bytes.copyInto(output, position)
            position += chunk.bytes.size
            if (!current()) {
                data = null
                throw DiagnosticError("SESSION_ENDED")
            }
            if (position != output.size) return null
            val record = StrictJson.decode(output, maxDepth = DiagnosticProxyWire.FETCH_DEPTH, trackSizes = false)
            require(record.opt("role") == role &&
                LiveSummaryWire.positive(record.opt("session")) == session &&
                LiveSummaryWire.identifier(record.opt("captureId")) == captureId &&
                LiveSummaryWire.positive(record.opt("seq")) == sequence)
            lastSequence = sequence
            data = null
            return output
        }
    }
}
