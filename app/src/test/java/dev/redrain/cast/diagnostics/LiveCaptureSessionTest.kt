package dev.redrain.cast.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/** All transports and clocks in this fixture are in memory; no application singleton is initialized. */
class LiveCaptureSessionTest {
    private var now = 100L
    private val owner = AtomicBoolean(true)
    private fun capture() = LiveCaptureSession("p", 7, 9,
        LiveCaptureSession.Source("s", "cs"), LiveCaptureSession.Source("r", "cr"),
        LiveTrackApplicability("enabled", "disabled"), owner::get, { now }).also { it.commitAttach() }

    private fun record(role: String, seq: Long, terminal: Boolean = false): JSONObject {
        val data = if (terminal) JSONObject().put("reason", "requested")
            .put("pendingProducers", JSONObject.NULL).put("tailTruncated", true)
        else JSONObject().put("schema", "live_summary_v1").put("startedNs", "100")
            .put("sampledAtNs", now.toString()).put("final", false)
            .put("video", JSONObject.NULL).put("audio", JSONObject.NULL).put("queue", JSONObject.NULL)
            .put("videoProducersPending", JSONObject.NULL).put("videoTailUnknown", true)
            .put("audioCoverage", "not_applicable").put("audioTailUnknown", false).put("nativeTailUnknown", false)
            .put("admissionDrops", "0")
        return JSONObject().put("captureId", if (role == "sender") "s" else "r")
            .put("seq", seq.toString()).put("monoNs", now.toString())
            .put("kind", if (terminal) "diagnostic_stopped" else "LIVE_SUMMARY").put("data", data)
            .put("role", role).put("session", "9")
    }

    private fun loss(seq: Long) = JSONArray().put("live1").put(seq.toString())
        .put(seq.toString()).put(seq.toString()).put("0")
        .put(JSONArray().also { reasons ->
            repeat(5) { reasons.put(JSONArray().put("0").put(JSONObject.NULL).put(JSONObject.NULL)) }
        }).put(JSONArray().also { reasons ->
            repeat(3) { reasons.put(JSONArray().put("0").put(JSONObject.NULL).put(JSONObject.NULL).put(false)) }
        })

    @Test fun attachUsesOriginalRequestDeadlineNotReadyArrivalAndCommitsSourceAtSameInstant() {
        var committed: Long? = null
        now = 4_999_999_999L
        val capture = LiveCaptureSession("p", 7, 9,
            LiveCaptureSession.Source("s", "cs"), LiveCaptureSession.Source("r", "cr"),
            LiveTrackApplicability("unknown", "unknown"), owner::get, { now },
            requestDeadlineNs = 5_000_000_000L, commitSource = { committed = it })
        capture.commitAttach()
        assertEquals(now, committed)
        now = 5_000_000_000L
        assertFalse(capture.responseFence(attaching = true))
    }

    @Test fun stopFencesSourceBeforeEnqueuesUsingOriginalReceiptCutoff() {
        var fencedAt: Long? = null
        var cutoff: Long? = null
        val capture = LiveCaptureSession("p", 7, 9,
            LiveCaptureSession.Source("s", "cs"), LiveCaptureSession.Source("r", "cr"),
            LiveTrackApplicability("unknown", "unknown"), owner::get, { now },
            stopSource = { at, deadline -> fencedAt = at; cutoff = deadline })
        capture.commitAttach()
        now = 2_000_000_000L
        assertTrue(capture.beginStop(1_000_000_000L))
        assertEquals(now, fencedAt)
        assertEquals(6_000_000_000L, cutoff)
    }

    @Test fun terminalRequiresActualPrecedingLossAndRemainsImmutableAfterCutoff() {
        val capture = capture()
        assertTrue(capture.beginStop(now))
        capture.acknowledgeStopEnqueues(true, true)
        try {
            capture.admitRecord("receiver", record("receiver", 1, true))
            fail("Missing LOSS")
        } catch (error: DiagnosticError) { assertEquals("PROTOCOL", error.code) }
        capture.admitLoss("receiver", loss(1))
        assertTrue(capture.admitRecord("receiver", record("receiver", 1, true)))
        capture.resolveUnknown("sender")
        assertEquals(LiveCaptureSession.State.STOPPED, capture.state)
        assertFalse(capture.admitRecord("receiver", record("receiver", 2, true)))
        val page = capture.prepareFetch(0, 0, 1, "2")
        val result = capture.commitFetch(page)
        val receiver = result.getJSONObject("roles").getJSONObject("receiver")
        assertTrue(receiver.getBoolean("terminalConfirmed"))
        assertTrue(receiver.isNull("pendingProducers"))
        assertTrue(receiver.getBoolean("tailTruncated"))
        assertEquals("diagnostic_stopped", result.getJSONArray("records").getJSONObject(0)
            .getJSONObject("record").getString("kind"))
        assertTrue(capture.completeFetch(page, true))
    }

