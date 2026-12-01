package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ReceiverLiveDiagnosticBridgeTest {
    private fun command(id: String) = JSONObject().put("state", "live-diagnostic-request")
        .put("message", "metadata").put("run", "1".repeat(32)).put("requestId", id)
        .put("after", "0").put("sequence", JSONObject.NULL).put("offset", 0)

    @Test fun cancellingBeforeFirstRequestFencesAndCleansPrearmedCapture() {
        val recorder = DiagnosticRecorder { 10L }
        val prepared = recorder.prepareLiveReceiver(AtomicBoolean(true))
        assertTrue(recorder.bindPreparedReceiver(prepared, 8,
            LiveTrackApplicability("enabled", "disabled"), null, null))
        val cleaned = CountDownLatch(1)
        val bridge = ReceiverLiveDiagnosticBridge({ true },
            { AdmittedLiveDiagnosticSource.adoptReceiver(recorder, 8, prepared) { true } },
            { _, _ -> },
            initialFence = { prepared.owner.set(false) },
            initialCleanup = { recorder.retireLiveCapture(prepared.capture.id, prepared.owner); cleaned.countDown() })
        bridge.startInitialLease()
        bridge.close()
        assertFalse(prepared.owner.get())
        assertFalse(bridge.request(command("late")))
        assertTrue(cleaned.await(2, TimeUnit.SECONDS))
        assertNull(recorder.captureIdentity)
    }

    @Test fun prearmCleanupDoesNotBlockClose() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fenced = AtomicBoolean()
        val bridge = ReceiverLiveDiagnosticBridge({ true },
            { throw AssertionError("not requested") }, { _, _ -> },
            initialFence = { fenced.set(true) },
            initialCleanup = { entered.countDown(); release.await(2, TimeUnit.SECONDS) })
        try {
            bridge.startInitialLease()
            bridge.close()
            assertTrue(fenced.get())
            assertTrue(entered.await(2, TimeUnit.SECONDS))
        } finally { release.countDown(); bridge.close() }
    }

    @Test fun workerPublishesRealSourceRecordAndFencesClose() {
        var now = 10L
        val recorder = DiagnosticRecorder { now }
        recorder.sessionStarted("receiver", 8)
        val current = AtomicBoolean(true)
        val output = LinkedBlockingQueue<Pair<JSONObject, () -> Boolean>>()
        val bridge = ReceiverLiveDiagnosticBridge(current::get, {
            AdmittedLiveDiagnosticSource.attach(recorder, 8, current::get, setOf("session"),
                LiveTrackApplicability("enabled", "disabled"), null, null).also {
                recorder.observe("receiver", 8, DiagnosticKind.SESSION, DiagnosticStage.FAILED)
                now += 5_000_000_000L
            }
        }, { frame, fence -> output.add(frame to fence) })
        try {
            assertTrue(bridge.request(command("r1")))
            val sent = checkNotNull(output.poll(2, TimeUnit.SECONDS))
            assertTrue(sent.second())
            val result = sent.first.getJSONObject("result")
            assertEquals("available", result.getString("status"))
            val chunk = result.getJSONObject("chunk")
            val parsed = LiveDiagnosticChunks.parse(chunk)
            assertEquals(8L, parsed.session)
            assertTrue(JSONObject(String(parsed.bytes)).getString("kind") == "SESSION")
            bridge.close()
            assertFalse(sent.second())
        } finally { bridge.close() }
    }

    @Test fun setModeUsesTheAdmittedDiagnosticWorkerAndReturnsOwnerStatus() {
        val recorder = DiagnosticRecorder { 10L }
        recorder.sessionStarted("receiver", 8)
        val output = LinkedBlockingQueue<JSONObject>()
        val calls = AtomicBoolean()
        val bridge = ReceiverLiveDiagnosticBridge({ true }, {
            AdmittedLiveDiagnosticSource.attach(recorder, 8, { true }, setOf("session"),
                LiveTrackApplicability("enabled", "disabled"), null, null)
        }, { frame, _ -> output.add(frame) },
            setVideoMode = { mode ->
                calls.set(true)
                JSONObject().put("status", "effective").put("sequence", mode.getString("sequence"))
            })
        try {
            val request = command("i1").put("setMode",
                JSONObject().put("session", "8").put("sequence", "1")
                    .put("track", 1).put("cut", "DECODE_DROP"))
            assertTrue(bridge.request(request))
            val response = checkNotNull(output.poll(2, TimeUnit.SECONDS))
            assertTrue(calls.get())
            assertEquals("effective", response.getJSONObject("result").getString("status"))
            assertEquals("1", response.getJSONObject("result").getString("sequence"))
        } finally { bridge.close() }
    }

    @Test fun retirementDuringAttachCannotPublish() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val current = AtomicBoolean(true)
        val output = LinkedBlockingQueue<JSONObject>()
        val recorder = DiagnosticRecorder { 10L }
        recorder.sessionStarted("receiver", 8)
        val bridge = ReceiverLiveDiagnosticBridge(current::get, {
            started.countDown()
            assertTrue(release.await(2, TimeUnit.SECONDS))
            AdmittedLiveDiagnosticSource.attach(recorder, 8, current::get, emptySet(),
                LiveTrackApplicability("enabled", "disabled"), null, null)
        }, { frame, _ -> output.add(frame) })
        try {
            assertTrue(bridge.request(command("r1")))
            assertTrue(started.await(2, TimeUnit.SECONDS))
            current.set(false)
            bridge.close()
            release.countDown()
            assertNull(output.poll(100, TimeUnit.MILLISECONDS))
        } finally { release.countDown(); bridge.close() }
    }

    @Test fun expiredSourceReportsErrorButStillFencesOnBridgeClose() {
        val source = AtomicReference<AdmittedLiveDiagnosticSource>()
        val recorder = DiagnosticRecorder { 10L }
        recorder.sessionStarted("receiver", 8)
        val output = LinkedBlockingQueue<Pair<JSONObject, () -> Boolean>>()
        val bridge = ReceiverLiveDiagnosticBridge({ true }, {
            AdmittedLiveDiagnosticSource.attach(recorder, 8, { true }, emptySet(),
                LiveTrackApplicability("enabled", "disabled"), null, null).also(source::set)
        }, { frame, fence -> output.add(frame to fence) })
        try {
            assertTrue(bridge.request(command("r1")))
            assertNotNull(output.poll(2, TimeUnit.SECONDS))
            source.get().fence()
            assertTrue(bridge.request(command("r2")))
            val sent = checkNotNull(output.poll(2, TimeUnit.SECONDS))
            assertEquals("SESSION_ENDED", sent.first.getJSONObject("result").getString("code"))
            assertTrue(sent.second())
            bridge.close()
            assertFalse(sent.second())
        } finally { bridge.close() }
    }
}
