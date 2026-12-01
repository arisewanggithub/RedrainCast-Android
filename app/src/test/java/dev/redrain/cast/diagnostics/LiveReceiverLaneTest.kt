package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque

class LiveReceiverLaneTest {
    @Test fun disabledAvailabilityDoesNotInvokePlatformBindingFactory() {
        val f = ReceiverFixture()
        val lane = LiveReceiverLane(f.registry, { false }) { f.now }
        var invoked = false
        assertFalse(lane.start { invoked = true; null })
        assertFalse(invoked)
        lane.close()
    }

    @Test fun availableFeatureInvokesPlatformBindingFactory() {
        val f = ReceiverFixture()
        val lane = LiveReceiverLane(f.registry, { true }) { f.now }
        var invoked = false
        assertFalse(lane.start { invoked = true; null })
        assertTrue(invoked)
        lane.close()
    }

    @Test fun fakeByteTransportUsesOneScpyAckThenReadyLossAndRealTerminalWithoutCastChanges() {
        val f = ReceiverFixture()
        f.register()
        val io = ScriptedIo(f)
        io.frames.add(LiveReceiverLane.Read.Frame(LiveSummaryWire.encodeLengthFrame(f.attach(7))))
        io.frames.add(LiveReceiverLane.Read.Frame(LiveSummaryWire.encodeLengthFrame(f.control("STOP"))))
        io.frames.add(LiveReceiverLane.Read.Eof)
        LiveReceiverLane(f.registry) { f.now }.serve(io, f.listener, 0)
        assertTrue(io.closed)
        assertTrue(f.ownerValid)
        assertFalse(f.proofRetired)
        assertEquals(1, f.source.requests)
        assertEquals(1, f.source.retired)
        val ack = LiveSummaryWire.decodeHandshake(io.writes.first(), 9)
        assertEquals("reserved", ack.payload.getString("state"))
        assertFalse(ack.payload.has("ownerToken"))
        val outputs = io.writes.drop(1).map(LiveSummaryWire::decodeLengthFrame)
        assertEquals("READY", outputs.first().getString("type"))
        val terminal = outputs.indexOfFirst { it.opt("type") == "RECORD" }
        assertTrue(terminal > 0)
        assertEquals("LOSS", outputs[terminal - 1].getString("type"))
        assertEquals("diagnostic_stopped", outputs[terminal].getJSONObject("record").getString("kind"))
    }

    @Test fun ambiguousAckWriteClosesAndNeverReadsAttachOrCommitsSource() {
        val f = ReceiverFixture()
        f.register()
        val io = ScriptedIo(f)
        io.fullWrite = false
        io.frames.add(LiveReceiverLane.Read.Frame(LiveSummaryWire.encodeLengthFrame(f.attach(7))))
        LiveReceiverLane(f.registry) { f.now }.serve(io, f.listener, 0)
        assertEquals(0, io.frameReads)
        assertEquals(0, f.producer.commits)
        assertEquals(1, f.producer.releases)
        assertTrue(io.closed)
    }

    @Test fun validBusyReturnsOnlyScpyRejectionAndConsumesEpochNotExistingHandle() {
        val f = ReceiverFixture()
        f.register()
        val active = f.reserve(7)
        val io = ScriptedIo(f, epoch = 8)
        LiveReceiverLane(f.registry) { f.now }.serve(io, f.listener, 0)
        assertEquals(1, io.writes.size)
        val rejection = LiveSummaryWire.decodeHandshake(io.writes.single(), 9)
        assertEquals(5, rejection.type)
        assertEquals("BUSY", rejection.payload.getString("code"))
        assertTrue(f.registry.valid(active, active.attachDeadlineNs))
    }