    @Test fun stopDrainsHistoricalSamplesWithoutInventingLossOrIncludingSenderPostCutoff() {
        val capture = capture()
        val senderRecords = (1L..34L).map { record("sender", it) }
        val receiverRecords = (1L..34L).map { record("receiver", it) }
        now = 200
        assertTrue(capture.beginStop(now))
        capture.acknowledgeStopEnqueues(true, true)
        senderRecords.forEach { assertTrue(capture.admitRecord("sender", it)) }
        receiverRecords.forEach { assertTrue(capture.admitRecord("receiver", it)) }
        assertFalse(capture.admitRecord("sender", record("sender", 35)))
        capture.admitLoss("sender", loss(36))
        assertTrue(capture.admitRecord("sender", record("sender", 36, true)))
        capture.admitLoss("receiver", loss(35))
        assertTrue(capture.admitRecord("receiver", record("receiver", 35, true)))
        var senderCursor = 0L
        var receiverCursor = 0L
        var senderCount = 0
        var receiverCount = 0
        var exhausted = false
        for (pageNumber in 0 until 70) {
            val page = capture.prepareFetch(senderCursor, receiverCursor, 32, "1")
            val result = capture.commitFetch(page)
            val roles = result.getJSONObject("roles")
            for (role in listOf("sender", "receiver")) {
                val intake = roles.getJSONObject(role).getJSONObject("proxyLoss").getJSONObject("intake")
                assertEquals("0", intake.getString("count"))
            }
            val records = result.getJSONArray("records")
            repeat(records.length()) { index ->
                if (records.getJSONObject(index).getString("role") == "sender") senderCount++ else receiverCount++
            }
            senderCursor = roles.getJSONObject("sender").getString("nextAfterSeq").toLong()
            receiverCursor = roles.getJSONObject("receiver").getString("nextAfterSeq").toLong()
            assertTrue(capture.completeFetch(page, true))
            if (!roles.getJSONObject("sender").getBoolean("hasMore") &&
                !roles.getJSONObject("receiver").getBoolean("hasMore")) {
                exhausted = true
                break
            }
        }
        assertTrue(exhausted)
        assertEquals(35, senderCount)
        assertEquals(35, receiverCount)
        assertEquals(36, senderCursor)
        assertEquals(35, receiverCursor)
    }

    @Test fun deadlineEqualityFencesAllLateAdmissionsWithoutTimerCallback() {
        val capture = capture()
        assertTrue(capture.beginStop(now))
        capture.acknowledgeStopEnqueues(true, true)
        now += 5_000_000_000L
        assertFalse(capture.admitLoss("receiver", loss(1)))
        assertFalse(capture.admitRecord("receiver", record("receiver", 1, true)))
        assertEquals(LiveCaptureSession.State.STOPPED, capture.state)
        val page = capture.prepareFetch(0, 0, 1, "2")
        assertFalse(page.result.getJSONObject("roles").getJSONObject("receiver").getBoolean("terminalConfirmed"))
        assertTrue(page.result.getJSONObject("roles").getJSONObject("receiver").isNull("tailTruncated"))
        capture.completeFetch(page, true)
    }

    @Test fun limitOneAlternatesOnlyAfterFullyCompletedResponse() {
        val capture = capture()
        capture.admitRecord("sender", record("sender", 1))
        capture.admitRecord("receiver", record("receiver", 1))
        val first = capture.prepareFetch(0, 0, 1, "1")
        assertEquals("sender", first.result.getJSONArray("records").getJSONObject(0).getString("role"))
        capture.commitFetch(first)
        assertTrue(capture.completeFetch(first, true))
        val second = capture.prepareFetch(1, 0, 1, "2")
        assertEquals("receiver", second.result.getJSONArray("records").getJSONObject(0).getString("role"))
        capture.commitFetch(second)
        assertFalse(capture.completeFetch(second, false))
        assertEquals(LiveCaptureSession.State.RETIRED, capture.state)
        assertFalse(capture.completeFetch(second, true))
    }

    @Test fun renewalSnapshotIsExactly60000AndEqualityCannotResurrect() {
        val capture = capture()
        now += 1_234_567L
        val snapshot = capture.renew()
        now += 1_500_000L
        assertEquals(60_000, snapshot.getInt("leaseMs"))
        now += 60_000_000_000L - 1_500_000L
        assertFalse(capture.responseFence())
        assertEquals(LiveCaptureSession.State.RETIRED, capture.state)
    }

