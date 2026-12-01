package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveCollectorProtocolTest {
    private val identity = LiveCastIdentity(9, LivePeerIdentity("cs", "a".repeat(32), "cr", "receiver"))
    private var now = 0L
    private var valid = true
    private var attachCalls = 0
    private var workerEnqueues = 0
    private var laneEnqueues = 0
    private var laneAccepted = true
    private val attachment = object : LiveCastAttachment {
        override fun inspect() = identity
        override fun attach(deadlineNs: Long, expected: LiveCastIdentity): LiveCaptureSession {
            if (expected != identity) throw DiagnosticError("SESSION_ENDED")
            attachCalls++
            return LiveCaptureSession("p", 1, 9, LiveCaptureSession.Source("s", "cs"),
                LiveCaptureSession.Source("r", "cr"), LiveTrackApplicability("unknown", "unknown"),
                { valid }, { now })
        }
        override fun enqueueFinalSample(capture: LiveCaptureSession): Boolean { workerEnqueues++; return true }
        override fun enqueueReceiverStop(capture: LiveCaptureSession): Boolean { laneEnqueues++; return laneAccepted }
        override fun detached(capture: LiveCaptureSession) {}
    }
    private fun engine() = LiveCollectorProtocol("cs", attachment, { valid }, { now })
    private fun request(id: String, op: String, args: JSONObject =
        if (op == "ATTACH") JSONObject().put("expected", identity.json()) else JSONObject()) =
        JSONObject().put("v", 2).put("id", id).put("op", op).put("args", args)
            .toString().toByteArray(Charsets.UTF_8)
    private fun negotiate(engine: LiveCollectorProtocol) {
        val response = engine.handle(request("r1", "HELLO", JSONObject().put("liveSummary", true)))
        assertTrue(engine.beforeWrite(response))
        assertTrue(engine.completed(response, true))
    }

    @Test fun peerObservedResponseDoesNotAuthorizeSpeculativeNextDispatch() {
        val engine = engine()
        val response = engine.handle(request("r1", "HELLO", JSONObject().put("liveSummary", true)))
        try { engine.handle(request("1", "ATTACH")); fail("Response not locally completed") }
        catch (_: IllegalStateException) {}
        assertEquals(0, attachCalls)
        valid = false
        assertFalse(engine.completed(response, true))
        assertEquals(0, attachCalls)
        assertTrue(engine.closing)
    }

    @Test fun maximumIdGetsOneOrdinaryResponseThenCloses() {
        val engine = engine()
        negotiate(engine)
        val response = engine.handle(request(Long.MAX_VALUE.toString(), "PING"))
        assertTrue(JSONObject(String(response.bytes, Charsets.UTF_8)).getBoolean("ok"))
        assertFalse(engine.completed(response, true))
        assertTrue(engine.closing)
    }

    @Test fun failedArgumentConsumesIdBeforeNextAttempt() {
        val engine = engine()
        negotiate(engine)
        val invalid = engine.handle(request("1", "PING", JSONObject().put("unexpected", 1)))
        assertEquals("INVALID_ARGUMENT", JSONObject(String(invalid.bytes, Charsets.UTF_8))
            .getJSONObject("error").getString("code"))
        assertTrue(engine.completed(invalid, true))
        val replay = engine.handle(request("1", "PING"))
        assertEquals("DUPLICATE_ID", JSONObject(String(replay.bytes, Charsets.UTF_8))
            .getJSONObject("error").getString("code"))
        engine.completed(replay, true)
    }

    @Test fun callerSuppliedCastIdentityCannotTurnAttachIntoTargetedAdmission() {
        val engine = engine()
        negotiate(engine)
        val args = JSONObject().put("session", "9").put("receiverIp", "192.168.1.2")
            .put("receiverClockId", "cr")
        val response = engine.handle(request("1", "ATTACH", args))
        assertEquals("INVALID_ARGUMENT", JSONObject(String(response.bytes, Charsets.UTF_8))
            .getJSONObject("error").getString("code"))
        assertEquals(0, attachCalls)
        assertEquals(0, workerEnqueues)
        assertEquals(0, laneEnqueues)
        assertTrue(engine.completed(response, true))
    }

    @Test fun statusBeforeAttachIsNotACurrentCastIdentityPreflight() {
        val engine = engine()
        negotiate(engine)
        val response = engine.handle(request("1", "STATUS",
            JSONObject().put("pairId", "caller_supplied").put("captureEpoch", "1")))
        assertEquals("STATE_UNAVAILABLE", JSONObject(String(response.bytes, Charsets.UTF_8))
            .getJSONObject("error").getString("code"))
        assertEquals(0, attachCalls)
        assertTrue(engine.completed(response, true))
    }

    @Test fun inspectIsReadOnlyAndConditionalIdentityMustMatchActualOwner() {
        val engine = engine()
        negotiate(engine)
        val inspection = engine.handle(request("1", "INSPECT"))
        val observed = JSONObject(String(inspection.bytes, Charsets.UTF_8)).getJSONObject("result")
        assertEquals(identity, LiveCastIdentity.parse(observed))
        assertEquals(0, attachCalls)
        assertEquals(0, workerEnqueues)
        assertEquals(0, laneEnqueues)
        assertTrue(engine.completed(inspection, true))
        val wrong = identity.copy(peer = identity.peer.copy(receiverCastId = "other_owner"))
        val denied = engine.handle(request("2", "ATTACH", JSONObject().put("expected", wrong.json())))
        assertEquals("SESSION_ENDED", JSONObject(String(denied.bytes, Charsets.UTF_8))
            .getJSONObject("error").getString("code"))
        assertEquals(0, attachCalls)
        assertTrue(engine.completed(denied, true))
    }

    @Test fun helloDeadlineEqualityCannotNegotiateAndPingDoesNotResetIdle() {
        val engine = engine()
        val hello = engine.handle(request("r1", "HELLO", JSONObject().put("liveSummary", true)))
        now = 5_000_000_000L
        assertFalse(engine.completed(hello, true))
        now = 0
        val second = engine()
        negotiate(second)
        now = 40_000_000_000L
        val ping = second.handle(request("1", "PING"))
        assertTrue(second.completed(ping, true))
        now = 60_000_000_000L
        try { second.readDeadlineNs(); fail("Original idle deadline") }
        catch (error: DiagnosticError) { assertEquals("STATE_UNAVAILABLE", error.code) }
    }

    @Test fun stopQueuesOnceAndFailureAfterCommitClosesWithoutErrorResponse() {
        val engine = engine()
        negotiate(engine)
        val attach = engine.handle(request("1", "ATTACH"))
        assertTrue(engine.completed(attach, true))
        laneAccepted = false
        try {
            engine.handle(request("2", "STOP", JSONObject().put("pairId", "p").put("captureEpoch", "1")))
            fail("Postcommit failure must close")
        } catch (error: DiagnosticError) { assertEquals("STATE_UNAVAILABLE", error.code) }
        assertEquals(1, workerEnqueues)
        assertEquals(1, laneEnqueues)
        assertTrue(engine.closing)
    }
}

