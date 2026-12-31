package org.screencopy.receiver.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.media.PlaybackException
import org.screencopy.receiver.protocol.*
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    private fun commit(ready: Message, marker: String = "1000000", bootstrap: String = "midstream") =
        Message.json(Type.AUDIO_RECOVERY_COMMIT, JSONObject()
            .put("incarnation", ready.json().getInt("incarnation"))
            .put("readyNonce", ready.json().getString("readyNonce"))
            .put("recoveryPtsUs", marker).put("bootstrap", bootstrap), 19, 2, 1)
    private fun packet(pts: Long = 1_000_000) =
        Message(Type.AUDIO_PACKET, 19, 2, 1, pts, payload = byteArrayOf(0))

    private fun configureWindows(lanes: ReceiverV4Lanes, lease: ReceiverV4Lanes.Lease,
                                 origin: String = "5000007", generation: Long = 1): Boolean {
        val json = JSONObject().put("codec", "aac").put("sampleRate", 48000).put("channels", 2)
            .put("csd", org.json.JSONArray().put("EZA=")).put("estimatedSourcePcmOriginUs", origin)
            .put("sourcePrimingFrames", 2112).put("audioRecovery", "deferred-v1")
            .put("incarnation", lease.identity.incarnation)
        val format = Configuration.audio(json, Request("h264", "aac", 60, "", audioLedPresentation = true,
            estimatedAudioLed = true, windowsEstimatedAudioLed = true))
        val message = Message.json(Type.STREAM_CONFIG, json, 19, 2, generation)
        return lanes.configureGeneration(lease, lanes.prepareConfiguration(lease, message, format)) != null
    }

    @Test fun windowsPacketAtReadyDeadlineArbitratesWithPublishedComplete() {
        assertWindowsPacketAtReadyDeadline(queueFirst = false)
        assertWindowsPacketAtReadyDeadline(queueFirst = true)
    }

    @Test fun windowsRawCompletionDoesNotAdmitPacketsAtNewerRecoveryDeadline() {
        val now = AtomicLong(1_000)
        val lanes = ReceiverV4Lanes(19, token, setOf(2), now::get, windowsEstimatedAudioLed = true)
        val lease = lanes.claim(hello(1)).lease
        assertTrue(lanes.acknowledged(lease))
        assertTrue(lanes.configure(lease, config(1, codec = "raw", deferred = false)))
        val worker = Any()
        assertTrue(lanes.install(lease, 1, worker))
        val ready = checkNotNull(lanes.ready(lease, 1, worker))
        assertTrue(lanes.readyWritten(ready))
        val proof = lanes.audiblySubmitted(lease, 1, worker, 1_000_000).single().message()
        val prepared = checkNotNull(lanes.prepareAudioWrite(lease, 1, worker, proof))
        assertTrue(lanes.claimWindowsAudioWrite(prepared) { true })
        lanes.audioWriteCompleted(prepared, 1_000)
        now.set(2_000)
        assertTrue(lanes.recoveryStarted(lease, 1, worker))
        now.set(12_000)
        assertEquals("TIMEOUT", assertThrows(PlaybackException::class.java) {
            lanes.accepts(lease, packet(), worker)
        }.code)
        assertEquals("TIMEOUT", assertThrows(PlaybackException::class.java) {
            lanes.admitWindowsAudio(lease, 1, worker) { error("Expired packet must not enqueue") }
        }.code)
    }

    @Test fun windowsReadyWriteClaimRejectsExpiredAndStaleAttempts() {
        val now = AtomicLong(1_000)
        val lanes = ReceiverV4Lanes(19, token, setOf(2), now::get, windowsEstimatedAudioLed = true)
        val lease = lanes.claim(hello(1)).lease
        assertTrue(lanes.acknowledged(lease))
        now.set(3_000)
        assertTrue(configureWindows(lanes, lease))
        val worker = Any()
        assertTrue(lanes.install(lease, 1, worker))
        checkNotNull(lanes.ready(lease, 1, worker))
        assertTrue(lanes.claimWindowsAudioReady(lease, 1, worker) { true })
        assertFalse(lanes.claimWindowsAudioReady(lease, 1, Any()) { error("Wrong worker must not claim") })
        now.set(11_000)
        assertFalse(lanes.claimWindowsAudioReady(lease, 1, worker) { error("Expired READY must not claim") })
    }

    @Test(timeout = 10000) fun windowsCompleteUsesTransportResultBeforePostWriteObserver() {
        for (writeAt in listOf(10_999L, 11_000L, null)) {
            val now = AtomicLong(1_000)
            val lanes = ReceiverV4Lanes(19, token, setOf(2), now::get, windowsEstimatedAudioLed = true)
            val lease = lanes.claim(hello(1)).lease
            assertTrue(lanes.acknowledged(lease))
            assertTrue(configureWindows(lanes, lease))
            val worker = Any()
            assertTrue(lanes.install(lease, 1, worker))
            val ready = checkNotNull(lanes.ready(lease, 1, worker))
            assertTrue(lanes.readyWritten(ready))
            assertTrue(lanes.accepts(lease, packet(4_956_007), worker))
            checkNotNull(lanes.validateCommit(lease, commit(ready, "4956007", "initial"), worker) {}).join()
            val proof = lanes.audiblySubmitted(lease, 1, worker, 5_020_007).single().message()
            val prepared = checkNotNull(lanes.prepareAudioWrite(lease, 1, worker, proof))
            val observerEntered = CountDownLatch(1)
            val releaseObserver = CountDownLatch(1)
            val failed = CountDownLatch(1)
            val settled = CompletableFuture<ReceiverV4Lanes.Lease?>()
            Socket().use { socket ->
                val writer = ControlWriter(socket, { settled.complete(lanes.audioProofWritten(it)) },
                    { failed.countDown() }, clock = now::get, writeFrame = { _, _ ->
                        if (writeAt == null) throw IOException("Modeled COMPLETE write failure")
                        now.set(writeAt)
                    }, afterFrameWrite = { _, _ ->
                        observerEntered.countDown()
                        check(releaseObserver.await(5, TimeUnit.SECONDS))
                    })
                try {
                    now.set(10_998)
                    assertTrue(writer.offerTrackWithWritten(2, proof, { lanes.current(lease, 1, worker) },
                        admitted = {}, onWritten = {},
                        onWriteCompleted = { lanes.audioWriteCompleted(prepared, it) },
                        guardWriteClaim = { claim -> lanes.claimWindowsAudioWrite(prepared, claim) }))
                    assertTrue((if (writeAt == null) failed else observerEntered).await(2, TimeUnit.SECONDS))
                    assertFalse(settled.isDone)
                    now.set(11_000)
                    val next = packet(5_020_007)
                    if (writeAt == 10_999L) {
                        assertTrue(lanes.accepts(lease, next, worker))
                    } else {
                        assertEquals("TIMEOUT", assertThrows(PlaybackException::class.java) {
                            lanes.accepts(lease, next, worker)
                        }.code)
                    }
                    now.set(11_001)
                    releaseObserver.countDown()
                    if (writeAt == 10_999L) assertSame(lease, settled.get(2, TimeUnit.SECONDS))
                    else if (writeAt != null) assertNull(settled.get(2, TimeUnit.SECONDS))
                    else {
                        assertEquals(1L, observerEntered.count)
                        assertFalse(settled.isDone)
                    }
                } finally {
                    releaseObserver.countDown()
                    writer.close()
                }
            }
        }
    }

    private fun assertWindowsPacketAtReadyDeadline(queueFirst: Boolean) {
        for (completeFirst in listOf(false, true)) {
            val now = AtomicLong(1000)
            val lanes = ReceiverV4Lanes(19, token, setOf(2), now::get, windowsEstimatedAudioLed = true)
            val lease = lanes.claim(hello(1)).lease
            assertTrue(lanes.acknowledged(lease))
            assertTrue(configureWindows(lanes, lease))
            val worker = Any()
            assertTrue(lanes.install(lease, 1, worker))
            val ready = checkNotNull(lanes.ready(lease, 1, worker))
            assertTrue(lanes.readyWritten(ready))
            val initial = packet(4_956_007)
            assertTrue(lanes.accepts(lease, initial, worker))
            checkNotNull(lanes.validateCommit(lease, commit(ready, "4956007", "initial"), worker) {}).join()
            val proof = lanes.audiblySubmitted(lease, 1, worker, 5_020_007).single().message()
            val prepared = checkNotNull(lanes.prepareAudioWrite(lease, 1, worker, proof))
            val publication = TrackControlPublication(proof, { true }, {},
                guardWriteClaim = { claim -> lanes.claimWindowsAudioWrite(prepared, claim) })
            now.set(10_999)
            assertTrue(publication.claimWrite())
            if (completeFirst) lanes.audioWriteCompleted(prepared, now.get())
            val next = packet(5_020_007)
            assertTrue(lanes.accepts(lease, next, worker))
            now.set(11_000)
            val enqueued = AtomicInteger()
            fun enqueue() = lanes.admitWindowsAudio(lease, 1, worker) { enqueued.incrementAndGet() }
            fun atDeadline() = if (queueFirst) enqueue() else lanes.accepts(lease, next, worker)
            assertFalse(lanes.admitWindowsAudio(lease, 1, Any()) { enqueued.incrementAndGet() })
            if (completeFirst) {
                assertTrue(atDeadline())
                if (!queueFirst) assertTrue(enqueue())
                assertEquals(1, enqueued.get())
                assertSame(lease, lanes.audioProofWritten(proof))
            } else {
                assertFalse(lanes.claimWindowsAudioWrite(prepared) { error("Expired claim must not run") })
                assertEquals("TIMEOUT", assertThrows(PlaybackException::class.java) { atDeadline() }.code)
                lanes.audioWriteCompleted(prepared, 10_999)
                assertEquals("TIMEOUT", assertThrows(PlaybackException::class.java) {
                    lanes.accepts(lease, next, worker)
                }.code)
                assertNull(lanes.audioProofWritten(proof))
                assertEquals(0, enqueued.get())
            }
        }
    }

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

    @Test fun windowsReplacementIsImmutableAndCommitRetainsExactFirstAuPts() {
        val now = AtomicLong(1000)
        val lanes = ReceiverV4Lanes(19, token, setOf(2), now::get, windowsEstimatedAudioLed = true)
        fun attach(incarnation: Int) = lanes.claim(hello(incarnation)).lease.also {
            assertTrue(lanes.acknowledged(it))
        }
        val old = attach(1)
        assertTrue(configureWindows(lanes, old))
        val oldWorker = Any()
        assertTrue(lanes.install(old, 1, oldWorker))
        val oldReady = checkNotNull(lanes.ready(old, 1, oldWorker))
        assertThrows(ProtocolException::class.java) {
            lanes.validateCommit(old, commit(oldReady, "4956007"), oldWorker) {} // AU0 cannot be midstream.
        }
        val accepted = AtomicInteger()
        val pending = checkNotNull(lanes.validateCommit(old,
            commit(oldReady, "4956007", "initial"), oldWorker) { accepted.incrementAndGet() })
        now.set(2_000)
        val replacement = attach(2)
        pending.join()
        assertEquals(0, accepted.get())
        assertThrows(ProtocolException::class.java) { configureWindows(lanes, replacement, "5000008") }
        assertThrows(ProtocolException::class.java) { configureWindows(lanes, replacement, generation = 2) }
        assertTrue(configureWindows(lanes, replacement))
        val worker = Any()
        assertTrue(lanes.install(replacement, 1, worker))
        val ready = checkNotNull(lanes.ready(replacement, 1, worker))
        assertTrue(lanes.readyWritten(ready))
        assertTrue(lanes.accepts(replacement, packet(4_998_673), worker))
        assertEquals("AUDIO_FAILED", assertThrows(ProtocolException::class.java) {
            lanes.validateCommit(replacement, commit(ready, "4998674"), worker) {}
        }.code)
        assertEquals("PROTOCOL", assertThrows(ProtocolException::class.java) {
            lanes.validateCommit(replacement, commit(ready, "5020007"), worker) {}
        }.code)
        checkNotNull(lanes.validateCommit(replacement, commit(ready, "4998673"), worker) {
            accepted.incrementAndGet()
        }).join()
        assertEquals(1, accepted.get())
        val proof = lanes.audiblySubmitted(replacement, 1, worker, 5_020_007).single()
        assertEquals(4_998_673L, proof.ptsUs)
        val prepared = checkNotNull(lanes.prepareAudioWrite(replacement, 1, worker, proof.message()))
        assertTrue(lanes.accepts(replacement, packet(5_020_007), worker))
        now.set(11_000)
        assertFalse(lanes.claimWindowsAudioWrite(prepared) { error("Expired claim must not run") })
        assertEquals("TIMEOUT", assertThrows(PlaybackException::class.java) {
            lanes.admitWindowsAudio(replacement, 1, worker) { error("Expired packet must not enqueue") }
        }.code)
        assertEquals("TIMEOUT", assertThrows(PlaybackException::class.java) {
            lanes.accepts(replacement, packet(5_020_007), worker)
        }.code)
    }
}