    @Test fun malformedLengthOrEofAfterAckReleasesDiagnosticOnlyAndCannotUseLegacyEnded() {
        for (frame in listOf(
            byteArrayOf(0, 0, 0, 0),
            LiveSummaryWire.encodeLengthFrame(JSONObject().put("v", 1).put("type", "ENDED"))
        )) {
            val f = ReceiverFixture()
            f.register()
            val io = ScriptedIo(f)
            io.frames.add(LiveReceiverLane.Read.Frame(frame))
            LiveReceiverLane(f.registry) { f.now }.serve(io, f.listener, 0)
            assertEquals(0, f.producer.commits)
            assertEquals(1, f.producer.releases)
            assertTrue(f.ownerValid)
            assertTrue(io.closed)
        }
    }

    @Test fun lateFullAckOrRevokedProofCannotReadFollowingFrame() {
        val f = ReceiverFixture()
        f.register()
        val io = ScriptedIo(f)
        io.afterWrite = { f.now = 2_000_000_000L }
        LiveReceiverLane(f.registry) { f.now }.serve(io, f.listener, 0)
        assertEquals(0, io.frameReads)
        assertEquals(1, f.producer.releases)
        val revoke = ReceiverFixture()
        revoke.register()
        val second = ScriptedIo(revoke)
        second.afterWrite = { revoke.listenerValid = false }
        LiveReceiverLane(revoke.registry) { revoke.now }.serve(second, revoke.listener, 0)
        assertEquals(0, second.frameReads)
        assertTrue(second.closed)
    }

    @Test fun diagnosticCloseFencesBeforeHandleCloseAndOldCallbackCannotFenceSuccessor() {
        val f = ReceiverFixture()
        f.register()
        val io = ScriptedIo(f)
        io.beforeHandleClose = { assertFalse(checkNotNull(f.producer.captureOwner).get()) }
        io.afterWrite = { io.close() }
        LiveReceiverLane(f.registry) { f.now }.serve(io, f.listener, 0)
        assertEquals(0, io.frameReads)
        assertTrue(f.ownerValid)
        val successor = f.reserve(8)
        io.lateClosedCallback()
        assertTrue(f.registry.valid(successor, successor.attachDeadlineNs))
        assertTrue(checkNotNull(f.producer.captureOwner).get())
    }

    private class ScriptedIo(private val f: ReceiverFixture, epoch: Long = 7) : LiveReceiverLane.Io {
        override val identity = f.diagnosticSocket
        val frames = ArrayDeque<LiveReceiverLane.Read>()
        val writes = ArrayList<ByteArray>()
        var fullWrite = true
        var afterWrite: (() -> Unit)? = null
        var frameReads = 0
        var closed = false
        var beforeHandleClose: (() -> Unit)? = null
        private var closedFence: (() -> Unit)? = null
        private val hello = LiveSummaryWire.encodeHandshake(1, 9,
            JSONObject().put("role", "diagnostic-live").put("version", 1).put("pairId", "p")
                .put("captureEpoch", epoch.toString()).put("ownerToken", f.token)
                .put("attachToken", f.attachToken).put("leaseMs", 60000)
                .put("expected", LiveCastIdentity(9, f.identity).json()))
        override fun handshake(deadlineNs: Long, current: () -> Boolean): ByteArray? =
            hello.copyOf().takeIf { current() }
        override fun frame(deadlineNs: Long, current: () -> Boolean): LiveReceiverLane.Read {
            frameReads++
            if (!current()) return LiveReceiverLane.Read.Eof
            return frames.pollFirst() ?: LiveReceiverLane.Read.Eof
        }
        override fun write(bytes: ByteArray, deadlineNs: Long, current: () -> Boolean): Boolean {
            if (!current()) return false
            writes.add(bytes.copyOf())
            afterWrite?.invoke()
            return fullWrite
        }
        override fun onClosed(fence: () -> Unit) {
            closedFence = fence
            if (closed) fence()
        }
        fun lateClosedCallback() { closedFence?.invoke() }
        override fun close() {
            if (closed) return
            closedFence?.invoke()
            beforeHandleClose?.invoke()
            closed = true
        }
    }
}
