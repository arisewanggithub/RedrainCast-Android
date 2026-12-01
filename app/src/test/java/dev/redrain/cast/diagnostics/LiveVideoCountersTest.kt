package dev.redrain.cast.diagnostics

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class LiveVideoCountersTest {
    @Test fun exhaustedLossCounterBecomesPermanentlyUnavailable() {
        val counters = LiveVideoCounters { 1L }
        counters.record(1, DiagnosticVideoStage.DECODED, 1)
        val field = LiveVideoCounters::class.java.getDeclaredField("generationContention")
            .apply { isAccessible = true }
        val loss = field.get(counters) as AtomicLong
        incrementVideoLossCounter(loss, attempts = 0)
        incrementVideoLossCounter(loss)
        val sample = counters.sample()!!
        assertTrue(sample.has("generationContentionDrops"))
        assertTrue(sample.isNull("generationContentionDrops"))
        assertTrue(sample.getBoolean("generationCoverageUnknown"))
        assertEquals("1", sample.getJSONObject("stages").getString("decoded"))
    }

    @Test fun samplesDeltasAndMarksGenerationChanges() {
        var now = 10L
        val counters = LiveVideoCounters { now }
        assertNull(counters.sample())
        counters.record(1, DiagnosticVideoStage.DECODED, 2)
        now = 20
        val first = counters.sample()!!
        assertTrue(first.getBoolean("partial"))
        assertEquals("10", first.getString("baselineFromNs"))
        assertEquals("2", first.getJSONObject("stages").getString("decoded"))
        counters.record(1, DiagnosticVideoStage.DECODED, 3)
        now = 30
        val second = counters.sample()!!
        assertFalse(second.getBoolean("partial"))
        assertEquals("20", second.getString("baselineThroughNs"))
        assertEquals("3", second.getJSONObject("stages").getString("decoded"))
        counters.record(2, DiagnosticVideoStage.RELEASED, 1)
        counters.record(1, DiagnosticVideoStage.DECODED, 1)
        now = 40
        val replacement = counters.sample()!!
        assertTrue(replacement.getBoolean("partial"))
        assertTrue(replacement.getBoolean("previousGenerationTailUnknown"))
        assertEquals(2, replacement.getInt("generation"))
        assertEquals("1", replacement.getJSONObject("stages").getString("released"))
        assertFalse(replacement.getJSONObject("stages").has("decoded"))
    }

    @Test fun overflowIsReportedInsteadOfWrapping() {
        val counters = LiveVideoCounters { 1L }
        counters.record(1, DiagnosticVideoStage.RENDERED, Long.MAX_VALUE)
        counters.record(1, DiagnosticVideoStage.RENDERED, 1)
        val sample = counters.sample()!!
        assertEquals("1", sample.getString("counterOverflow"))
        assertTrue(sample.getJSONObject("stages").isNull("rendered"))
    }

    @Test fun replacementBeforeFirstSampleIsReportedAsUnknownCoverage() {
        val counters = LiveVideoCounters { 1L }
        counters.record(1, DiagnosticVideoStage.DECODED, 1)
        counters.record(2, DiagnosticVideoStage.DECODED, 1)
        assertTrue(counters.sample()!!.getBoolean("unsampledEarlierGenerationUnknown"))
    }

    @Test fun newerFirstRecordRetriesAfterOlderGenerationWinsInitialization() {
        val newerAtClock = CountDownLatch(1)
        val releaseNewer = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val counters = LiveVideoCounters {
            if (Thread.currentThread().name == "newer-video-record") {
                newerAtClock.countDown()
                check(releaseNewer.await(5, TimeUnit.SECONDS))
            }
            1L
        }
        try {
            val newer = executor.submit {
                Thread.currentThread().name = "newer-video-record"
                counters.record(2, DiagnosticVideoStage.RELEASED, 3)
            }
            assertTrue(newerAtClock.await(5, TimeUnit.SECONDS))
            counters.record(1, DiagnosticVideoStage.DECODED, 1)
            releaseNewer.countDown()
            newer.get(5, TimeUnit.SECONDS)
            val sample = counters.sample()!!
            assertEquals(2, sample.getInt("generation"))
            assertEquals("3", sample.getJSONObject("stages").getString("released"))
            assertTrue(sample.getBoolean("unsampledEarlierGenerationUnknown"))
            assertFalse(sample.has("generationContentionDrops"))
        } finally {
            releaseNewer.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun exhaustedGenerationRetriesReportUnknownCoverage() {
        lateinit var counters: LiveVideoCounters
        var interveningGeneration = 0
        var recordingIntervening = false
        counters = LiveVideoCounters {
            if (!recordingIntervening && interveningGeneration < 4) {
                recordingIntervening = true
                counters.record(++interveningGeneration, DiagnosticVideoStage.DECODED, 1)
                recordingIntervening = false
            }
            1L
        }
        counters.record(10, DiagnosticVideoStage.RELEASED, 1)
        val sample = counters.sample()!!
        assertEquals(4, sample.getInt("generation"))
        assertEquals("1", sample.getString("generationContentionDrops"))
        assertTrue(sample.getBoolean("generationCoverageUnknown"))
        assertFalse(sample.getJSONObject("stages").has("released"))
        counters.record(11, DiagnosticVideoStage.RELEASED, 2)
        val later = counters.sample()!!
        assertEquals(11, later.getInt("generation"))
        assertEquals("1", later.getString("generationContentionDrops"))
        assertTrue(later.getBoolean("generationCoverageUnknown"))
        assertEquals("2", later.getJSONObject("stages").getString("released"))
    }
}
