package dev.redrain.cast.diagnostics

import org.json.JSONObject
import dev.redrain.cast.BuildConfig
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.media.AudioStartDecision
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class DiagnosticRecorderTest {
    @Test fun queueSnapshotsKeepCaptureGenerationAgeAndRejectedBoundary() {
        val id = start(setOf("audio.queue"))
        recorder.receiverQueue(73, 4, DiagnosticStage.ADMITTED, 10, 10, 1, 8,
            2, 16, 100, 0, 1000, 150)
        recorder.receiverQueue(73, 4, DiagnosticStage.REJECTED, 10, 10, 1, 8,
            2, 16, 100, 0, 1000, 175)
        recorder.end(id)
        recorder.receiverQueue(73, 5, DiagnosticStage.ADMITTED, 20, 20, 1, 8,
            2, 16, 100, 0, 1000, 200)
        val rows = allRecords(id).filter { it.optString("kind") == "AUDIO_QUEUE" }
        assertEquals(2, rows.size)
        assertEquals(listOf("admitted", "rejected"), rows.map { it.getJSONObject("data").getString("stage") })
        assertTrue(rows.all { it.getInt("generation") == 4 })
        assertEquals(listOf("50", "75"), rows.map {
            it.getJSONObject("data").getJSONObject("metrics").getString("oldestAgeNs")
        })
    }

    @Test fun stalledQueuePublisherDoesNotBlockOtherQueuePublishers() {
        val id = start(setOf("audio.queue"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val failure = AtomicReference<Throwable>()
        recorder.afterSequenceReservation = {
            if (first.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
        }
        fun publish(stage: DiagnosticStage) = recorder.receiverQueue(73, 4, stage, 10, 10,
            1, 8, 2, 16, 100, 0, 1000, 150)
        val slow = Thread {
            try { publish(DiagnosticStage.ADMITTED) }
            catch (error: Throwable) { failure.set(error) }
        }
        slow.start()
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val done = CountDownLatch(1)
            val fast = Thread {
                try { publish(DiagnosticStage.REJECTED) }
                catch (error: Throwable) { failure.set(error) }
                finally { done.countDown() }
            }
            fast.start()
            assertTrue(done.await(3, TimeUnit.SECONDS))
            fast.join()
        } finally {
            release.countDown()
            slow.join(3000)
            recorder.afterSequenceReservation = null
        }
        assertNull(failure.get())
        recorder.end(id)
        val rows = allRecords(id).filter { it.optString("kind") == "AUDIO_QUEUE" }
        assertEquals(listOf("admitted", "rejected"), rows.map { it.getJSONObject("data").getString("stage") })
    }

    @Test fun queueOverflowCountsRoutineLossAndKeepsReservedRejection() {
        val id = start(setOf("audio.queue"))
        recorder.tick()
        repeat(DiagnosticRecorder.PENDING - DiagnosticRecorder.CRITICAL_RESERVED + 5) {
            recorder.receiverQueue(73, 4, DiagnosticStage.ADMITTED, it.toLong(), it.toLong(),
                1, 8, 2, 16, 100, 0, 1000, 150)
        }
        recorder.receiverQueue(73, 4, DiagnosticStage.REJECTED, 999, 999,
            1, 8, 2, 16, 100, 0, 1000, 150)
        recorder.tick()
        val page = recorder.fetch(id, 0, 32)
        assertEquals("5", page.getJSONObject("lossWatermarks").getJSONObject("admission")
            .getJSONObject("routine_capacity").getString("count"))
        assertTrue(allRecords(id).any {
            it.optString("kind") == "AUDIO_QUEUE" && it.getJSONObject("data").getString("stage") == "rejected"
        })
        recorder.end(id)
    }

    @Test fun activationInsideExistingHoldDoesNotInventOuterOwnership() {
        val recorder = DiagnosticRecorder()
        val lock = Any()
        val flags = setOf("audio.timing", "audio.timing.work", "audio.timing.detail", "audio.timing.owner")
        lateinit var timing: DiagnosticAudioTiming
        lateinit var id: String
        synchronized(lock) {
            assertNull(recorder.audioOwnerTiming(73))
            id = recorder.startAdmittedReceiver(73, flags, System.nanoTime() + 10_000_000_000L,
                100, AtomicBoolean(true)).getString("captureId")
            timing = checkNotNull(recorder.audioOwnerTiming(73))
            synchronized(lock) {
                timing.ownerInterval(1) { assertTrue(Thread.holdsLock(lock)) }
            }
        }
        val events = timing.drain(8)
        assertEquals(listOf(DiagnosticAudioTiming.OWNER_BEGIN, DiagnosticAudioTiming.OWNER_END),
            events.map { it.type })
        assertEquals(events[0].value2, events[1].value2)
        recorder.end(id)
    }

    @Test fun ownerCaptureIsProxyScopedAndFencedOnRevocation() {
        val recorder = DiagnosticRecorder()
        val flags = setOf("audio.timing", "audio.timing.work", "audio.timing.detail", "audio.timing.owner")
        val owner = AtomicBoolean(true)
        val id = recorder.startAdmittedReceiver(74, flags, System.nanoTime() + 10_000_000_000L,
            100, owner).getString("captureId")
        assertNull(recorder.audioOwnerTiming(75))
        val timing = checkNotNull(recorder.audioOwnerTiming(74))
        val outer = timing.ownerBegin(2)
        owner.set(false)
        assertNull(recorder.audioOwnerTiming(74))
        timing.ownerEnd(2, outer)
        assertEquals(1L, timing.droppedBeforeSequence())
        val events = timing.drain(8)
        assertEquals(listOf(DiagnosticAudioTiming.OWNER_BEGIN), events.map { it.type })
        recorder.end(id)
    }

    @Test fun ownerBatchesRequireExplicitProxyNegotiation() {
        val recorder = DiagnosticRecorder()
        val flags = setOf("audio.timing", "audio.timing.work", "audio.timing.detail", "audio.timing.owner")
        val id = recorder.startAdmittedReceiver(75, flags, System.nanoTime() + 10_000_000_000L,
            100, AtomicBoolean(true)).getString("captureId")
        val timing = checkNotNull(recorder.audioOwnerTiming(75))
        timing.ownerInterval(1) { }
        recorder.fetch(id, 0, 32)
        val records = recorder.fetch(id, 0, 32).getJSONArray("records")
        val batch = (0 until records.length()).map { records.getJSONObject(it) }
            .single { it.optString("kind") == "AUDIO_TIMING" }
        assertEquals("audio_timing_v4", batch.getJSONObject("data").getString("schema"))
        assertThrows(org.screencopy.receiver.protocol.ProtocolException::class.java) {
            DiagnosticProxyWire.validateSource(batch, "receiver", "75", id, false, true, true, true)
        }
        DiagnosticProxyWire.validateSource(batch, "receiver", "75", id, false, true, true, true, true)
        recorder.end(id)
    }

    @Test fun legacySelectionCannotSerializeWorkAndWorkDependencyFailsBeforeCaptureStarts() {
        val recorder = DiagnosticRecorder { 1_000_000_000L }
        val invalid = assertThrows(DiagnosticError::class.java) {
            recorder.startAdmittedReceiver(73, setOf("audio.timing.work"), 2_000_000_000L,
                100, AtomicBoolean(true))
        }
        assertEquals("INVALID_ARGUMENT", invalid.code)
        val id = recorder.startAdmittedReceiver(73, setOf("audio.timing"), 2_000_000_000L,
            100, AtomicBoolean(true)).getString("captureId")
        val timing = checkNotNull(recorder.audioTiming(73))
        timing.record(1_000_000_001L, 1, 7, DiagnosticAudioTiming.WORK_BEGIN, 2, 100)
        timing.record(1_000_000_002L, 1, 7, DiagnosticAudioTiming.RECEIVED, 100, 4)
        recorder.fetch(id, 0, 32)
        val records = recorder.fetch(id, 0, 32).getJSONArray("records")
        val batch = (0 until records.length()).map { records.getJSONObject(it) }
            .single { it.optString("kind") == "AUDIO_TIMING" }
        assertEquals("audio_timing_v1", batch.getJSONObject("data").getString("schema"))
        assertEquals("1", batch.getJSONObject("data").getString("attempted"))
        DiagnosticProxyWire.validateSource(batch, "receiver", "73", id, false, true)
    }

    @Test fun audioTimingBatchRemainsProxySafeWhenLossPassesTheAttemptedSnapshot() {
        val id = start(setOf("audio.timing"))
        val timing = checkNotNull(recorder.audioTiming(73))
        timing.record(now, 1, 1, DiagnosticAudioTiming.RECEIVED, 0, 0)
        val attemptedBeforeProduction = timing.attempted()
        var produced = false
        recorder.afterAudioTimingAttemptedSnapshot = {
            recorder.afterAudioTimingAttemptedSnapshot = null
            // The drained event freed its slot. Fill every slot, then lose a full
            // buffer between reading attempted and the old location of the loss read.
            repeat(2 * DiagnosticAudioTiming.CAPACITY) {
                timing.record(now, 1, 1, DiagnosticAudioTiming.RECEIVED, 0, 0)
            }
            produced = true
        }

        recorder.tick()
        val batch = allRecords(id).first { it.getString("kind") == "AUDIO_TIMING" }
        assertTrue(produced)
        assertEquals(DiagnosticAudioTiming.CAPACITY.toLong(), timing.dropped())
        assertTrue(timing.dropped() > attemptedBeforeProduction)
        DiagnosticProxyWire.validateSource(batch, "receiver", "73", id, false, true)
        val data = batch.getJSONObject("data")
        assertEquals("1", data.getString("attempted"))
        assertEquals("0", data.getString("dropped"))
        assertEquals("0", data.getString("batchDropped"))
        assertEquals("0", data.getString("droppedBeforeSequence"))
        assertEquals("1", data.getJSONArray("events").getJSONArray(0).getString(0))
        val torn = JSONObject(batch.toString())
        torn.getJSONObject("data").put("dropped", timing.dropped().toString())
        assertThrows(org.screencopy.receiver.protocol.ProtocolException::class.java) {
            DiagnosticProxyWire.validateSource(torn, "receiver", "73", id, false, true)
        }
    }

    @Test fun audioTimingTerminalKeepsUnsequencedLossIndependentOfAttempts() {
        val id = start(setOf("audio.timing"))
        val timing = checkNotNull(recorder.audioTiming(73))
        timing.record(now, 1, 1, DiagnosticAudioTiming.RECEIVED, 0, 0)
        allRecords(id)
        timing.shortenDeadline(now)
        repeat(3) { timing.record(now, 1, 1, DiagnosticAudioTiming.RECEIVED, 0, 0) }
        var snapshots = 0
        recorder.afterAudioTimingAttemptedSnapshot = {
            snapshots++
            // A retained producer reference can still report rejected work after close.
            assertEquals(0L, timing.packetId())
        }

        recorder.end(id)
        val terminal = allRecords(id).single { it.getString("kind") == "CAPTURE_ENDED" }
        assertEquals(1, snapshots)
        val summary = terminal.getJSONObject("data").getJSONObject("audioTiming")
        assertEquals("1", summary.getString("attempted"))
        assertEquals("0", summary.getString("dropped"))
        assertEquals("0", summary.getString("batchDropped"))
        assertEquals("3", summary.getString("droppedBeforeSequence"))
        assertEquals("0", summary.getString("producersAtClose"))
        assertEquals("0", summary.getString("pendingProducers"))
        assertEquals(4L, timing.droppedBeforeSequence())
        DiagnosticProxyWire.validateSource(terminal, "receiver", "73", id, false, true)
    }

    @Test fun selectedBatchUsesBoundedSourceRecordsAndStrictNegotiatedParsing() {
        val now = Long.MAX_VALUE - 10_000_000_000L
        val recorder = DiagnosticRecorder { now }
        val id = recorder.startAdmittedReceiver(91, setOf("audio.timing", "audio.timing.work"), now + 5_000_000_000L,
            100, AtomicBoolean(true)).getString("captureId")
        val timing = checkNotNull(recorder.audioTiming(91))
        repeat(8) {
            timing.record(now + 4_999_999_999L, Int.MAX_VALUE, Long.MAX_VALUE, DiagnosticAudioTiming.RECEIVED,
                Long.MIN_VALUE, Long.MAX_VALUE)
        }
        recorder.fetch(id, 0, 32)
        val records = recorder.fetch(id, 0, 32).getJSONArray("records")
        val batch = (0 until records.length()).map { records.getJSONObject(it) }
            .single { it.optString("kind") == "AUDIO_TIMING" }
        assertEquals("audio_timing_v1", batch.getJSONObject("data").getString("schema"))
        assertTrue(batch.toString().toByteArray(Charsets.UTF_8).size <= DiagnosticRecorder.MAX_RECORD_BYTES)
        DiagnosticProxyWire.validateSource(batch, "receiver", "91", id, false, true)
        assertThrows(org.screencopy.receiver.protocol.ProtocolException::class.java) {
            DiagnosticProxyWire.validateSource(batch, "receiver", "91", id, false)
        }
        val invalidSchema = JSONObject(batch.toString())
        invalidSchema.getJSONObject("data").put("schema", "audio_timing_v3")
        val duplicated = JSONObject(batch.toString())
        val events = duplicated.getJSONObject("data").getJSONArray("events")
        events.put(1, events.getJSONArray(0))
        val oversized = JSONObject(batch.toString()).put("padding", "x".repeat(2048))
        listOf(invalidSchema, duplicated, oversized).forEach {
            assertThrows(org.screencopy.receiver.protocol.ProtocolException::class.java) {
                DiagnosticProxyWire.validateSource(it, "receiver", "91", id, false, true)
            }
        }
        timing.record(now, 1, 0, DiagnosticAudioTiming.WORK_BEGIN, DiagnosticAudioTiming.RESAMPLING.toLong(), 100)
        timing.record(now + 40_000_000, 1, 0, DiagnosticAudioTiming.WORK_END,
            DiagnosticAudioTiming.RESAMPLING.toLong(), 4_000_100)
        recorder.fetch(id, 0, 32)
        val updated = recorder.fetch(id, 0, 32).getJSONArray("records")
        val workBatch = (0 until updated.length()).map { updated.getJSONObject(it) }
            .last { it.optString("kind") == "AUDIO_TIMING" }
        assertEquals("audio_timing_v2", workBatch.getJSONObject("data").getString("schema"))
        DiagnosticProxyWire.validateSource(workBatch, "receiver", "91", id, false, true, true)
        assertEquals("4000100", workBatch.getJSONObject("data").getJSONArray("events")
            .getJSONArray(1).getString(6))
    }

    @Test fun activeAudioObservationSamplesAreRateLimitedWithSequenceIdentity() {
        val id = start()
        val timing = org.screencopy.receiver.media.AudioOutputTiming(48000, 4800, 100, 90, 80, 5,
            org.screencopy.receiver.media.AudioClockSource.TIMESTAMP, timestampAtNs = 900,
            timestampFramePosition = 75)
        val first = org.screencopy.receiver.media.AudioClockObservation(1, 1000, 10, 1010, timing, 2)
        recorder.audioClockObservation(73, 1, first)
        recorder.audioClockObservation(73, 1, first.copy(sequence = 2))
        now += 250_000_000
        recorder.audioClockObservation(73, 1, first.copy(sequence = 3))
        val samples = allRecords(id).mapNotNull { it.getJSONObject("data").optJSONObject("metrics") }
            .filter { it.optString("schema") == "audio_clock_observation" }
        assertEquals(listOf("1", "3"), samples.map { it.getString("sequence") })
        assertEquals("100", samples.first().getString("submittedFrames"))
        assertEquals("75", samples.first().getString("nativeTimestampFrame"))
    }

    private var now = 1_000_000_000L
    private val recorder = DiagnosticRecorder { now }
    private fun start(
        flags: Set<String> = setOf("audio.output"), session: Long? = 73,
        durationMs: Int = 1000, periodMs: Int = 100
    ): String {
        recorder.sessionStarted("receiver", 73)
        return recorder.start("receiver", session, flags, durationMs, periodMs).getString("captureId")
    }
    private fun records(id: String) = recorder.fetch(id, 0, 32).getJSONArray("records")
    private fun allRecords(id: String): List<JSONObject> {
        val result = ArrayList<JSONObject>()
        var cursor = 0L
        do {
            val page = recorder.fetch(id, cursor, 32)
            val records = page.getJSONArray("records")
            for (index in 0 until records.length()) result.add(records.getJSONObject(index))
            cursor = page.getString("nextAfterSeq").toLong()
        } while (page.getBoolean("hasMore"))
        return result
    }
    private fun error(code: String, action: () -> Unit) {
        try { action(); fail("Expected $code") } catch (e: DiagnosticError) { assertEquals(code, e.code) }
    }
    private fun publishAfterResponseSnapshot(action: () -> Unit): AtomicReference<Throwable?> {
        val snapshotTaken = CountDownLatch(1)
        val publicationFinished = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        Thread {
            try {
                if (!snapshotTaken.await(5, TimeUnit.SECONDS)) throw AssertionError("Response snapshot was not taken")
                action()
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                publicationFinished.countDown()
            }
        }.start()
        recorder.afterResponseSnapshot = {
            recorder.afterResponseSnapshot = null
            snapshotTaken.countDown()
            assertTrue("Concurrent publication did not finish",
                publicationFinished.await(5, TimeUnit.SECONDS))
        }
        return failure
    }
    private fun assertLossWatermarks(response: JSONObject) {
        val watermarks = response.getJSONObject("lossWatermarks")
        assertEquals(response.getString("latestSeq"), watermarks.getString("publishedSeq"))
        assertEquals(response.getString("oldestSeq"), watermarks.getString("oldestRetainedSeq"))
        assertTrue(watermarks.getString("latestRetainedSeq").toLong() <=
            watermarks.getString("publishedSeq").toLong())
        val admission = watermarks.getJSONObject("admission")
        assertEquals(response.getString("droppedBeforeRetention"), admission.getString("total"))
        val admissionTotal = listOf("routine_capacity", "critical_capacity", "closed_capture",
            "expired", "oversized_record").sumOf {
            admission.getJSONObject(it).getString("count").toLong()
        }
        assertEquals(admission.getString("total").toLong(), admissionTotal)
        val retention = watermarks.getJSONObject("retention")
        val evicted = retention.getJSONObject("routine").getString("count").toLong() +
            retention.getJSONObject("critical").getString("count").toLong()
        assertEquals(response.getString("evictedAfterRetention").toLong(), evicted)
    }
    @Test fun admittedReceiverStartsBoundOnceWithOriginalLocalDeadlineAndFencedOwner() {
        recorder.revoke()
        val owner = AtomicBoolean(true)
        val expiry = now + 500_000_000L
        val started = recorder.startAdmittedReceiver(77, setOf("session"), expiry, 100, owner)
        val id = started.getString("captureId")
        assertEquals("$expiry", started.getString("expiresNs"))
        recorder.sessionStarted("receiver", 77)
        val events = allRecords(id)
        assertEquals(1, events.count { it.getString("kind") == "SESSION_BOUND" })
        val build = events.single { it.getString("kind") == "SESSION_BOUND" }.getJSONObject("data")
        assertEquals(BuildConfig.VERSION_NAME, build.getString("versionName"))
        assertEquals(BuildConfig.VERSION_CODE, build.getInt("versionCode"))
        assertEquals(1, events.count {
            it.getString("kind") == "SESSION" && it.getJSONObject("data").optString("stage") == "started"
        })
        assertTrue(events.all { it.getString("role") == "receiver" && it.getString("session") == "77" })
        owner.set(false)
        assertFalse(recorder.enabled("receiver", 77, DiagnosticKind.SESSION))
        recorder.observe("receiver", 77, DiagnosticKind.SESSION, DiagnosticStage.CONFIG)
        recorder.finishAdmittedReceiver(id, "retired")
        assertFalse(allRecords(id).any { it.getJSONObject("data").optString("stage") == "config" })
        recorder.discardAdmittedReceiver(id)
        recorder.sessionEnded("receiver", 77)
        error("CAPTURE_NOT_FOUND") { recorder.fetch(id, 0, 32) }
    }

    @Test fun audioStartDecisionsAreCaptureScopedAndProxySafe() {
        val id = start()
        val decision = AudioStartDecision(1, 1, 1_000_000, 500_000, 500_000,
            100_000, 900_000, 25_000, 7, 15, 123_000, 7680, 2, 3840, 1,
            sampledAtNs = 1000, queueSampledAtNs = 1100, observationSequence = 8,
            observationAtNs = 900, observationPtsUs = 500_000,
            outputSource = org.screencopy.receiver.media.AudioClockSource.TIMESTAMP,
            nativeTimestampAtNs = 800, nativeTimestampFrame = 100,
            appliedOffsetUs = -10, correctionSequence = 3)
        recorder.audioStartDecision(73, 2, 42, decision)
        recorder.audioStartDecision(73, 2, 42, decision.copy(reason = 4, delayUs = -1))
        val samples = allRecords(id).filter {
            it.getJSONObject("data").optJSONObject("metrics")?.optString("schema") == "audio_start_decision"
        }

        assertEquals(2, samples.size)
        val first = samples.first()
        assertEquals("42", first.getJSONObject("data").getString("operationId"))
        assertEquals("1000000", first.getJSONObject("data").getString("ptsUs"))
        val metrics = first.getJSONObject("data").getJSONObject("metrics")
        assertEquals(1, metrics.getInt("decision"))
        assertEquals("500000", metrics.getString("delayUs"))
        assertEquals("900000", metrics.getString("releasedVideoUs"))
        assertEquals("123000", metrics.getString("observationAgeUs"))
        assertEquals(7680, metrics.getInt("retainedDecodedBytes"))
        assertEquals(2, metrics.getInt("retainedDecodedPackets"))
        assertEquals(3840, metrics.getInt("encodedQueueBytes"))
        assertEquals(1, metrics.getInt("encodedQueuePackets"))
        assertEquals("1000", metrics.getString("sampledAtNs"))
        assertEquals("1100", metrics.getString("queueSampledAtNs"))
        assertEquals("8", metrics.getString("observationSequence"))
        assertEquals("900", metrics.getString("observationAtNs"))
        assertEquals("500000", metrics.getString("observationPtsUs"))
        assertEquals("timestamp", metrics.getString("outputSource"))
        assertEquals("800", metrics.getString("nativeTimestampAtNs"))
        assertEquals("100", metrics.getString("nativeTimestampFrame"))
        assertEquals("-10", metrics.getString("appliedOffsetUs"))
        assertEquals("3", metrics.getString("correctionSequence"))
        val fullBytes = first.toString().toByteArray(Charsets.UTF_8).size
        val baseline = JSONObject(first.toString())
        val baselineMetrics = baseline.getJSONObject("data").getJSONObject("metrics")
        listOf("sampledAtNs", "queueSampledAtNs", "observationSequence", "observationAtNs",
            "observationPtsUs", "outputSource", "nativeTimestampAtNs", "nativeTimestampFrame",
            "appliedOffsetUs", "correctionSequence").forEach { baselineMetrics.remove(it) }
        val baselineBytes = baseline.toString().toByteArray(Charsets.UTF_8).size
        println("audio-start fixture: $baselineBytes -> $fullBytes bytes (+${fullBytes - baselineBytes})")
        assertTrue(fullBytes <= DiagnosticRecorder.MAX_RECORD_BYTES)
        samples.forEach {
            DiagnosticProxyWire.validateSource(it, "receiver", "73", id, false)
            DiagnosticProxyWire.writeFrame(java.io.ByteArrayOutputStream(),
                JSONObject().put("v", 2).put("type", "RECORD").put("record", it))
            val fetch = JSONObject().put("records", org.json.JSONArray().put(
                JSONObject().put("role", "receiver").put("record", it)))
            org.screencopy.receiver.protocol.StrictJson.decode(fetch.toString().toByteArray(),
                maxDepth = DiagnosticProxyWire.FETCH_DEPTH, trackSizes = false)
        }
        recorder.end(id)
        recorder.audioStartDecision(73, 2, 42, decision)
        assertEquals(2, allRecords(id).count {
            it.getJSONObject("data").optJSONObject("metrics")?.optString("schema") == "audio_start_decision"
        })
        recorder.clear(id)
        val withoutOutput = recorder.start("receiver", 73, setOf("session"), 1000, 100).getString("captureId")
        recorder.audioStartDecision(73, 2, 42, decision)
        assertFalse(allRecords(withoutOutput).any {
            it.getJSONObject("data").optJSONObject("metrics")?.optString("schema") == "audio_start_decision"
        })
    }

    @Test fun terminalCoverageRetainsTypedSkipWithoutPeerText() {
        val metrics = DiagnosticTerminalCoverage(null, false,
            ReceiverTelemetrySession.FinalSkipReason.PREPARATION_TIMEOUT).json()
        assertEquals("terminal_coverage", metrics.getString("schema"))
        assertTrue(metrics.isNull("finalSeq"))
        assertFalse(metrics.getBoolean("cleanupSucceeded"))
        assertEquals("PREPARATION_TIMEOUT", metrics.getString("finalSkipReason"))
        val detailed = DiagnosticTerminalCoverage(null, false,
            ReceiverTelemetrySession.FinalSkipReason.PREPARATION_TIMEOUT,
            DiagnosticPreparationTimeout(ReceiverTelemetrySession.PreparationPhase.PUBLISHING, 42, 2)).json()
            .getJSONObject("preparationTimeout")
        assertEquals("PUBLISHING", detailed.getString("phase"))
        assertEquals("42", detailed.getString("elapsedNs"))
        assertEquals(2, detailed.getInt("activeProducers"))
        assertEquals("17", DiagnosticTerminalCoverage(17, true, null).json().getString("finalSeq"))
    }

    @Test fun terminalFailureSurvivesRecorderAndProxyValidation() {
        val id = start(setOf("session"))
        recorder.observe("receiver", 73, DiagnosticKind.SESSION, DiagnosticStage.FAILED,
            track = 2, generation = 9, reason = DiagnosticReason.FAILURE,
            metadata = DiagnosticTerminalFailure(IncidentEvidence.cause("AUDIO_FAILED"), 0))
        val record = allRecords(id).single {
            it.optString("kind") == "SESSION" && it.optJSONObject("data")?.optString("stage") == "failed"
        }
        val metrics = record.getJSONObject("data").getJSONObject("metrics")
        assertEquals(IncidentEvidence.cause("AUDIO_FAILED"), metrics.getLong("cause"))
        assertEquals(0, metrics.getInt("origin"))
        assertEquals(9, record.getInt("generation"))
        DiagnosticProxyWire.validateSource(record, "receiver", "73", id, false)
    }

    @Test fun invalidAdmittedReceiverStartDoesNotRegisterOrAllocate() {
        val owner = AtomicBoolean(false)
        error("SESSION_ENDED") {
            recorder.startAdmittedReceiver(77, setOf("session"), now + 500_000_000L, 100, owner)
        }
        owner.set(true)
        error("INVALID_ARGUMENT") {
            recorder.startAdmittedReceiver(77, setOf("video.timing"), now + 500_000_000L, 100, owner)
        }
        error("INVALID_ARGUMENT") {
            recorder.startAdmittedReceiver(77, setOf("session"), now, 100, owner)
        }
        val started = recorder.startAdmittedReceiver(77, setOf("session"), now + 500_000_000L, 100, owner)
        assertTrue(recorder.collecting)
        recorder.finishAdmittedReceiver(started.getString("captureId"), "retired")
        recorder.discardAdmittedReceiver(started.getString("captureId"))
        recorder.sessionEnded("receiver", 77)
    }
    @Test fun retiredProxyGateCannotFenceAReplacementCapture() {
        val owner = AtomicBoolean(true)
        val id = recorder.startAdmittedReceiver(77, setOf("session"), now + 500_000_000L, 100, owner)
            .getString("captureId")
        recorder.finishAdmittedReceiver(id, "retired")
        recorder.clear(id)
        recorder.sessionEnded("receiver", 77)
        recorder.grantConsent()
        val next = recorder.start("sender", null, setOf("session"), 1000, 100).getString("captureId")
        owner.set(false)
        assertTrue(recorder.collecting)
        recorder.end(next)
    }
    @Test fun receiverLaneCanShortenButNeverRenewAdmittedLease() {
        val owner = AtomicBoolean(true)
        val expires = now + 5_000_000_000L
        val id = recorder.startAdmittedReceiver(77, setOf("session"), expires, 100, owner).getString("captureId")
        now += 1_000_000_000L
        assertEquals(expires, recorder.shortenAdmittedReceiver(id, 5000, now))
        assertEquals(now + 500_000_000L, recorder.shortenAdmittedReceiver(id, 500, now))
        now += 500_000_000L
        error("SESSION_ENDED") { recorder.shortenAdmittedReceiver(id, 1000, now) }
        assertEquals("lease_expired", recorder.end(id).getString("reason"))
        recorder.discardAdmittedReceiver(id)
        recorder.sessionEnded("receiver", 77)
    }
    @Test fun laneLeaseUsesReceiptTimeDespiteDelayedProcessingAndNeverExtendsShorterDeadline() {
        val owner = AtomicBoolean(true)
        val initialExpiry = now + 5_000_000_000L
        val id = recorder.startAdmittedReceiver(77, setOf("session"), initialExpiry, 100, owner)
            .getString("captureId")
        val receipt = now + 100_000_000L
        now = receipt + 250_000_000L
        error("INVALID_ARGUMENT") { recorder.shortenAdmittedReceiver(id, 1000, Long.MAX_VALUE) }
        assertEquals("$initialExpiry", recorder.status().getString("expiresNs"))
        assertEquals(receipt + 1_000_000_000L, recorder.shortenAdmittedReceiver(id, 1000, receipt))
        assertEquals(receipt + 1_000_000_000L, recorder.shortenAdmittedReceiver(id, 5000, now))
        now = receipt + 1_000_000_000L
        error("SESSION_ENDED") { recorder.shortenAdmittedReceiver(id, 5000, now) }
        recorder.discardAdmittedReceiver(id)
        recorder.sessionEnded("receiver", 77)
    }

    @Test fun laneLeaseAlreadyExpiredAtProcessingFailsClosed() {
        val owner = AtomicBoolean(true)
        val id = recorder.startAdmittedReceiver(77, setOf("session"), now + 5_000_000_000L, 100, owner)
            .getString("captureId")
        val receipt = now
        now += 500_000_000L
        error("SESSION_ENDED") { recorder.shortenAdmittedReceiver(id, 500, receipt) }
        assertEquals("lease_expired", recorder.end(id).getString("reason"))
        recorder.discardAdmittedReceiver(id)
        recorder.sessionEnded("receiver", 77)
    }
    @Test fun claimingNextSenderIsCaptureFencedAndNeverRebinds() {
        val id = recorder.start("sender", null, setOf("session"), 1000, 100).getString("captureId")
        assertFalse(recorder.claimNextSender("old-capture", 77))
        assertTrue(recorder.claimNextSender(id, 77))
        assertFalse(recorder.claimNextSender(id, 78))
        val bound = allRecords(id).filter { it.getString("kind") == "SESSION_BOUND" }
        assertEquals(1, bound.size)
        assertEquals("77", bound.single().getString("session"))
        recorder.sessionEnded("sender", 77)
        recorder.clear(id)
        val expired = recorder.start("sender", null, setOf("session"), 1000, 100).getString("captureId")
        now += 1_000_000_000L
        assertFalse(recorder.claimNextSender(expired, 78))
        assertEquals("lease_expired", recorder.end(expired).getString("reason"))
    }
    @Test fun stagedUnboundLifecycleRecordKeepsItsOriginalIdentityAfterBinding() {
        val id = recorder.start("sender", null, setOf("session"), 1000, 100).getString("captureId")
        val field = DiagnosticRecorder::class.java.getDeclaredField("capture").apply { isAccessible = true }
        val capture = field.get(recorder) as DiagnosticRecorder.Capture
        capture.session = 77
        val event = records(id).getJSONObject(0)
        assertEquals("CAPTURE_STARTED", event.getString("kind"))
        assertFalse(event.has("role"))
        assertFalse(event.has("session"))
        recorder.end(id)
    }
    @Test fun noHistoryOrClockReadsBeforeStartAndOnlySelectedGroups() {
        var clocks = 0
        val inactive = DiagnosticRecorder { clocks++; now }
        repeat(100) {
            inactive.observe("sender", 73, DiagnosticKind.AUDIO_CAPTURE, DiagnosticStage.BEGIN)
        }
        assertEquals(0, clocks)
        val id = start()
        recorder.observe("receiver", 73, DiagnosticKind.AUDIO_TRANSPORT, DiagnosticStage.BEGIN)
        recorder.observe("sender", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.BEGIN)
        recorder.observe("receiver", 74, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.BEGIN)
        recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.BEGIN)
        assertEquals(2, records(id).length())
    }
    @Test fun endIsIdempotentRejectsLateObservationsAndRetainsExactly120Seconds() {
        val id = start()
        val ended = recorder.end(id)
        recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.COMPLETE)
        assertEquals(ended.toString(), recorder.end(id).toString())
        assertEquals("frozen", recorder.status().getString("state"))
        assertEquals(3, records(id).length())
        now += 119_999_999_999
        assertEquals("frozen", recorder.status().getString("state"))
        now++
        assertEquals("idle", recorder.status().getString("state"))
        error("CAPTURE_NOT_FOUND") { recorder.fetch(id, 0, 32) }
    }
    @Test fun leaseDisconnectAndConsentNeverRenewOrCarryIntoAnotherCast() {
        val id = start()
        now += 1_000_000_000
        assertEquals("lease_expired", recorder.end(id, "lease_expired").getString("reason"))
        recorder.clear(id)
        val second = start()
        recorder.disconnect()
        assertEquals("client_disconnected", recorder.end(second).getString("reason"))
        recorder.revoke()
        assertFalse(recorder.collecting)
        error("PERMISSION_REQUIRED") { recorder.start("receiver", null, setOf("session"), 1000, 100) }
        assertEquals("idle", recorder.status().getString("state"))
    }
    @Test fun nextSessionBindsOnlyNewIdentityAndNeverReplacement() {
        val id = start(setOf("session"), null)
        recorder.observe("receiver", 73, DiagnosticKind.SESSION, DiagnosticStage.CONFIG)
        assertEquals(1, records(id).length())
        recorder.sessionStarted("sender", 74)
        recorder.sessionStarted("receiver", 75)
        assertEquals("75", recorder.status().getJSONObject("target").getString("session"))
        recorder.sessionEnded("receiver", 75)
        recorder.sessionStarted("receiver", 76)
        assertEquals("frozen", recorder.status().getString("state"))
        assertEquals("75", recorder.status().getJSONObject("target").getString("session"))
    }
    @Test fun validationIsAtomicAndClearNeverStartsCollection() {
        error("UNSUPPORTED_FLAG") { recorder.start("receiver", null, setOf("video.unknown"), 1000, 100) }
        error("SESSION_NOT_FOUND") { recorder.start("receiver", 999, setOf("session"), 1000, 100) }
        assertEquals("idle", recorder.status().getString("state"))
        val id = start()
        error("CAPTURE_ACTIVE") { recorder.clear(id) }
        recorder.end(id)
        error("RETAINED_CAPTURE_EXISTS") { recorder.start("receiver", null, setOf("session"), 1000, 100) }
        recorder.clear(id)
        assertFalse(recorder.collecting)
    }
    @Test fun fullAdmissionDropsAndSequencesExposeGapsWithBoundedRetention() {
        val id = start()
        recorder.tick()
        repeat(3000) {
            recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.CONFIG)
        }
        recorder.tick()
        val page = recorder.fetch(id, 0, 32)
        assertEquals("${3000 - (DiagnosticRecorder.PENDING - DiagnosticRecorder.CRITICAL_RESERVED)}",
            page.getString("droppedBeforeRetention"))
        assertEquals("${2 + DiagnosticRecorder.PENDING - DiagnosticRecorder.CRITICAL_RESERVED}",
            page.getString("latestSeq"))
        val watermarks = page.getJSONObject("lossWatermarks")
        assertEquals(page.getString("latestSeq"), watermarks.getString("publishedSeq"))
        assertEquals(page.getString("droppedBeforeRetention"),
            watermarks.getJSONObject("admission").getString("total"))
        assertEquals(page.getString("droppedBeforeRetention"),
            watermarks.getJSONObject("admission").getJSONObject("routine_capacity").getString("count"))
        repeat(8) {
            repeat(1024) { recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.CONFIG) }
            recorder.tick()
        }
        val status = recorder.status()
        assertTrue(status.getString("evictedAfterRetention").toLong() > 0)
        assertTrue(status.getJSONObject("lossWatermarks").getJSONObject("retention")
            .getJSONObject("routine").getString("count").toLong() > 0)
        val empty = recorder.fetch(id, Long.MAX_VALUE, 32)
        assertEquals("${Long.MAX_VALUE}", empty.getString("nextAfterSeq"))
        assertEquals(0, empty.getJSONArray("records").length())
    }
    @Test fun blockedOperationAgeSurvivesWithoutInventedCompletion() {
        val id = start()
        val operation = recorder.operation("receiver", 73, DiagnosticKind.AUDIO_OUTPUT)
        recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.BEGIN,
            operation = operation, pts = 8800, endPts = 9200, count = 20, bytes = 80,
            point = DiagnosticPoint.WRITE)
        now += 200_000_000
        recorder.tick()
        val all = records(id)
        val sample = (0 until all.length()).map { all.getJSONObject(it) }.first { it.getString("kind") == "RECORDER_SAMPLE" }
        val pending = sample.getJSONObject("data").getJSONArray("inFlight").getJSONObject(0)
        assertEquals("$operation", pending.getString("operationId"))
        assertEquals("200000000", pending.getString("ageNs"))
        assertEquals("8800", pending.getString("ptsUs"))
        assertEquals("9200", pending.getString("endPtsUs"))
        assertEquals("20", pending.getString("count"))
        assertEquals("80", pending.getString("bytes"))
        recorder.end(id)
        val terminal = allRecords(id).last { it.getString("kind") == "CAPTURE_ENDED" }.getJSONObject("data")
        assertEquals(1, terminal.getInt("inFlightCount"))
        assertEquals("$operation", terminal.getJSONArray("inFlight").getJSONObject(0).getString("operationId"))
        assertEquals("200000000", terminal.getJSONArray("inFlight").getJSONObject(0).getString("ageNs"))
        assertEquals("8800", terminal.getJSONArray("inFlight").getJSONObject(0).getString("ptsUs"))
        assertFalse(recorder.collecting)
    }
    @Test fun concurrentProducersAndEndCannotReenableAnEpoch() {
        val id = start()
        val begin = CountDownLatch(1)
        val done = CountDownLatch(4)
        repeat(4) {
            Thread {
                begin.await()
                repeat(150) { recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.CONFIG) }
                done.countDown()
            }.start()
        }
        begin.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        recorder.end(id)
        recorder.tick()
        assertFalse(recorder.collecting)
        assertEquals("frozen", recorder.status().getString("state"))
        assertEquals((1L..603L).toList(), allRecords(id).map { it.getString("seq").toLong() })
        recorder.clear(id)
        val fresh = start()
        assertEquals("2", recorder.fetch(fresh, 0, 32).getString("latestSeq"))
    }
    @Test fun staleSlowWriteCannotEndAReplacementCapture() {
        val first = start()
        recorder.end(first)
        recorder.clear(first)
        val second = start()
        recorder.disconnectCapture(first, "slow_client")
        assertTrue(recorder.collecting)
        assertEquals(second, recorder.status().getString("captureId"))
    }
    @Test fun oldNativeCompletionCannotContaminateNewCaptureOnTheSameSession() {
        val first = start()
        val operation = recorder.operation("receiver", 73, DiagnosticKind.AUDIO_OUTPUT)
        recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.BEGIN,
            operation = operation, point = DiagnosticPoint.WRITE)
        recorder.end(first)
        recorder.clear(first)
        val second = start()
        recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.COMPLETE,
            operation = operation, point = DiagnosticPoint.WRITE)
        recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.COMPLETE,
            operation = 0, point = DiagnosticPoint.WRITE)
        assertEquals(2, records(second).length())
    }
    @Test fun completedFastOperationsAggregateDurationAndBytes() {
        val id = start()
        val operation = recorder.operation("receiver", 73, DiagnosticKind.AUDIO_OUTPUT)
        recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.BEGIN,
            operation = operation, point = DiagnosticPoint.WRITE)
        now += 500_000
        recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.COMPLETE,
            operation = operation, point = DiagnosticPoint.WRITE, count = 64, bytes = 128)
        now += 200_000_000
        recorder.tick()
        val summary = allRecords(id).first { it.getJSONObject("data").optJSONObject("metrics")
            ?.optString("schema") == "operation_summary" }
            .getJSONObject("data").getJSONObject("metrics")
        assertEquals("1", summary.getString("started"))
        assertEquals("1", summary.getString("completed"))
        assertEquals("128", summary.getString("bytes"))
        assertEquals("64", summary.getString("units"))
        assertEquals("1", summary.getJSONObject("durationBuckets").getString("under1Ms"))
        assertEquals("500000", summary.getString("maxDurationNs"))
        assertTrue(allRecords(id).none {
            it.getString("kind") == "AUDIO_OUTPUT" &&
                it.getJSONObject("data").getString("stage") in setOf("begin", "complete")
        })
    }

    @Test fun pairedAudioAndTransportMetricsUseIndependentOperations() {
        val id = start(setOf("audio.transport", "transport.health"))
        val operations = recorder.transportOperations("receiver", 73, includeAudio = true)
        assertTrue(operations.audio > 0)
        assertTrue(operations.health > 0)
        assertNotEquals(operations.audio, operations.health)

        for ((kind, operation) in listOf(
            DiagnosticKind.AUDIO_TRANSPORT to operations.audio,
            DiagnosticKind.TRANSPORT_HEALTH to operations.health
        )) {
            recorder.observe("receiver", 73, kind, DiagnosticStage.BEGIN, track = 2,
                operation = operation, point = DiagnosticPoint.READ)
            now += 1_000_000
            recorder.observe("receiver", 73, kind, DiagnosticStage.COMPLETE, track = 2,
                operation = operation, point = DiagnosticPoint.READ)
        }
        recorder.end(id)

        val records = allRecords(id)
        val ended = records.single { it.getString("kind") == "CAPTURE_ENDED" }.getJSONObject("data")
        assertEquals("0", ended.getString("inFlightNotTracked"))
        assertEquals(0, ended.getInt("inFlightCount"))
        for (kind in listOf("AUDIO_TRANSPORT", "TRANSPORT_HEALTH")) {
            val summary = records.single {
                it.getString("kind") == kind &&
                    it.getJSONObject("data").optJSONObject("metrics")?.optString("schema") == "operation_summary"
            }.getJSONObject("data").getJSONObject("metrics")
            assertEquals("1", summary.getString("started"))
            assertEquals("1", summary.getString("completed"))
        }
    }

    @Test fun routineFloodCannotEvictRecoverySessionOrLifecycleEvidence() {
        val id = start(setOf("audio.output", "recovery", "session"))
        recorder.tick()
        recorder.observe("receiver", 73, DiagnosticKind.RECOVERY, DiagnosticStage.RESET,
            track = 2, generation = 9, reason = DiagnosticReason.FAILURE)
        repeat(24) {
            repeat(800) {
                recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.CONFIG)
            }
            recorder.tick()
        }
        recorder.observe("receiver", 73, DiagnosticKind.SESSION, DiagnosticStage.FAILED)
        recorder.end(id)
        val retained = allRecords(id)
        assertTrue(retained.any { it.getString("kind") == "RECOVERY" &&
            it.getJSONObject("data").getString("stage") == "reset" })
        assertTrue(retained.any { it.getString("kind") == "SESSION" &&
            it.getJSONObject("data").getString("stage") == "failed" })
        assertTrue(retained.any { it.getString("kind") == "CAPTURE_ENDED" })
        assertTrue(recorder.status().getString("evictedAfterRetention").toLong() > 0)
    }

    @Test fun sustainedThreeMinuteTrafficIsSampledAndStaysInsideRetentionBudget() {
        val id = start(durationMs = 180000, periodMs = 1000)
        repeat(180) {
            repeat(1254) {
                val operation = recorder.operation("receiver", 73, DiagnosticKind.AUDIO_OUTPUT)
                recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.BEGIN,
                    operation = operation, point = DiagnosticPoint.READ)
                recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.COMPLETE,
                    operation = operation, point = DiagnosticPoint.READ, bytes = 256)
            }
            now += 1_000_000_000L
            recorder.tick()
        }
        recorder.end(id)
        val retained = allRecords(id)
        val summaries = retained.filter {
            it.getJSONObject("data").optJSONObject("metrics")?.optString("schema") == "operation_summary"
        }
        assertEquals(180, summaries.size)
        assertEquals(225720L, summaries.sumOf {
            it.getJSONObject("data").getJSONObject("metrics").getString("completed").toLong()
        })
        assertTrue(retained.size < DiagnosticRecorder.MAX_RECORDS)
        val bytes = retained.sumOf { it.toString().toByteArray(Charsets.UTF_8).size }
        assertTrue(bytes <= DiagnosticRecorder.MAX_BYTES)
        assertEquals("0", recorder.status().getJSONObject("lossWatermarks").getJSONObject("retention")
            .getJSONObject("routine").getString("count"))
    }

    @Test fun zeroOperationTimingCallsCoalesceToOneTypedPerPeriodSummary() {
        val id = start()
        repeat(5000) {
            recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.SAMPLE,
                point = DiagnosticPoint.TIMING, bytes = 4)
        }
        now += 100_000_000L
        recorder.tick()
        val summary = allRecords(id).single { it.getJSONObject("data").optJSONObject("metrics")
            ?.optString("schema") == "operation_summary" }
            .getJSONObject("data").getJSONObject("metrics")
        assertEquals("5000", summary.getString("zeroOperationEvents"))
        assertEquals("20000", summary.getString("bytes"))
        assertEquals("timing", summary.getString("point"))
    }

    @Test fun slowOperationSummaryRetainsOneBoundedCorrelatedExample() {
        val id = start()
        val operation = recorder.operation("receiver", 73, DiagnosticKind.AUDIO_OUTPUT)
        recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.BEGIN,
            track = 2, generation = 7, operation = operation, point = DiagnosticPoint.AUDIO_START_WAIT)
        now += 25_000_000L
        recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.COMPLETE,
            track = 2, generation = 7, operation = operation, pts = 12345, count = 4,
            bytes = 256, point = DiagnosticPoint.AUDIO_START_WAIT)
        now += 100_000_000L
        recorder.tick()
        val metrics = allRecords(id).single { it.getJSONObject("data").optJSONObject("metrics")
            ?.optString("schema") == "operation_summary" }
            .getJSONObject("data").getJSONObject("metrics")
        assertEquals("audio_start_wait", metrics.getString("point"))
        assertEquals("1", metrics.getString("slow"))
        assertEquals("$operation", metrics.getString("slowExampleOperationId"))
        assertEquals("25000000", metrics.getString("slowExampleDurationNs"))
        assertEquals(2, metrics.getInt("slowExampleTrack"))
        assertEquals(7, metrics.getInt("slowExampleGeneration"))
        assertEquals("12345", metrics.getString("slowExamplePtsUs"))
        assertEquals("4", metrics.getString("slowExampleCount"))
        assertEquals("256", metrics.getString("slowExampleBytes"))
    }

    @Test fun fetchAndStatusCursorMetadataShareOneLivePublicationSnapshot() {
        val id = start()
        val fetchFailure = publishAfterResponseSnapshot {
            recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.CONFIG)
        }
        val page = recorder.fetch(id, 0, 32)
        assertNull(fetchFailure.get())
        assertLossWatermarks(page)
        val pageLatest = page.getString("latestSeq").toLong()
        val records = page.getJSONArray("records")
        for (index in 0 until records.length()) {
            assertTrue(records.getJSONObject(index).getString("seq").toLong() <= pageLatest)
        }

        val statusFailure = publishAfterResponseSnapshot {
            recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.CONFIG)
        }
        val status = recorder.status()
        assertNull(statusFailure.get())
        assertLossWatermarks(status)

        recorder.end(id)
        val frozen = recorder.status()
        assertEquals("frozen", frozen.getString("state"))
        assertLossWatermarks(frozen)
        assertLossWatermarks(recorder.fetch(id, 0, 32))
    }

    @Test fun admissionLossMetadataStaysAlignedWithConcurrentCapacityDrops() {
        val id = start()
        recorder.tick()
        val failure = publishAfterResponseSnapshot {
            repeat(DiagnosticRecorder.PENDING - DiagnosticRecorder.CRITICAL_RESERVED + 1) {
                recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.CONFIG)
            }
        }
        val page = recorder.fetch(id, 0, 32)
        assertNull(failure.get())
        assertEquals("0", page.getString("droppedBeforeRetention"))
        assertLossWatermarks(page)

        val updated = recorder.status()
        assertEquals("1", updated.getString("droppedBeforeRetention"))
        assertLossWatermarks(updated)
    }

    private fun withReservedProducer(action: (String) -> Unit) {
        val id = start()
        recorder.tick()
        val reserved = CountDownLatch(1)
        val publish = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        recorder.afterSequenceReservation = {
            recorder.afterSequenceReservation = null
            reserved.countDown()
            check(publish.await(5, TimeUnit.SECONDS)) { "Publication was not released" }
        }
        Thread {
            try {
                recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.CONFIG)
            } catch (error: Throwable) {
                failure.set(error)
            } finally { finished.countDown() }
        }.start()
        try {
            assertTrue(reserved.await(5, TimeUnit.SECONDS))
            action(id)
        } finally {
            publish.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertNull(failure.get())
        }
    }

    @Test fun frozenFetchDistinguishesUnpublishedReservationAndDeliversFinalTailAfterResume() {
        var id = ""
        var endedNs = ""
        fun fetch() = recorder.fetch(id, 2, 32)
        withReservedProducer { capture ->
            id = capture
            val operation = recorder.operation("receiver", 73, DiagnosticKind.AUDIO_OUTPUT)
            recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.BEGIN,
                operation = operation, point = DiagnosticPoint.READ)
            endedNs = recorder.end(id).getString("endedNs")
            repeat(3) {
                val page = fetch()
                assertEquals(0, page.getJSONArray("records").length())
                assertEquals("2", page.getString("latestSeq"))
                assertEquals("2", page.getString("nextAfterSeq"))
                assertFalse(page.getBoolean("hasMore"))
                assertEquals(3, page.getInt("pendingRecords"))
                assertLossWatermarks(page)
                assertEquals(3, recorder.status().getInt("pendingRecords"))
            }
        }
        val page = fetch()
        val tail = page.getJSONArray("records")
        assertEquals(3, tail.length())
        assertEquals(listOf("3", "4", "5"), (0 until tail.length()).map {
            tail.getJSONObject(it).getString("seq")
        })
        assertEquals("AUDIO_OUTPUT", tail.getJSONObject(0).getString("kind"))
        assertEquals("operation_summary", tail.getJSONObject(1).getJSONObject("data")
            .getJSONObject("metrics").getString("schema"))
        assertEquals("CAPTURE_ENDED", tail.getJSONObject(2).getString("kind"))
        assertEquals(0, page.getInt("pendingRecords"))
        assertFalse(page.getBoolean("hasMore"))
        assertEquals("5", page.getString("latestSeq"))
        assertEquals(endedNs, recorder.status().getString("endedNs"))
        assertEquals("frozen", recorder.status().getString("state"))
        assertLossWatermarks(page)
    }

    @Test fun stalledReservationKeepsAdmissionBoundedAndCannotRenewOrResurrectFrozenLease() {
        withReservedProducer { id ->
            repeat(3000) {
                recorder.observe("receiver", 73, DiagnosticKind.AUDIO_OUTPUT, DiagnosticStage.WINDOW)
            }
            recorder.end(id)
            val page = recorder.fetch(id, 2, 32)
            assertTrue(page.getInt("pendingRecords") in 1..DiagnosticRecorder.PENDING)
            assertTrue(page.getString("droppedBeforeRetention").toLong() > 0)
            assertFalse(page.getBoolean("hasMore"))
            assertEquals("2", page.getString("latestSeq"))
            assertLossWatermarks(page)
            now += 120_000_000_000L
            assertEquals("idle", recorder.status().getString("state"))
            error("CAPTURE_NOT_FOUND") { recorder.fetch(id, 2, 32) }
        }
        assertEquals("idle", recorder.status().getString("state"))
        assertFalse(recorder.collecting)
    }
}