/** In-memory duplexes only; no listener, socket, descriptor, executor or native construction. */
class LiveNativeCollectorIoTest {
    private var now = 0L
    private class Duplex(private val input: ByteArray) : LiveNativeDuplex {
        override val identity = Any()
        override val listenerIdentity: Any? = Any()
        private var open = true
        var cursor = 0
        var chunk = 3
        var closeCount = 0
        var afterRead: () -> Unit = {}
        var afterWrite: () -> Unit = {}
        val output = ArrayList<Byte>()
        val writeDeadlines = ArrayList<Long>()
        override fun isOpen() = open
        override fun read(
            target: ByteArray, offset: Int, length: Int, deadlineNs: Long, current: () -> Boolean
        ): Int {
            if (cursor == input.size) return -1
            val count = minOf(length, chunk, input.size - cursor)
            input.copyInto(target, offset, cursor, cursor + count)
            cursor += count
            afterRead()
            return count
        }
        override fun write(
            bytes: ByteArray, offset: Int, length: Int, deadlineNs: Long, current: () -> Boolean
        ): Int {
            writeDeadlines.add(deadlineNs)
            val count = minOf(length, chunk)
            repeat(count) { output.add(bytes[offset + it]) }
            afterWrite()
            return count
        }
        override fun close() {
            if (open) { open = false; closeCount++ }
        }
    }
    private val attachment = object : LiveCastAttachment {
        override fun attach(deadlineNs: Long, expected: LiveCastIdentity): LiveCaptureSession =
            throw AssertionError("Unexpected attach")
        override fun enqueueFinalSample(capture: LiveCaptureSession) = throw AssertionError("Unexpected sample")
        override fun enqueueReceiverStop(capture: LiveCaptureSession) = throw AssertionError("Unexpected STOP")
        override fun detached(capture: LiveCaptureSession) {}
    }
    private fun frame(id: String, op: String, args: JSONObject = JSONObject()) =
        (JSONObject().put("v", 2).put("id", id).put("op", op).put("args", args).toString() + "\n")
            .toByteArray(Charsets.UTF_8)
    private fun session(duplex: Duplex, complete: () -> Unit = {}): LiveCollectorNativeSession {
        val valid = { duplex.isOpen() }
        return LiveCollectorNativeSession(duplex,
            LiveCollectorProtocol("clock", attachment, valid, { now }), valid, { now }, {}, complete)
    }

