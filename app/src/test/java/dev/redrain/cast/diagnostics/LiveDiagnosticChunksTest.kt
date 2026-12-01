package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class LiveDiagnosticChunksTest {
    private val capture = "9fc7eead-e71b-4140-a129-6ed4df95faad"
    private fun record(seq: Long, size: Int) = JSONObject().put("role", "receiver").put("session", "12")
        .put("captureId", capture).put("seq", seq.toString()).put("kind", "VIDEO_TIMING")
        .put("data", JSONObject().put("padding", "x".repeat(size))).toString().toByteArray()

    @Test fun largeRecordIsBoundedAndRoundTripsInOrder() {
        val bytes = record(1, 10_000)
        assertTrue(bytes.size > 8192)
        val assembly = LiveDiagnosticChunks.Assembly(12, capture) { true }
        var result: ByteArray? = null
        var offset = 0
        while (offset < bytes.size) {
            val chunk = LiveDiagnosticChunks.chunk(12, capture, 1, bytes, offset)
            assertTrue(chunk.toString().toByteArray().size < 8192)
            result = assembly.accept(chunk)
            offset += LiveDiagnosticChunks.CHUNK_BYTES
        }
        assertArrayEquals(bytes, result)
    }

    @Test fun reorderedDuplicateAndRetiredChunksAreRejected() {
        val bytes = record(2, 5000)
        val owner = AtomicBoolean(true)
        val assembly = LiveDiagnosticChunks.Assembly(12, capture, current = owner::get)
        val first = LiveDiagnosticChunks.chunk(12, capture, 2, bytes, 0)
        val second = LiveDiagnosticChunks.chunk(12, capture, 2, bytes, LiveDiagnosticChunks.CHUNK_BYTES)
        try { assembly.accept(second); fail("Reordered chunk accepted") }
        catch (_: IllegalArgumentException) { }
        assertNull(assembly.accept(first))
        try { assembly.accept(first); fail("Duplicate chunk accepted") }
        catch (_: IllegalArgumentException) { }
        owner.set(false)
        try { assembly.accept(second); fail("Retired owner delivered") }
        catch (error: DiagnosticError) { assertEquals("SESSION_ENDED", error.code) }
    }

    @Test fun assembledRecordIdentityMustMatchFrame() {
        val bytes = record(3, 10)
        val assembly = LiveDiagnosticChunks.Assembly(12, capture) { true }
        val chunk = LiveDiagnosticChunks.chunk(12, capture, 4, bytes, 0)
        try { assembly.accept(chunk); fail("Mismatched record accepted") }
        catch (_: IllegalArgumentException) { }
    }
}