    @Test fun revokedOwnerCannotCompleteAnOldPinnedPage() {
        val capture = capture()
        capture.admitRecord("sender", record("sender", 1))
        val page = capture.prepareFetch(0, 0, 1, "1")
        capture.commitFetch(page)
        owner.set(false)
        assertFalse(capture.completeFetch(page, true))
        assertEquals(LiveCaptureSession.State.RETIRED, capture.state)
    }

    @Test fun failedStopEnqueueRetiresRatherThanPretendingPrecommitRejection() {
        val capture = capture()
        assertTrue(capture.beginStop(now))
        try {
            capture.acknowledgeStopEnqueues(true, false)
            fail("Failed lane enqueue")
        } catch (error: DiagnosticError) { assertEquals("STATE_UNAVAILABLE", error.code) }
        assertEquals(LiveCaptureSession.State.RETIRED, capture.state)
    }

    @Test fun higherBusyEpochDoesNotInvalidateEarlierHandleAndMaximumIsConsumedOnce() {
        val epochs = LiveCaptureEpochs()
        assertTrue(epochs.consumeReceiverAttempt(7, true))
        val active = capture()
        assertTrue(epochs.consumeReceiverAttempt(8, true))
        assertTrue(active.responseFence())
        assertTrue(epochs.consumeReceiverAttempt(Long.MAX_VALUE, true))
        try {
            epochs.consumeReceiverAttempt(Long.MAX_VALUE, true)
            fail("Exhausted epoch")
        } catch (error: DiagnosticError) { assertEquals("EPOCH_EXHAUSTED", error.code) }
    }

    @Test fun liveReservationBlocksLegacyAndStaleReleaseCannotAffectSuccessor() {
        val recorder = DiagnosticRecorder { now }
        recorder.sessionStarted("sender", 9)
        val first = recorder.reserveLiveSummary("sender", 9, owner)
        try {
            recorder.start("sender", 9, setOf("session"), 1000, 100)
            fail("Reserved slot")
        } catch (error: DiagnosticError) { assertEquals("CAPTURE_ACTIVE", error.code) }
        recorder.releaseLiveReservation(first)
        val second = recorder.reserveLiveSummary("sender", 9, owner)
        recorder.releaseLiveReservation(first)
        val capture = recorder.commitLiveReservation(second)
        recorder.setLiveTrackApplicability(capture.getString("captureId"), "enabled", "disabled")
        recorder.prepareLiveSummaryStop(capture.getString("captureId"))
        recorder.end(capture.getString("captureId"))
        val records = recorder.fetch(capture.getString("captureId"), 0, 32).getJSONArray("records")
        val terminal = records.getJSONObject(records.length() - 1)
        assertEquals("diagnostic_stopped", terminal.getString("kind"))
        assertEquals(setOf("reason", "pendingProducers", "tailTruncated"),
            terminal.getJSONObject("data").keys().asSequence().toSet())
        val summary = records.getJSONObject(0).getJSONObject("data")
        assertEquals("not_applicable", summary.getString("audioCoverage"))
        assertTrue(summary.isNull("audioStopNs"))
    }

    @Test fun actualLegacyArmAndLiveReservationArbitrateSameRecorderWithoutChangingWinner() {
        val recorder = DiagnosticRecorder { now }
        recorder.sessionStarted("sender", 9)
        val registry = DiagnosticArmRegistry(recorder) { now }
        val reservation = recorder.reserveLiveSummary("sender", 9, owner)
        try {
            registry.start("legacy", setOf("session"), setOf("session"), 1000, 100)
            fail("Live reservation owns the real recorder slot")
        } catch (error: DiagnosticError) { assertEquals("CAPTURE_ACTIVE", error.code) }
        assertEquals("idle", registry.statusCurrent("legacy").getString("state"))
        recorder.releaseLiveReservation(reservation)
        val arm = registry.start("legacy", setOf("session"), setOf("session"), 1000, 100)
        recorder.releaseLiveReservation(reservation)
        try {
            recorder.reserveLiveSummary("sender", 9, owner)
            fail("Actual armed legacy capture owns the slot")
        } catch (error: DiagnosticError) { assertEquals("CAPTURE_ACTIVE", error.code) }
        val retained = registry.status("legacy", arm.getString("pairId"))
        assertEquals("armed", retained.getString("state"))
        assertEquals(arm.getString("expiresNs"), retained.getString("expiresNs"))
        assertEquals(arm.getString("senderCaptureId"), recorder.captureIdentity)
    }
}
