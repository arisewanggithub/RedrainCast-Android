package dev.redrain.cast.diagnostics

import org.junit.Assert.*
import org.junit.Test

class LiveReceiverSessionTest {
    @Test fun readyRemainingLeaseIncludesHandshakeTimeAndUsesActualSourceBoundary() {
        val f = ReceiverFixture()
        f.register()
        val reservation = f.reserve(7)
        f.now = 1_500_000_000L
        val session = f.registry.commitAttach(reservation, f.attach(7))
        f.now = 2_500_000_000L
        val write = session.prepareReady()
        val ready = LiveSummaryWire.decodeLengthFrame(write.bytes)
        assertEquals(57500, ready.getInt("leaseMs"))
        assertEquals("1500000000", ready.getJSONObject("bootstrap").getString("attachedNs"))
        assertEquals("disabled", ready.getJSONObject("bootstrap").getJSONObject("trackApplicability").getString("audio"))
        assertEquals(LiveReceiverSession.State.READY_PENDING, session.state)
        assertTrue(session.completeWrite(checkNotNull(session.nextWrite()), true))
        assertEquals(LiveReceiverSession.State.ACTIVE, session.state)
    }

    @Test fun partialOrEqualDeadlineWriteNeverCommitsReadyOrResurrects() {
        val f = ReceiverFixture()
        f.register()
        val reserved = f.reserve(7)
        val session = f.registry.commitAttach(reserved, f.attach(7))
        session.prepareReady()
        val write = checkNotNull(session.nextWrite())
        f.now = session.writeDeadlineNs()
        assertFalse(session.completeWrite(write, true))
        assertEquals(LiveReceiverSession.State.RETIRED, session.state)
        assertFalse(session.completeWrite(write, true))
        assertEquals(1, f.source.retired)
    }

    @Test fun stopIsOneRequestAndRealLossImmediatelyPrecedesPinnedTerminal() {
        val f = ReceiverFixture()
        val session = f.open()
        session.receive(f.control("STOP"))
        session.receive(f.control("STOP"))
        assertEquals(1, f.source.requests)
        assertEquals(5_000_000_000L, f.source.stopDeadline)
        session.pump()
        val loss = checkNotNull(session.nextWrite())
        assertEquals("LOSS", LiveSummaryWire.decodeLengthFrame(loss.bytes).getString("type"))
        assertTrue(session.completeWrite(loss, true))
        val terminal = checkNotNull(session.nextWrite())
        val record = LiveSummaryWire.decodeLengthFrame(terminal.bytes).getJSONObject("record")
        assertEquals("diagnostic_stopped", record.getString("kind"))
        assertTrue(record.getJSONObject("data").isNull("pendingProducers"))
        assertTrue(session.completeWrite(terminal, true))
        assertEquals(LiveReceiverSession.State.STOPPED, session.state)
        assertEquals(1, f.source.finishes)
        session.receive(f.control("STOP"))
        assertEquals(1, f.source.requests)
    }

    @Test fun unpinnedTerminalAndLateSnapshotFailClosedWithoutPublishingTerminal() {
        val f = ReceiverFixture()
        val session = f.open()
        f.source.pinned = false
        session.receive(f.control("STOP"))
        assertThrows(IllegalArgumentException::class.java) { session.pump() }
        session.retire()
        assertEquals(1, f.source.retired)
        val late = ReceiverFixture()
        val capture = late.open()
        capture.receive(late.control("STOP"))
        late.source.afterSnapshot = { late.now = 5_000_000_000L }
        capture.pump()
        assertEquals(LiveReceiverSession.State.RETIRED, capture.state)
    }

    @Test fun waitingProducerCutoffIsFixedAndDoesNotFinishOrReadNativeAtEquality() {
        val f = ReceiverFixture()
        val session = f.open()
        f.source.ready = false
        session.receive(f.control("STOP"))
        f.now = 4_999_999_999L
        session.pump()
        assertEquals(0, f.source.finishes)
        f.now = 5_000_000_000L
        session.pump()
        assertEquals(LiveReceiverSession.State.RETIRED, session.state)
        assertEquals(0, f.source.finishes)
        assertEquals(1, f.source.requests)
    }

    @Test fun heartbeatExtendsLocalLeaseButNeverRetentionOrStopDeadline() {
        val f = ReceiverFixture()
        val session = f.open()
        f.now = 1_000_000_000L
        session.receive(f.control("STOP"))
        session.pump()
        while (true) {
            val write = session.nextWrite() ?: break
            assertTrue(session.completeWrite(write, true))
        }
        f.now = 59_000_000_000L
        session.receive(f.control("HEARTBEAT"))
        assertEquals(119_000_000_000L, session.readDeadlineNs())
        f.now = 118_000_000_000L
        session.receive(f.control("HEARTBEAT"))
        assertEquals(121_000_000_000L, session.readDeadlineNs())
        assertEquals(6_000_000_000L, f.source.stopDeadline)
        f.now = 121_000_000_000L
        assertThrows(IllegalArgumentException::class.java) { session.readDeadlineNs() }
        assertEquals(1, f.source.retired)
    }

    @Test fun noControlDispatchWhileOutputPendingAndNoRecordControlFromSender() {
        val f = ReceiverFixture()
        val session = f.open()
        session.pump()
        assertThrows(IllegalArgumentException::class.java) { session.receive(f.control("STOP")) }
        assertEquals(0, f.source.requests)
        val record = ReceiverFixture()
        val second = record.open()
        assertThrows(IllegalArgumentException::class.java) { second.receive(record.control("RECORD")) }
    }

    @Test fun timelyBytesButLateFrameValidationCannotRenewOrCommitStop() {
        val f = ReceiverFixture()
        val session = f.open()
        f.now = 5_000_000_000L
        assertThrows(IllegalArgumentException::class.java) {
            session.receive(f.control("HEARTBEAT"), 5_000_000_000L)
        }
        assertNull(f.source.renewed)
        assertEquals(LiveReceiverSession.State.RETIRED, session.state)
        assertEquals(0, f.source.requests)
    }

    @Test fun independentStopWatchdogIsArmedBeforeTheProducerCallback() {
        val f = ReceiverFixture()
        val session = f.open()
        var armed: Long? = null
        session.deadlineChanged = { armed = it }
        f.source.beforeStop = { assertEquals(5_000_000_000L, armed) }
        session.receive(f.control("STOP"))
        assertEquals(1, f.source.requests)
    }
}
