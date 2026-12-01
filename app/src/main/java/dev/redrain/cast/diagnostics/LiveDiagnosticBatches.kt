package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.screencopy.receiver.protocol.StrictJson
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater

/** Compression runs only on diagnostic workers; both encoded and expanded work are bounded. */
internal object LiveDiagnosticBatches {
    const val RECORDS = 128
    const val RAW_BYTES = 64 * 1024
    const val ENCODED_BYTES = 4096

    fun encode(records: List<ByteArray>): JSONObject? {
        var selected = records.take(RECORDS)
        while (selected.size >= 8) {
            val rawSize = selected.sumOf { it.size + 1 }
            if (rawSize > RAW_BYTES) { selected = selected.take(selected.size / 2); continue }
            val raw = ByteArrayOutputStream(rawSize)
            selected.forEach { raw.write(it); raw.write(10) }
            val compressor = Deflater(Deflater.BEST_SPEED)
            val compressed = ByteArray(ENCODED_BYTES + 1)
            val size = try {
                compressor.setInput(raw.toByteArray())
                compressor.finish()
                val count = compressor.deflate(compressed)
                if (compressor.finished()) count else ENCODED_BYTES + 1
            } finally { compressor.end() }
            if (size > ENCODED_BYTES) { selected = selected.take(selected.size / 2); continue }
            val first = JSONObject(String(selected.first(), Charsets.UTF_8))
            val last = JSONObject(String(selected.last(), Charsets.UTF_8))
            return JSONObject().put("session", first.getString("session"))
                .put("captureId", first.getString("captureId")).put("firstSeq", first.getString("seq"))
                .put("lastSeq", last.getString("seq")).put("count", selected.size).put("rawBytes", rawSize)
                .put("data", Base64.getEncoder().encodeToString(compressed.copyOf(size)))
        }
        return null
    }

    fun validateEnvelope(batch: JSONObject, session: Long, capture: String): Long {
        require(batch.keys().asSequence().toSet() ==
            setOf("session", "captureId", "firstSeq", "lastSeq", "count", "rawBytes", "data"))
        require(LiveSummaryWire.positive(batch.opt("session")) == session && batch.opt("captureId") == capture)
        val count = batch.opt("count") as? Int ?: throw IllegalArgumentException("Invalid count")
        val rawBytes = batch.opt("rawBytes") as? Int ?: throw IllegalArgumentException("Invalid size")
        require(count in 8..RECORDS && rawBytes in 1..RAW_BYTES)
        val first = LiveSummaryWire.positive(batch.opt("firstSeq"))
        val last = LiveSummaryWire.positive(batch.opt("lastSeq"))
        require(last >= first && last - first >= count - 1L)
        val encoded = batch.opt("data") as? String ?: throw IllegalArgumentException("Invalid data")
        require(encoded.length <= ((ENCODED_BYTES + 2) / 3) * 4)
        val compressed = Base64.getDecoder().decode(encoded)
        require(compressed.size <= ENCODED_BYTES && Base64.getEncoder().encodeToString(compressed) == encoded)
        return first
    }

    fun decode(batch: JSONObject, session: Long, capture: String, role: String): List<JSONObject> {
        validateEnvelope(batch, session, capture)
        val count = batch.getInt("count")
        val rawBytes = batch.getInt("rawBytes")
        val compressed = Base64.getDecoder().decode(batch.getString("data"))
        val inflater = Inflater()
        val raw = ByteArray(rawBytes + 1)
        val size = try {
            inflater.setInput(compressed)
            var position = 0
            while (!inflater.finished() && position < raw.size) {
                val n = inflater.inflate(raw, position, raw.size - position)
                require(n > 0)
                position += n
            }
            require(inflater.finished() && inflater.remaining == 0)
            position
        } finally { inflater.end() }
        require(size == rawBytes && raw[size - 1] == 10.toByte())
        val lines = String(raw, 0, size - 1, Charsets.UTF_8).split('\n', limit = RECORDS + 1)
        require(lines.size == count)
        var previous = 0L
        val records = lines.map {
            val bytes = it.toByteArray(Charsets.UTF_8)
            require(bytes.size in 1..LiveDiagnosticChunks.RECORD_BYTES)
            val record = StrictJson.decode(bytes, maxDepth = DiagnosticProxyWire.FETCH_DEPTH, trackSizes = false)
            val sequence = LiveSummaryWire.positive(record.opt("seq"))
            require(sequence > previous && record.opt("captureId") == capture &&
                record.opt("role") == role && LiveSummaryWire.positive(record.opt("session")) == session)
            previous = sequence
            record
        }
        require(records.first().opt("seq") == batch.opt("firstSeq") &&
            records.last().opt("seq") == batch.opt("lastSeq"))
        return records
    }
}