    @Test fun partialNativeWritesCompleteBeforeReadingNextRequestAndReleaseExactChild() {
        val hello = frame("hello", "HELLO", JSONObject().put("liveSummary", true))
        val duplex = Duplex(hello + frame("1", "PING"))
        duplex.afterRead = {
            if (duplex.cursor > hello.size)
                assertTrue("No speculative next read", duplex.output.contains(10.toByte()))
        }
        session(duplex).run()
        val responses = String(duplex.output.toByteArray(), Charsets.UTF_8).trim().split("\n")
        assertEquals(2, responses.size)
        assertEquals("HELLO", JSONObject(responses[0]).getString("op"))
        assertEquals("PING", JSONObject(responses[1]).getString("op"))
        assertEquals(1, duplex.closeCount)
    }

    @Test fun nativePartialWriteAtOriginalDeadlineCannotCompleteHelloOrReadNextFrame() {
        val hello = frame("hello", "HELLO", JSONObject().put("liveSummary", true))
        val duplex = Duplex(hello + frame("1", "PING")).apply {
            chunk = 1
            afterWrite = { now = 2_000_000_000L }
        }
        var completed = false
        try {
            session(duplex) { completed = true }.run()
            fail("Original write deadline is strict")
        } catch (_: java.io.InterruptedIOException) {}
        assertFalse(completed)
        assertEquals(hello.size, duplex.cursor)
        assertEquals(1, duplex.output.size)
        assertEquals(listOf(2_000_000_000L), duplex.writeDeadlines)
        assertEquals(1, duplex.closeCount)
    }

    @Test fun nativeIncompleteLfFrameAtFiveSecondsClosesWithoutDispatch() {
        val hello = frame("hello", "HELLO", JSONObject().put("liveSummary", true))
        val duplex = Duplex(hello).apply {
            afterRead = { if (cursor == hello.size) now = 5_000_000_000L }
        }
        try {
            session(duplex).run()
            fail("Equality cannot admit a completed frame")
        } catch (_: java.io.InterruptedIOException) {}
        assertTrue(duplex.output.isEmpty())
        assertEquals(1, duplex.closeCount)
    }

    @Test fun nativeSenderPartialWritesKeepDeadlineAndRevocationCannotTouchSuccessor() {
        val work = object : LiveSenderWork {
            override fun schedule(delayNs: Long, action: () -> Unit) =
                object : LiveSenderWork.Ticket { override fun cancel() {} }
            override fun sample(action: () -> Unit) = throw AssertionError("Unexpected sample")
            override fun lane(action: () -> Unit) = throw AssertionError("Unexpected lane")
            override fun reader(action: () -> Unit) = throw AssertionError("Unexpected reader")
            override fun cleanup(action: () -> Unit) = throw AssertionError("Unexpected cleanup")
            override fun close() {}
        }
        var valid = true
        val old = Duplex(ByteArray(0)).apply {
            chunk = 1
            afterWrite = { now += 100 }
        }
        val successor = Duplex(ByteArray(0))
        val lane = LiveNativeSenderLane(old, work, { now }, { valid })
        lane.write(byteArrayOf(1, 2, 3), 10_000_000_000L)
        assertEquals(listOf(2_000_000_000L, 2_000_000_000L, 2_000_000_000L), old.writeDeadlines)
        valid = false
        try { lane.write(byteArrayOf(4), 10_000_000_000L); fail("Revoked diagnostic owner") }
        catch (_: java.io.IOException) {}
        lane.close()
        lane.close()
        assertEquals(listOf<Byte>(1, 2, 3), old.output)
        assertEquals(1, old.closeCount)
        assertTrue(successor.isOpen())
    }
}
