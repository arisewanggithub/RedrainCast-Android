package dev.redrain.cast.diagnostics

import org.json.JSONObject
import dev.redrain.cast.BuildConfig
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.media.AudioStartDecision
import org.screencopy.receiver.media.AudioCumulativeSnapshot
import org.screencopy.receiver.media.AudioSummaryOutputMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class DiagnosticRecorderTest {
    @Test fun legacyDropAndMaximumContentionAreBoundedAndUnknown() {
        var now = 100L
        val recorder = DiagnosticRecorder { now }
        recorder.sessionStarted("receiver", 42)
        val id = recorder.start("receiver", 42, setOf("audio.output"), 1000, 100).getString("captureId")
        val field = DiagnosticRecorder::class.java.getDeclaredField("capture").apply { isAccessible = true }
        val capture = field.get(recorder) as DiagnosticRecorder.Capture
        var drops = 0
        recorder.recordAdmissionDrop(capture, 0, now, beforeCountCasForTest = {
            drops++
            capture.dropCounts.incrementAndGet(0)
        })
        assertEquals(4, drops)
        val loss = recorder.status().getJSONObject("lossWatermarks").getJSONObject("admission")
        assertTrue(loss.isNull("total"))
        assertTrue(loss.getJSONObject("routine_capacity").isNull("count"))
        assertTrue(recorder.status().isNull("droppedBeforeRetention"))

        val index = (DiagnosticKind.AUDIO_OUTPUT.ordinal * DiagnosticPoint.values().size +
            DiagnosticPoint.READ.ordinal) * 11 + 10
        var conflicts = 0
        recorder.updateMax(capture, DiagnosticKind.AUDIO_OUTPUT, DiagnosticPoint.READ, 100,
            beforeCasForTest = { conflicts++; capture.metrics.incrementAndGet(index) })
        assertEquals(4, conflicts)
        now += 100_000_000L
        recorder.tick()
        val records = recorder.fetch(id, 0, 32).getJSONArray("records")
        val summary = (0 until records.length()).map { records.getJSONObject(it) }
            .mapNotNull { it.optJSONObject("data")?.optJSONObject("metrics") }
            .single { it.optString("schema") == "operation_summary" }
        assertTrue(summary.isNull("maxDurationNs"))
    }

    @Test fun liveAdmissionLossIsBoundedAndReportsUnknownOnContentionAndOverflow() {
        val recorder = DiagnosticRecorder { 100L }
        recorder.sessionStarted("sender", 42)
        val id = recorder.startLiveSummary("sender", 42, 60_000, AtomicBoolean(true)).getString("captureId")
        val field = DiagnosticRecorder::class.java.getDeclaredField("capture").apply { isAccessible = true }
        val capture = field.get(recorder) as DiagnosticRecorder.Capture
        recorder.recordAdmissionDrop(capture, 0, 100)
        assertEquals("1", recorder.liveLoss(id).getJSONArray(5).getJSONArray(0).getString(0))
        var conflicts = 0
        recorder.recordAdmissionDrop(capture, 0, 101, beforeCountCasForTest = {
            conflicts++
            capture.dropCounts.incrementAndGet(0)
        })
        assertEquals(4, conflicts)
        recorder.recordAdmissionDrop(capture, 0, 102)
        var watermarks = recorder.liveLoss(id)
        assertTrue(watermarks.isNull(4))
        assertTrue(watermarks.getJSONArray(5).getJSONArray(0).isNull(0))
        assertTrue(recorder.status().isNull("droppedBeforeRetention"))
        LiveSummaryWire.validateLoss(watermarks)
        capture.dropCounts.set(1, Long.MAX_VALUE)
        recorder.recordAdmissionDrop(capture, 1, 103)
        watermarks = recorder.liveLoss(id)
        assertTrue(watermarks.getJSONArray(5).getJSONArray(1).isNull(0))
        LiveSummaryWire.validateLoss(watermarks)
        recorder.recordAdmissionDrop(capture, 2, 104, attempts = 0)
        watermarks = recorder.liveLoss(id)
        assertTrue(watermarks.getJSONArray(5).getJSONArray(2).isNull(1))
        assertTrue(watermarks.getJSONArray(5).getJSONArray(2).isNull(2))
        LiveSummaryWire.validateLoss(watermarks)
    }

    @Test fun batchedReceiverTailDrainsThroughTerminalAndCannotCrossReplacement() {
        val recorder = DiagnosticRecorder { 10L }
        recorder.sessionStarted("receiver", 944)
        val source = AdmittedLiveDiagnosticSource.attach(recorder, 944, { true },
            setOf("audio.queue"), LiveTrackApplicability("enabled", "enabled"), null, null)
        try {
            repeat(100) {
                recorder.observe("receiver", 944, DiagnosticKind.AUDIO_QUEUE, DiagnosticStage.ADMITTED)
            }
            source.finishReceiverTail()
            val page = source.page(0, null, 0)
            val records = LiveDiagnosticBatches.decode(page.getJSONObject("batch"), 944, source.captureId, "receiver")
            assertTrue(records.any { it.optString("kind") == "LIVE_SUMMARY" &&
                it.getJSONObject("data").optBoolean("final") })
            assertEquals("diagnostic_stopped", records.last().getString("kind"))
            val last = records.last().getString("seq").toLong()
            assertEquals("ended", source.page(last, null, 0).getString("status"))
            recorder.sessionStarted("receiver", 945)
            assertEquals("SESSION_ENDED",
                assertThrows(DiagnosticError::class.java) { source.page(0, null, 0) }.code)
        } finally { source.cleanup() }
    }

    @Test fun batchedPagesSustainAsymmetricCapturedRatesWithoutDeliveryGaps() {
        val contract = JSONObject()
        for ((role, rate, fetchPeriod) in listOf(Triple("sender", 55, 2), Triple("receiver", 180, 4))) {
            var now = 10L
            val recorder = DiagnosticRecorder { now }
            recorder.sessionStarted(role, 945)
            val permitted = AtomicBoolean(true)
            val source = AdmittedLiveDiagnosticSource.attach(recorder, 945, permitted::get,
                if (role == "receiver") setOf("audio.queue", "audio.transport", "audio.output")
                else setOf("audio.queue"), LiveTrackApplicability("enabled", "enabled"), null, null, role)
            var after = 0L
            var summaries = 0
            var requests = 0
            var delivered = 0
            var maxFrame = 0
            try {
                repeat(1000) { step ->
                    val count = ((step + 1) * rate / 10) - (step * rate / 10)
                    repeat(count) {
                        val kind = if (role == "sender") DiagnosticKind.AUDIO_QUEUE else when (it % 3) {
                            0 -> DiagnosticKind.AUDIO_QUEUE
                            1 -> DiagnosticKind.AUDIO_TRANSPORT
                            else -> DiagnosticKind.AUDIO_OUTPUT
                        }
                        recorder.observe(role, 945, kind, DiagnosticStage.ADMITTED,
                            generation = step / 100 + 1, pts = step * 100_000L + it, count = it.toLong())
                    }
                    now += 100_000_000L
                    recorder.tick()
                    if ((step + 1) % fetchPeriod == 0) {
                        source.renew()
                        val page = source.page(after, null, 0)
                        if (page.has("batch")) contract.put(role, page)
                        requests++
                        assertFalse(page.has("selectionSkipped"))
                        val frame = JSONObject().put("state", "session-live-diagnostic").put("message", "metadata")
                            .put("run", "a".repeat(32)).put("requestId", "b".repeat(64)).put("result", page)
                        maxFrame = maxOf(maxFrame, frame.toString().toByteArray(Charsets.UTF_8).size)
                        assertTrue(maxFrame < 8192)
                        val records = if (page.has("batch")) {
                            LiveDiagnosticBatches.decode(page.getJSONObject("batch"), 945, source.captureId, role)
                        } else {
                            val chunk = LiveDiagnosticChunks.parse(page.getJSONObject("chunk"))
                            assertEquals(chunk.total, chunk.bytes.size)
                            listOf(JSONObject(String(chunk.bytes, Charsets.UTF_8)))
                        }
                        for (record in records) {
                            assertEquals(after + 1, record.getString("seq").toLong())
                            after++
                            delivered++
                            if (record.getString("kind") == "LIVE_SUMMARY") summaries++
                        }
                        assertEquals("0", page.getJSONArray("watermarks").getString(4))
                    }
                }
                assertTrue(delivered >= rate * 100)
                assertEquals(20, summaries)
                // Retention eviction also includes records already fetched: it is not delivery loss.
                assertTrue(recorder.liveLoss(source.captureId).getJSONArray(6)
                    .getJSONArray(0).getString(0).toLong() > 0)
                println("live-batch $role: delivered=$delivered requests=$requests simulatedSeconds=100 maxFrame=$maxFrame")
                permitted.set(false)
                val denied = assertThrows(DiagnosticError::class.java) { source.page(after, null, 0) }
                assertEquals("SESSION_ENDED", denied.code)
            } finally { source.cleanup() }
        }
        val directory = java.io.File("build", "diagnostics-contract").apply { mkdirs() }
        java.io.File(directory, "live-record-batches.json").writeText(contract.toString())
    }

    @Test fun liveCatchupPreservesOrderWithoutBacklogOrSummaryAndPinsContinuation() {
        var now = 10L
        val recorder = DiagnosticRecorder { now }
        recorder.sessionStarted("sender", 946)
        val source = AdmittedLiveDiagnosticSource.attach(recorder, 946, { true },
            setOf("audio.queue"), LiveTrackApplicability("enabled", "enabled"), null, null, "sender")
        try {
            repeat(10) { recorder.observe("sender", 946, DiagnosticKind.AUDIO_QUEUE, DiagnosticStage.ADMITTED) }
            val first = source.chunk(0, null, 0)
            assertFalse(first.has("selectionSkipped"))
            val firstSeq = LiveDiagnosticChunks.parse(first.getJSONObject("chunk")).sequence
            now += 5_000_000_000L
            recorder.tick()
            val ordered = source.chunk(firstSeq, null, 0)
            assertFalse(ordered.has("selectionSkipped"))
            val secondSeq = LiveDiagnosticChunks.parse(ordered.getJSONObject("chunk")).sequence
            assertEquals(firstSeq + 1, secondSeq)

            repeat(100) { recorder.observe("sender", 946, DiagnosticKind.AUDIO_QUEUE, DiagnosticStage.ADMITTED) }
            recorder.tick()
            // The older summary is already behind this cursor, so backlog alone must not skip.
            val summarySeq = source.snapshot(secondSeq, 32).records.map {
                JSONObject(String(it, Charsets.UTF_8))
            }.first { it.getString("kind") == "LIVE_SUMMARY" }.getString("seq").toLong()
            val noSummary = source.chunk(summarySeq, null, 0)
            assertFalse(noSummary.has("selectionSkipped"))
            val pinnedSeq = LiveDiagnosticChunks.parse(noSummary.getJSONObject("chunk")).sequence
            now += 5_000_000_000L
            recorder.tick()
            val continuation = source.chunk(summarySeq, pinnedSeq, 0)
            assertFalse(continuation.has("selectionSkipped"))
            assertEquals(pinnedSeq, LiveDiagnosticChunks.parse(continuation.getJSONObject("chunk")).sequence)
            val catchup = source.chunk(summarySeq, null, 0)
            val latest = LiveDiagnosticChunks.parse(catchup.getJSONObject("chunk"))
            assertEquals("LIVE_SUMMARY", JSONObject(String(latest.bytes, Charsets.UTF_8)).getString("kind"))
            assertTrue(catchup.getString("selectionSkipped").toLong() > 0)
        } finally { source.cleanup() }
    }

    @Test fun highRateLiveBacklogPrioritizesRecentSummariesAndReportsSkippedRecords() {
        for (role in listOf("sender", "receiver")) {
            var now = 10L
            val recorder = DiagnosticRecorder { now }
            recorder.sessionStarted(role, 947)
            val source = AdmittedLiveDiagnosticSource.attach(recorder, 947, { true },
                setOf("audio.queue"), LiveTrackApplicability("enabled", "enabled"), null, null, role)
            try {
                var after = 0L
                repeat(5) {
                    repeat(5) {
                        repeat(if (role == "sender") 180 else 700) {
                            recorder.observe(role, 947, DiagnosticKind.AUDIO_QUEUE, DiagnosticStage.ADMITTED)
                        }
                        now += 1_000_000_000L
                        recorder.tick()
                    }
                    val result = source.chunk(after, null, 0)
                    assertEquals("available", result.getString("status"))
                    val chunk = LiveDiagnosticChunks.parse(result.getJSONObject("chunk"))
                    val record = JSONObject(String(chunk.bytes, Charsets.UTF_8))
                    assertEquals("LIVE_SUMMARY", record.getString("kind"))
                    assertTrue(result.getString("selectionSkipped").toLong() > 0)
                    assertTrue(result.getString("selectionSkipped").toLong() <= chunk.sequence - after - 1)
                    assertEquals("0", result.getJSONArray("watermarks").getString(4))
                    after = chunk.sequence
                }
                assertTrue(recorder.liveLoss(source.captureId).getJSONArray(6)
                    .getJSONArray(0).getString(0).toLong() > 0)
            } finally { source.cleanup() }
        }
    }

    @Test fun senderPrearmCancellationNotifiesExactlyOnceRegardlessOfRegistrationOrder() {
        val early = LiveSenderPrearm()
        var earlyCalls = 0
        early.cancel()
        early.onCancel { earlyCalls++ }
        early.cancel()
        assertEquals(1, earlyCalls)
        val late = LiveSenderPrearm()
        var lateCalls = 0
        late.onCancel { lateCalls++ }
        late.cancel()
        late.cancel()
        assertEquals(1, lateCalls)
    }

    @Test fun receiverPrearmCapturesBeforeFetchAndExactCleanupDoesNotRetireSuccessor() {
        var now = 10L
        val recorder = DiagnosticRecorder { now }
        val prepared = recorder.prepareLiveReceiver(AtomicBoolean(true))
        assertTrue(recorder.bindPreparedReceiver(prepared, 9,
            LiveTrackApplicability("enabled", "disabled"), null, null))
        recorder.observe("receiver", 9, DiagnosticKind.SESSION, DiagnosticStage.ADMITTED)
        val conflict = recorder.prepareLiveReceiver(AtomicBoolean(true))
        assertFalse(recorder.bindPreparedReceiver(conflict, 10,
            LiveTrackApplicability("enabled", "disabled"), null, null))
        val source = AdmittedLiveDiagnosticSource.adoptReceiver(recorder, 9, prepared) { true }
        val records = source.snapshot(0, 32).records.map { JSONObject(String(it, Charsets.UTF_8)) }
        assertTrue(records.any { it.getString("kind") == "SESSION" &&
            it.getJSONObject("data").optString("stage") == "admitted" })
        source.cleanup()
        recorder.sessionEnded("receiver", 9)
        assertTrue(recorder.bindPreparedReceiver(conflict, 10,
            LiveTrackApplicability("enabled", "disabled"), null, null))
        recorder.retireLiveCapture(prepared.capture.id, prepared.owner)
        val replacement = AdmittedLiveDiagnosticSource.adoptReceiver(recorder, 10, conflict) { true }
        assertTrue(replacement.current())
        replacement.cleanup()
    }

    @Test fun receiverSessionEndFencesPrearmAndRetiresOnlyItsOwner() {
        val recorder = DiagnosticRecorder { 10L }
        val prepared = recorder.prepareLiveReceiver(AtomicBoolean(true))
        assertTrue(recorder.bindPreparedReceiver(prepared, 9,
            LiveTrackApplicability("enabled", "disabled"), null, null))
        val source = AdmittedLiveDiagnosticSource.adoptReceiver(recorder, 9, prepared) { true }
        recorder.sessionEnded("receiver", 9)
        assertFalse(prepared.owner.get())
        assertFalse(source.current())
        assertNull(recorder.captureIdentity)
        val next = recorder.prepareLiveReceiver(AtomicBoolean(true))
        assertTrue(recorder.bindPreparedReceiver(next, 10,
            LiveTrackApplicability("enabled", "disabled"), null, null))
        source.cleanup()
        assertTrue(AdmittedLiveDiagnosticSource.adoptReceiver(recorder, 10, next) { true }.current())
        recorder.retireLiveCapture(next.capture.id, next.owner)
    }

    @Test fun prearmedSenderCapturesStartupAndExactRetirementPreservesSuccessor() {
        var now = 10L
        val recorder = DiagnosticRecorder { now }
        val arm = LiveSenderPrearm()
        val owner = arm.owner
        val id = checkNotNull(recorder.armNextLiveSender(arm, 10_000))
        now += 1_000_000_000L
        recorder.sessionStarted("sender", 42)
        recorder.observe("sender", 42, DiagnosticKind.SESSION, DiagnosticStage.ADMITTED)
        recorder.senderAudioRead(42, 3840)
        val source = AdmittedLiveDiagnosticSource.adoptSender(recorder, 42, owner, id, { true },
            LiveTrackApplicability("disabled", "enabled"), null)
        now += 5_000_000_000L
        val records = source.snapshot(0, 32).records.map { JSONObject(String(it, Charsets.UTF_8)) }
        assertTrue(records.any { it.getString("kind") == "SESSION" &&
            it.getJSONObject("data").optString("stage") == "admitted" })
        assertEquals("960", records.single { it.getString("kind") == "LIVE_SUMMARY" }
            .getJSONObject("data").getJSONObject("senderAudio").getString("frames"))
        source.cleanup()
        val successor = AdmittedLiveDiagnosticSource.attach(recorder, 42, { true },
            setOf("session"), LiveTrackApplicability("disabled", "disabled"), null, null, role = "sender")
        recorder.retireLiveCapture(id, owner)
        assertTrue(successor.current())
        successor.cleanup()
    }

    @Test fun cancelledOrExpiredPrearmCannotClaimLaterSession() {
        var now = 10L
        val recorder = DiagnosticRecorder { now }
        val arm = LiveSenderPrearm()
        val owner = arm.owner
        val id = checkNotNull(recorder.armNextLiveSender(arm, 1000))
        arm.cancel()
        recorder.sessionStarted("sender", 42)
        assertFalse(recorder.collecting)
        recorder.sessionEnded("sender", 42)
        recorder.retireLiveCapture(id, owner)
        val nextOwner = LiveSenderPrearm()
        checkNotNull(recorder.armNextLiveSender(nextOwner, 1000))
        now += 1_000_000_000L
        recorder.sessionStarted("sender", 43)
        assertFalse(recorder.collecting)
        assertNull(recorder.captureIdentity)
    }

    @Test fun liveSenderSummaryIncludesCaptureAudioCountersAndFencesRetiredOwner() {
        var now = 10L
        val recorder = DiagnosticRecorder { now }
        val active = AtomicBoolean(true)
        recorder.sessionStarted("sender", 9)
        val source = AdmittedLiveDiagnosticSource.attach(recorder, 9, active::get,
            setOf("session", "audio.capture"), LiveTrackApplicability("disabled", "enabled"),
            null, null, role = "sender")
        recorder.senderAudioRead(9, 3840)
        recorder.senderAudioRead(9, 0)
        recorder.senderAudioRead(9, -1)
        recorder.senderAudioRead(10, 3840)
        now += 5_000_000_000L
        val records = source.snapshot(0, 32).records.map { JSONObject(String(it, Charsets.UTF_8)) }
        val audio = records.single { it.getString("kind") == "LIVE_SUMMARY" }
            .getJSONObject("data").getJSONObject("senderAudio")
        assertEquals("3", audio.getString("reads"))
        assertEquals("3840", audio.getString("bytes"))
        assertEquals("960", audio.getString("frames"))
        assertEquals("1", audio.getString("emptyReads"))
        assertEquals("1", audio.getString("failedReads"))
        active.set(false)
        recorder.senderAudioRead(9, 3840)
        source.cleanup()
        val next = AdmittedLiveDiagnosticSource.attach(recorder, 9, { true },
            setOf("audio.capture"), LiveTrackApplicability("disabled", "enabled"),
            null, null, role = "sender")
        now += 5_000_000_000L
        val nextAudio = next.snapshot(0, 32).records.map { JSONObject(String(it, Charsets.UTF_8)) }
            .single { it.getString("kind") == "LIVE_SUMMARY" }
            .getJSONObject("data").getJSONObject("senderAudio")
        assertEquals("0", nextAudio.getString("reads"))
        next.cleanup()
    }

    @Test fun liveReservationCanProduceSummaryAndSelectedDiagnosticRecordsTogether() {
        var localNow = 10L
        val local = DiagnosticRecorder { localNow }
        val owner = AtomicBoolean(true)
        local.sessionStarted("receiver", 9)
        val reservation = local.reserveLiveSummary("receiver", 9, owner,
            diagnosticFlags = setOf("session", "video.progress"))
        local.commitLiveReservation(reservation, applicability = LiveTrackApplicability("enabled", "disabled"))
        local.video("receiver", 9, 1, DiagnosticVideoStage.DECODED, 10)
        local.observe("receiver", 9, DiagnosticKind.SESSION, DiagnosticStage.FAILED,
            reason = DiagnosticReason.FAILURE)
        localNow += 5_000_000_000L
        val records = local.liveLaneSnapshot(reservation.captureId, 0, 32).records.map {
            JSONObject(String(it, Charsets.UTF_8))
        }
        assertTrue(records.any { it.getString("kind") == "LIVE_SUMMARY" })
        assertTrue(records.any { it.getString("kind") == "SESSION" &&
            it.getJSONObject("data").getString("stage") == "failed" })
        assertTrue(records.any { it.getString("kind") == "VIDEO_PROGRESS" })
        owner.set(false)
        local.tick()
        assertFalse(local.collecting)
        local.retireLiveCapture(reservation.captureId, owner)
        val successor = AtomicBoolean(true)
        val next = local.reserveLiveSummary("receiver", 9, successor)
        local.commitLiveReservation(next)
        local.retireLiveCapture(reservation.captureId, owner)
        assertEquals(next.captureId, local.captureIdentity)
    }

    @Test fun liveDiagnosticTimingRenewsAndRetiresWithExactOwner() {
        var localNow = 10L
        val local = DiagnosticRecorder { localNow }
        val owner = AtomicBoolean(true)
        local.sessionStarted("receiver", 9)
        val reservation = local.reserveLiveSummary("receiver", 9, owner,
            diagnosticFlags = setOf("audio.timing"))
        local.commitLiveReservation(reservation)
        val timing = checkNotNull(local.audioTiming(9))
        localNow += 59_000_000_000L
        local.renewLiveSummary(reservation.captureId, 60_000)
        localNow += 2_000_000_000L
        timing.record(localNow, 1, 1, DiagnosticAudioTiming.RECEIVED, 0, 0)
        assertEquals(1L, timing.attempted())
        local.retireLiveCapture(reservation.captureId, owner)
        timing.record(localNow, 1, 2, DiagnosticAudioTiming.RECEIVED, 0, 0)
        assertEquals(1L, timing.attempted())
        assertEquals(1L, timing.droppedBeforeSequence())
    }

    @Test fun admittedReceiverSourcePublishesAudioVideoAndLogsAndFencesRetiredOwner() {
        var localNow = 10_000_000_000L
        val local = DiagnosticRecorder { localNow }
        val active = AtomicBoolean(true)
        val audio = FakeLiveAudio("receiver")
        val attach = localNow
        audio.sample = audio.snapshot(1, attach - 1, attach - 1, 0, 3)
        local.sessionStarted("receiver", 9)
        val source = AdmittedLiveDiagnosticSource.attach(local, 9, active::get,
            setOf("session", "video.progress"), LiveTrackApplicability("enabled", "enabled"),
            { audio }, null)
        local.video("receiver", 9, 1, DiagnosticVideoStage.DECODED, 10)
        local.observe("receiver", 9, DiagnosticKind.SESSION, DiagnosticStage.FAILED,
            reason = DiagnosticReason.FAILURE)
        localNow += 1_000_000_000L
        audio.sample = audio.snapshot(2, localNow, attach - 1, 2, 10)
        local.tick()
        localNow += 4_000_000_000L
        audio.sample = audio.snapshot(5, localNow, attach + 1, 3, 15, 4)
        val records = source.snapshot(0, 32).records.map { JSONObject(String(it, Charsets.UTF_8)) }
        val summary = records.single { it.getString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertEquals("5", summary.getJSONObject("audio").getString("silenceFrames"))
        assertFalse(summary.isNull("video"))
        assertTrue(records.any { it.getString("kind") == "SESSION" &&
            it.getJSONObject("data").getString("stage") == "failed" })
        val assembly = LiveDiagnosticChunks.Assembly(9, source.captureId, current = source::current)
        val firstChunk = source.chunk(0, null, 0)
        assertEquals("available", firstChunk.getString("status"))
        val firstFrame = firstChunk.getJSONObject("chunk")
        val firstSequence = firstFrame.getString("seq").toLong()
        var combined = assembly.accept(firstFrame)
        var offset = LiveDiagnosticChunks.CHUNK_BYTES
        while (combined == null) {
            combined = assembly.accept(source.chunk(0, firstSequence, offset).getJSONObject("chunk"))
            offset += LiveDiagnosticChunks.CHUNK_BYTES
        }
        assertEquals(records.first().toString(), JSONObject(String(combined, Charsets.UTF_8)).toString())
        active.set(false)
        try {
            source.snapshot(0, 32)
            fail("Retired owner must not deliver records")
        } catch (error: DiagnosticError) { assertEquals("SESSION_ENDED", error.code) }
        source.cleanup()
        val next = AdmittedLiveDiagnosticSource.attach(local, 9, { true }, emptySet(),
            LiveTrackApplicability("enabled", "disabled"), null, null)
        source.cleanup()
        assertTrue(next.current())
        assertEquals(next.captureId, local.captureIdentity)
        next.cleanup()
    }

    @Test fun admittedReceiverSourceFencesRecorderSessionReplacementAndLeaseExpiry() {
        var localNow = 10L
        val local = DiagnosticRecorder { localNow }
        local.sessionStarted("receiver", 9)
        val source = AdmittedLiveDiagnosticSource.attach(local, 9, { true }, emptySet(),
            LiveTrackApplicability("enabled", "disabled"), null, null)
        local.sessionStarted("receiver", 10)
        assertFalse(source.current())
        try {
            source.snapshot(0, 1)
            fail("Replaced session must not deliver records")
        } catch (error: DiagnosticError) { assertEquals("SESSION_ENDED", error.code) }
        source.cleanup()
        val next = AdmittedLiveDiagnosticSource.attach(local, 10, { true }, emptySet(),
            LiveTrackApplicability("enabled", "disabled"), null, null)
        localNow += 60_000_000_000L
        assertFalse(next.current())
        next.cleanup()
    }

    @Test fun reservedReceiverLeaseStartsBeforeAckWhileSourceBoundaryUsesAttachCommit() {
        var localNow = 10L
        val local = DiagnosticRecorder { localNow }
        val owner = AtomicBoolean(true)
        local.sessionStarted("receiver", 9)
        val reservation = local.reserveLiveSummary("receiver", 9, owner)
        localNow += 1_000_000_000L
        val committed = localNow
        val info = local.commitLiveReservation(reservation,
            audioProvider = { throw AssertionError("Disabled audio must not bind") }, committedNs = committed,
            applicability = LiveTrackApplicability("enabled", "disabled"))
        assertEquals(committed.toString(), info.getString("startedNs"))
        assertEquals("60000000010", info.getString("expiresNs"))
        localNow = 60_000_000_010L
        local.video("receiver", 9, 1, DiagnosticVideoStage.DECODED, 0)
        local.tick()
        assertFalse(local.collecting)
        assertEquals("lease_expired", local.lastEndReason)
    }

    @Test fun processLiveConsentDoesNotGrantOrArmLegacyNextCast() {
        val local = DiagnosticRecorder { 10L }
        local.revoke()
        local.sessionStarted("sender", 9)
        val owner = AtomicBoolean(true)
        val reservation = local.reserveLiveSummary("sender", 9, owner, liveConsent = true)
        local.commitLiveReservation(reservation)
        local.retireLiveCapture(reservation.captureId, owner)
        try {
            local.startPairedSender(setOf("session"), 1000, 100)
            fail("Live consent is not legacy consent")
        } catch (error: DiagnosticError) { assertEquals("PERMISSION_REQUIRED", error.code) }
    }

    @Test fun liveStopCutoffDoesNotAdmitFinalOrTerminalAtEqualityAndExactRetirePreservesSuccessor() {
        var localNow = 10L
        val local = DiagnosticRecorder { localNow }
        val owner = AtomicBoolean(true)
        local.sessionStarted("sender", 9)
        val reservation = local.reserveLiveSummary("sender", 9, owner)
        val info = local.commitLiveReservation(reservation, committedNs = localNow,
            applicability = LiveTrackApplicability("enabled", "disabled"))
        val id = info.getString("captureId")
        local.fenceLiveSummaryAdmissions(id, localNow, 5_000_000_010L)
        local.prepareLiveSummaryStop(id)
        localNow = 5_000_000_010L
        local.end(id)
        val snapshot = local.liveLaneSnapshot(id, 0, 32)
        assertTrue(snapshot.records.isEmpty())
        assertFalse(snapshot.terminalPinned)
        local.retireLiveCapture(id, owner)
        val nextOwner = AtomicBoolean(true)
        val next = local.reserveLiveSummary("sender", 9, nextOwner)
        local.commitLiveReservation(next)
        local.retireLiveCapture(id, owner)
        assertEquals(next.captureId, local.captureIdentity)
    }

    @Test fun senderSummaryUsesRealRoleAndLossIncludesActuallyRetainedPinnedTerminal() {
        var localNow = 10L
        val local = DiagnosticRecorder { localNow }
        val owner = AtomicBoolean(true)
        local.sessionStarted("sender", 9)
        val reservation = local.reserveLiveSummary("sender", 9, owner)
        local.commitLiveReservation(reservation, committedNs = localNow,
            applicability = LiveTrackApplicability("enabled", "enabled"))
        local.prepareLiveSummaryStop(reservation.captureId)
        localNow++
        local.end(reservation.captureId)
        val snapshot = local.liveLaneSnapshot(reservation.captureId, 0, 32)
        assertTrue(snapshot.terminalPinned)
        val source = snapshot.records.map { LiveSummaryWire.decodeObject(it, 2048, 7) }
        source.forEach { LiveSummaryWire.validateSource(it, "sender", 9, reservation.captureId, "enabled", "enabled") }
        assertEquals("not_applicable", source.first().getJSONObject("data").getString("audioCoverage"))
        val terminal = LiveSummaryWire.validateSource(source.last(), "sender", 9, reservation.captureId, "enabled", "enabled")
        assertNotNull(LiveSummaryWire.validateTerminalLink(snapshot.watermarks, terminal))
    }

    @Test fun liveQueueAgeOverflowIsUnknownInsteadOfWrappedZero() {
        assertNull(liveQueueAgeNs(Long.MAX_VALUE, -1))
        assertNull(liveQueueAgeNs(0, Long.MIN_VALUE))
        assertEquals(Long.MAX_VALUE, liveQueueAgeNs(Long.MAX_VALUE, 0))
    }

    @Test fun liveQueueReversedClockAgeIsUnknown() {
        assertNull(liveQueueAgeNs(10, 11))
        assertNull(liveQueueAgeNs(Long.MIN_VALUE, Long.MAX_VALUE))
    }

    @Test fun liveQueueOrdinaryAgeUsesActualSignedClockDifference() {
        assertEquals(15L, liveQueueAgeNs(10, -5))
        assertEquals(15L, liveQueueAgeNs(-5, -20))
        assertEquals(0L, liveQueueAgeNs(-5, -5))
    }

    @Test fun liveQueueLookupFailuresNeverEmitCachedSuccess() {
        for (failAt in 1..3) {
            val source = LiveQueueSource()
            var calls = 0
            var failing = false
            recorder.sessionStarted("receiver", 73)
            val id = recorder.startLiveSummary("receiver", 73, 60_000, AtomicBoolean(true)).getString("captureId")
            recorder.setLiveSummaryQueueSources(id) { track ->
                if (track != 2) null else {
                    calls++
                    if (failing && calls == failAt) throw IllegalStateException("lookup failed")
                    source
                }
            }
            now++
            source.publish(checkNotNull(source.beginSample()), 73, 3, now, 2, 20, null, 48, 1000)
            failing = true
            repeat(2) {
                calls = 0
                now += 5_000_000_000L
                recorder.tick()
                val queue = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }
                    .getJSONObject("data").getJSONObject("queue").getJSONObject("audio")
                assertEquals("failure at lookup $failAt", "source_error", queue.getString("status"))
                assertFalse(queue.has("entries"))
                assertFalse(queue.has("observedAtNs"))
            }
            recorder.end(id)
            recorder.clear(id)
        }
    }

    @Test fun liveQueueInitialRequestExhaustionRemainsExplicit() {
        val source = LiveQueueSource(Long.MAX_VALUE)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummary("receiver", 73, 60_000, AtomicBoolean(true)).getString("captureId")
        recorder.setLiveSummaryQueueSources(id) { if (it == 2) source else null }
        repeat(2) {
            now += 5_000_000_000L
            recorder.tick()
        }
        recorder.prepareLiveSummaryStop(id)
        recorder.end(id)
        val queues = allRecords(id).filter { it.optString("kind") == "LIVE_SUMMARY" }.map {
            it.getJSONObject("data").getJSONObject("queue").getJSONObject("audio")
        }
        assertEquals(3, queues.size)
        queues.forEach {
            assertEquals("request_exhausted", it.getString("status"))
            assertFalse(it.has("entries"))
        }
    }

    @Test fun liveQueueExhaustionAfterValidSampleNeverRepeatsSuccess() {
        val source = LiveQueueSource(Long.MAX_VALUE - 1)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummary("receiver", 73, 60_000, AtomicBoolean(true)).getString("captureId")
        recorder.setLiveSummaryQueueSources(id) { if (it == 2) source else null }
        now++
        source.publish(checkNotNull(source.beginSample()), 73, 3, now, 2, 20, null, 48, 1000)
        assertEquals(Long.MAX_VALUE, source.latest()?.requestId)
        repeat(2) {
            now += 5_000_000_000L
            recorder.tick()
            val queue = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }
                .getJSONObject("data").getJSONObject("queue").getJSONObject("audio")
            assertEquals("request_exhausted", queue.getString("status"))
            assertFalse(queue.has("entries"))
            assertFalse(queue.has("observedAtNs"))
        }
    }

    @Test fun liveQueuesFenceCaptureAndReplacementAndReportStale() {
        val first = LiveQueueSource()
        val replacement = LiveQueueSource()
        var active: LiveQueueSource? = first
        first.request()
        first.publish(checkNotNull(first.beginSample()), 73, 1, now - 1, 9, 99, null, 48, 1000)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummary("receiver", 73, 60_000, AtomicBoolean(true)).getString("captureId")
        recorder.setLiveSummaryQueueSources(id) { if (it == 2) active else null }
        now += 1
        first.publish(checkNotNull(first.beginSample()), 73, 3, now, 2, 20, now - 1, 48, 1000)
        now += 4_999_999_999L
        recorder.tick()
        fun queue() = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }
            .getJSONObject("data").getJSONObject("queue").getJSONObject("audio")
        assertEquals("available", queue().getString("status"))
        assertEquals("4999999999", queue().getString("ageNs"))
        assertEquals("1000000001", queue().getString("observedAtNs"))
        assertEquals(3, queue().getInt("generation"))
        assertEquals(20, queue().getInt("bytes"))
        now += 5_000_000_000L
        recorder.tick()
        assertEquals("stale", queue().getString("status"))
        assertEquals("9999999999", queue().getString("ageNs"))
        active = replacement
        now += 5_000_000_000L
        recorder.tick()
        assertEquals("worker_changed", queue().getString("status"))
        now++
        replacement.publish(checkNotNull(replacement.beginSample()), 73, 4, now, 1, 7, null, 48, 1000)
        now += 4_999_999_999L
        recorder.tick()
        assertEquals("available", queue().getString("status"))
        assertEquals(4, queue().getInt("generation"))
        assertTrue(queue().getBoolean("workerChanged"))
        recorder.end(id)
        recorder.clear(id)
        val next = recorder.startLiveSummary("receiver", 73, 60_000, AtomicBoolean(true)).getString("captureId")
        recorder.setLiveSummaryQueueSources(next) { if (it == 2) active else null }
        now += 5_000_000_000L
        recorder.tick()
        val second = allRecords(next).last { it.optString("kind") == "LIVE_SUMMARY" }
            .getJSONObject("data").getJSONObject("queue").getJSONObject("audio")
        assertEquals("unavailable", second.getString("status"))
    }

    @Test fun liveQueueRejectsFutureAndWrongSessionSamples() {
        val source = LiveQueueSource()
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummary("receiver", 73, 60_000, AtomicBoolean(true)).getString("captureId")
        recorder.setLiveSummaryQueueSources(id) { if (it == 2) source else null }
        source.publish(checkNotNull(source.beginSample()), 74, 3, now, 1, 3, null, 48, 1000)
        now += 5_000_000_000L
        recorder.tick()
        fun queue() = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }
            .getJSONObject("data").getJSONObject("queue").getJSONObject("audio")
        assertEquals("unavailable", queue().getString("status"))
        source.publish(checkNotNull(source.beginSample()), 73, 3, now + 5_000_000_001L, 1, 3, null, 48, 1000)
        now += 5_000_000_000L
        recorder.tick()
        assertEquals("unavailable", queue().getString("status"))
    }

    private class FakeLiveAudio(val name: String) : LiveAudioSource {
        override val identity: Any = Any()
        var requests = 0L
        var sample: AudioCumulativeSnapshot? = null
        var onLatest: (() -> Unit)? = null
        var currentGeneration: Int? = null
        override fun request(): Long = ++requests
        override fun matchesSample(sample: AudioCumulativeSnapshot) =
            currentGeneration == null || currentGeneration == sample.generation
        override fun latest(): AudioCumulativeSnapshot? {
            val result = sample
            onLatest?.invoke()
            return result
        }
        fun snapshot(id: Long, at: Long, nativeAt: Long?, underruns: Long?, silence: Long,
                     discarded: Long = 0, request: Long = requests, epoch: Long = 0,
                     resets: Long = 0) = AudioCumulativeSnapshot(name, epoch, id, request, 7, at, 48000,
            AudioSummaryOutputMode.PLAYBACK_OUTPUT, nativeAt, underruns, resets,
            silence, silence, discarded, silence)
    }

    @Test fun liveAudioUsesActualIndependentBoundariesAndStopFence() {
        val source = FakeLiveAudio("producer")
        val attach = now
        source.sample = source.snapshot(1, attach - 1, attach - 1, 0, 3)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        assertEquals(1L, source.requests)
        now += 1_000_000_000L
        source.sample = source.snapshot(2, now, attach - 1, 2, 10)
        recorder.tick()
        now += 4_000_000_000L
        source.sample = source.snapshot(5, now, attach + 1, 3, 15, 4)
        recorder.tick()
        val first = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        val audio = first.getJSONObject("audio")
        assertEquals("delta", first.getString("audioCoverage"))
        assertEquals("${attach + 1_000_000_000L}", audio.getString("fromNs"))
        assertEquals("$now", audio.getString("toNs"))
        assertEquals("5", audio.getString("silenceFrames"))
        assertEquals("2", audio.getString("missedSamples"))
        assertTrue(audio.getBoolean("attachGap"))
        assertTrue(audio.getBoolean("partial"))
        assertTrue(audio.getBoolean("nativeAttachGap"))
        assertTrue(audio.isNull("nativeUnderruns"))
        assertEquals("${attach + 1}", audio.getString("nativeBaselineNs"))

        now += 2_000_000_000L
        val stoppedAt = recorder.prepareLiveSummaryStop(id)
        assertFalse(recorder.isLiveSummaryStopReady(id))
        source.sample = source.snapshot(6, now, now - 1, 5, 18, 7)
        assertTrue(recorder.isLiveSummaryStopReady(id))
        recorder.end(id)
        assertTrue(recorder.isLiveSummaryStopReady(id))
        val final = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertEquals(stoppedAt, now)
        assertFalse(final.getBoolean("audioTailUnknown"))
        assertTrue(final.getBoolean("nativeTailUnknown"))
        assertEquals("3", final.getJSONObject("audio").getString("silenceFrames"))
        assertEquals("2", final.getJSONObject("audio").getString("nativeUnderruns"))
    }

    @Test fun liveAudioStopTimestampFollowsAdmissionFence() {
        val source = FakeLiveAudio("producer")
        source.sample = source.snapshot(1, now, now, 0, 0)
        var advanceDuringLookup = false
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) {
            if (advanceDuringLookup) {
                now++
                advanceDuringLookup = false
            }
            source
        }.getString("captureId")
        val before = now
        advanceDuringLookup = true
        val stoppedAt = recorder.prepareLiveSummaryStop(id)
        assertEquals(before + 1, stoppedAt)
        source.sample = source.snapshot(2, before, before, 0, 0)
        assertFalse(recorder.isLiveSummaryStopReady(id))
        recorder.end(id)
    }

    @Test fun liveAudioReplacementAndUnpreparedStopNeverAttributeRetiredWorker() {
        val a = FakeLiveAudio("a")
        val b = FakeLiveAudio("b")
        var active: FakeLiveAudio? = a
        a.sample = a.snapshot(1, now, now, 0, 4)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { active }
            .getString("captureId")
        now += 5_000_000_000L
        a.sample = a.snapshot(2, now, now, 1, 6)
        recorder.tick()
        now += 1_000_000_000L
        b.sample = b.snapshot(1, now - 1, now - 1, 0, 99)
        active = b
        recorder.tick()
        now += 4_000_000_000L
        recorder.tick()
        val missing = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertTrue(missing.isNull("audio"))
        assertEquals("worker_changed", missing.getString("audioCoverage"))
        b.sample = b.snapshot(2, now, now, 0, 100)
        recorder.tick()
        now += 5_000_000_000L
        b.sample = b.snapshot(3, now, now, 0, 104)
        recorder.tick()
        val replacement = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertEquals("4", replacement.getJSONObject("audio").getString("silenceFrames"))
        assertEquals("0", replacement.getJSONObject("audio").getString("nativeUnderruns"))
        assertTrue(replacement.getJSONObject("audio").getBoolean("workerChanged"))
        recorder.prepareLiveSummaryStop(id)
        active = a
        assertTrue(recorder.isLiveSummaryStopReady(id))
        recorder.end(id)
        val final = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertTrue(final.isNull("audio"))
        assertTrue(final.getBoolean("audioTailUnknown"))
        assertTrue(final.getBoolean("nativeTailUnknown"))
    }

    @Test fun liveAudioFallbackAndNativeResetAreExplicit() {
        val source = FakeLiveAudio("12345678-1234-1234-1234-123456789012")
        source.sample = source.snapshot(1, now, now, 0, 0)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        now += 5_000_000_000L
        source.sample = source.snapshot(1, now, now, 0, 0, epoch = 1, resets = 1)
        recorder.tick()
        val reset = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertEquals("discontinuity", reset.getString("audioCoverage"))
        assertEquals("1", reset.getJSONObject("audio").getString("nativeResetsObserved"))
        assertTrue(reset.getJSONObject("audio").isNull("nativeUnderruns"))
        assertEquals("${now - 5_000_000_000L}", reset.getJSONObject("audio").getString("nativeFromNs"))
        assertEquals("$now", reset.getJSONObject("audio").getString("nativeToNs"))
        assertTrue(reset.getJSONObject("audio").isNull("missedSamples"))
        recorder.end(id)
        val final = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertEquals("no_new_sample", final.getString("audioCoverage"))
        assertTrue(final.getJSONObject("audio").isNull("silenceFrames"))
        assertTrue(final.getBoolean("audioTailUnknown"))
        assertTrue(final.getBoolean("nativeTailUnknown"))
    }

    @Test fun liveAudioUnacknowledgedStopAndChangedCastStayUnknown() {
        val source = FakeLiveAudio("a")
        source.sample = source.snapshot(1, now, now, 0, 0)
        val owner = AtomicBoolean(true)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, owner) { source }
            .getString("captureId")
        now += 1_000_000_000L
        recorder.prepareLiveSummaryStop(id)
        assertFalse(recorder.isLiveSummaryStopReady(id))
        var staleReads = 0
        source.onLatest = { staleReads++ }
        recorder.sessionStarted("receiver", 74)
        assertTrue(recorder.isLiveSummaryStopReady(id))
        recorder.end(id)
        val records = allRecords(id)
        assertEquals(0, staleReads)
        assertFalse(records.any { it.optString("kind") == "LIVE_SUMMARY" })
        val terminal = records.last { it.optString("kind") == "diagnostic_stopped" }.getJSONObject("data")
        assertEquals("session_ended", terminal.getString("reason"))
        assertTrue(terminal.isNull("tailTruncated"))
    }

    @Test fun liveAudioFencesReplacementDuringSnapshotRead() {
        val first = FakeLiveAudio("retired")
        val next = FakeLiveAudio("current")
        var active: FakeLiveAudio? = first
        first.sample = first.snapshot(1, now, now, 0, 0)
        first.onLatest = { active = next }
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { active }
            .getString("captureId")
        now += 5_000_000_000L
        recorder.tick()
        val summary = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertTrue(summary.isNull("audio"))
        assertEquals("worker_changed", summary.getString("audioCoverage"))
        assertTrue(summary.getBoolean("audioTailUnknown"))
    }

    @Test fun liveAudioLateWorkerCannotUsePreBindingSampleAsBaseline() {
        val source = FakeLiveAudio("late")
        var active: FakeLiveAudio? = null
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { active }
            .getString("captureId")
        source.sample = source.snapshot(1, now + 1_000_000_000L, now + 1_000_000_000L, 0, 50)
        now += 2_000_000_000L
        active = source
        recorder.tick()
        now += 3_000_000_000L
        recorder.tick()
        val summary = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertTrue(summary.isNull("audio"))
        assertTrue(summary.getBoolean("audioTailUnknown"))
        assertEquals(2L, source.requests)
    }

    @Test fun liveAudioFencesOldGenerationAndRevokedOwner() {
        val source = FakeLiveAudio("a")
        val owner = AtomicBoolean(true)
        source.currentGeneration = 7
        source.sample = source.snapshot(1, now, now, 0, 0)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, owner) { source }
            .getString("captureId")
        source.currentGeneration = 8
        now += 5_000_000_000L
        recorder.tick()
        val stale = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertTrue(stale.isNull("audio"))
        assertEquals("worker_changed", stale.getString("audioCoverage"))
        owner.set(false)
        recorder.tick()
        val final = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertTrue(final.isNull("audio"))
        assertTrue(final.getBoolean("audioTailUnknown"))
    }

    @Test fun liveAudioStopTimeoutDoesNotDuplicateLastSample() {
        val source = FakeLiveAudio("a")
        source.sample = source.snapshot(1, now, now, 0, 0)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        now += 5_000_000_000L
        source.sample = source.snapshot(2, now, now, 1, 2)
        recorder.tick()
        now += 2_000_000_000L
        recorder.prepareLiveSummaryStop(id)
        assertFalse(recorder.isLiveSummaryStopReady(id))
        recorder.end(id)
        val final = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertEquals("no_new_sample", final.getString("audioCoverage"))
        assertTrue(final.getJSONObject("audio").isNull("silenceFrames"))
        assertFalse(final.getBoolean("audioFenceAcknowledged"))
        assertTrue(final.getBoolean("audioTailUnknown"))
        assertTrue(final.getBoolean("nativeTailUnknown"))
    }

    @Test fun liveAudioVirtualDiscardNeverClaimsNativeZero() {
        val source = FakeLiveAudio("a")
        source.sample = source.snapshot(1, now, null, null, 0)
            .copy(outputMode = AudioSummaryOutputMode.VIRTUAL_DISCARD)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        now += 5_000_000_000L
        source.sample = source.snapshot(2, now, null, null, 0)
            .copy(outputMode = AudioSummaryOutputMode.VIRTUAL_DISCARD)
        recorder.tick()
        val audio = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }
            .getJSONObject("data").getJSONObject("audio")
        assertEquals("virtual_discard", audio.getString("mode"))
        assertEquals("0", audio.getString("silenceFrames"))
        assertFalse(audio.getBoolean("nativeAvailable"))
        assertTrue(audio.isNull("nativeUnderruns"))
        assertTrue(audio.isNull("nativeResetsObserved"))
    }

    @Test fun liveAudioRejectsFutureSourceTimestamps() {
        val source = FakeLiveAudio("a")
        source.sample = source.snapshot(1, now, now, 0, 0)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        now += 5_000_000_000L
        source.sample = source.snapshot(2, now + 1, now + 1, 3, 10)
        recorder.tick()
        val data = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        val audio = data.getJSONObject("audio")
        assertTrue(audio.getBoolean("sourceError"))
        assertTrue(audio.isNull("silenceFrames"))
        assertTrue(data.getBoolean("audioTailUnknown"))
    }

    @Test fun liveAudioAndVideoMaximumValuesFit() {
        val source = FakeLiveAudio("12345678-1234-1234-1234-123456789012")
        source.sample = source.snapshot(1, now, now, 0, 0)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        for (stage in DiagnosticVideoStage.entries)
            recorder.video("receiver", 73, Int.MAX_VALUE, stage, -1, count = Long.MAX_VALUE)
        now += 5_000_000_000L
        source.sample = source.snapshot(Long.MAX_VALUE, now, now, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE)
        recorder.tick()
        val summary = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }
        assertTrue(summary.toString().toByteArray(Charsets.UTF_8).size <= DiagnosticRecorder.MAX_RECORD_BYTES)
        assertNotNull(summary.toString(), summary.getJSONObject("data").optJSONObject("audio"))
        assertNotNull(summary.toString(), summary.getJSONObject("data").optJSONObject("video"))
    }

    @Test fun liveSummaryWithBothQueuesAudioAndVideoFitsEnvelope() {
        val source = FakeLiveAudio("producer")
        source.sample = source.snapshot(1, now, now, 0, 0)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        val video = LiveQueueSource()
        val audio = LiveQueueSource()
        recorder.setLiveSummaryQueueSources(id) { if (it == 1) video else audio }
        video.publish(checkNotNull(video.beginSample()), 73, 1, now, 3, 300, now, 48, 8_388_608)
        audio.publish(checkNotNull(audio.beginSample()), 73, 1, now, 2, 20, now, 48, 524_288)
        recorder.video("receiver", 73, 1, DiagnosticVideoStage.DECODED, -1, count = 10)
        now += 5_000_000_000L
        source.sample = source.snapshot(2, now, now, 1, 10)
        recorder.tick()
        val summary = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }
        val data = summary.getJSONObject("data")
        assertTrue(summary.toString().toByteArray(Charsets.UTF_8).size <= DiagnosticRecorder.MAX_RECORD_BYTES)
        assertNotNull(summary.toString(), data.optJSONObject("audio"))
        assertNotNull(summary.toString(), data.optJSONObject("video"))
        val queues = data.getJSONObject("queue")
        assertEquals(3, queues.getJSONObject("video").getInt("entries"))
        assertEquals(2, queues.getJSONObject("audio").getInt("entries"))
    }

    @Test fun oversizedCombinedSummaryExplicitlyOmitsQueue() {
        val source = FakeLiveAudio("12345678-1234-1234-1234-123456789012")
        source.sample = source.snapshot(1, now, now, 0, 0)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        val video = LiveQueueSource()
        val audio = LiveQueueSource()
        recorder.setLiveSummaryQueueSources(id) { if (it == 1) video else audio }
        video.publish(checkNotNull(video.beginSample()), 73, Int.MAX_VALUE, now, Int.MAX_VALUE, Int.MAX_VALUE, now, Int.MAX_VALUE, Int.MAX_VALUE)
        audio.publish(checkNotNull(audio.beginSample()), 73, Int.MAX_VALUE, now, Int.MAX_VALUE, Int.MAX_VALUE, now, Int.MAX_VALUE, Int.MAX_VALUE)
        for (stage in DiagnosticVideoStage.entries)
            recorder.video("receiver", 73, Int.MAX_VALUE, stage, -1, count = Long.MAX_VALUE)
        now += 5_000_000_000L
        source.sample = source.snapshot(Long.MAX_VALUE, now, now, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE)
        recorder.tick()
        val summary = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }
        val data = summary.getJSONObject("data")
        assertTrue(summary.toString().toByteArray(Charsets.UTF_8).size <= DiagnosticRecorder.MAX_RECORD_BYTES)
        assertTrue(data.isNull("queue"))
        assertTrue(data.getBoolean("queueSizeOmitted"))
        assertNotNull(data.optJSONObject("audio"))
        assertNotNull(data.optJSONObject("video"))
        assertEquals("0", data.getString("admissionDrops"))
    }

    @Test fun finalLiveAudioAndVideoMaximumValuesFit() {
        val source = FakeLiveAudio("12345678-1234-1234-1234-123456789012")
        source.sample = source.snapshot(1, now, now, 0, 0)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        for (stage in DiagnosticVideoStage.entries)
            recorder.video("receiver", 73, Int.MAX_VALUE, stage, -1, count = Long.MAX_VALUE)
        now += 5_000_000_000L
        recorder.prepareLiveSummaryStop(id)
        source.sample = source.snapshot(Long.MAX_VALUE, now, now, Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE)
        recorder.end(id)
        val summary = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }
        val data = summary.getJSONObject("data")
        assertTrue(summary.toString().toByteArray(Charsets.UTF_8).size <= DiagnosticRecorder.MAX_RECORD_BYTES)
        assertNotNull(summary.toString(), data.optJSONObject("audio"))
        assertNotNull(summary.toString(), data.optJSONObject("video"))
        assertTrue(data.getBoolean("audioFenceAcknowledged"))
    }

    @Test fun oversizedLiveAudioTrimsWithoutAllocatingAnAdmissionLoss() {
        val source = FakeLiveAudio("x".repeat(3000))
        source.sample = source.snapshot(1, now, now, 0, 0)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        now += 5_000_000_000L
        source.sample = source.snapshot(2, now, now, 0, 1)
        recorder.tick()
        val summary = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }
        val data = summary.getJSONObject("data")
        assertTrue(summary.toString().toByteArray(Charsets.UTF_8).size <= DiagnosticRecorder.MAX_RECORD_BYTES)
        assertEquals("size_error", data.getString("audioCoverage"))
        assertEquals("0", data.getString("admissionDrops"))
        assertTrue(data.getBoolean("audioTailUnknown"))
    }

    @Test fun liveSummaryStopsAndReattachesWithoutRemovingCastRegistration() {
        recorder.sessionStarted("receiver", 73)
        val firstOwner = AtomicBoolean(true)
        val first = recorder.startLiveSummary("receiver", 73, 60_000, firstOwner).getString("captureId")
        recorder.video("receiver", 73, 1, DiagnosticVideoStage.DECODED, 10)
        now += 5_000_000_000L
        recorder.tick()
        val sample = allRecords(first).single { it.optString("kind") == "LIVE_SUMMARY" }
            .getJSONObject("data")
        assertEquals("1", sample.getJSONObject("video").getJSONObject("stages").getString("decoded"))
        assertTrue(sample.isNull("audio"))
        recorder.end(first)
        val final = allRecords(first).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertTrue(final.getBoolean("final"))
        recorder.clear(first)
        val second = recorder.startLiveSummary("receiver", 73, 60_000, AtomicBoolean(true))
            .getString("captureId")
        assertNotEquals(first, second)
        error("CAPTURE_NOT_FOUND") { recorder.renewLiveSummary(first, 60_000) }
        recorder.end(second)
    }

    @Test fun liveLeaseRenewalCannotReviveExpiredOrRevokedOwner() {
        recorder.sessionStarted("sender", 42)
        val owner = AtomicBoolean(true)
        val id = recorder.startLiveSummary("sender", 42, 60_000, owner).getString("captureId")
        now += 59_000_000_000L
        assertEquals(now + 60_000_000_000L, recorder.renewLiveSummary(id, 60_000))
        now += 60_000_000_000L
        error("SESSION_ENDED") { recorder.renewLiveSummary(id, 60_000) }
        recorder.clear(id)
        val nextOwner = AtomicBoolean(true)
        val next = recorder.startLiveSummary("sender", 42, 60_000, nextOwner).getString("captureId")
        nextOwner.set(false)
        error("SESSION_ENDED") { recorder.renewLiveSummary(next, 60_000) }
    }

    @Test fun liveLeaseCannotRenewAfterCastRegistrationChanges() {
        recorder.sessionStarted("sender", 42)
        val id = recorder.startLiveSummary("sender", 42, 60_000, AtomicBoolean(true)).getString("captureId")
        recorder.sessionStarted("sender", 43)
        error("SESSION_ENDED") { recorder.renewLiveSummary(id, 60_000) }
        assertEquals("session_ended", recorder.status().getString("endReason"))
    }

    @Test fun liveLeaseClockRegressionEndsCaptureAndCannotRenew() {
        val source = FakeLiveAudio("a")
        source.sample = source.snapshot(1, now, now, 0, 0)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        now += 5_000_000_000L
        source.sample = source.snapshot(2, now, now, 1, 1)
        recorder.tick()
        now -= 1
        recorder.tick()
        error("SESSION_ENDED") { recorder.renewLiveSummary(id, 60_000) }
        val final = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertTrue(final.getBoolean("final"))
        assertTrue(final.getBoolean("audioTailUnknown"))
        assertTrue(final.getBoolean("nativeTailUnknown"))
        assertEquals("lease_expired", recorder.end(id).getString("reason"))
    }

    @Test fun liveLeaseSignedWrapAndUnrepresentableElapsedFailClosed() {
        for ((start, after) in listOf(
            (Long.MAX_VALUE - 70_000_000_000L) to Long.MIN_VALUE,
            Long.MIN_VALUE to Long.MAX_VALUE
        )) {
            now = start
            recorder.sessionStarted("sender", 42)
            val id = recorder.startLiveSummary("sender", 42, 60_000, AtomicBoolean(true)).getString("captureId")
            now = after
            error("SESSION_ENDED") { recorder.renewLiveSummary(id, 60_000) }
            assertEquals("lease_expired", recorder.end(id).getString("reason"))
            recorder.clear(id)
        }
    }

    @Test fun liveProducerDetectsRegressionEvenIfClockRecoversBeforeRenewal() {
        recorder.sessionStarted("sender", 42)
        val id = recorder.startLiveSummary("sender", 42, 60_000, AtomicBoolean(true)).getString("captureId")
        now += 1_000_000_000L
        recorder.tick()
        now--
        recorder.video("sender", 42, 1, DiagnosticVideoStage.ENCODED, 10)
        now++
        error("SESSION_ENDED") { recorder.renewLiveSummary(id, 60_000) }
        assertEquals("lease_expired", recorder.end(id).getString("reason"))
    }

    @Test fun liveRenewalDeadlineOverflowEndsInsteadOfLeavingLeaseActive() {
        now = Long.MAX_VALUE - 70_000_000_000L
        recorder.sessionStarted("sender", 42)
        val id = recorder.startLiveSummary("sender", 42, 60_000, AtomicBoolean(true)).getString("captureId")
        now += 20_000_000_000L
        error("SESSION_ENDED") { recorder.renewLiveSummary(id, 60_000) }
        assertEquals("lease_expired", recorder.end(id).getString("reason"))
    }

    @Test fun liveProducerObservedExpiryCannotBeUndoneByClockRegression() {
        recorder.sessionStarted("sender", 42)
        val id = recorder.startLiveSummary("sender", 42, 60_000, AtomicBoolean(true)).getString("captureId")
        now += 60_000_000_000L
        recorder.video("sender", 42, 1, DiagnosticVideoStage.ENCODED, 10)
        now -= 1
        error("SESSION_ENDED") { recorder.renewLiveSummary(id, 60_000) }
        assertEquals("lease_expired", recorder.end(id).getString("reason"))
    }

    @Test fun liveStopClockRegressionDuringSnapshotCannotAcknowledge() {
        val source = FakeLiveAudio("a")
        source.sample = source.snapshot(1, now, now, 0, 0)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        now += 1_000_000_000L
        recorder.prepareLiveSummaryStop(id)
        source.sample = source.snapshot(2, now, now, 1, 1)
        source.onLatest = { now--; source.onLatest = null }
        assertTrue(recorder.isLiveSummaryStopReady(id))
        val final = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertFalse(final.getBoolean("audioFenceAcknowledged"))
        assertTrue(final.getBoolean("audioTailUnknown"))
        assertTrue(final.getBoolean("nativeTailUnknown"))
        error("SESSION_ENDED") { recorder.renewLiveSummary(id, 60_000) }
    }

    @Test fun liveRejectedAudioClockCannotMakeCachedTailsKnown() {
        val source = FakeLiveAudio("a")
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        now += 5_000_000_000L
        source.sample = source.snapshot(1, now, now, 0, 0)
        source.onLatest = {
            source.sample = source.snapshot(2, now + 1, now + 1, 1, 1)
            source.onLatest = null
        }
        recorder.tick()
        val summary = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertTrue(summary.getBoolean("audioTailUnknown"))
        assertTrue(summary.getBoolean("nativeTailUnknown"))
    }

    @Test fun liveNegativeClockSupportsRenewalAndCoveredStop() {
        now = -100_000_000_000L
        val source = FakeLiveAudio("a")
        source.sample = source.snapshot(1, now, now, 0, 0)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        now += 5_000_000_000L
        assertEquals(now + 60_000_000_000L, recorder.renewLiveSummary(id, 60_000))
        recorder.prepareLiveSummaryStop(id)
        source.sample = source.snapshot(2, now, now, 1, 1)
        assertTrue(recorder.isLiveSummaryStopReady(id))
        recorder.end(id)
        val final = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertTrue(final.getBoolean("audioFenceAcknowledged"))
        assertFalse(final.getBoolean("audioTailUnknown"))
        assertFalse(final.getBoolean("nativeTailUnknown"))
    }

    @Test fun liveClockMayCrossZeroWithoutDiscontinuity() {
        now = -5_000_000_000L
        val source = FakeLiveAudio("a")
        source.sample = source.snapshot(1, now, now, 0, 0)
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummaryWithAudioSource("receiver", 73, 60_000, AtomicBoolean(true)) { source }
            .getString("captureId")
        now = 1_000_000_000L
        recorder.prepareLiveSummaryStop(id)
        source.sample = source.snapshot(2, now, now, 1, 1)
        assertTrue(recorder.isLiveSummaryStopReady(id))
        recorder.end(id)
        val final = allRecords(id).last { it.optString("kind") == "LIVE_SUMMARY" }.getJSONObject("data")
        assertTrue(final.getBoolean("audioFenceAcknowledged"))
        assertFalse(final.getBoolean("audioTailUnknown"))
        assertFalse(final.getBoolean("nativeTailUnknown"))
    }

    @Test fun liveVideoSummaryFitsSourceEnvelopeAtLargestCounterValues() {
        recorder.sessionStarted("receiver", 73)
        val id = recorder.startLiveSummary("receiver", 73, 60_000, AtomicBoolean(true)).getString("captureId")
        for (stage in DiagnosticVideoStage.entries)
            recorder.video("receiver", 73, Int.MAX_VALUE, stage, -1, count = Long.MAX_VALUE)
        now += 5_000_000_000L
        recorder.tick()
        val summary = allRecords(id).single { it.optString("kind") == "LIVE_SUMMARY" }
        assertTrue(summary.toString().toByteArray(Charsets.UTF_8).size <= DiagnosticRecorder.MAX_RECORD_BYTES)
        assertEquals(DiagnosticVideoStage.entries.size,
            summary.getJSONObject("data").getJSONObject("video").getJSONObject("stages").length())
    }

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
        error(if (BuildConfig.DEBUG) "INVALID_ARGUMENT" else "UNSUPPORTED_FLAG") {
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
