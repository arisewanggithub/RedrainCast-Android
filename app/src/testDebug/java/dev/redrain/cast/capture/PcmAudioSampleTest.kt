package dev.redrain.cast.capture

import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.AudioFormat
import org.screencopy.receiver.protocol.AudioPacketTiming
import java.io.ByteArrayOutputStream

class PcmAudioSampleTest {
    private class Sink : AudioSampleSink {
        val data = ByteArrayOutputStream()
        var started = false
        var finished = false
        var discarded = false
        override fun start(format: AudioFormat) { started = true }
        override fun write(bytes: ByteArray, offset: Int, length: Int) { data.write(bytes, offset, length) }
        override fun silence(frames: Int) { data.write(ByteArray(frames * 4)) }
        override fun finish() { finished = true }
        override fun discard() { discarded = true }
    }

    private val format = AudioFormat("pcm", 48000, 2, ByteArray(0))
    private val sink = Sink()
    private val sample = PcmAudioSample(1_000_000, 0, format, sink)

    private fun packet(pts: Long, frames: Int = 1, value: Int = 7) {
        sample.offer(AccessUnit(pts, ByteArray(frames * 4) { value.toByte() }), 1)
        sample.pump(1)
    }

    @Test fun floorAndNearestOneFrameCadencesNeverOverlapOrInsertPhantomSilence() {
        val timing = AudioPacketTiming("pcm")
        assertEquals(20L, timing.diagnosticDurationUs(ByteArray(4)))
        assertEquals(20L, timing.endPts(0, ByteArray(4)))
        for (rounding in listOf("floor", "nearest")) {
            val sink = Sink()
            val sample = PcmAudioSample(1_000_000, 0, format, sink, packetLimit = 48_000)
            for (frame in 0 until 48000) {
                val relative = if (rounding == "floor") frame * 1_000_000L / 48000
                    else (frame * 1_000_000L + 24000) / 48000
                val value = frame % 127 + 1
                sample.offer(AccessUnit(1_000_000 + relative, ByteArray(4) { value.toByte() }), 1)
                sample.pump(1)
                assertEquals("$rounding frame $frame", null, sample.result.takeUnless { it == "COMPLETE" })
            }
            assertTrue(sink.started)
            assertTrue(sink.finished)
            assertFalse(sink.discarded)
            assertEquals("COMPLETE", sample.result)
            assertEquals(48000L, sample.metadata().getLong("packets"))
            assertEquals(0, sample.metadata().getInt("silenceFrames"))
            assertEquals(1_000_000L, sample.metadata().getLong("firstPtsUs"))
            val data = sink.data.toByteArray()
            assertEquals(192000, data.size)
            for (frame in 0 until 48000) assertEquals((frame % 127 + 1).toByte(), data[frame * 4])
        }
    }

    @Test fun defaultPacketLimitStillRejectsThe9001stPacket() {
        for (frame in 0 until 9000) packet(frame * 1_000_000L / 48000)
        assertNull(sample.result)
        packet(9000 * 1_000_000L / 48000)
        assertEquals("PACKET_COUNT_LIMIT", sample.result)
        assertTrue(sink.discarded)
    }

    @Test fun realOverlapFailsEvenWhenReceiverDurationFloors() {
        for ((frames, nextPts) in listOf(1 to 0L, 1 to 19L, 2 to 40L, 3 to 61L, 6 to 124L)) {
            val sink = Sink()
            val sample = PcmAudioSample(1_000_000, 0, format, sink)
            sample.offer(AccessUnit(1_000_000, ByteArray(frames * 4) { 7 }), 1)
            sample.pump(1)
            sample.offer(AccessUnit(1_000_000 + nextPts, ByteArray(4) { 9 }), 2)
            sample.pump(2)
            assertEquals("frames=$frames next=$nextPts", "UNSUPPORTED_PTS", sample.result)
            assertTrue(sink.discarded)
            assertFalse(sink.finished)
            assertEquals(1L, sample.metadata().getLong("packets"))
            assertEquals(0, sample.metadata().getInt("silenceFrames"))
        }
    }

    @Test fun cumulativeFramePositionDetectsOverlapDespiteLocallyFlooredEndpoints() {
        for (frame in 0..13) packet(frame * 20L)
        assertEquals("UNSUPPORTED_PTS", sample.result)
        assertEquals(13L, sample.metadata().getLong("packets"))
        assertEquals(0, sample.metadata().getInt("silenceFrames"))
    }

    @Test fun mixedRoundingAndVariablePacketLengthsKeepTheirCumulativeFramePositions() {
        var frame = 0
        var packets = 0
        for (frames in List(100) { listOf(1, 2, 3, 5, 6, 7)[it % 6] }) {
            val relative = if (packets % 2 == 0) frame * 1_000_000L / 48000
                else (frame * 1_000_000L + 24000) / 48000
            packet(relative, frames)
            assertNull(sample.result)
            frame += frames
            packets++
        }
        packet(1_000_000)
        assertEquals("COMPLETE", sample.result)
        assertEquals(packets.toLong(), sample.metadata().getLong("packets"))
        assertEquals(48000 - frame, sample.metadata().getInt("silenceFrames"))
    }

    @Test fun switchingRoundingAtFractionalBoundariesDoesNotInventOverlap() {
        packet(0, frames = 3)
        packet(63, frames = 6)
        packet(187)
        assertNull(sample.result)
        assertEquals(3L, sample.metadata().getLong("packets"))
        assertEquals(0, sample.metadata().getInt("silenceFrames"))
    }

    @Test fun genuineGapsArePaddedOnCumulativeFrameBoundaries() {
        packet(0, value = 7)
        packet(100, value = 9)
        packet(1_000_000)
        assertEquals("COMPLETE", sample.result)
        assertEquals(2L, sample.metadata().getLong("packets"))
        assertEquals(47998, sample.metadata().getInt("silenceFrames"))
        val data = sink.data.toByteArray()
        assertEquals(192000, data.size)
        assertEquals(7.toByte(), data[0])
        assertTrue(data.copyOfRange(4, 20).all { it == 0.toByte() })
        assertEquals(9.toByte(), data[20])
        assertTrue(data.copyOfRange(24, data.size).all { it == 0.toByte() })
    }
}
