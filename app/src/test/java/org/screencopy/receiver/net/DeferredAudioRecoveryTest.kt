package org.screencopy.receiver.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DeferredAudioRecoveryTest {
    private val token = "a".repeat(64)
    private fun hello(incarnation: Int) = Message.json(Type.HELLO, JSONObject()
        .put("role", "media").put("channel", "audio").put("token", token)
        .put("incarnation", incarnation), 19)
    private fun config(incarnation: Int, codec: String = "opus", deferred: Boolean = true) =
        Message.json(Type.STREAM_CONFIG, JSONObject().put("codec", codec).put("csd", "original")
            .put("incarnation", incarnation).apply {
                if (deferred) put("audioRecovery", AudioRecoveryCommit.MODE)
            }, 19, 2, 1)
    private fun setup(lanes: ReceiverV4Lanes, incarnation: Int): Pair<ReceiverV4Lanes.Lease, Any> {
        val lease = lanes.claim(hello(incarnation)).lease
        assertTrue(lanes.acknowledged(lease))
        assertTrue(lanes.configure(lease, config(incarnation)))
        val worker = Any()
        assertTrue(lanes.install(lease, 1, worker))
        return lease to worker
    }
    private fun commit(ready: Message, marker: String = "1000000") =
        Message.json(Type.AUDIO_RECOVERY_COMMIT, JSONObject()
            .put("incarnation", ready.json().getInt("incarnation"))
            .put("readyNonce", ready.json().getString("readyNonce"))
            .put("recoveryPtsUs", marker).put("bootstrap", "midstream"), 19, 2, 1)
    private fun packet(pts: Long = 1_000_000) =
        Message(Type.AUDIO_PACKET, 19, 2, 1, pts, payload = byteArrayOf(0))

    @Test fun everyCompressedConfigRequiresDeferredMode() {
        for (codec in listOf("aac", "opus")) {
            val lanes = ReceiverV4Lanes(19, token, setOf(2))
            val lease = lanes.claim(hello(1)).lease
            assertTrue(lanes.acknowledged(lease))
            assertThrows(ProtocolException::class.java) { lanes.configure(lease, config(1, codec, false)) }
            assertTrue(lanes.configure(lease, config(1, codec)))
        }
    }

    @Test fun racingCommitWaitsAsynchronouslyForReadyAndCompletesOnlyWithWrittenProof() {
        val now = AtomicLong(1000)
        val lanes = ReceiverV4Lanes(19, token, setOf(2), now::get)
        val (lease, worker) = setup(lanes, 1)
        val ready = checkNotNull(lanes.ready(lease, 1, worker))
        val accepted = AtomicInteger()
        val settlement = checkNotNull(lanes.validateCommit(lease, commit(ready), worker) { accepted.incrementAndGet() })
        assertFalse(settlement.isDone)
        assertEquals(0, accepted.get())
        assertTrue(lanes.accepts(lease, packet(), worker))
        assertTrue(lanes.audiblySubmitted(lease, 1, worker, 1_000_000).isEmpty())
        assertTrue(lanes.readyWritten(ready))
        settlement.join()
        assertEquals(1, accepted.get())
        val proof = lanes.audiblySubmitted(lease, 1, worker, 1_000_000).single().message()
        assertEquals(StreamRecoveryProtocol.COMPLETE, proof.json().getString("state"))
        assertEquals("1000000", proof.json().getString("audioPtsUs"))
        assertEquals(ready.json().getString("readyNonce"), proof.json().getString("readyNonce"))
        assertNull(lanes.audioProofWritten(Message.json(Type.STATUS,
            JSONObject(proof.json().toString()).put("readyNonce", "0".repeat(32)), 19)))
        assertSame(lease, lanes.audioProofWritten(proof))
        now.addAndGet(10_000)
        assertNull(lanes.expiredAudio(now.get()))
    }

    @Test fun retirementInvalidatesPendingCommitAndDoesNotReleaseReplacement() {
        val lanes = ReceiverV4Lanes(19, token, setOf(2))
        val (old, worker) = setup(lanes, 1)
        val ready = checkNotNull(lanes.ready(old, 1, worker))
        val accepted = AtomicInteger()
        val pending = checkNotNull(lanes.validateCommit(old, commit(ready), worker) { accepted.incrementAndGet() })
        val (replacement, nextWorker) = setup(lanes, 2)
        pending.join()
        assertEquals(0, accepted.get())
        assertFalse(lanes.readyWritten(ready))
        val next = checkNotNull(lanes.ready(replacement, 1, nextWorker))
        assertNotEquals(ready.json().getString("readyNonce"), next.json().getString("readyNonce"))
    }

    @Test fun firstPacketMustMatchCommitAndAggregateDeadlineCannotBeExtended() {
        val now = AtomicLong(1000)
        val lanes = ReceiverV4Lanes(19, token, setOf(2), now::get)
        val (first, worker) = setup(lanes, 1)
        val ready = checkNotNull(lanes.ready(first, 1, worker))
        assertTrue(lanes.accepts(first, packet(), worker))
        assertThrows(ProtocolException::class.java) {
            lanes.validateCommit(first, commit(ready, "1000001"), worker) {}
        }
        lanes.retire(first)
        now.addAndGet(9_000)
        val (next, nextWorker) = setup(lanes, 2)
        val nextReady = checkNotNull(lanes.ready(next, 1, nextWorker))
        now.addAndGet(1_000)
        assertEquals("TIMEOUT", assertThrows(ProtocolException::class.java) {
            lanes.validateCommit(next, commit(nextReady), nextWorker) {}
        }.code)
        assertNotNull(lanes.expiredAudio(now.get()))
    }
}
