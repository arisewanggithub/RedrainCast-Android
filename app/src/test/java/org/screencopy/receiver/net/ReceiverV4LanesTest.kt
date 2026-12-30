package org.screencopy.receiver.net

import dev.screencopy.sender.ReceiverTarget
import dev.screencopy.sender.SenderV4Lane
import dev.screencopy.sender.Wire as SenderWire
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.media.AudioLedPresentation
import org.screencopy.receiver.media.PlayedSourcePoint
import org.screencopy.receiver.media.VideoSchedulingClock
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.ProtocolException
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.WireV4
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ReceiverV4LanesTest {
    @Test fun audioCatchupRejectsExpiredObservationAndRetirementBeforeDropClaim() {
        val presentation = AudioLedPresentation()
        val audio = Any()
        val video = Any()
        presentation.install(1, video)
        presentation.install(2, audio)
        val now = 1_000_000_000L
        val independent = VideoSchedulingClock(-600_000, now, 0, 1_200_000, 100_000_000)
        presentation.publish(audio, PlayedSourcePoint(1_200_000, now))
        fun claim(nanoTime: () -> Long) = presentation.admitCatchup(video, 600_000, 980_000,
            independent, AudioLedPresentation.Mode.AUDIO, false, { true }, nanoTime)
        assertTrue(claim { now })
        assertFalse(claim { now + 100_000_001 })
        assertFalse(claim { presentation.retire(1, video); now })
    }

    private val session = 19L
    private val token = "a".repeat(64)
    private fun hello(track: Int, incarnation: Int, claimToken: String = token, owner: Long = session) =
        Message.json(Type.HELLO, JSONObject().put("role", "media")
            .put("channel", if (track == 1) "video" else "audio")
            .put("token", claimToken).put("incarnation", incarnation), owner)
    private fun config(track: Int, incarnation: Int, generation: Long, codec: String = "h264") =
        Message.json(Type.STREAM_CONFIG, JSONObject().put("codec", codec)
            .put("csd", JSONArray()).put("incarnation", incarnation), session, track, generation)
    private fun configured(registry: ReceiverV4Lanes, track: Int, incarnation: Int, generation: Long) =
        registry.claim(hello(track, incarnation)).lease.also {
            assertNotNull(registry.acknowledgement(it))
            assertTrue(registry.acknowledged(it))
            assertTrue(registry.configure(it, config(track, incarnation, generation)))
        }
    private fun ready(registry: ReceiverV4Lanes, lease: ReceiverV4Lanes.Lease, generation: Long, worker: Any) {
        assertTrue(registry.install(lease, generation, worker))
        lease.identity.requireReady(checkNotNull(registry.ready(lease, generation, worker)), generation)
    }
    private fun frame(track: Int, generation: Long) = Message(
        if (track == 1) Type.VIDEO_FRAME else Type.AUDIO_PACKET,
        session, track, generation, 10, if (track == 1) 1 else 0, byteArrayOf(1, 2))

    @Test fun audioSkewUsesNativeSampleInstantButDueUsesConfirmedPts() {
        val presentation = AudioLedPresentation()
        val audio = Any()
        val video = Any()
        presentation.install(1, video)
        presentation.install(2, audio)
        val now = 1_025_000_000L
        val sample = PlayedSourcePoint(970_000, 1_000_000_000)
        presentation.publish(audio, sample)
        val picture = 980_000L
        val independent = VideoSchedulingClock(-45_000, now, 0, 1_025_000, 900_000_000)
        val scheduled = presentation.schedule(picture, independent, recovery = false, first = false)
        assertEquals(AudioLedPresentation.Mode.AUDIO, scheduled.mode)
        assertEquals(10_000L, scheduled.delayUs)
        assertNull(presentation.admit(video, picture, scheduled.mode, false, false, independent, { true }) {
            now + 20_000_000
        })
        assertEquals(AudioLedPresentation.Mode.INDEPENDENT, presentation.schedule(picture,
            independent.copy(delayUs = null, positionUs = null, anchorAtNs = null), false, false).mode)
        assertEquals(AudioLedPresentation.Mode.INDEPENDENT, presentation.schedule(picture,
            independent.copy(anchorAtNs = now), false, false).mode)
    }

    @Test fun presentationAdmissionChecksFreshnessAndRetirementInTheSameAtomicOrder() {
        val presentation = AudioLedPresentation()
        val registry = ReceiverV4Lanes(session, token, setOf(1, 2), presentation = presentation)
        val video = Any()
        val audio = Any()
        val v = configured(registry, 1, 1, 1)
        val a = configured(registry, 2, 1, 1)
        ready(registry, v, 1, video)
        ready(registry, a, 1, audio)
        val independent = VideoSchedulingClock(0, 100_000_000, 0, 1_000_000)
        val pts = 1_000_000L
        val source = PlayedSourcePoint(pts, 50_000_000)
        presentation.publish(audio, source)
        fun mode() = presentation.schedule(pts, independent, recovery = false, first = false).mode
        assertEquals(AudioLedPresentation.Mode.AUDIO, mode())
        assertNull(presentation.admit(video, pts, mode(), false, false, independent, { true }) { 150_000_001 })
        assertNull(presentation.admit(video, pts, mode(), false, false, independent, { true }) {
            registry.retire(a)
            independent.readAtNs
        })
        presentation.publish(audio, source.copy(ptsUs = pts + 1))
        assertEquals(AudioLedPresentation.Mode.INDEPENDENT, mode())
        assertEquals(independent.readAtNs, presentation.admit(video, pts, mode(), false, false,
            independent, { true }) { independent.readAtNs })
        assertNull(presentation.admit(video, pts, AudioLedPresentation.Mode.RECOVERY, true, false, independent, { true }) {
            registry.retire(v)
            independent.readAtNs
        })
    }

    @Test fun windowsOrdinaryAdmissionRejectsBracketCrossingWithoutAnotherPublisher() {
        val video = Any()
        val audio = Any()
        val presentation = AudioLedPresentation(estimated = true, windowsEstimated = true)
        presentation.install(1, video)
        presentation.install(2, audio)
        presentation.publish(audio, PlayedSourcePoint(960_000, 10_000_000))
        presentation.publish(audio, PlayedSourcePoint(1_000_000, 50_000_000))
        val independent = VideoSchedulingClock(0, 100_000_000, 0, 1_000_000)
        val atCutoff = 130_000_000L
        val mode = AudioLedPresentation.Mode.AUDIO
        fun admit(vararg samples: Long): Long? {
            val clock = samples.iterator()
            return presentation.admit(video, 980_000, mode, false, false, independent, { true }, clock::nextLong)
        }
        fun catchup(vararg samples: Long): Boolean {
            val clock = samples.iterator()
            return presentation.admitCatchup(video, 980_000, 990_000, independent, mode, false, { true }, clock::nextLong)
        }
        assertNull(admit(atCutoff, atCutoff + 1))
        assertFalse(catchup(atCutoff, atCutoff + 1))
        assertEquals(atCutoff, admit(atCutoff, atCutoff))
        assertTrue(catchup(atCutoff, atCutoff))
    }

    @Test fun surfaceCloseBetweenOwnerCheckAndAdmissionCasFencesCurrentAndLateInstall() {
        val presentation = AudioLedPresentation()
        val registry = ReceiverV4Lanes(session, token, setOf(1), presentation = presentation)
        val surface = org.screencopy.receiver.lifecycle.ResourceSlot<AutoCloseable>()
        val worker = checkNotNull(surface.replaceIfOpen({
            assertFalse(surface.isClosed)
            presentation.closeVideo()
        }) { AutoCloseable {} })
        val lease = configured(registry, 1, 1, 1)
        ready(registry, lease, 1, worker)
        val clock = VideoSchedulingClock(-1, 1_000_000, 0, 21)
        fun admit(owner: Any, current: () -> Boolean, onClock: () -> Long) =
            presentation.admit(owner, 20, AudioLedPresentation.Mode.RECOVERY, true, false, clock, current, onClock)

        assertEquals(clock.readAtNs, admit(worker, { !surface.isClosed && registry.current(lease, 1, worker) }) {
            clock.readAtNs
        })
        assertNull(admit(worker, { !surface.isClosed && registry.current(lease, 1, worker) }) {
            surface.close()
            assertTrue(surface.isClosed)
            assertTrue("Surface close need not wait for lane retirement", registry.current(lease, 1, worker))
            clock.readAtNs
        })
        val replacement = configured(registry, 1, 2, 1)
        val late = Any()
        ready(registry, replacement, 1, late)
        assertNull(admit(late, { true }) { clock.readAtNs })
    }

    @Test fun videoKeyStatusIncludesRequiredMessageWithoutChangingProofFields() {
        assertProofStatus(ReceiverV4Lanes.Proof.KEY, 1, 123, "stream-recovery-key")
    }

    @Test fun videoCompleteStatusIncludesRequiredMessageWithoutChangingProofFields() {
        assertProofStatus(ReceiverV4Lanes.Proof.COMPLETE, 1, 123, "stream-recovery-complete")
    }

    @Test fun audioCompleteStatusIncludesRequiredMessageWithoutChangingProofFields() {
        assertProofStatus(ReceiverV4Lanes.Proof.COMPLETE, 2, 1_000_000, "stream-recovery-complete")
    }

    @Test fun compressedCommitBindsFirstAuAndFreshLaneWithoutDecodedSourcePositionProof() {
        for (codec in listOf("aac", "opus")) {
            val registry = ReceiverV4Lanes(session, token, setOf(2))
            fun compressed(incarnation: Int, generation: Long, rate: Int = 48000) =
                config(2, incarnation, generation, codec).let {
                    it.copy(payload = it.json().put("sampleRate", rate).put("channels", 2)
                        .put("audioRecovery", "deferred-v1").toString().toByteArray())
                }
            val first = registry.claim(hello(2, 1)).lease
            assertTrue(registry.acknowledged(first))
            assertTrue(registry.configure(first, compressed(1, 1)))
            assertThrows(ProtocolException::class.java) { registry.configure(first, compressed(1, 1)) }
            assertThrows(ProtocolException::class.java) { registry.configure(first, compressed(1, 2)) }
            val worker = Any()
            assertTrue(registry.install(first, 1, worker))
            val ready = checkNotNull(registry.ready(first, 1, worker))
            assertTrue(registry.readyWritten(ready))
            assertThrows(ProtocolException::class.java) { registry.configure(first, compressed(1, 2)) }
            val packet = frame(2, 1)
            assertTrue(registry.accepts(first, packet, worker))
            assertTrue(registry.audiblySubmitted(first, 1, worker, 3000).isEmpty())
            fun commit(marker: Long, bootstrap: String = "initial") = Message.json(Type.AUDIO_RECOVERY_COMMIT,
                JSONObject().put("incarnation", 1).put("readyNonce", ready.json().getString("readyNonce"))
                    .put("recoveryPtsUs", marker.toString()).put("bootstrap", bootstrap), session, 2, 1)
            assertThrows(ProtocolException::class.java) {
                registry.validateCommit(first, commit(packet.ptsUs + 1), worker) {}
            }
            assertThrows(ProtocolException::class.java) {
                registry.validateCommit(first, commit(packet.ptsUs, "unknown"), worker) {}
            }
            val settlement = checkNotNull(registry.validateCommit(first, commit(packet.ptsUs), worker) {})
            assertTrue(settlement.isDone)
            settlement.join()
            val complete = registry.audiblySubmitted(first, 1, worker, 3000).single().message()
            assertEquals(packet.ptsUs.toString(), complete.json().getString("audioPtsUs"))
            assertEquals(ready.json().getString("readyNonce"), complete.json().getString("readyNonce"))
            assertFalse(complete.json().has("audioOrigin"))
            assertSame(first, registry.audioProofWritten(complete))
            val resume = registry.claim(hello(2, 2)).lease
            assertTrue(registry.acknowledged(resume))
            assertTrue(registry.configure(resume, compressed(2, 1)))
            assertFalse(registry.accepts(first, packet, worker))
            assertTrue(registry.audiblySubmitted(first, 1, worker, 3000).isEmpty())
            assertNull(registry.audioProofWritten(complete))
            val newEncoder = registry.claim(hello(2, 3)).lease
            assertTrue(registry.acknowledged(newEncoder))
            assertTrue(registry.configure(newEncoder, compressed(3, 2)))
            val changedFormat = registry.claim(hello(2, 4)).lease
            assertTrue(registry.acknowledged(changedFormat))
            assertThrows(ProtocolException::class.java) { registry.configure(changedFormat, compressed(4, 3, 24000)) }
        }
    }

    @Test fun pendingCommitRejectsDuplicatesAndExpiresBeforeLateReadySettlement() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(2), clock = { now })
        val lease = registry.claim(hello(2, 1)).lease
        assertTrue(registry.acknowledged(lease))
        val configuration = config(2, 1, 1, "opus")
        assertTrue(registry.configure(lease, configuration.copy(payload = configuration.json()
            .put("sampleRate", 48000).put("channels", 2).put("audioRecovery", "deferred-v1")
            .toString().toByteArray())))
        val worker = Any()
        assertTrue(registry.install(lease, 1, worker))
        val ready = checkNotNull(registry.ready(lease, 1, worker))
        val commit = Message.json(Type.AUDIO_RECOVERY_COMMIT, JSONObject()
            .put("incarnation", 1).put("readyNonce", ready.json().getString("readyNonce"))
            .put("recoveryPtsUs", "10").put("bootstrap", "initial"), session, 2, 1)
        var applied = false
        val settlement = checkNotNull(registry.validateCommit(lease, commit, worker) { applied = true })
        assertFalse(settlement.isDone)
        assertThrows(ProtocolException::class.java) { registry.validateCommit(lease, commit, worker) {} }
        now = 10_000
        assertTrue(registry.readyWritten(ready))
        val error = assertThrows(java.util.concurrent.CompletionException::class.java) { settlement.join() }
        assertEquals("TIMEOUT", checkNotNull(error.cause as? ProtocolException).code)
        assertFalse(applied)
    }

    @Test(timeout = 20000) fun readySettlementFencesBeforeContinuationsAndReleasesLaneMonitor() {
        for (action in listOf("claim", "retire", "disable", "disableTrack", "expiredAudio", "expire", "stop",
            "readyWritten")) {
            val registry = ReceiverV4Lanes(session, token, setOf(2), clock = { 0L })
            val deferred = registry.claim(hello(2, 1)).lease
            assertTrue(registry.acknowledged(deferred))
            val configuration = config(2, 1, 1, "opus")
            assertTrue(registry.configure(deferred, configuration.copy(payload = configuration.json()
                .put("sampleRate", 48000).put("channels", 2).put("audioRecovery", "deferred-v1")
                .toString().toByteArray())))
            val worker = Any()
            assertTrue(registry.install(deferred, 1, worker))
            val ready = checkNotNull(registry.ready(deferred, 1, worker))
            val commit = Message.json(Type.AUDIO_RECOVERY_COMMIT, JSONObject()
                .put("incarnation", 1).put("readyNonce", ready.json().getString("readyNonce"))
                .put("recoveryPtsUs", "10").put("bootstrap", "initial"), session, 2, 1)
            var accepted = false
            val settlement = checkNotNull(registry.validateCommit(deferred, commit, worker) { accepted = true })
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val continuation = settlement.thenRun {
                assertEquals(action == "readyWritten", registry.current(deferred))
                assertFalse(registry.readyWritten(ready))
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
            val cancelling = CompletableFuture.runAsync {
                when (action) {
                    "claim" -> registry.claim(hello(2, 2))
                    "retire" -> registry.retire(deferred)
                    "disable" -> registry.disable(deferred)
                    "disableTrack" -> registry.disableTrack(2)
                    "expiredAudio" -> registry.expiredAudio(10_000)
                    "expire" -> registry.expire(10_000)
                    "stop" -> registry.stop()
                    "readyWritten" -> assertTrue(registry.readyWritten(ready))
                }
            }
            try {
                assertTrue("$action must settle READY", entered.await(2, TimeUnit.SECONDS))
                val admission = CompletableFuture.supplyAsync {
                    registry.withCurrent(deferred, 1, worker) { true }
                }
                assertEquals("$action continuation must not hold the lane monitor",
                    true.takeIf { action == "readyWritten" }, admission.get(1, TimeUnit.SECONDS))
                assertEquals(action == "readyWritten", accepted)
                if (action == "readyWritten") {
                    assertNotNull(registry.retire(deferred))
                    assertFalse(registry.readyWritten(ready))
                }
            } finally {
                release.countDown()
                cancelling.get(3, TimeUnit.SECONDS)
                continuation.get(3, TimeUnit.SECONDS)
            }
        }
    }

    @Test(timeout = 10000) fun videoGenerationAdvanceCancelsReadyAfterTransitionOutsideLaneMonitor() {
        val registry = ReceiverV4Lanes(session, token, setOf(1))
        val lease = configured(registry, 1, 1, 1)
        val worker = Any()
        ready(registry, lease, 1, worker)
        val slots = ReceiverV4Lanes::class.java.getDeclaredField("slots")
            .apply { isAccessible = true }.get(registry) as Array<*>
        val slot = checkNotNull(slots[0])
        val state = checkNotNull(slot.javaClass.getDeclaredField("current")
            .apply { isAccessible = true }.get(slot))
        @Suppress("UNCHECKED_CAST")
        val readyWrite = state.javaClass.getDeclaredField("readyWrite")
            .apply { isAccessible = true }.get(state) as CompletableFuture<Boolean>
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val outerMediaLock = Any()
        val outerPlaybackLock = Any()
        val completions = mutableListOf<CompletableFuture<Boolean>>()
        val prepared = registry.prepareConfiguration(lease, config(1, 1, 2))
        val continuation = readyWrite.thenAccept { written ->
            assertFalse(written)
            assertFalse(Thread.holdsLock(outerMediaLock))
            assertFalse(Thread.holdsLock(outerPlaybackLock))
            assertFalse(registry.current(lease, 1, worker))
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
        }
        val advancing = CompletableFuture.runAsync {
            synchronized(outerMediaLock) {
                synchronized(outerPlaybackLock) {
                    assertNotNull(registry.configureGeneration(lease, prepared, completions))
                    assertFalse(readyWrite.isDone)
                }
            }
            completions.forEach { it.complete(false) }
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val replacement = Any()
            assertTrue(CompletableFuture.supplyAsync { registry.install(lease, 2, replacement) }
                .get(1, TimeUnit.SECONDS))
            assertTrue(registry.current(lease, 2, replacement))
        } finally {
            release.countDown()
            advancing.get(3, TimeUnit.SECONDS)
            continuation.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun preparedConfigurationPreservesImmutableReplayAndFencesReplacedLease() {
        val registry = ReceiverV4Lanes(session, token, setOf(1))
        val lease = registry.claim(hello(1, 1)).lease
        assertTrue(registry.acknowledged(lease))
        val message = config(1, 1, 1)
        val original = message.payload.copyOf()
        val prepared = registry.prepareConfiguration(lease, message)
        message.payload.fill(0)
        assertNotNull(registry.configureGeneration(lease, prepared))
        assertArrayEquals(original, checkNotNull(registry.configuration(lease)).payload)
        val replacement = registry.claim(hello(1, 2)).lease
        assertTrue(registry.acknowledged(replacement))
        assertNull(registry.configureGeneration(lease, prepared))
        assertThrows(ProtocolException::class.java) { registry.configureGeneration(replacement, prepared) }
        assertTrue(registry.configure(replacement, config(1, 2, 1)))
    }

    @Test fun preparedReadyRetainsExactOwnerAndDoesNotReviveRetiredAttempt() {
        val registry = ReceiverV4Lanes(session, token, setOf(1))
        val lease = configured(registry, 1, 1, 1)
        val worker = Any()
        assertTrue(registry.install(lease, 1, worker))
        val prepared = registry.prepareReady(lease, 1, false)
        assertNull(registry.ready(lease, 1, Any(), prepared))
        val replacement = configured(registry, 1, 2, 1)
        val replacementWorker = Any()
        assertTrue(registry.install(replacement, 1, replacementWorker))
        assertNull(registry.ready(lease, 1, worker, prepared))
        assertThrows(IllegalArgumentException::class.java) {
            registry.ready(replacement, 1, replacementWorker, prepared)
        }
        val fresh = registry.prepareReady(replacement, 1, false)
        assertNotNull(registry.ready(replacement, 1, replacementWorker, fresh))
        assertNull(registry.ready(replacement, 1, replacementWorker, fresh))
    }

    @Test fun writtenVideoCompletionRequiresCurrentRenderedLease() {
        val registry = ReceiverV4Lanes(session, token, setOf(1))
        val lease = configured(registry, 1, 1, 7)
        val worker = Any()
        ready(registry, lease, 7, worker)
        val key = registry.decodedRecoveryKey(lease, 7, worker, 10, 10, true).single().message()
        assertNull(registry.videoProofWritten(key))
        val complete = registry.presented(lease, 7, worker, 10).single().message()
        assertSame(lease, registry.videoProofWritten(complete))
        val replacement = configured(registry, 1, 2, 7)
        val replacementWorker = Any()
        ready(registry, replacement, 7, replacementWorker)
        assertNull(registry.videoProofWritten(complete))
        registry.decodedRecoveryKey(replacement, 7, replacementWorker, 20, 20, true)
        val replacementComplete = registry.presented(replacement, 7, replacementWorker, 20).single().message()
        assertSame(replacement, registry.videoProofWritten(replacementComplete))
        registry.stop()
        assertNull(registry.videoProofWritten(replacementComplete))
    }

    @Test fun videoCompletionWriteHonorsOriginalRecoveryDeadline() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(1), clock = { now })
        val first = configured(registry, 1, 1, 1)
        val original = Any()
        ready(registry, first, 1, original)
        registry.decodedRecoveryKey(first, 1, original, 10, 10, true)
        assertSame(first, registry.videoProofWritten(registry.presented(first, 1, original, 10).single().message()))
        assertTrue(registry.recoveryStarted(first))
        now = 9_000
        val replacement = configured(registry, 1, 2, 1)
        val worker = Any()
        ready(registry, replacement, 1, worker)
        registry.decodedRecoveryKey(replacement, 1, worker, 20, 20, true)
        val complete = registry.presented(replacement, 1, worker, 20).single().message()
        now = 10_000
        assertNull(registry.videoProofWritten(complete))
    }

    @Test fun activeVideoRecoveryExpiresAtOriginalDeadlineAndStopsBothTracks() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(1, 2), clock = { now })
        val video = configured(registry, 1, 1, 1)
        val videoWorker = Any()
        ready(registry, video, 1, videoWorker)
        registry.decodedRecoveryKey(video, 1, videoWorker, 10, 10, true)
        assertSame(video, registry.videoProofWritten(
            registry.presented(video, 1, videoWorker, 10).single().message()))
        val audio = configured(registry, 2, 1, 1)
        val audioWorker = Any()
        ready(registry, audio, 1, audioWorker)
        assertSame(audio, registry.audioProofWritten(
            registry.audiblySubmitted(audio, 1, audioWorker, 10).single().message()))

        assertTrue(registry.recoveryStarted(video))
        now = 9_999
        assertTrue(registry.recoveryStarted(video))
        assertTrue(registry.expire(now).isEmpty())
        now = 10_000
        assertTrue(registry.expiredVideo(now))
        assertFalse(registry.expiredVideo(now))
        assertFalse(registry.current(video, 1, videoWorker))
        val retired = registry.stop()
        assertEquals(setOf(video, audio), retired.map { it.lease }.toSet())
        assertFalse(registry.accepts(audio, frame(2, 1), audioWorker))
        assertTrue(registry.expire(now).isEmpty())
        assertTrue(registry.stop().isEmpty())
        assertThrows(ProtocolException::class.java) { registry.claim(hello(1, 2)) }
    }

    @Test fun lateVideoCompletionExpiresPendingProofAndStopsAudio() {
        for (presentationFirst in listOf(false, true)) {
            var now = 0L
            val registry = ReceiverV4Lanes(session, token, setOf(1, 2), clock = { now })
            val original = configured(registry, 1, 1, 1)
            val oldWorker = Any()
            ready(registry, original, 1, oldWorker)
            registry.decodedRecoveryKey(original, 1, oldWorker, 10, 10, true)
            assertSame(original, registry.videoProofWritten(
                registry.presented(original, 1, oldWorker, 10).single().message()))
            val audio = configured(registry, 2, 1, 1)
            val audioWorker = Any()
            ready(registry, audio, 1, audioWorker)
            assertSame(audio, registry.audioProofWritten(
                registry.audiblySubmitted(audio, 1, audioWorker, 10).single().message()))
            assertTrue(registry.recoveryStarted(original))
            now = 9_000
            val replacement = configured(registry, 1, 2, 1)
            val worker = Any()
            ready(registry, replacement, 1, worker)
            now = 9_900
            val complete = if (presentationFirst) {
                assertTrue(registry.presented(replacement, 1, worker, 20).isEmpty())
                registry.decodedRecoveryKey(replacement, 1, worker, 20, 20, true).last().message()
            } else {
                registry.decodedRecoveryKey(replacement, 1, worker, 20, 20, true)
                registry.presented(replacement, 1, worker, 20).single().message()
            }
            assertTrue(registry.expire(now).isEmpty())
            now = 10_000
            assertNull(registry.videoProofWritten(complete))
            assertTrue(registry.expiredVideo(now))
            assertFalse(registry.current(replacement, 1, worker))
            assertNull(registry.videoProofWritten(complete))
            assertTrue(registry.presented(replacement, 1, worker, 20).isEmpty())
            assertEquals(setOf(replacement, audio), registry.stop().map { it.lease }.toSet())
            assertFalse(registry.accepts(audio, frame(2, 1), audioWorker))
            assertTrue(registry.expire(20_000).isEmpty())
        }
    }

    @Test fun detachedVideoRecoveryStillExpiresAndStaleProofCannotClearIt() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(1, 2), clock = { now })
        val video = configured(registry, 1, 1, 1)
        val worker = Any()
        ready(registry, video, 1, worker)
        registry.decodedRecoveryKey(video, 1, worker, 10, 10, true)
        assertSame(video, registry.videoProofWritten(registry.presented(video, 1, worker, 10).single().message()))
        val audio = configured(registry, 2, 1, 1)
        val audioWorker = Any()
        ready(registry, audio, 1, audioWorker)
        assertTrue(registry.recoveryStarted(video))
        assertNotNull(registry.retire(video))
        now = 9_000
        val replacement = configured(registry, 1, 2, 2)
        val replacementWorker = Any()
        ready(registry, replacement, 2, replacementWorker)
        registry.decodedRecoveryKey(replacement, 2, replacementWorker, 20, 20, true)
        val stale = registry.presented(replacement, 2, replacementWorker, 20).single().message()
        assertNotNull(registry.retire(replacement))
        assertNull(registry.videoProofWritten(stale))
        assertFalse(registry.recoveryStarted(video))
        now = 9_999
        assertTrue(registry.expire(now).isEmpty())
        assertTrue(registry.accepts(audio, frame(2, 1), audioWorker))
        now = 10_000
        assertTrue(registry.expiredVideo(now))
        assertEquals(listOf(audio), registry.stop().map { it.lease })
        assertFalse(registry.current(audio))
        assertTrue(registry.stop().isEmpty())
    }

    @Test fun timelyCurrentVideoCompleteClearsOriginalRecoveryDeadline() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(1, 2), clock = { now })
        val first = configured(registry, 1, 1, 1)
        val firstWorker = Any()
        ready(registry, first, 1, firstWorker)
        registry.decodedRecoveryKey(first, 1, firstWorker, 10, 10, true)
        assertSame(first, registry.videoProofWritten(registry.presented(first, 1, firstWorker, 10).single().message()))
        assertTrue(registry.recoveryStarted(first))
        val replacement = configured(registry, 1, 2, 1)
        val worker = Any()
        ready(registry, replacement, 1, worker)
        registry.decodedRecoveryKey(replacement, 1, worker, 20, 20, true)
        val complete = registry.presented(replacement, 1, worker, 20).single().message()
        now = 9_999
        assertSame(replacement, registry.videoProofWritten(complete))
        now = 10_000
        assertFalse(registry.expiredVideo(now))
        assertTrue(registry.expire(now).isEmpty())
        assertTrue(registry.current(replacement, 1, worker))
    }

    @Test(timeout = 10000) fun videoCompleteActuallyWrittenBeforeDeadlineSurvivesDelayedSettlement() {
        val now = AtomicLong(0)
        val registry = ReceiverV4Lanes(session, token, setOf(1), clock = { now.get() })
        val original = configured(registry, 1, 1, 1)
        val oldWorker = Any()
        ready(registry, original, 1, oldWorker)
        registry.decodedRecoveryKey(original, 1, oldWorker, 10, 10, true)
        assertSame(original, registry.videoProofWritten(registry.presented(original, 1, oldWorker, 10).single().message()))
        assertTrue(registry.recoveryStarted(original))
        val replacement = configured(registry, 1, 2, 1)
        val worker = Any()
        ready(registry, replacement, 1, worker)
        registry.decodedRecoveryKey(replacement, 1, worker, 20, 20, true)
        val complete = registry.presented(replacement, 1, worker, 20).single().message()
        val prepared = checkNotNull(registry.prepareVideoWrite(replacement, 1, worker, complete))
        val sent = CountDownLatch(1)
        val published = CountDownLatch(1)
        val settled = CountDownLatch(1)
        val writtenLease = AtomicReference<ReceiverV4Lanes.Lease?>()
        val slots = ReceiverV4Lanes::class.java.getDeclaredField("slots")
            .apply { isAccessible = true }.get(registry) as Array<*>
        val slot = checkNotNull(slots[0])
        val slotLock = checkNotNull(slot.javaClass.getDeclaredField("lock")
            .apply { isAccessible = true }.get(slot))
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            Socket(InetAddress.getLoopbackAddress(), listener.localPort).use { output ->
                listener.accept().use { input ->
                    input.soTimeout = 3000
                    val writer = ControlWriter(output, {
                        writtenLease.set(registry.videoProofWritten(it))
                        settled.countDown()
                    }, { fail(it) },
                        writeFrame = { socket, message ->
                            WireV4.write(socket.outputStream, message)
                            sent.countDown()
                        }, clock = { now.get() })
                    try {
                        synchronized(slotLock) {
                            now.set(9_999)
                            assertTrue(writer.offerTrackWithWritten(1, complete, { true }, {}, {}, { at ->
                                registry.videoWriteCompleted(prepared, at)
                                published.countDown()
                            }))
                            assertTrue(sent.await(2, TimeUnit.SECONDS))
                            assertEquals(Type.STATUS, WireV4.read(input.inputStream).type)
                            assertTrue(published.await(2, TimeUnit.SECONDS))
                            now.set(10_000)
                            assertFalse("A successfully written COMPLETE must win over expiry",
                                registry.expiredVideo(now.get()))
                        }
                        assertTrue(settled.await(2, TimeUnit.SECONDS))
                        assertSame(replacement, writtenLease.get())
                    } finally {
                        writer.close()
                    }
                }
            }
        }
    }

    @Test(timeout = 10000) fun initialVideoActualCompleteWriteSurvivesDelayedSettlement() {
        initialActualCompleteWriteSurvivesDelayedSettlement(1)
    }

    @Test(timeout = 10000) fun initialRawAudioActualCompleteWriteSurvivesDelayedSettlement() {
        initialActualCompleteWriteSurvivesDelayedSettlement(2)
    }

    @Test fun initialRawCompletionCannotSettleALaterExactOwnerRecoveryRequest() {
        for (settlement in listOf("written", "expiry", "legacy")) for (publishBeforeRequest in listOf(true, false)) {
            val now = AtomicLong(0)
            val registry = ReceiverV4Lanes(session, token, setOf(1, 2), clock = now::get)
            val lease = registry.claim(hello(2, 1)).lease
            assertTrue(registry.acknowledged(lease))
            assertTrue(registry.configure(lease, config(2, 1, 1, "raw")))
            val worker = Any()
            ready(registry, lease, 1, worker)
            val complete = registry.audiblySubmitted(lease, 1, worker, 0).single().message()
            val prepared = checkNotNull(registry.prepareAudioWrite(lease, 1, worker, complete))
            if (settlement != "legacy" && publishBeforeRequest) registry.audioWriteCompleted(prepared, 1)
            now.set(2)
            assertFalse(registry.recoveryStarted(lease, 1, Any()))
            assertTrue(registry.recoveryStarted(lease, 1, worker))
            if (settlement != "legacy" && !publishBeforeRequest) registry.audioWriteCompleted(prepared, 3)
            if (settlement != "expiry") {
                assertSame(lease, registry.audioProofWritten(complete))
                assertNull(registry.audioProofWritten(complete))
            }
            assertNull(registry.expiredAudio(10_001))
            val failure = checkNotNull(registry.expiredAudio(10_002))
            assertEquals(2, failure.track)
            assertEquals(1, failure.incarnation)
            assertSame(lease, failure.retirement?.lease)
        }
    }

    private fun initialActualCompleteWriteSurvivesDelayedSettlement(track: Int) {
        val now = AtomicLong(0)
        val registry = ReceiverV4Lanes(session, token, setOf(1, 2), clock = { now.get() })
        val peerTrack = 3 - track
        val peer = configured(registry, peerTrack, 1, 1)
        val peerWorker = Any()
        ready(registry, peer, 1, peerWorker)
        val lease = registry.claim(hello(track, 1)).lease
        assertTrue(registry.acknowledged(lease))
        assertTrue(registry.configure(lease, config(track, 1, 1, if (track == 1) "h264" else "raw")))
        val worker = Any()
        ready(registry, lease, 1, worker)
        val complete = if (track == 1) {
            registry.decodedRecoveryKey(lease, 1, worker, 10, 10, true)
            registry.presented(lease, 1, worker, 10).single().message()
        } else registry.audiblySubmitted(lease, 1, worker, 0).single().message()
        val prepared = if (track == 1) checkNotNull(registry.prepareVideoWrite(lease, 1, worker, complete)) else null
        val preparedAudio = if (track == 2) checkNotNull(registry.prepareAudioWrite(lease, 1, worker, complete)) else null
        val published = CountDownLatch(1)
        val settled = CountDownLatch(1)
        val writtenLease = AtomicReference<ReceiverV4Lanes.Lease?>()
        val slots = ReceiverV4Lanes::class.java.getDeclaredField("slots")
            .apply { isAccessible = true }.get(registry) as Array<*>
        val slot = checkNotNull(slots[track - 1])
        val slotLock = checkNotNull(slot.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(slot))
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            Socket(InetAddress.getLoopbackAddress(), listener.localPort).use { output ->
                listener.accept().use { input ->
                    input.soTimeout = 3000
                    val writer = ControlWriter(output, {
                        writtenLease.set(if (track == 1) registry.videoProofWritten(it) else registry.audioProofWritten(it))
                        settled.countDown()
                    }, { fail(it) }, writeFrame = { socket, message ->
                        WireV4.write(socket.outputStream, message)
                    }, clock = { now.get() })
                    try {
                        synchronized(slotLock) {
                            now.set(9_999)
                            assertTrue(writer.offerTrackWithWritten(track, complete,
                                { registry.current(lease, 1, worker) }, {}, {}, { at ->
                                    prepared?.let { registry.videoWriteCompleted(it, at) }
                                    preparedAudio?.let { registry.audioWriteCompleted(it, at) }
                                    published.countDown()
                                }))
                            assertEquals(complete.json().toString(), WireV4.read(input.inputStream).json().toString())
                            assertTrue(published.await(2, TimeUnit.SECONDS))
                            assertEquals(1L, settled.count)
                            now.set(10_000)
                            assertFalse(registry.expiredVideo(now.get()))
                            assertNull(registry.expiredAudio(now.get()))
                            val retired = registry.expire(now.get())
                            assertFalse("Actual COMPLETE write at 9999 must preserve initial track $track",
                                retired.any { it.lease === lease })
                            assertTrue(registry.accepts(lease, frame(track, 1), worker))
                            assertSame(peer, retired.single().lease)
                        }
                        assertTrue(settled.await(2, TimeUnit.SECONDS))
                        assertSame(lease, writtenLease.get())
                        assertTrue(registry.expire(20_000).isEmpty())
                    } finally { writer.close() }
                }
            }
        }
    }

    @Test fun initialPublishedCompleteRejectsDeadlineExpiryFirstAndStaleOwners() {
        for (track in 1..2) for (mode in listOf("deadline", "expiryFirst", "retired", "replacement")) {
            var now = 0L
            val registry = ReceiverV4Lanes(session, token, setOf(1, 2), clock = { now })
            val lease = registry.claim(hello(track, 1)).lease
            assertTrue(registry.acknowledged(lease))
            assertTrue(registry.configure(lease, config(track, 1, 1, if (track == 1) "h264" else "raw")))
            val worker = Any()
            ready(registry, lease, 1, worker)
            val complete = if (track == 1) {
                registry.decodedRecoveryKey(lease, 1, worker, 10, 10, true)
                registry.presented(lease, 1, worker, 10).single().message()
            } else registry.audiblySubmitted(lease, 1, worker, 0).single().message()
            val videoWrite = if (track == 1) checkNotNull(registry.prepareVideoWrite(lease, 1, worker, complete)) else null
            val audioWrite = if (track == 2) checkNotNull(registry.prepareAudioWrite(lease, 1, worker, complete)) else null
            val fresh = if (mode == "replacement") {
                now = 1000
                registry.claim(hello(track, 2)).lease
            } else null
            if (mode == "retired") assertNotNull(registry.retire(lease))
            now = 10_000
            if (mode == "expiryFirst") assertSame(lease, registry.expire(now).single().lease)
            videoWrite?.let { registry.videoWriteCompleted(it, if (mode == "deadline") 10_000 else 9_999) }
            audioWrite?.let { registry.audioWriteCompleted(it, if (mode == "deadline") 10_000 else 9_999) }
            assertNull("$track/$mode stale or expired COMPLETE must not activate",
                if (track == 1) registry.videoProofWritten(complete) else registry.audioProofWritten(complete))
            if (mode != "deadline") assertFalse(registry.current(lease))
            if (mode == "deadline") assertSame(lease, registry.expire(now).single().lease)
            if (fresh != null) assertTrue("Old write must not retire replacement", registry.current(fresh))
            assertFalse(registry.expiredVideo(now))
        }
    }

    @Test fun publishedAudioCompleteUsesOriginalAggregateDeadlineAndMatchingProof() {
        for (at in listOf(9_999L, 10_000L)) {
            var now = 0L
            val registry = ReceiverV4Lanes(session, token, setOf(2), clock = { now })
            val lease = registry.claim(hello(2, 1)).lease
            assertTrue(registry.acknowledged(lease))
            assertTrue(registry.recoveryStarted(lease))
            now = 1000
            assertTrue(registry.configure(lease, config(2, 1, 1, "raw")))
            val worker = Any()
            ready(registry, lease, 1, worker)
            assertNull(registry.prepareAudioWrite(lease, 1, worker,
                ReceiverV4Lanes.ProofReceipt(session, 2, 1, 1, ReceiverV4Lanes.Proof.COMPLETE, 0).message()))
            val complete = registry.audiblySubmitted(lease, 1, worker, 0).single().message()
            assertNull(registry.prepareAudioWrite(lease, 1, Any(), complete))
            val forged = complete.copy(payload = complete.json().put("audioPtsUs", "1").toString().toByteArray())
            assertNull(registry.prepareAudioWrite(lease, 1, worker, forged))
            assertNull(registry.audioProofWritten(forged))
            val prepared = checkNotNull(registry.prepareAudioWrite(lease, 1, worker, complete))
            registry.audioWriteCompleted(prepared, at)
            now = 10_000
            val failure = registry.expiredAudio(now)
            if (at == 9_999L) {
                assertNull(failure)
                assertSame(lease, registry.audioProofWritten(complete))
                assertNull(registry.audioProofWritten(complete))
                now = 20_000
                assertNull(registry.expiredAudio(now))
                assertTrue(registry.current(lease, 1, worker))
            } else {
                assertSame(lease, checkNotNull(failure).retirement?.lease)
                assertNull(registry.audioProofWritten(complete))
                assertFalse(registry.current(lease))
            }
        }
    }

    @Test(timeout = 15000) fun initialBlockedOrFailedControlWriteCannotPreventExpiry() {
        for (track in 1..2) for (blocked in listOf(false, true)) {
            val now = AtomicLong(0)
            val registry = ReceiverV4Lanes(session, token, setOf(track), clock = { now.get() })
            val lease = registry.claim(hello(track, 1)).lease
            assertTrue(registry.acknowledged(lease))
            assertTrue(registry.configure(lease, config(track, 1, 1, if (track == 1) "h264" else "raw")))
            val worker = Any()
            ready(registry, lease, 1, worker)
            val complete = if (track == 1) {
                registry.decodedRecoveryKey(lease, 1, worker, 10, 10, true)
                registry.presented(lease, 1, worker, 10).single().message()
            } else registry.audiblySubmitted(lease, 1, worker, 0).single().message()
            val videoWrite = if (track == 1) checkNotNull(registry.prepareVideoWrite(lease, 1, worker, complete)) else null
            val audioWrite = if (track == 2) checkNotNull(registry.prepareAudioWrite(lease, 1, worker, complete)) else null
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val failed = CountDownLatch(1)
            val published = CountDownLatch(1)
            Socket().use { socket ->
                val writer = ControlWriter(socket, {}, { failed.countDown() }, writeFrame = { _, _ ->
                    entered.countDown()
                    if (blocked) check(release.await(3, TimeUnit.SECONDS))
                    throw java.io.IOException("modeled unsuccessful application write")
                }, clock = { now.get() })
                try {
                    now.set(9_999)
                    assertTrue(writer.offerTrackWithWritten(track, complete, { true }, {}, {}, { at ->
                        videoWrite?.let { registry.videoWriteCompleted(it, at) }
                        audioWrite?.let { registry.audioWriteCompleted(it, at) }
                        published.countDown()
                    }))
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    if (!blocked) assertTrue(failed.await(2, TimeUnit.SECONDS))
                    now.set(10_000)
                    assertSame(lease, registry.expire(now.get()).single().lease)
                    assertEquals(1L, published.count)
                    release.countDown()
                    assertTrue(failed.await(2, TimeUnit.SECONDS))
                    assertEquals(1L, published.count)
                    assertNull(if (track == 1) registry.videoProofWritten(complete) else registry.audioProofWritten(complete))
                } finally {
                    release.countDown()
                    writer.close()
                }
            }
        }
    }

    @Test fun expiredVideoRejectsLateOrRetiredWriteCompletion() {
        for (mode in listOf("late", "detached", "expiryFirst", "generationAdvance")) {
            var now = 0L
            val registry = ReceiverV4Lanes(session, token, setOf(1), clock = { now })
            val original = configured(registry, 1, 1, 1)
            val old = Any()
            ready(registry, original, 1, old)
            registry.decodedRecoveryKey(original, 1, old, 10, 10, true)
            assertSame(original, registry.videoProofWritten(registry.presented(original, 1, old, 10).single().message()))
            assertTrue(registry.recoveryStarted(original))
            val replacement = configured(registry, 1, 2, 1)
            val worker = Any()
            ready(registry, replacement, 1, worker)
            registry.decodedRecoveryKey(replacement, 1, worker, 20, 20, true)
            val complete = registry.presented(replacement, 1, worker, 20).single().message()
            val prepared = checkNotNull(registry.prepareVideoWrite(replacement, 1, worker, complete))
            if (mode == "detached") assertNotNull(registry.retire(replacement))
            if (mode == "generationAdvance")
                assertTrue(registry.configure(replacement, config(1, 2, 2)))
            now = 10_000
            if (mode == "expiryFirst") assertTrue(registry.expiredVideo(now))
            registry.videoWriteCompleted(prepared, if (mode == "late") now else 9_999)
            if (mode == "expiryFirst") {
                assertFalse(registry.expiredVideo(now))
                assertNull(registry.videoProofWritten(complete))
                continue
            }

            assertTrue(registry.expiredVideo(now))
            assertNull(registry.videoProofWritten(complete))
        }
    }

    @Test fun terminalVideoExpiryFencesPresentationButTimelyCompleteLeavesOwnerAdmissible() {
        for (completeInTime in listOf(false, true)) {
            var now = 0L
            val presentation = AudioLedPresentation()
            val registry = ReceiverV4Lanes(session, token, setOf(1), clock = { now }, presentation = presentation)
            val original = configured(registry, 1, 1, 1)
            val old = Any()
            ready(registry, original, 1, old)
            registry.decodedRecoveryKey(original, 1, old, 10, 10, true)
            assertSame(original, registry.videoProofWritten(registry.presented(original, 1, old, 10).single().message()))
            assertTrue(registry.recoveryStarted(original))
            val replacement = configured(registry, 1, 2, 1)
            val worker = Any()
            ready(registry, replacement, 1, worker)
            registry.decodedRecoveryKey(replacement, 1, worker, 20, 20, true)
            val complete = registry.presented(replacement, 1, worker, 20).single().message()
            val prepared = checkNotNull(registry.prepareVideoWrite(replacement, 1, worker, complete))
            if (completeInTime) registry.videoWriteCompleted(prepared, 9_999)

            val clock = VideoSchedulingClock(-1, 10_000_000_000, 0, 21)
            val admitted = presentation.admit(worker, 20, AudioLedPresentation.Mode.RECOVERY, true, false,
                clock, { registry.current(replacement, 1, worker) }) {
                now = 10_000
                assertEquals(!completeInTime, registry.expiredVideo(now))
                clock.readAtNs
            }
            if (completeInTime) {
                assertEquals(clock.readAtNs, admitted)
                assertSame(replacement, registry.videoProofWritten(complete))
            } else {
                assertNull(admitted)
                registry.videoWriteCompleted(prepared, 9_999)
                assertNull(registry.videoProofWritten(complete))
            }
        }
    }

    @Test fun previousWrittenProofCannotClearNewVideoRecovery() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(1), clock = { now })
        val lease = configured(registry, 1, 1, 1)
        val worker = Any()
        ready(registry, lease, 1, worker)
        registry.decodedRecoveryKey(lease, 1, worker, 10, 10, true)
        val complete = registry.presented(lease, 1, worker, 10).single().message()
        val prepared = checkNotNull(registry.prepareVideoWrite(lease, 1, worker, complete))
        registry.videoWriteCompleted(prepared, now)
        assertSame(lease, registry.videoProofWritten(complete))
        assertTrue(registry.recoveryStarted(lease, 1, worker))
        now = 10_000
        assertTrue(registry.expiredVideo(now))
        assertNull(registry.videoProofWritten(complete))
    }

    @Test(timeout = 10000) fun failedVideoControlWriteCannotPreventExpiry() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(1), clock = { now })
        val original = configured(registry, 1, 1, 1)
        val old = Any()
        ready(registry, original, 1, old)
        registry.decodedRecoveryKey(original, 1, old, 10, 10, true)
        assertSame(original, registry.videoProofWritten(registry.presented(original, 1, old, 10).single().message()))
        assertTrue(registry.recoveryStarted(original))
        val replacement = configured(registry, 1, 2, 1)
        val worker = Any()
        ready(registry, replacement, 1, worker)
        registry.decodedRecoveryKey(replacement, 1, worker, 20, 20, true)
        val complete = registry.presented(replacement, 1, worker, 20).single().message()
        val prepared = checkNotNull(registry.prepareVideoWrite(replacement, 1, worker, complete))
        val failed = CountDownLatch(1)
        Socket().use { socket ->
            val writer = ControlWriter(socket, {}, { failed.countDown() },
                writeFrame = { _, _ -> throw java.io.IOException("modeled failed write") },
                clock = { now })
            try {
                assertTrue(writer.offerTrackWithWritten(1, complete, { true }, {}, {}, {
                    registry.videoWriteCompleted(prepared, it)
                }))
                assertTrue(failed.await(2, TimeUnit.SECONDS))
                now = 10_000
                assertTrue(registry.expiredVideo(now))
                assertNull(registry.videoProofWritten(complete))
            } finally { writer.close() }
        }
    }

    @Test fun recoveryRequestBeforeInitialVideoCompleteKeepsConstructorRetryBehavior() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(1), clock = { now })
        val initial = configured(registry, 1, 1, 1)
        val worker = Any()
        ready(registry, initial, 1, worker)
        assertTrue(registry.recoveryStarted(initial))
        now = 10_000
        assertFalse(registry.expiredVideo(now))
        assertSame(initial, registry.expire(now).single().lease)
        val retry = configured(registry, 1, 2, 1)
        assertTrue(registry.current(retry))
    }

    @Test fun staleVideoWorkerCannotStartRecoveryOnAdvancedGeneration() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(1), clock = { now })
        val lease = configured(registry, 1, 1, 1)
        val old = Any()
        ready(registry, lease, 1, old)
        registry.decodedRecoveryKey(lease, 1, old, 10, 10, true)
        assertSame(lease, registry.videoProofWritten(registry.presented(lease, 1, old, 10).single().message()))
        assertTrue(registry.configure(lease, config(1, 1, 2)))
        val fresh = Any()
        ready(registry, lease, 2, fresh)
        registry.decodedRecoveryKey(lease, 2, fresh, 20, 20, true)
        assertSame(lease, registry.videoProofWritten(registry.presented(lease, 2, fresh, 20).single().message()))
        assertFalse(registry.recoveryStarted(lease, 1, old))
        now = 10_000
        assertFalse(registry.expiredVideo(now))
        assertTrue(registry.current(lease, 2, fresh))
    }

    @Test fun unconfirmedInitialVideoCompletionExpiresButWrittenActiveVideoDoesNot() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(1), clock = { now })
        val lease = configured(registry, 1, 1, 1)
        val worker = Any()
        ready(registry, lease, 1, worker)
        registry.decodedRecoveryKey(lease, 1, worker, 10, 10, true)
        now = 9_999
        val complete = registry.presented(lease, 1, worker, 10).single().message()
        now = 10_000
        assertNull(registry.videoProofWritten(complete))
        assertSame(lease, registry.expire(now).single().lease)

        val fresh = configured(registry, 1, 2, 1)
        val freshWorker = Any()
        ready(registry, fresh, 1, freshWorker)
        registry.decodedRecoveryKey(fresh, 1, freshWorker, 20, 20, true)
        assertSame(fresh, registry.videoProofWritten(
            registry.presented(fresh, 1, freshWorker, 20).single().message()))
        now = 20_000
        assertTrue(registry.expire(now).isEmpty())
        assertTrue(registry.current(fresh, 1, freshWorker))
    }

    @Test fun initialRawCompletionWrittenAtReadyDeadlineExpiresOnlyAudio() {
        assertInitialRawCompletionExpiresOnlyAudio(10_000)
    }

    @Test fun initialRawCompletionWrittenAfterReadyDeadlineExpiresOnlyAudio() {
        assertInitialRawCompletionExpiresOnlyAudio(10_100)
    }

    private fun assertInitialRawCompletionExpiresOnlyAudio(writtenAt: Long) {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(1, 2), clock = { now })
        val video = configured(registry, 1, 1, 1)
        val videoWorker = Any()
        ready(registry, video, 1, videoWorker)
        registry.decodedRecoveryKey(video, 1, videoWorker, 10, 10, true)
        assertSame(video, registry.videoProofWritten(
            registry.presented(video, 1, videoWorker, 10).single().message()))
        val audio = registry.claim(hello(2, 1)).lease
        assertTrue(registry.acknowledged(audio))
        assertTrue(registry.configure(audio, config(2, 1, 1, "raw")))
        val audioWorker = Any()
        ready(registry, audio, 1, audioWorker)
        now = 9_900
        val complete = registry.audiblySubmitted(audio, 1, audioWorker, 20).single().message()
        assertTrue(registry.expire(now).isEmpty())
        now = writtenAt
        assertNull(registry.audioProofWritten(complete))
        val retired = registry.expire(now).single()
        assertSame(audio, retired.lease)
        assertSame(audioWorker, retired.worker)
        assertFalse(registry.current(audio, 1, audioWorker))
        assertNull(registry.audioProofWritten(complete))
        assertTrue(registry.audiblySubmitted(audio, 1, audioWorker, 20).isEmpty())
        assertTrue(registry.accepts(video, frame(1, 1), videoWorker))
        assertTrue(registry.expire(20_000).isEmpty())
    }

    @Test fun initialRawCompletionWrittenBeforeReadyDeadlineRemainsActive() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(2), clock = { now })
        val audio = registry.claim(hello(2, 1)).lease
        assertTrue(registry.acknowledged(audio))
        assertTrue(registry.configure(audio, config(2, 1, 1, "raw")))
        val worker = Any()
        ready(registry, audio, 1, worker)
        now = 9_900
        val complete = registry.audiblySubmitted(audio, 1, worker, 20).single().message()
        now = 9_999
        assertSame(audio, registry.audioProofWritten(complete))
        now = 10_100
        assertTrue(registry.expire(now).isEmpty())
        assertTrue(registry.current(audio, 1, worker))
    }

    @Test fun advancingUnwrittenVideoCompletionRetainsDeadlineAndFencesOldProof() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(1), clock = { now })
        val lease = configured(registry, 1, 1, 1)
        val firstWorker = Any()
        ready(registry, lease, 1, firstWorker)
        registry.decodedRecoveryKey(lease, 1, firstWorker, 10, 10, true)
        val firstComplete = registry.presented(lease, 1, firstWorker, 10).single().message()
        assertTrue(registry.accepts(lease, frame(1, 1), firstWorker))

        now = 9_000
        val change = checkNotNull(registry.configureGeneration(lease, config(1, 1, 2)))
        assertSame(firstWorker, checkNotNull(change.replaced).worker)
        val secondWorker = Any()
        ready(registry, lease, 2, secondWorker)
        assertFalse(registry.accepts(lease, frame(1, 1), firstWorker))
        assertTrue(registry.accepts(lease, frame(1, 2), secondWorker))
        assertNull(registry.videoProofWritten(firstComplete))
        registry.decodedRecoveryKey(lease, 2, secondWorker, 20, 20, true)
        val secondComplete = registry.presented(lease, 2, secondWorker, 20).single().message()
        now = 10_000
        assertNull(registry.videoProofWritten(secondComplete))
        assertSame(secondWorker, registry.expire(now).single().worker)
    }

    private fun assertProofStatus(proof: ReceiverV4Lanes.Proof, track: Int, ptsUs: Long, state: String) {
        val message = ReceiverV4Lanes.ProofReceipt(session, track, 1, 1, proof, ptsUs).message()
        val output = ByteArrayOutputStream()
        WireV4.write(output, message)
        val input = ByteArrayInputStream(output.toByteArray())
        val received = WireV4.read(input)
        assertEquals(-1, input.read())
        assertEquals(Type.STATUS, received.type)
        assertEquals(session, received.session)
        assertEquals(0, received.track)
        assertEquals(0L, received.generation)
        assertEquals(-1L, received.ptsUs)
        assertEquals(0, received.flags)
        assertArrayEquals(message.payload, received.payload)
        val json = received.json()
        val ptsField = if (track == 1) "keyPtsUs" else "audioPtsUs"
        assertEquals(state, json.getString("state"))
        assertEquals(track, json.get("track"))
        assertEquals(1, json.get("generation"))
        assertEquals(1, json.get("incarnation"))
        assertEquals(ptsUs.toString(), json.get(ptsField))
        println("RECOVERY_PROOF_PAYLOAD ${proof.name} $track ${String(message.payload, Charsets.UTF_8)}")
        val description = json.opt("message")
        assertTrue("Recovery STATUS.message must be a string", description is String)
        assertTrue("Recovery STATUS.message must be descriptive and bounded",
            (description as String).isNotBlank() && description.length <= 2048)
        assertEquals(setOf("state", "message", "track", "generation", "incarnation", ptsField),
            json.keys().asSequence().toSet())
    }

    @Test fun replacementFencesSameSourceCallbacksWithoutWaitingForOldWorkerOrSibling() {
        val registry = ReceiverV4Lanes(session, token, setOf(1, 2))
        val old = configured(registry, 1, 1, 7)
        val oldWorker = Any()
        ready(registry, old, 7, oldWorker)
        val audio = configured(registry, 2, 1, 3)
        val audioWorker = Any()
        ready(registry, audio, 3, audioWorker)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val claim = registry.claim(hello(1, 2))
        assertSame(old, claim.replaced?.lease)
        assertSame(oldWorker, claim.replaced?.worker)
        val retiring = CompletableFuture.runAsync {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
        }

        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertFalse(registry.current(old, 7, oldWorker))
            assertFalse(registry.accepts(old, frame(1, 7), oldWorker))
            assertFalse(registry.configure(old, config(1, 1, 7)))
            assertNull(registry.ready(old, 7, oldWorker))
            assertTrue(registry.decodedRecoveryKey(old, 7, oldWorker, 10, 10, true).isEmpty())
            assertNull(registry.disable(old))
            assertTrue(registry.accepts(audio, frame(2, 3), audioWorker))
            val submitted = registry.audiblySubmitted(audio, 3, audioWorker, 10).single()
            assertSame(audio, registry.audioProofWritten(submitted.message()))
            assertEquals(1, submitted.incarnation)
            assertEquals(ReceiverV4Lanes.Proof.COMPLETE, submitted.proof)
            assertTrue(registry.acknowledged(claim.lease))
            assertTrue(registry.configure(claim.lease, config(1, 2, 7)))
            val replacement = Any()
            ready(registry, claim.lease, 7, replacement)
            assertTrue(registry.accepts(claim.lease, frame(1, 7), replacement))
            assertFalse(registry.current(claim.lease, 7, oldWorker))
            val key = registry.decodedRecoveryKey(claim.lease, 7, replacement, 10, 10, true).single()
            assertEquals(2, key.incarnation)
            assertEquals(7L, key.sourceGeneration)
            assertTrue(registry.decodedRecoveryKey(claim.lease, 7, replacement, 10, 10, true).isEmpty())
            assertEquals(ReceiverV4Lanes.Proof.COMPLETE,
                registry.presented(claim.lease, 7, replacement, 10).single().proof)
        } finally { release.countDown(); retiring.get(2, TimeUnit.SECONDS) }
    }

    @Test fun sameLaneVideoAdvanceFencesOldReadinessAndProofsWithoutTouchingAudio() {
        val registry = ReceiverV4Lanes(session, token, setOf(1, 2))
        val video = configured(registry, 1, 1, 1)
        val old = Any()
        assertTrue(registry.install(video, 1, old))
        val oldReady = checkNotNull(registry.ready(video, 1, old))
        val audio = configured(registry, 2, 1, 1)
        val audible = Any()
        ready(registry, audio, 1, audible)
        assertTrue(registry.configure(video, config(1, 1, 2)))
        assertFalse(registry.current(video, 1, old))
        assertFalse(registry.readyWritten(oldReady))
        assertNull(registry.ready(video, 1, old))
        assertFalse(registry.install(video, 1, old))
        assertTrue(registry.decodedRecoveryKey(video, 1, old, 10, 10, true).isEmpty())
        assertTrue(registry.presented(video, 1, old, 10).isEmpty())
        assertTrue(registry.accepts(audio, frame(2, 1), audible))
        val replacement = Any()
        assertTrue(registry.install(video, 2, replacement))
        val freshReady = checkNotNull(registry.ready(video, 2, replacement))
        assertTrue(registry.readyWritten(freshReady))
        assertTrue(registry.accepts(video, frame(1, 2), replacement))
        assertFalse(registry.accepts(video, frame(1, 1), old))
        assertFalse(registry.accepts(video, frame(1, 3), replacement))
        assertEquals(ReceiverV4Lanes.Proof.KEY,
            registry.decodedRecoveryKey(video, 2, replacement, 20, 20, true).single().proof)
        assertEquals(ReceiverV4Lanes.Proof.COMPLETE,
            registry.presented(video, 2, replacement, 20).single().proof)
        assertTrue(registry.configure(video, config(1, 1, 3)))
        assertTrue(registry.current(audio, 1, audible))
        assertEquals(video, registry.stop().first().lease)
        assertFalse(registry.install(video, 3, Any()))
    }

    @Test fun sameLaneAdvanceRejectsDuplicatesInflightAndMismatchesAndKeepsUnresolvedDeadline() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(1, 2), clock = { now })
        val video = configured(registry, 1, 1, 1)
        assertThrows(ProtocolException::class.java) { registry.configure(video, config(1, 1, 2)) }
        val old = Any()
        ready(registry, video, 1, old)
        assertThrows(ProtocolException::class.java) { registry.configure(video, config(1, 1, 1)) }
        assertThrows(ProtocolException::class.java) { registry.configure(video, config(1, 2, 2)) }
        assertThrows(ProtocolException::class.java) { registry.configure(video, config(1, 3, 2)) }
        now = 9000
        assertTrue(registry.configure(video, config(1, 1, 2)))
        assertThrows(ProtocolException::class.java) { registry.configure(video, config(1, 1, 1)) }
        assertThrows(ProtocolException::class.java) { registry.configure(video, config(1, 1, 2)) }
        assertThrows(ProtocolException::class.java) { registry.configure(video, config(1, 1, 3)) }
        val replacement = Any()
        ready(registry, video, 2, replacement)
        now = 10_000
        assertEquals(video, registry.expire(now).single().lease)
        val replay = registry.claim(hello(1, 2)).lease
        assertTrue(registry.acknowledged(replay))
        assertThrows(ProtocolException::class.java) { registry.configure(replay, config(1, 2, 1)) }
        assertThrows(ProtocolException::class.java) { registry.configure(replay, config(1, 2, 2, "av1")) }
        assertTrue(registry.configure(replay, config(1, 2, 2)))
        val audio = configured(registry, 2, 1, 1)
        ready(registry, audio, 1, Any())
        assertThrows(ProtocolException::class.java) { registry.configure(audio, config(2, 1, 2)) }
    }

    @Test fun rejectedClaimsDoNotPoisonOwnershipAndConfigurationReplayIsImmutable() {
        val registry = ReceiverV4Lanes(session, token, setOf(1))
        val first = configured(registry, 1, 1, 7)
        assertThrows(ProtocolException::class.java) { registry.claim(hello(2, 1)) }
        assertThrows(ProtocolException::class.java) { registry.claim(hello(1, 2, "b".repeat(64))) }
        assertThrows(ProtocolException::class.java) { registry.claim(hello(1, 2, owner = session + 1)) }
        assertThrows(ProtocolException::class.java) { registry.claim(hello(1, 1)) }
        assertTrue(registry.current(first, 7))
        val second = registry.claim(hello(1, 2)).lease
        assertTrue(registry.acknowledged(second))
        assertThrows(ProtocolException::class.java) { registry.configure(second, config(1, 2, 6)) }
        assertThrows(ProtocolException::class.java) { registry.configure(second, config(1, 2, 7, "av1")) }
        val replay = config(1, 2, 7).let {
            it.copy(payload = it.json().put("recoveryPtsUs", "10").toString().toByteArray())
        }
        assertTrue(registry.configure(second, replay))
        replay.payload.fill(0)
        val snapshot = checkNotNull(registry.configuration(second))
        assertEquals("h264", snapshot.json().getString("codec"))
        snapshot.payload.fill(0)
        assertEquals("h264", checkNotNull(registry.configuration(second)).json().getString("codec"))
        assertThrows(ProtocolException::class.java) { registry.configure(second, config(1, 2, 8)) }
        assertNotNull(registry.disable(second))
        assertThrows(ProtocolException::class.java) { registry.claim(hello(1, 3)) }
    }

    @Test fun presentationAndProtectedDecodingAreDistinctAndDeadlinesRetireOnlyAffectedAttempt() {
        var now = 0L
        val registry = ReceiverV4Lanes(session, token, setOf(1, 2), clock = { now })
        val video = configured(registry, 1, 1, 7)
        val worker = Any()
        ready(registry, video, 7, worker)
        val audio = configured(registry, 2, 1, 1)
        val audible = Any()
        ready(registry, audio, 1, audible)
        val audioProof = registry.audiblySubmitted(audio, 1, audible, 0).single()
        assertEquals(ReceiverV4Lanes.Proof.COMPLETE, audioProof.proof)
        assertSame(audio, registry.audioProofWritten(audioProof.message()))
        assertTrue(registry.presented(video, 7, worker, 10).isEmpty())
        assertTrue(registry.decodedRecoveryKey(video, 7, worker, 10, 10, false).isEmpty())
        now = 10_000
        assertEquals(video, registry.expire(now).single().lease)
        assertTrue(registry.current(audio, 1, audible))
        val replay = configured(registry, 1, 2, 7)
        val replayWorker = Any()
        ready(registry, replay, 7, replayWorker)
        assertEquals(ReceiverV4Lanes.Proof.KEY,
            registry.decodedRecoveryKey(replay, 7, replayWorker, 10, 10, true).single().proof)
        now = 20_000
        assertEquals(replay, registry.expire(now).single().lease)
        val max = registry.claim(hello(1, Int.MAX_VALUE)).lease
        assertTrue(registry.exhausted(1))
        assertNotNull(registry.retire(max))
        assertThrows(ProtocolException::class.java) { registry.claim(hello(1, 3)) }
        assertEquals(audio, registry.stop().single().lease)
        assertFalse(registry.current(audio, 1, audible))
    }

    @Test fun stopFencesConstructionAndAllLateProofsWithoutWaitingForFactory() {
        val registry = ReceiverV4Lanes(session, token, setOf(1, 2))
        val lease = configured(registry, 1, 1, 7)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val creating = CompletableFuture.supplyAsync {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
            val worker = Any()
            registry.install(lease, 7, worker)
        }
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertEquals(lease, registry.stop().single().lease)
            assertNull(registry.acknowledgement(lease))
            assertTrue(registry.presented(lease, 7, Any(), 10).isEmpty())
            assertThrows(ProtocolException::class.java) { registry.claim(hello(2, 1)) }
            release.countDown()
            assertFalse(creating.get(1, TimeUnit.SECONDS))
        } finally { release.countDown(); creating.get(2, TimeUnit.SECONDS) }
    }

    @Test(timeout = 15_000) fun senderAndReceiverWireInteroperateAcrossSameSourceIncarnationReplay() {
        val registry = ReceiverV4Lanes(session, token, setOf(1))
        val readies = Array(2) { CompletableFuture<Message>() }
        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 3000
            val peer = CompletableFuture.runAsync {
                repeat(2) { index ->
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val lease = registry.claim(WireV4.read(socket.inputStream)).lease
                        WireV4.write(socket.outputStream, checkNotNull(registry.acknowledgement(lease)))
                        assertTrue(registry.acknowledged(lease))
                        assertTrue(registry.configure(lease, WireV4.read(socket.inputStream)))
                        val worker = Any()
                        assertTrue(registry.install(lease, 7, worker))
                        readies[index].complete(checkNotNull(registry.ready(lease, 7, worker)))
                        assertTrue(registry.accepts(lease, WireV4.read(socket.inputStream), worker))
                        assertEquals(index + 1,
                            registry.decodedRecoveryKey(lease, 7, worker, 10, 10, true).single().incarnation)
                        assertEquals(ReceiverV4Lanes.Proof.COMPLETE,
                            registry.presented(lease, 7, worker, 10).single().proof)
                        assertEquals(-1, socket.inputStream.read())
                        registry.retire(lease)
                    }
                }
            }
            try {
                SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), session, 1, token).use { sender ->
                    repeat(2) { index ->
                        val identity = sender.attach()
                        sender.configure(7, JSONObject().put("codec", "h264").put("csd", JSONArray()))
                        val ready = readies[index].get(2, TimeUnit.SECONDS)
                        assertTrue(sender.ready(SenderWire.Message(SenderWire.STREAM_READY, 0,
                            ready.session, ready.track, ready.generation.toInt(), ready.ptsUs, ready.payload)))
                        val receipt = sender.send(identity.incarnation, SenderWire.Message(
                            SenderWire.VIDEO_FRAME, 1, session, 1, 7, 10, byteArrayOf(1, 2)))
                        assertEquals(identity.incarnation, receipt.incarnation)
                        assertEquals(7, receipt.sourceGeneration)
                        assertTrue(sender.retire(identity.incarnation))
                    }
                }
                peer.get(3, TimeUnit.SECONDS)
            } finally { registry.stop() }
        }
    }
}
