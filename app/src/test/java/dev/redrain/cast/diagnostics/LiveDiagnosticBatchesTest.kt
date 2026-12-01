package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class LiveDiagnosticBatchesTest {
    private fun records() = (1..128).map {
        JSONObject().put("session", "12").put("captureId", "capture").put("role", "receiver")
            .put("seq", it.toString()).put("kind", "SESSION").put("data", JSONObject().put("count", it))
            .toString().toByteArray(Charsets.UTF_8)
    }

    @Test fun batchRoundTripPreservesAllRecordsAndBounds() {
        val input = records()
        val encoded = checkNotNull(LiveDiagnosticBatches.encode(input))
        val decoded = LiveDiagnosticBatches.decode(encoded, 12, "capture", "receiver")
        assertEquals(input.size, decoded.size)
        input.zip(decoded).forEach { (raw, record) -> assertEquals(String(raw, Charsets.UTF_8), record.toString()) }
        assertTrue(encoded.toString().toByteArray(Charsets.UTF_8).size < 8192)
    }

    @Test fun malformedCompressionBoundsIdentityOrderingAndTrailingBytesAreRejected() {
        val valid = checkNotNull(LiveDiagnosticBatches.encode(records()))
        val compressed = Base64.getDecoder().decode(valid.getString("data"))
        for (invalid in listOf(
            JSONObject(valid.toString()).put("count", 129),
            JSONObject(valid.toString()).put("rawBytes", 65537),
            JSONObject(valid.toString()).put("rawBytes", 1),
            JSONObject(valid.toString()).put("captureId", "replacement"),
            JSONObject(valid.toString()).put("firstSeq", "2"),
            JSONObject(valid.toString()).put("data", Base64.getEncoder().encodeToString(compressed + 1.toByte())),
            checkNotNull(LiveDiagnosticBatches.encode(records().reversed()))
        )) {
            assertThrows(Exception::class.java) {
                LiveDiagnosticBatches.decode(invalid, 12, "capture", "receiver")
            }
        }
    }

    @Test fun oversizedRecordsFallBackToChunkTransport() {
        assertNull(LiveDiagnosticBatches.encode(List(8) { ByteArray(12_000) }))
        assertNull(LiveDiagnosticBatches.encode(records().take(7)))
    }
}
