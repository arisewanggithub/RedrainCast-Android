package dev.redrain.cast.diagnostics

import dev.screencopy.sender.SenderCongestionException
import dev.screencopy.sender.SenderLimit
import dev.screencopy.sender.SenderQueue
import dev.screencopy.sender.SenderQueueFailure
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class SenderLiveDiagnosticBridgeTest {
    private fun rejectedAdmission() = SenderCongestionException(SenderQueueFailure(
        queue = SenderQueue.CONTROL, limit = SenderLimit.CONTROL_COUNT, count = 64, countCap = 64,
        bytes = 4096, byteCap = 256 * 1024, incomingBytes = 256, trackCount = 0, trackBytes = 0,
        queuedSpanUs = 0, attemptedSpanUs = 0, sourceStepUs = 0, ageMs = 1000, waitMs = 1000,
        ready = true, writerQueue = SenderQueue.CONTROL, writerBytes = 256, writerMs = 1000,
        writerAdmittedAgeMs = 1000, lastWriteMs = 1000))

    private fun reply(request: JSONObject, result: JSONObject) =
        JSONObject().put("state", "session-live-diagnostic").put("message", "metadata")
            .put("run", request.getString("run")).put("requestId", request.getString("requestId"))
            .put("result", result)

    @Test(timeout = 10_000) fun rejectedModeAdmissionRetriesSameCommandAndDoesNotPoisonNewFetches() {
        val clock = AtomicLong()
        val attempts = AtomicLong()
        val rejected = AtomicReference<JSONObject>()
        val retried = AtomicReference<JSONObject>()
        val fetch = AtomicReference<JSONObject>()
        val fetched = CountDownLatch(1)
        val newFetched = CountDownLatch(1)
        val retrySent = CountDownLatch(1)
        val nextModeSent = CountDownLatch(1)
        val bridge = SenderLiveDiagnosticBridge(71, { true }, { frame ->
            if (frame.has("setMode")) {
                when (attempts.incrementAndGet()) {
                    1L -> { rejected.set(frame); throw rejectedAdmission() }
                    2L -> { retried.set(frame); retrySent.countDown() }
                    else -> nextModeSent.countDown()
                }
            } else if (frame.optString("state") == "live-diagnostic-request") {
                fetch.set(frame)
                fetched.countDown()
                if (frame.optString("after") == "5") newFetched.countDown()
            }
        }, clock = { clock.get() })
        try {
            bridge.setMode(1, 1, "QUEUE_DROP")
            bridge.fetch(0, null, 0)
            // This later worker task also fences publication of the admission rejection.
            assertTrue(fetched.await(3, TimeUnit.SECONDS))
            assertEquals("BUSY", assertThrows(DiagnosticError::class.java) {
                bridge.setMode(1, 1, "QUEUE_DROP")
            }.code)
            assertEquals("BUSY", assertThrows(DiagnosticError::class.java) {
                bridge.setMode(2, 1, "NORMAL")
            }.code)
            assertEquals(1L, attempts.get())
            assertTrue(bridge.accept(reply(fetch.get(),
                JSONObject().put("status", "error").put("code", "INTERNAL"))))
            assertEquals("INTERNAL", bridge.fetch(0, null, 0).getString("code"))
            assertEquals("pending", bridge.fetch(5, null, 0).getString("status"))
            assertTrue(newFetched.await(3, TimeUnit.SECONDS))

            clock.set(1_000_000_000L)
            assertEquals("BUSY", assertThrows(DiagnosticError::class.java) {
                bridge.setMode(1, 1, "QUEUE_DROP")
            }.code)
            assertTrue(retrySent.await(3, TimeUnit.SECONDS))
            assertEquals(rejected.get().toString(), retried.get().toString())
            assertTrue(bridge.accept(reply(retried.get(), JSONObject().put("status", "accepted")
                .put("session", "71").put("sequence", "1").put("track", 1).put("cut", "QUEUE_DROP")
                .put("effectiveMode", "QUEUE_DROP").put("pending", false))))
            assertEquals("accepted", bridge.setMode(1, 1, "QUEUE_DROP").getString("status"))
            assertTrue(bridge.setMode(2, 1, "NORMAL").getBoolean("pending"))
            assertTrue(nextModeSent.await(3, TimeUnit.SECONDS))
            assertEquals(3L, attempts.get())
        } finally { bridge.close() }
    }

    @Test(timeout = 10_000) fun rejectedFetchAdmissionReportsBusyAndAllowsAnUncachedFetch() {
        val fetched = CountDownLatch(1)
        val modeSent = CountDownLatch(1)
        val attempts = AtomicLong()
        val first = AtomicReference<JSONObject>()
        val next = AtomicReference<JSONObject>()
        val bridge = SenderLiveDiagnosticBridge(71, { true }, { frame ->
            if (frame.has("setMode")) modeSent.countDown()
            else if (frame.optString("state") == "live-diagnostic-request") {
                if (attempts.incrementAndGet() == 1L) {
                    first.set(frame)
                    throw rejectedAdmission()
                }
                next.set(frame)
                fetched.countDown()
            }
        })
        try {
            bridge.fetch(0, null, 0)
            bridge.setMode(1, 1, "NORMAL")
            assertTrue(modeSent.await(3, TimeUnit.SECONDS))
            assertEquals("BUSY", assertThrows(DiagnosticError::class.java) {
                bridge.fetch(0, null, 0)
            }.code)
            assertEquals("pending", bridge.fetch(0, null, 0).getString("status"))
            assertTrue(fetched.await(3, TimeUnit.SECONDS))
            assertNotEquals(first.get().getString("requestId"), next.get().getString("requestId"))
            assertEquals(first.get().getString("after"), next.get().getString("after"))
            assertTrue(bridge.accept(reply(next.get(),
                JSONObject().put("status", "error").put("code", "INTERNAL"))))
            assertEquals("INTERNAL", bridge.fetch(0, null, 0).getString("code"))
            assertEquals(2L, attempts.get())
        } finally { bridge.close() }
    }

    @Test(timeout = 10_000) fun ambiguousSendFailuresRemainPermanentForModeAndUncachedFetch() {
        for (failMode in listOf(true, false)) {
            val barrier = CountDownLatch(1)
            val releaseFailure = CountDownLatch(1)
            val attempts = AtomicLong()
            val clock = AtomicLong()
            val bridge = SenderLiveDiagnosticBridge(71, { true }, { frame ->
                if (frame.optString("state") == "live-diagnostic-request") {
                    attempts.incrementAndGet()
                    if (frame.has("setMode") == failMode) {
                        check(releaseFailure.await(3, TimeUnit.SECONDS))
                        throw IOException("Ambiguous write")
                    }
                    barrier.countDown()
                }
            }, clock = { clock.get() })
            try {
                if (failMode) {
                    bridge.setMode(1, 1, "QUEUE_DROP")
                    bridge.fetch(0, null, 0)
                } else {
                    bridge.fetch(0, null, 0)
                    bridge.setMode(1, 1, "NORMAL")
                }
                releaseFailure.countDown()
                assertTrue(barrier.await(3, TimeUnit.SECONDS))
                clock.set(5_000_000_000L)
                assertEquals("TAIL_TRANSPORT_FAILED", assertThrows(DiagnosticError::class.java) {
                    bridge.setMode(1, 1, if (failMode) "QUEUE_DROP" else "NORMAL")
                }.code)
                assertEquals("TAIL_TRANSPORT_FAILED", assertThrows(DiagnosticError::class.java) {
                    bridge.fetch(0, null, 0)
                }.code)
                assertEquals(2L, attempts.get())
            } finally {
                releaseFailure.countDown()
                bridge.close()
            }
        }
    }

    @Test(timeout = 10_000) fun predecodeModeResponsesSurviveTheAdmittedSenderProxy() {
        for ((track, cut, coverage) in listOf(
                Triple(1, "RECEIVE_DROP", "video_validated_receive"),
                Triple(1, "QUEUE_DROP", "video_validated_receive_queue"),
                Triple(2, "RECEIVE_DROP", "audio_timing_validated_receive"),
                Triple(2, "QUEUE_DROP", "audio_timing_validated_receive_queue"))) {
            val sent = CountDownLatch(1)
            val request = AtomicReference<JSONObject>()
            val bridge = SenderLiveDiagnosticBridge(71, { true }, { request.set(it); sent.countDown() })
            try {
                bridge.setMode(1, track, cut)
                assertTrue(sent.await(3, TimeUnit.SECONDS))
                val frame = request.get()
                val result = JSONObject().put("status", "accepted").put("session", "71")
                    .put("sequence", "1").put("track", track).put("cut", cut)
                    .put("effectiveMode", cut).put("pending", false)
                    .put("metrics", JSONObject().put("session", "71").put("coverage", coverage))
                assertTrue(bridge.accept(JSONObject().put("state", "session-live-diagnostic")
                    .put("message", "metadata").put("run", frame.getString("run"))
                    .put("requestId", frame.getString("requestId")).put("result", result)))
                assertEquals(cut, bridge.setMode(1, track, cut).getString("effectiveMode"))
            } finally { bridge.close() }
        }
    }

    @Test(timeout = 10_000) fun videoModeRetriesRefreshStatusWithoutChangingCommand() {
        val request = AtomicReference<JSONObject>()
        val sent = CountDownLatch(1)
        val refreshed = CountDownLatch(1)
        val count = AtomicLong()
        val clock = AtomicLong()
        val bridge = SenderLiveDiagnosticBridge(71, { true }, { frame ->
            request.set(frame)
            sent.countDown()
            if (count.incrementAndGet() == 2L) refreshed.countDown()
        }, clock = { clock.get() })
        try {
            assertTrue(bridge.setMode(1, 1, "DECODE_DROP").getBoolean("pending"))
            assertTrue(sent.await(3, TimeUnit.SECONDS))
            val sentRequest = checkNotNull(request.get())
            assertEquals("live-diagnostic-request", sentRequest.getString("state"))
            assertEquals("DECODE_DROP", sentRequest.getJSONObject("setMode").getString("cut"))
            val result = JSONObject().put("status", "accepted").put("session", "71")
                .put("sequence", "1").put("track", 1).put("cut", "DECODE_DROP")
                .put("effectiveMode", "DECODE_DROP").put("pending", false)
                .put("metrics", JSONObject().put("session", "71").put("coverage", "video_decode_input_output"))
            val response = JSONObject().put("state", "session-live-diagnostic").put("message", "metadata")
                .put("run", sentRequest.getString("run"))
                .put("requestId", sentRequest.getString("requestId")).put("result", result)
            assertTrue(bridge.accept(response))
            assertEquals("accepted", bridge.setMode(1, 1, "DECODE_DROP").getString("status"))
            assertEquals("video_decode_input_output", bridge.setMode(1, 1, "DECODE_DROP")
                .getJSONObject("metrics").getString("coverage"))
            clock.set(1_500_000_000L)
            assertEquals("DECODE_DROP", bridge.setMode(1, 1, "DECODE_DROP").getString("effectiveMode"))
            assertTrue(refreshed.await(3, TimeUnit.SECONDS))
            assertEquals(sentRequest.getJSONObject("setMode").toString(),
                request.get().getJSONObject("setMode").toString())
            result.put("effectiveMode", "NORMAL")
            assertTrue(bridge.accept(response))
            clock.set(3_000_000_000L)
            assertEquals("NORMAL", bridge.setMode(1, 1, "DECODE_DROP").getString("effectiveMode"))
            assertEquals("STALE_SEQUENCE", assertThrows(DiagnosticError::class.java) {
                bridge.setMode(1, 1, "QUEUE_DROP")
            }.code)
        } finally {
            bridge.close()
        }
    }

    @Test(timeout = 10_000) fun closeFencesResponseWhilePermissionCheckIsBlocked() {
        val request = AtomicReference<JSONObject>()
        val sent = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocked = AtomicBoolean(false)
        val bridge = SenderLiveDiagnosticBridge(71, {
            if (blocked.get()) {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
            true
        }, { frame -> request.set(frame); sent.countDown() })
        val worker = Executors.newSingleThreadExecutor()
        try {
            assertEquals("pending", bridge.fetch(0, null, 0).getString("status"))
            assertTrue(sent.await(3, TimeUnit.SECONDS))
            val sentRequest = checkNotNull(request.get())
            val response = JSONObject().put("state", "session-live-diagnostic").put("message", "metadata")
                .put("run", sentRequest.getString("run")).put("requestId", sentRequest.getString("requestId"))
                .put("result", JSONObject().put("status", "error").put("code", "INTERNAL"))
            blocked.set(true)
            val accepted = worker.submit<Boolean> { bridge.accept(response) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            bridge.close()
            release.countDown()
            assertFalse(accepted.get(3, TimeUnit.SECONDS))
            assertEquals("SESSION_ENDED", assertThrows(DiagnosticError::class.java) {
                bridge.fetch(0, null, 0)
            }.code)
        } finally {
            release.countDown()
            bridge.close()
            worker.shutdownNow()
        }
    }
}
