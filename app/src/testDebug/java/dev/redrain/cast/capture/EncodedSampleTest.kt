package dev.redrain.cast.capture

import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.VideoFormat

class EncodedSampleTest {
    private fun EncodedSample.offer(packet: AccessUnit) = offer(packet, 1)
    private fun nal(type: Int, hevc: Boolean = true, value: Int = 42): ByteArray =
        byteArrayOf(0, 0, 0, 1) + if (hevc) byteArrayOf((type shl 1).toByte(), 1, value.toByte())
        else byteArrayOf(type.toByte(), value.toByte())

    private fun format(hevc: Boolean = true) = VideoFormat(
        if (hevc) "video/hevc" else "video/avc", 640, 360,
        if (hevc) listOf(nal(32) + nal(33) + nal(34)) else listOf(nal(7, false), nal(8, false)), 30)

    private class Sink : SampleSink {
        var starts = 0
        var rotation = -1
        val pts = mutableListOf<Long>()
        val keys = mutableListOf<Boolean>()
        var duration = -1L
        var discarded = false
        var failWrite = false
        override fun start(format: VideoFormat, rotation: Int) { starts++; this.rotation = rotation }
        override fun write(bytes: ByteArray, ptsUs: Long, key: Boolean) {
            if (failWrite) throw IllegalStateException()
            pts.add(ptsUs)
            keys.add(key)
        }
        override fun finish(durationUs: Long) { duration = durationUs }
        override fun discard() { discarded = true }
    }

    @Test fun avcAndHevcWaitForRealIdrNormalizePtsAndPreserveRotation() {
        for (hevc in listOf(false, true)) {
            val sink = Sink()
            val sample = EncodedSample(1_000_000, 0, sink, format(hevc))
            sample.offer(AccessUnit(8_000_000, nal(1, hevc)))
            sample.pump(1)
            assertEquals(0, sink.starts)
            sample.offer(AccessUnit(9_000_000, nal(if (hevc) 19 else 5, hevc), true, 270))
            sample.offer(AccessUnit(9_500_000, nal(1, hevc), false, 270))
            sample.offer(AccessUnit(10_000_000, nal(1, hevc), false, 90))
            sample.pump(2)
            assertEquals("COMPLETE", sample.result)
            assertEquals(listOf(0L, 500_000L), sink.pts)
            assertEquals(listOf(true, false), sink.keys)
            assertEquals(270, sink.rotation)
            assertEquals(1_000_000L, sink.duration)
            assertFalse(sink.discarded)
            assertEquals(0, sample.queuedPacketsForTests())
        }
    }

    @Test fun falseKeyFlagAndHevcCraAreExplicitFailures() {
        for (type in listOf(1, 21)) {
            val sink = Sink()
            val sample = EncodedSample(1_000_000, 0, sink, format())
            sample.offer(AccessUnit(0, nal(type), true))
            sample.pump(1)
            assertEquals("UNSUPPORTED_RANDOM_ACCESS", sample.result)
            assertTrue(sink.discarded)
            assertEquals(0, sink.starts)
        }
    }

    @Test fun missingConfigurationUnsupportedFormatsAndInBandChangesFail() {
        val malformed = listOf(
            format().copy(configuration = listOf(nal(33))),
            format().copy(mime = "video/av01"),
            format().copy(toneMapToSdr = true))
        for (format in malformed) {
            val sink = Sink()
            val sample = EncodedSample(1_000_000, 0, sink, format)
            sample.pump(1)
            assertTrue(sample.done)
            assertTrue(sink.discarded)
        }
        val sink = Sink()
        val sample = EncodedSample(1_000_000, 0, sink, format())
        sample.offer(AccessUnit(0, nal(19), true))
        sample.offer(AccessUnit(100, nal(33, value = 43) + nal(1)))
        sample.pump(1)
        assertEquals("CONFIGURATION_CHANGED", sample.result)
        assertTrue(sink.discarded)
    }

    @Test fun ptsRegressionDuplicatesGapsAndRotationChangesDiscardWholeSample() {
        for ((second, expected) in listOf(
            AccessUnit(999, nal(1)) to "UNSUPPORTED_PTS",
            AccessUnit(1000, nal(1)) to "UNSUPPORTED_PTS",
            AccessUnit(1_001_001, nal(1)) to "UNSUPPORTED_PTS",
            AccessUnit(2000, nal(1), rotation = 90) to "ROTATION_CHANGED")) {
            val sink = Sink()
            val sample = EncodedSample(1_000_000, 0, sink, format())
            sample.offer(AccessUnit(1000, nal(19), true))
            sample.offer(second)
            sample.pump(1)
            assertEquals(expected, sample.result)
            assertTrue(sink.discarded)
            assertEquals(-1L, sink.duration)
        }
    }

