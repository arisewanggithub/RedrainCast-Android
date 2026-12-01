package dev.screencopy.sender

import dev.redrain.cast.diagnostics.LiveDiagnosticChunks
import dev.redrain.cast.diagnostics.LiveTrackApplicability
import dev.redrain.cast.diagnostics.DiagnosticError
import dev.redrain.cast.diagnostics.DiagnosticProtocol
import dev.redrain.cast.diagnostics.DiagnosticRecorder
import dev.redrain.cast.diagnostics.DiagnosticKind
import dev.redrain.cast.diagnostics.DiagnosticStage
import dev.redrain.cast.diagnostics.SenderTelemetrySession
import dev.redrain.cast.diagnostics.TelemetryRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.net.ReceiverServer
import java.util.concurrent.Semaphore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class SenderDiagnosticTailTest {
    @Test(timeout = 20_000) fun prearmedShortCastCanFirstInspectAndDrainAfterRetirement() {
        val prepared = CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", livePrearmPreparedForTests = { prepared.countDown() }).use { receiver ->
            receiver.start()
            val link = ReceiverLink(ReceiverTarget("127.0.0.1", receiver.listeningPort))
            val recorder = DiagnosticRecorder()
            val protocolClock = java.util.concurrent.atomic.AtomicLong()
            val protocol = DiagnosticProtocol(recorder, clock = { protocolClock.addAndGet(100_000_000) })
            val telemetry = SenderTelemetrySession(true, {})
            val tailRef = AtomicReference<SenderDiagnosticTail?>()
            val frames = Semaphore(0)
            var serial = 0
            fun command(op: String, args: JSONObject = JSONObject()): JSONObject {
                val response = protocol.handle(JSONObject().put("v", 2).put("id", "r${++serial}")
                    .put("op", op).put("args", args).toString().toByteArray())
                assertTrue(response.toString(), response.getBoolean("ok"))
                assertTrue(protocol.beforeWrite(response))
                return response.getJSONObject("result")
            }
            try {
                command("HELLO")
                assertEquals("armed", command("LIVE_ARM", JSONObject().put("waitMs", 30_000)).getString("status"))
                recorder.sessionStarted("sender", 941)
                val arm = checkNotNull(recorder.senderPrearm(941))
                link.diagnosticPrearm = arm
                link.connect()
                link.liveControlSocket.soTimeout = 3000
                assertTrue(prepared.await(3, TimeUnit.SECONDS))
                val settings = Settings().apply { audio = false }
                val request = settings.request()
                link.selectReceiverOptions(request, settings, playbackStats = false)
                link.selectVideoClock(request, settings)
                link.selectSessionTelemetry(request)
                link.send(Wire.control(Wire.SESSION_REQUEST, 941, request))
                val accepted = link.receive()
                assertEquals(Wire.SESSION_ACCEPT, accepted.type)
                assertEquals("armed", accepted.json().getJSONObject("liveDiagnosticArm").getString("state"))
                telemetry.configureLiveDiagnostics({ frame ->
                    tailRef.get()?.send(frame) ?: link.send(Wire.control(Wire.STATUS, 941, frame))
                }, LiveTrackApplicability("enabled", "disabled"), startCoverage = "prearmed") { null }
                telemetry.bindLivePrearm(arm)
                TelemetryRegistry.beginSender(941, telemetry)
                telemetry.primeLivePrearm()
                val prearmHandle = checkNotNull(TelemetryRegistry.liveSession(arm) { arm.owner.get() })
                recorder.observe("sender", 941, DiagnosticKind.SESSION, DiagnosticStage.FAILED)
                link.send(Wire.control(Wire.STOP, 941, JSONObject().put("reason", "test")))
                var terminal = false
                for (i in 0 until 32) {
                    if (link.receive().type == Wire.SESSION_END) { terminal = true; break }
                }
                assertTrue(terminal)
                lateinit var tail: SenderDiagnosticTail
                lateinit var close: () -> Unit
                close = { tail.close() }
                tail = SenderDiagnosticTail(link, 941, telemetry,
                    { telemetry.clearLiveTail(close) }, frameAccepted = { frames.release() })
                tailRef.set(tail)
                assertTrue(telemetry.installLiveTail(close))
                assertTrue(tail.start())
                val finished = CountDownLatch(1)
                TelemetryRegistry.endLiveSender(recorder, 941) { finished.countDown() }
                TelemetryRegistry.end("sender", telemetry)
                telemetry.finish()
                assertTrue(finished.await(3, TimeUnit.SECONDS))

                assertEquals("941", command("LIVE_INSPECT").getString("session"))
                for (role in listOf("sender", "receiver")) {
                    var after = 0L
                    var sequence: Long? = null
                    var offset = 0
                    var bytes = java.io.ByteArrayOutputStream()
                    val records = mutableListOf<JSONObject>()
                    var ended = false
                    for (i in 0 until 100) {
                        val args = JSONObject().put("session", "941").put("role", role)
                            .put("afterSeq", after.toString())
                            .put("sequence", sequence?.toString() ?: JSONObject.NULL).put("offset", offset)
                        var result = command("LIVE_RECORD_FETCH", args)
                        assertEquals("draining", result.getString("tailState"))
                        if (result.getString("status") == "pending" && role == "receiver") {
                            assertTrue("Receiver response missing", frames.tryAcquire(3, TimeUnit.SECONDS))
                            result = command("LIVE_RECORD_FETCH", args)
                        }
                        if (result.getString("status") == "ended") { ended = true; break }
                        assertEquals(result.toString(), "available", result.getString("status"))
                        val chunk = LiveDiagnosticChunks.parse(result.getJSONObject("chunk"))
                        bytes.write(chunk.bytes)
                        sequence = chunk.sequence
                        offset += chunk.bytes.size
                        if (offset == chunk.total) {
                            records.add(JSONObject(bytes.toString("UTF-8")))
                            after = chunk.sequence
                            sequence = null
                            offset = 0
                            bytes = java.io.ByteArrayOutputStream()
                        }
                    }
                    assertTrue("$role did not end: $records", ended)
                    assertTrue("$role final summary missing: $records", records.any {
                        it.optString("kind") == "LIVE_SUMMARY" && it.getJSONObject("data").optBoolean("final")
                    })
                    assertTrue("$role terminal missing: $records", records.any {
                        it.optString("kind") == "diagnostic_stopped"
                    })
                    if (role == "sender") assertTrue(records.any {
                        it.optString("kind") == "SESSION" && it.getJSONObject("data").optString("stage") == "failed"
                    })
                }
                protocol.closeLiveRecords()
                assertFalse(prearmHandle.current())
                assertFalse(tail.current())
            } finally {
                protocol.closeLiveRecords()
                tailRef.get()?.close()
                TelemetryRegistry.end("sender", telemetry)
                telemetry.finish()
                link.close()
            }
        }
    }

    @Test(timeout = 10_000) fun timeoutIsVisibleToCollector() {
        verifyTailFailure("TAIL_TIMEOUT", 50) { }
    }

    @Test(timeout = 10_000) fun transportFailureIsVisibleToCollector() {
        verifyTailFailure("TAIL_TRANSPORT_FAILED", 5000) { it.close() }
    }

    private fun verifyTailFailure(expected: String, timeoutMs: Long, trigger: (ReceiverServer) -> Unit) {
        ReceiverServer.forProtocolTests("Receiver").use { receiver ->
            receiver.start()
            val link = ReceiverLink(ReceiverTarget("127.0.0.1", receiver.listeningPort))
            val telemetry = SenderTelemetrySession(true, {})
            val finished = CountDownLatch(1)
            var tail: SenderDiagnosticTail? = null
            try {
                link.connect()
                telemetry.configureLiveDiagnostics({}, LiveTrackApplicability("enabled", "disabled")) { null }
                TelemetryRegistry.beginSender(940, telemetry)
                val handle = checkNotNull(TelemetryRegistry.liveSession { true })
                val bridge = handle.openRecords()
                assertEquals("pending", bridge.fetch(0, null, 0).getString("status"))
                tail = SenderDiagnosticTail(link, 940, telemetry, { finished.countDown() }, timeoutMs)
                assertTrue(tail.start())
                trigger(receiver)
                assertTrue("Tail did not finish", finished.await(6, TimeUnit.SECONDS))
                try {
                    bridge.fetch(0, null, 0)
                    fail("Tail failure must be visible")
                } catch (error: DiagnosticError) {
                    assertEquals(expected, error.code)
                }
                handle.closeRecords(bridge)
            } finally {
                tail?.close()
                TelemetryRegistry.end("sender", telemetry)
                telemetry.finish()
                link.close()
            }
        }
    }

    @Test(timeout = 20_000) fun handoffDrainsReceiverRecordsThroughAdmittedControl() {
        ReceiverServer.forProtocolTests("Receiver").use { receiver ->
            receiver.start()
            val link = ReceiverLink(ReceiverTarget("127.0.0.1", receiver.listeningPort))
            val telemetry = SenderTelemetrySession(true, {})
            val tailRef = AtomicReference<SenderDiagnosticTail?>()
            val frames = Semaphore(0)
            try {
                link.connect()
                link.liveControlSocket.soTimeout = 3000
                assertTrue(link.liveDiagnosticTail)
                val settings = Settings().apply { audio = false }
                val request = settings.request()
                link.selectReceiverOptions(request, settings, playbackStats = false)
                link.selectVideoClock(request, settings)
                link.selectSessionTelemetry(request)
                link.send(Wire.control(Wire.SESSION_REQUEST, 940, request))
                val accepted = link.receive()
                assertEquals(accepted.json().toString(), Wire.SESSION_ACCEPT, accepted.type)
                assertEquals(1, accepted.json().getInt("liveDiagnosticTail"))
                telemetry.configureLiveDiagnostics({ frame ->
                    val tail = tailRef.get()
                    if (tail == null) link.send(Wire.control(Wire.STATUS, 940, frame)) else tail.send(frame)
                }, LiveTrackApplicability("enabled", "disabled")) { null }
                TelemetryRegistry.beginSender(940, telemetry)
                val handle = checkNotNull(TelemetryRegistry.liveSession { true })
                val bridge = handle.openRecords()
                assertEquals("pending", bridge.fetch(0, null, 0).getString("status"))
                var received = false
                for (i in 0 until 32) {
                    val message = link.receive()
                    if (message.type == Wire.STATUS && message.json().optString("state") == "session-live-diagnostic") {
                        assertTrue(telemetry.acceptLiveDiagnostics(message.json()))
                        received = true
                        break
                    }
                }
                assertTrue(received)
                bridge.fetch(0, null, 0)
                link.send(Wire.control(Wire.STOP, 940, JSONObject().put("reason", "test")))
                var terminal = false
                for (i in 0 until 32) {
                    if (link.receive().type == Wire.SESSION_END) { terminal = true; break }
                }
                assertTrue(terminal)
                lateinit var tail: SenderDiagnosticTail
                lateinit var close: () -> Unit
                close = { tail.close() }
                tail = SenderDiagnosticTail(link, 940, telemetry,
                    { telemetry.clearLiveTail(close) }, frameAccepted = { frames.release() })
                tailRef.set(tail)
                assertTrue(telemetry.installLiveTail(close))
                assertTrue(tail.start())
                TelemetryRegistry.end("sender", telemetry)
                telemetry.finish()
                var after = 0L
                var sequence: Long? = null
                var offset = 0
                var bytes = java.io.ByteArrayOutputStream()
                val records = mutableListOf<JSONObject>()
                var ended = false
                for (i in 0 until 64) {
                    assertEquals("pending", bridge.fetch(after, sequence, offset).getString("status"))
                    assertTrue("Receiver tail response missing", frames.tryAcquire(3, TimeUnit.SECONDS))
                    val result = bridge.fetch(after, sequence, offset)
                    if (result.getString("status") == "ended") { ended = true; break }
                    assertEquals(result.toString(), "available", result.getString("status"))
                    val chunk = LiveDiagnosticChunks.parse(result.getJSONObject("chunk"))
                    bytes.write(chunk.bytes)
                    sequence = chunk.sequence
                    offset += chunk.bytes.size
                    if (offset == chunk.total) {
                        records.add(JSONObject(bytes.toString("UTF-8")))
                        after = chunk.sequence
                        sequence = null
                        offset = 0
                        bytes = java.io.ByteArrayOutputStream()
                    }
                }
                assertTrue("Receiver tail did not finish: $records", ended)
                assertTrue(records.any { it.optString("kind") == "LIVE_SUMMARY" &&
                    it.getJSONObject("data").optBoolean("final") })
                assertTrue(records.any { it.optString("kind") == "diagnostic_stopped" })
                handle.closeRecords(bridge)
            } finally {
                tailRef.get()?.close()
                TelemetryRegistry.end("sender", telemetry)
                telemetry.finish()
                link.close()
            }
        }
    }
}