    @Test fun queuePacketQueueByteTotalByteAndFrameLimitsAreFailClosed() {
        for ((limit, expected) in listOf("packets" to "QUEUE_OVERFLOW", "queueBytes" to "QUEUE_OVERFLOW",
            "total" to "BYTE_LIMIT", "frame" to "FRAME_LIMIT", "count" to "FRAME_COUNT_LIMIT")) {
            val sink = Sink()
            val sample = EncodedSample(1_000_000, 0, sink, format(),
                byteLimit = if (limit == "total") 5 else EncodedSample.MAX_BYTES,
                queueBytes = if (limit == "queueBytes") 5 else EncodedSample.QUEUE_BYTES,
                queuePackets = if (limit == "packets") 1 else 64,
                packetLimit = if (limit == "count") 1 else 9000)
            sample.offer(AccessUnit(0, if (limit == "frame")
                ByteArray(EncodedSample.MAX_FRAME_BYTES + 1) else nal(19), true))
            sample.offer(AccessUnit(1, nal(1)))
            sample.pump(1)
            assertEquals(expected, sample.result)
            assertTrue(sink.discarded)
            assertEquals(0, sample.queuedPacketsForTests())
        }
    }

    @Test fun deadlinesCancellationAndIoFailuresDiscardAndStopRetainingPackets() {
        for ((mode, expected) in listOf("key" to "KEYFRAME_TIMEOUT_NO_REQUEST_AVAILABLE",
            "stream" to "STREAM_TIMEOUT", "cancel" to "CANCELLED", "io" to "MUXER_FAILED")) {
            val sink = Sink()
            val sample = EncodedSample(1_000_000, 0, sink, format())
            when (mode) {
                "key" -> sample.pump(EncodedSample.KEY_WAIT_NS)
                "cancel" -> { sample.fail("CANCELLED"); sample.pump(1) }
                else -> {
                    sink.failWrite = mode == "io"
                    sample.offer(AccessUnit(0, nal(19), true))
                    sample.pump(1)
                    if (mode == "stream") sample.pump(6_000_000_001)
                }

            }
            assertEquals(expected, sample.result)
            assertTrue(sink.discarded)
            sample.offer(AccessUnit(0, nal(19), true))
            assertEquals(0, sample.queuedPacketsForTests())
        }
    }

    @Test fun producerEnforcesOptInExpiryEvenIfDiskWorkerCannotRun() {
        val sink = Sink()
        val sample = EncodedSample(1_000_000, 0, sink, format())
        sample.offer(AccessUnit(0, nal(19), true))
        sample.pump(1)
        sample.offer(AccessUnit(10, nal(1)), 20_999_999_999)
        assertEquals(1, sample.queuedPacketsForTests())
        sample.offer(AccessUnit(20, nal(1)), 21_000_000_000)
        sample.pump(2)
        assertEquals("OPT_IN_EXPIRED", sample.result)
        assertTrue(sink.discarded)
        assertEquals(0, sample.queuedPacketsForTests())
    }

    @Test fun defaultTenSecondIdrIntervalAndArrivalJustBeforeFifteenSecondsCanComplete() {
        for (arrivalNs in listOf(10_000_000_000L, 14_999_999_999L)) {
            val sink = Sink()
            val sample = EncodedSample(1_000_000, 0, sink, format())
            sample.pump(arrivalNs - 1)
            assertFalse(sample.done)
            sample.offer(AccessUnit(0, nal(19), true), arrivalNs)
            sample.pump(arrivalNs)
            sample.offer(AccessUnit(1_000_000, nal(1)), arrivalNs + 1_000_000_000)
            sample.pump(arrivalNs + 1_000_000_000)
            assertEquals("COMPLETE", sample.result)
            assertEquals(1_000_000L, sink.duration)
            assertFalse(sink.discarded)
        }
    }

    @Test fun longerKeyframeIntervalsTimeOutAtFifteenSecondsOnWriterAndIngress() {
        for (onIngress in listOf(false, true)) {
            val sink = Sink()
            val sample = EncodedSample(1_000_000, 0, sink, format())
            sample.pump(14_999_999_999)
            assertFalse(sample.done)
            if (onIngress) sample.offer(AccessUnit(0, nal(19), true), 15_000_000_000)
            sample.pump(15_000_000_000)
            assertEquals("KEYFRAME_TIMEOUT_NO_REQUEST_AVAILABLE", sample.result)
            assertTrue(sink.discarded)
            assertEquals(0, sink.starts)
            assertEquals(0, sample.queuedPacketsForTests())
        }
    }
}
