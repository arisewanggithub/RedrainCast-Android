package dev.screencopy.sender

import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.AudioPacketTiming
import org.screencopy.receiver.protocol.StreamRecoveryProtocol
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import dev.redrain.cast.diagnostics.*

class StreamRecoverySenderTest {
    @Test(timeout = 10_000) fun receiverRecoveryCauseIsParsedAndLoggedForV4() {
        val details = org.screencopy.receiver.protocol.StreamRecoveryProtocol.RecoveryDetails(
            queuedPackets = 8, queuedBytes = 4096, attemptedPackets = 9,
            attemptedBytes = 5000, retainedDecodedBytes = 1024, maxPackets = 8,
            maxBytes = 8192)
        val request = org.screencopy.receiver.protocol.StreamRecoveryProtocol.request(
            2, 1, org.screencopy.receiver.protocol.StreamRecoveryProtocol.RecoveryCause
                .RETAINED_RESERVATION_BYTES, details)
        val parsed = org.screencopy.receiver.protocol.StreamRecoveryProtocol.requestCause(request)

        val testNow = AtomicLong(1_000_000_000)
        val lines = CopyOnWriteArrayList<String>()
        val logged = CountDownLatch(1)
        val v4Budget = MediaBudget(true, testNow::get, 1)
        val v4 = StreamRecoverySenderV4(73, v4Budget, testNow::get, withVideo = false,
            retireLane = { _, _, _ -> }, diagnostic = {
                lines.add(it)
                logged.countDown()
            })
        v4.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
        v4.attached(2, 1)
        assertTrue(v4.request(2, 1, 1, parsed))
        assertTrue(logged.await(2, TimeUnit.SECONDS))
        assertTrue(lines.single().startsWith(
            "event=STREAM_RECOVERY_BEGIN track=2 reason=retained_reservation_bytes generation=1 incarnation=1"))
        assertTrue(lines.single().contains("attempted_bytes=5000"))
        assertTrue(lines.single().contains("retained_decoded_bytes=1024"))
        v4.attached(2, 2)
        val replacement = checkNotNull(v4Budget.takeV4(2, 2))
        assertFalse(replacement.json().has("recoveryOrigin"))
        assertFalse(replacement.json().has("recoveryCauseName"))
    }

    @Test(timeout = 10_000) fun olderReceiverRequestWithoutCauseRemainsCompatible() {
        val legacy = StreamRecoveryProtocol.requestCause(JSONObject().put("state", StreamRecoveryProtocol.REQUEST))
        assertEquals("receiver", legacy.reason())

        val budget = MediaBudget(withVideo = false, withAudio = true)
        val retired = CopyOnWriteArrayList<String>()
        val sender = StreamRecoverySenderV4(73, budget, withVideo = false,
            retireLane = { _, _, reason -> retired.add(reason) })
        sender.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
        sender.attached(2, 1)
        assertTrue(sender.request(2, 1, 1, legacy))
        assertEquals(listOf("receiver:receiver"), retired)
    }

    @Test(timeout = 10_000) fun senderOriginIsLoggedLocallyWithoutChangingReplacementAudioConfig() {
        val budget = MediaBudget(withAudio = true, withVideo = false)
        val logged = CountDownLatch(1)
        val lines = CopyOnWriteArrayList<String>()
        val sender = StreamRecoverySenderV4(73, budget, withVideo = false,
            retireLane = { _, _, _ -> }, diagnostic = { lines.add(it); logged.countDown() })
        sender.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
        sender.attached(2, 1)
        val first = checkNotNull(budget.takeV4(2, 1))
        assertTrue(sender.retired(2, 1))
        sender.attached(2, 2)
        val replacement = checkNotNull(budget.takeV4(2, 2))
        assertTrue(logged.await(2, TimeUnit.SECONDS))
        assertTrue(lines.single().startsWith(
            "event=STREAM_RECOVERY_BEGIN track=2 reason=transport generation=1 incarnation=1 session=73"))
        assertFalse(replacement.json().has("recoveryOrigin"))
        assertFalse(replacement.json().has("recoveryCauseName"))
        assertEquals(first.json().apply { remove("incarnation") }.toString(),
            replacement.json().apply { remove("incarnation") }.toString())
    }

    @Test fun v4ReplacementConfigRetainsLegacySourceIdentityAfterRetirement() {
        for (track in listOf(1, 2)) {
            val budget = MediaBudget(withVideo = track == 1, withAudio = track == 2)
            val sender = StreamRecoverySenderV4(73, budget, withVideo = track == 1, withAudio = track == 2,
                retireLane = { _, _, _ -> })
            val config = if (track == 1) Wire.obj("codec" to "h264") else
                Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2)
            sender.config(track, 1, config)
            sender.attached(track, 1)
            val original = checkNotNull(budget.takeV4(track, 1))
            assertTrue(sender.retired(track, 1))
            sender.attached(track, 2)
            val replacement = checkNotNull(budget.takeV4(track, 2))
            assertEquals(original.generation, replacement.generation)
            assertEquals(2, replacement.json().getInt("incarnation"))
            fun legacySource(message: Wire.Message): String {
                val json = message.json()
                json.remove("incarnation")
                json.remove("recoveryPtsUs")
                json.remove("audioRecovery")
                return json.toString()
            }
            assertEquals(legacySource(original), legacySource(replacement))
        }
    }

    @Test(timeout = 10000) fun v4BufferedAudioCommitDoesNotBlockControlDrainOnStreamingCheck() {
        val budget = MediaBudget(withAudio = true, withVideo = false)
        val lockHeld = CountDownLatch(1)
        val writerChecking = CountDownLatch(1)
        val armed = java.util.concurrent.atomic.AtomicBoolean()
        val sender = StreamRecoverySenderV4(73, budget, now = {
            if (armed.compareAndSet(true, false)) {
                lockHeld.countDown()
                check(writerChecking.await(3, TimeUnit.SECONDS))
            }
            1_000_000_000L
        }, withVideo = false, retireLane = { _, _, _ -> fail("Healthy audio was retired") })
        sender.config(2, 1, CodecConfig.audio("aac", byteArrayOf(0x11, 0x90.toByte())))
        sender.attached(2, 1)
        val config = checkNotNull(budget.takeV4(2, 1))
        assertTrue(budget.endWriteV4(2, 1, config))
        repeat(8) { index ->
            sender.packet(Wire.Message(Wire.AUDIO_PACKET, 0, 73, 2, 1,
                1_000_000L + index * 21_334L, byteArrayOf(1, 2), encoderStart = index == 0))
        }
        repeat(64) { budget.offer(Wire.control(Wire.PING, 73, Wire.obj("nonce" to it))) }
        val first = checkNotNull(budget.pollLane(0, 0))
        assertEquals(0, first.json().getInt("nonce"))
        budget.offer(Wire.control(Wire.PING, 73, Wire.obj("nonce" to 64)))
        val executor = Executors.newFixedThreadPool(2)
        try {
            armed.set(true)
            val ready = executor.submit<Boolean> { sender.ready(2, 1, 1, "b".repeat(32)) }
            assertTrue(lockHeld.await(3, TimeUnit.SECONDS))
            val writer = executor.submit<Wire.Message> {
                writerChecking.countDown()
                assertFalse(sender.isActive(2))
                for (nonce in 1..64) {
                    val message = checkNotNull(budget.pollLane(0, 1000))
                    assertEquals(Wire.PING, message.type)
                    assertEquals(nonce, message.json().getInt("nonce"))
                }
                checkNotNull(budget.pollLane(0, 1000))
            }
            assertTrue("COMMIT admission must progress while startup checks streaming", ready.get(3, TimeUnit.SECONDS))
            val commit = writer.get(3, TimeUnit.SECONDS)
            assertEquals(Wire.AUDIO_RECOVERY_COMMIT, commit.type)
            assertEquals(1, commit.json().getInt("incarnation"))
            assertEquals("b".repeat(32), commit.json().getString("readyNonce"))
            assertTrue(sender.audioCommitCurrent(commit))
            assertNull("Media stays held until the ordered COMMIT write settles", budget.takeV4(2, 1))
            budget.beginWrite(commit)
            org.screencopy.receiver.protocol.WireV4.write(java.io.ByteArrayOutputStream(),
                org.screencopy.receiver.protocol.Message(org.screencopy.receiver.protocol.Type.AUDIO_RECOVERY_COMMIT,
                    73, 2, 1, -1, 0, commit.payload))
            assertTrue(sender.audioCommitWritten(commit))
            budget.endWrite(commit)
            val packet = checkNotNull(budget.takeV4(2, 1))
            assertEquals(commit.json().getString("recoveryPtsUs").toLong(), packet.pts)
            sender.retired(2, 1)
            assertFalse(sender.audioCommitCurrent(commit))
            assertFalse(sender.isActive(2))
        } finally {
            writerChecking.countDown()
            executor.shutdownNow()
            check(executor.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    @Test fun v4EachRecoveryPhaseHasItsOwnDeadline() {
        val now = AtomicLong(1_000_000_000)
        val budget = MediaBudget(true, now::get, 1)
        val retired = CopyOnWriteArrayList<Triple<Int, Int, String>>()
        val sender = StreamRecoverySenderV4(73, budget, now::get, retireLane = { track, incarnation, reason ->
            retired.add(Triple(track, incarnation, reason))
        })
        sender.attached(1, 1)
        now.addAndGet(9_000_000_000)
        sender.config(1, 1, Wire.obj("codec" to "h264"))
        val config = checkNotNull(budget.takeV4(1, 1))
        assertTrue(budget.endWriteV4(1, 1, config))
        now.addAndGet(9_000_000_000)
        assertTrue(sender.ready(1, 1, 1))
        now.addAndGet(9_000_000_000)
        sender.packet(video(now.get() / 1000, true))
        now.addAndGet(9_000_000_000)
        assertFalse(sender.checkDeadline(1))
        now.addAndGet(1_000_000_000)
        assertTrue(sender.checkDeadline(1))
        assertEquals(listOf(Triple(1, 1, "deadline")), retired)
    }

    @Test fun v4InitialRawAudioProofDoesNotStartBeforeSenderCutoff() {
        val now = AtomicLong(1_000_000_000)
        val budget = MediaBudget(true, now::get, 1)
        val sender = StreamRecoverySenderV4(73, budget, now::get, retireLane = { _, _, _ -> })
        sender.attached(2, 1)
        sender.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
        val config = checkNotNull(budget.takeV4(2, 1))
        assertTrue(budget.endWriteV4(2, 1, config))
        sender.packet(audio(990_000))
        assertTrue(sender.ready(2, 1, 1))
        assertNull("an overlapping old packet cannot itself prove the cutoff", budget.takeV4(2, 1))
        sender.packet(audio(1_010_000))
        val fresh = checkNotNull(budget.takeV4(2, 1))
        assertEquals(1_010_000, fresh.pts)
        assertTrue(budget.beginWriteV4(2, 1, fresh))
        assertTrue(sender.written(2, 1, fresh))
        assertTrue(budget.endWriteV4(2, 1, fresh))
        assertTrue(sender.completed(2, 1, 1, fresh.pts))
        assertTrue(sender.isActive(2))
    }

    @Test fun v4IndependentLanesReplayConfigurationAndFenceOldProofs() {
        val now = AtomicLong(1_000_000_000)
        val budget = MediaBudget(true, now::get, 1)
        val retired = CopyOnWriteArrayList<Triple<Int, Int, String>>()
        val sender = StreamRecoverySenderV4(73, budget, now::get, retireLane = { track, incarnation, reason ->
            retired.add(Triple(track, incarnation, reason))
        })
        sender.config(1, 1, Wire.obj("codec" to "h264"))
        sender.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
        fun attach(track: Int, incarnation: Int) {
            sender.attached(track, incarnation)
            val config = checkNotNull(budget.takeV4(track, incarnation))
            assertEquals(1, config.generation)
            assertEquals(incarnation, config.json().getInt("incarnation"))
            assertTrue(budget.beginWriteV4(track, incarnation, config))
            assertTrue(budget.endWriteV4(track, incarnation, config))
            assertTrue(sender.ready(track, incarnation, 1))
        }
        fun finish(track: Int, incarnation: Int): Wire.Message {
            val message = checkNotNull(budget.takeV4(track, incarnation))
            assertTrue(budget.beginWriteV4(track, incarnation, message))
            assertTrue(sender.written(track, incarnation, message))
            assertTrue(budget.endWriteV4(track, incarnation, message))
            return message
        }
        attach(1, 1)
        assertTrue(sender.needsKeyFrame(1))
        sender.packet(video(1_000_000, true))
        finish(1, 1)
        assertTrue(sender.keyProved(1, 1, 1_000_000))
        assertTrue(sender.completed(1, 1, 1, 1_000_000))
        assertTrue(sender.isActive(1))
        attach(2, 1)
        sender.packet(audio(1_000_000))
        finish(2, 1)
        assertFalse(sender.isActive(2))
        assertTrue(sender.completed(2, 1, 1, 1_000_000))
        assertTrue(sender.isActive(2))

        assertTrue(sender.retired(1, 1))
        attach(1, 2)
        assertFalse(sender.ready(1, 1, 1))
        assertFalse(sender.keyProved(1, 1, 1_000_000))
        assertFalse(sender.completed(1, 1, 1, 1_000_000))
        assertFalse(sender.request(1, 1, 1))
        sender.packet(audio(1_020_000))
        finish(2, 1)
        sender.packet(video(1_020_000, true))
        finish(1, 2)
        assertThrows(IOException::class.java) { sender.completed(1, 2, 1, 1_020_000) }
        assertFalse("a prior incarnation's KEY cannot authorize this incarnation", sender.isActive(1))
        assertTrue(sender.keyProved(2, 1, 1_020_000))
        assertTrue(sender.completed(1, 2, 1, 1_020_000))
        assertTrue(sender.isActive(1))
        assertTrue(sender.isActive(2))
        assertTrue(retired.isEmpty())
    }

    @Test fun v4AttemptDeadlinesRetireOnlyTheLaneAndRestartOnEveryAttempt() {
        val now = AtomicLong(1_000_000_000)
        val budget = MediaBudget(true, now::get, 1)
        val retired = CopyOnWriteArrayList<Triple<Int, Int, String>>()
        val sender = StreamRecoverySenderV4(73, budget, now::get, retireLane = { track, incarnation, reason ->
            retired.add(Triple(track, incarnation, reason))
        })
        sender.config(1, 1, Wire.obj("codec" to "h264"))
        sender.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
        sender.attached(1, 1)
        sender.attached(2, 1)
        val audioConfig = checkNotNull(budget.takeV4(2, 1))
        assertTrue(budget.endWriteV4(2, 1, audioConfig))
        assertTrue(sender.ready(2, 1, 1))
        sender.packet(audio(1_000_000))
        val packet = checkNotNull(budget.takeV4(2, 1))
        assertTrue(budget.beginWriteV4(2, 1, packet))
        assertTrue(sender.written(2, 1, packet))
        assertTrue(budget.endWriteV4(2, 1, packet))
        assertTrue(sender.completed(2, 1, 1, 1_000_000))
        now.addAndGet(11_000_000_000)
        assertTrue(sender.checkDeadline(1))
        assertTrue(sender.isActive(2))
        sender.attached(1, 2)
        now.addAndGet(11_000_000_000)
        assertTrue(sender.checkDeadline(1))
        assertEquals(listOf(Triple(1, 1, "deadline"), Triple(1, 2, "deadline")), retired)
        assertTrue(sender.isActive(2))
    }

    @Test fun v4AudioProofCanRaceWriteCompletionButCannotCrossIncarnations() {
        val now = AtomicLong(1_000_000_000)
        val budget = MediaBudget(true, now::get, 1)
        val sender = StreamRecoverySenderV4(73, budget, now::get, retireLane = { _, _, _ -> })
        sender.attached(2, 1)
        sender.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
        fun ready(incarnation: Int) {
            val config = checkNotNull(budget.takeV4(2, incarnation))
            assertTrue(budget.endWriteV4(2, incarnation, config))
            assertTrue(sender.ready(2, incarnation, 1))
        }
        fun submit(incarnation: Int, pts: Long) {
            sender.packet(audio(pts))
            val packet = checkNotNull(budget.takeV4(2, incarnation))
            assertTrue(budget.beginWriteV4(2, incarnation, packet))
            assertTrue(sender.completed(2, incarnation, 1, pts))
            assertFalse(sender.isActive(2))
            assertTrue(sender.written(2, incarnation, packet))
            assertTrue(sender.isActive(2))
            assertTrue(budget.endWriteV4(2, incarnation, packet))
        }
        ready(1)
        submit(1, 1_000_000)
        assertTrue(sender.retired(2, 1))
        sender.attached(2, 2)
        ready(2)
        assertFalse(sender.completed(2, 1, 1, 1_000_000))
        submit(2, 1_020_000)
    }

    @Test fun v4NewSourceConfigurationRetiresLaneAndUsesNewGeneration() {
        val now = AtomicLong(1_000_000_000)
        val budget = MediaBudget(true, now::get, 1)
        val retired = CopyOnWriteArrayList<Triple<Int, Int, String>>()
        val sender = StreamRecoverySenderV4(73, budget, now::get, retireLane = { track, incarnation, reason ->
            retired.add(Triple(track, incarnation, reason))
        })
        sender.attached(1, 1)
        sender.config(1, 1, Wire.obj("codec" to "h264"))
        assertEquals(1, checkNotNull(budget.takeV4(1, 1)).generation)
        sender.config(1, 2, Wire.obj("codec" to "h264"))
        assertEquals(listOf(Triple(1, 1, "source-configuration")), retired)
        assertEquals(2, sender.sourceGeneration(1))
        assertNull(budget.takeV4(1, 1))
        assertFalse(sender.ready(1, 1, 1))
        sender.attached(1, 2)
        val replay = checkNotNull(budget.takeV4(1, 2))
        assertEquals(2, replay.generation)
        assertEquals(2, replay.json().getInt("incarnation"))
        assertThrows(IOException::class.java) { sender.packet(video(1_000_000, true)) }
    }

    @Test fun v4CompletionHonorsAttemptDeadlineBeforeWatchdogRuns() {
        for (elapsed in listOf(9_999_999_999L, 10_000_000_000L, 10_000_000_001L)) {
            val now = AtomicLong(1_000_000_000)
            val budget = MediaBudget(true, now::get, 1)
            val retired = CopyOnWriteArrayList<Triple<Int, Int, String>>()
            val sender = StreamRecoverySenderV4(73, budget, now::get, retireLane = { track, incarnation, reason ->
                retired.add(Triple(track, incarnation, reason))
            })
            sender.config(1, 1, Wire.obj("codec" to "h264"))
            sender.attached(1, 1)
            val config = checkNotNull(budget.takeV4(1, 1))
            assertTrue(budget.endWriteV4(1, 1, config))
            assertTrue(sender.ready(1, 1, 1))
            sender.packet(video(1_000_000, true))
            val key = checkNotNull(budget.takeV4(1, 1))
            assertTrue(budget.beginWriteV4(1, 1, key))
            assertTrue(sender.written(1, 1, key))
            assertTrue(budget.endWriteV4(1, 1, key))
            assertTrue(sender.keyProved(1, 1, 1_000_000))
            now.set(1_000_000_000 + elapsed)
            val completed = sender.completed(1, 1, 1, 1_000_000)
            assertEquals(elapsed < 10_000_000_000L, completed)
            assertEquals(completed, sender.isActive(1))
            assertEquals(if (completed) emptyList() else listOf(Triple(1, 1, "deadline")), retired)
            now.incrementAndGet()
            assertFalse(sender.checkDeadline(1))
        }
    }

    @Test fun v4PendingAudioProofCannotCompleteAfterDeadline() {
        val now = AtomicLong(1_000_000_000)
        val budget = MediaBudget(true, now::get, 1)
        val retired = CopyOnWriteArrayList<Triple<Int, Int, String>>()
        val logged = CountDownLatch(1)
        val lines = CopyOnWriteArrayList<String>()
        val sender = StreamRecoverySenderV4(73, budget, now::get, retireLane = { track, incarnation, reason ->
            retired.add(Triple(track, incarnation, reason))
        }, diagnostic = { lines.add(it); logged.countDown() })
        sender.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
        sender.attached(2, 1)
        assertTrue(budget.endWriteV4(2, 1, checkNotNull(budget.takeV4(2, 1))))
        assertTrue(sender.ready(2, 1, 1))
        sender.packet(audio(1_000_000))
        val packet = checkNotNull(budget.takeV4(2, 1))
        assertTrue(budget.beginWriteV4(2, 1, packet))
        assertTrue(sender.completed(2, 1, 1, 1_000_000))
        now.addAndGet(10_000_000_000)
        assertFalse(sender.written(2, 1, packet))
        assertFalse(sender.isActive(2))
        assertFalse(budget.endWriteV4(2, 1, packet))
        assertEquals(1, retired.size)
        assertEquals(2, retired.single().first)
        assertTrue(retired.single().third.startsWith("TIMEOUT:"))
        assertTrue(logged.await(2, TimeUnit.SECONDS))
        assertEquals(1, lines.size)
        assertTrue(lines.single().startsWith(
            "event=STREAM_RECOVERY_BEGIN track=2 reason=deadline generation=1 incarnation=1 session=73"))
    }

    @Test fun v4AudioSourceReplacementDropsOldPrerollAndFencesOldProofs() {
        val now = AtomicLong(1_000_000_000)
        val budget = MediaBudget(true, now::get, 1)
        val retired = CopyOnWriteArrayList<Triple<Int, Int, String>>()
        val sender = StreamRecoverySenderV4(73, budget, now::get, retireLane = { track, incarnation, reason ->
            retired.add(Triple(track, incarnation, reason))
        })
        fun config(csd: String) = Wire.obj("codec" to "raw", "sampleRate" to 48000,
            "channels" to 2, "csd" to csd)
        sender.config(2, 1, config("old"))
        sender.attached(2, 1)
        assertTrue(budget.endWriteV4(2, 1, checkNotNull(budget.takeV4(2, 1))))
        assertTrue(sender.ready(2, 1, 1))
        sender.packet(audio(1_000_000))
        val old = checkNotNull(budget.takeV4(2, 1))
        assertTrue(budget.beginWriteV4(2, 1, old))
        assertTrue(sender.completed(2, 1, 1, 1_000_000))
        sender.packet(audio(1_020_000))
        assertEquals(3840, budget.queuedBytes())
        sender.config(2, 2, config("new"))
        assertEquals(0, budget.queuedBytes())
        assertEquals(listOf(Triple(2, 1, "source-configuration")), retired)
        assertFalse(sender.written(2, 1, old))
        assertFalse(sender.completed(2, 1, 1, 1_000_000))
        sender.attached(2, 2)
        val freshConfig = checkNotNull(budget.takeV4(2, 2))
        assertEquals(2, freshConfig.generation)
        assertEquals("new", freshConfig.json().getString("csd"))
        assertFalse(freshConfig.json().has("recoveryPtsUs"))
        assertTrue(budget.endWriteV4(2, 2, freshConfig))
        assertTrue(sender.ready(2, 2, 2))
        val fresh = audio(1_040_000).copy(generation = 2)
        sender.packet(fresh)
        assertSame(fresh, budget.takeV4(2, 2))
        assertTrue(budget.beginWriteV4(2, 2, fresh))
        assertTrue(sender.written(2, 2, fresh))
        assertTrue(budget.endWriteV4(2, 2, fresh))
        assertTrue(sender.completed(2, 2, 2, 1_040_000))
        assertTrue(sender.isActive(2))
        assertThrows(IOException::class.java) {
            sender.config(2, 3, Wire.obj("codec" to "raw", "sampleRate" to 44100, "channels" to 2))
        }
        assertEquals(2, sender.sourceGeneration(2))
        assertTrue(sender.isActive(2))
    }

    @Test fun stalledTrackRecoveryDoesNotPreventOtherTrackStartup() {
        for (blockedTrack in 1..2) {
            val now = AtomicLong(1_000_000_000)
            val budget = MediaBudget(true, now::get, 1)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val sender = StreamRecoverySender(73, budget, now::get, diagnostic = { line ->
                if (line.startsWith("event=STREAM_RECOVERY_BEGIN track=$blockedTrack ")) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }, trackLocalStartup = true)
            fun config(track: Int) = if (track == 1) Wire.obj("codec" to "h264")
                else Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val stalled = executor.submit { sender.config(blockedTrack, 1, config(blockedTrack)) }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val other = 3 - blockedTrack
                val progressed = executor.submit<Int> {
                    sender.config(other, 1, config(other))
                    val config = checkNotNull(budget.pollLane(other, 1))
                    budget.endWrite(config)
                    budget.ready(other, 1)
                    sender.ready()
                    sender.packet(if (other == 1) video(1_000_000, true) else audio(1_000_000))
                    checkNotNull(budget.pollLane(other, 1)).track
                }
                assertEquals(other, progressed.get(2, TimeUnit.SECONDS).toInt())
                release.countDown()
                stalled.get(2, TimeUnit.SECONDS)
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test fun blockedRecoveryDiagnosticDoesNotBlockProducerOrTrackProgress() {
        val now = AtomicLong(1_000_000_000)
        val budget = MediaBudget(true, now::get, 1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sender = StreamRecoverySender(73, budget, now::get, diagnostic = { line ->
            if (line.startsWith("event=STREAM_RECOVERY_BEGIN track=1 ")) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }, trackLocalStartup = true)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val stalled = executor.submit { sender.config(1, 1, Wire.obj("codec" to "h264")) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            stalled.get(2, TimeUnit.SECONDS)
            val progress = executor.submit {
                budget.endWrite(checkNotNull(budget.pollLane(1, 1)))
                budget.ready(1, 1)
                assertTrue(sender.ready())
                sender.packet(video(1_000_000, true))
                budget.endWrite(checkNotNull(budget.pollLane(1, 1)))
                sender.keyProved(1, 1_000_000)
                sender.completed(1, 1, 1_000_000)
            }
            progress.get(2, TimeUnit.SECONDS)
            release.countDown()
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun diagnosticOverflowIsBoundedAndReportedAfterSubscriberResumes() {
        val dispatcher = RecoveryDiagnosticDispatcher(2)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(3)
        val lines = CopyOnWriteArrayList<String>()
        val callback: (String) -> Unit = {
            lines.add(it)
            if (it.startsWith("first ")) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            delivered.countDown()
        }
        try {
            assertTrue(dispatcher.publish("first", callback))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(dispatcher.publish("second", callback))
            assertTrue(dispatcher.publish("third", callback))
            assertFalse(dispatcher.publish("overflow", callback))
            assertEquals(1L, dispatcher.dropped())
            release.countDown()
            assertTrue(delivered.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("first", "second", "third"), lines.map { it.substringBefore(' ') })
            assertTrue(lines[1].contains("dispatcher_dropped_total=1"))
            assertEquals(0L, dispatcher.failed())
        } finally {
            release.countDown()
            dispatcher.shutdownForTest()
        }
    }

    @Test fun failedDiagnosticSubscriberDoesNotKillDispatcher() {
        val dispatcher = RecoveryDiagnosticDispatcher(2)
        val delivered = CountDownLatch(1)
        val line = java.util.concurrent.atomic.AtomicReference<String>()
        try {
            assertTrue(dispatcher.publish("failure") { throw AssertionError("subscriber failed") })
            assertTrue(dispatcher.publish("after") {
                line.set(it)
                delivered.countDown()
            })
            assertTrue(delivered.await(2, TimeUnit.SECONDS))
            assertEquals(1L, dispatcher.failed())
            assertTrue(line.get().contains("dispatcher_failed_total=1"))
        } finally {
            dispatcher.shutdownForTest()
        }
    }

    @Test fun recoveryLifecycleIsIndependentOfBlockedDiagnosticSubscriber() {
        val now = AtomicLong(1_000_000_000)
        val budget = MediaBudget(true, now::get, 1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val transitions = CopyOnWriteArrayList<String>()
        val sender = StreamRecoverySender(73, budget, now::get, diagnostic = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }, trackLocalStartup = true, stateChanged = { transitions.add(it) })
        try {
            sender.config(1, 1, Wire.obj("codec" to "h264"))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            budget.endWrite(checkNotNull(budget.pollLane(1, 1)))
            budget.ready(1, 1)
            assertTrue(sender.ready())
            sender.packet(video(1_000_000, true))
            budget.endWrite(checkNotNull(budget.pollLane(1, 1)))
            sender.keyProved(1, 1_000_000)
            sender.completed(1, 1, 1_000_000)
            assertEquals(2, transitions.size)
            assertTrue(transitions[0].startsWith("event=STREAM_RECOVERY_BEGIN "))
            assertTrue(transitions[1].startsWith("event=STREAM_RECOVERY_COMPLETE "))
        } finally {
            release.countDown()
        }
    }

    @Test fun blockedStreamingSubscriberDoesNotHoldEitherTrackLock() {
        activate()
        recovery.packet(audio(1_000_000)); finishWrite(2)
        assertTrue(recovery.isStreaming())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val stalled = executor.submit {
                recovery.whenStreaming {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val progress = executor.submit {
                recovery.packet(video(1_020_000)); finishWrite(1)
                recovery.packet(audio(1_020_000)); finishWrite(2)
            }
            progress.get(2, TimeUnit.SECONDS)
            release.countDown()
            stalled.get(2, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun expiredTrackDeadlineDoesNotRejectSiblingPackets() {
        for (expiredTrack in 1..2) {
            val now = AtomicLong(1_000_000_000)
            val budget = MediaBudget(true, now::get, 1)
            val sender = StreamRecoverySender(73, budget, now::get, trackLocalStartup = true)
            fun finish(track: Int) = checkNotNull(budget.pollLane(track, 1)).also {
                budget.beginWrite(it); sender.written(it); budget.endWrite(it)
            }
            sender.config(1, 1, Wire.obj("codec" to "h264"))
            sender.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
            for (track in 1..2) { finish(track); budget.ready(track, 1); sender.ready() }
            sender.packet(video(1_000_000, true)); finish(1)
            sender.keyProved(1, 1_000_000); sender.completed(1, 1, 1_000_000)
            sender.packet(audio(1_000_000)); finish(2)
            sender.request(expiredTrack, 1)
            finish(expiredTrack)
            now.set(11_000_000_000)
            val other = 3 - expiredTrack
            sender.packet(if (other == 1) video(11_000_000) else audio(11_000_000))
            assertEquals(other, finish(other).track)
            assertEquals(expiredTrack, assertThrows(RecoveryDeadlineException::class.java) {
                sender.checkDeadline()
            }.track)
        }
    }

    @Test fun stopFencesRecoveryOperationsAndStreamingPublication() {
        activate()
        recovery.packet(audio(1_000_000))
        finishWrite(2)
        assertTrue(recovery.isStreaming())
        mux.finish(Wire.control(Wire.STOP, 73, Wire.obj("reason" to "user")))
        assertFalse(recovery.isStreaming())
        var published = false
        recovery.whenStreaming { published = true }
        assertFalse(published)
        assertThrows(SessionCancelledException::class.java) { recovery.packet(video(1_020_000)) }
        assertThrows(SessionCancelledException::class.java) { recovery.request(2, 1) }
        assertThrows(SessionCancelledException::class.java) { recovery.completed(1, 1, 1_000_000) }
        assertThrows(SessionCancelledException::class.java) { recovery.ready() }
        assertThrows(SessionCancelledException::class.java) { recovery.retryKeyFrame() }
        assertThrows(SessionCancelledException::class.java) { recovery.checkDeadline() }
    }

    @Test fun stopCancelsRecoveryCallerWaitingForItsTrackLock() {
        val now = AtomicLong(1_000_000_000)
        val budget = MediaBudget(true, now::get, 1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requestStarted = CountDownLatch(1)
        val sender = StreamRecoverySender(73, budget, now = {
            if (Thread.currentThread().name == "blocked-recovery-clock") {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            now.get()
        }, trackLocalStartup = true)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val stalled = executor.submit {
                Thread.currentThread().name = "blocked-recovery-clock"
                assertThrows(SessionCancelledException::class.java) {
                    sender.config(1, 1, Wire.obj("codec" to "h264"))
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val waiting = executor.submit {
                requestStarted.countDown()
                assertThrows(SessionCancelledException::class.java) { sender.request(1, 1) }
            }
            assertTrue(requestStarted.await(2, TimeUnit.SECONDS))
            budget.finish(Wire.control(Wire.STOP, 73, Wire.obj("reason" to "user")))
            release.countDown()
            stalled.get(2, TimeUnit.SECONDS)
            waiting.get(2, TimeUnit.SECONDS)
            assertFalse(sender.isStreaming())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun trackLocalStartupForwardsEachReadyTrackBeforeTheOtherIsConfigured() {
        for (firstTrack in listOf(1, 2)) {
            val now = AtomicLong(1_000_000_000)
            val budget = MediaBudget(true, now::get, 1)
            val sender = StreamRecoverySender(73, budget, now::get, trackLocalStartup = true)
            fun finish(track: Int): Wire.Message = checkNotNull(budget.pollLane(track, 1)).also {
                budget.beginWrite(it); sender.written(it); budget.endWrite(it)
            }
            fun config(track: Int) = if (track == 1) Wire.obj("codec" to "h264")
                else Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2)
            sender.config(firstTrack, 1, config(firstTrack))
            finish(firstTrack)
            budget.ready(firstTrack, 1)
            assertEquals(firstTrack == 1, sender.ready())
            if (firstTrack == 1) {
                sender.packet(video(1_000_000, true))
                assertEquals(Wire.VIDEO_FRAME, finish(1).type)
                sender.keyProved(1, 1_000_000)
                sender.completed(1, 1, 1_000_000)
            } else {
                sender.packet(audio(1_000_000))
                assertEquals(Wire.AUDIO_PACKET, finish(2).type)
            }
            assertFalse(sender.isStreaming())
            val second = 3 - firstTrack
            sender.config(second, 1, config(second))
            finish(second)
            budget.ready(second, 1)
            assertEquals(second == 1, sender.ready())
            if (second == 1) {
                sender.packet(video(1_000_000, true))
                finish(1)
                sender.keyProved(1, 1_000_000)
                sender.completed(1, 1, 1_000_000)
            } else {
                sender.packet(audio(1_000_000))
                finish(2)
            }
            assertTrue(sender.isStreaming())
        }
    }

    @Test fun trackLocalRecoveryCanCompleteBeforeOtherTrackIsInitiallyReady() {
        val now = AtomicLong(1_000_000_000)
        val budget = MediaBudget(true, now::get, 1)
        val sender = StreamRecoverySender(73, budget, now::get, trackLocalStartup = true)
        fun finish(track: Int): Wire.Message = checkNotNull(budget.pollLane(track, 1)).also {
            budget.beginWrite(it); sender.written(it); budget.endWrite(it)
        }
        sender.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
        finish(2); budget.ready(2, 1); sender.ready()
        sender.packet(audio(1_000_000)); finish(2)
        sender.request(2, 1)
        val config = finish(2)
        assertEquals(2, config.generation)
        budget.ready(2, 2); sender.ready()
        sender.packet(audio(1_000_000))
        val recovered = finish(2)
        assertEquals(2, recovered.generation)
        sender.completed(2, 2, recovered.pts)
        assertFalse(sender.isStreaming())
        sender.config(1, 1, Wire.obj("codec" to "h264"))
        finish(1); budget.ready(1, 1)
        assertTrue(sender.ready())
        sender.packet(video(1_000_000, true)); finish(1)
        sender.keyProved(1, 1_000_000)
        sender.completed(1, 1, 1_000_000)
        assertTrue(sender.isStreaming())
    }

    @Test fun negotiatedConcurrentRecoveriesReleaseEachReadyTrackSeparately() {
        val now = AtomicLong(1_000_000_000)
        val budget = MediaBudget(true, now::get, 1)
        val sender = StreamRecoverySender(73, budget, now::get, trackLocalStartup = true)
        fun finish(track: Int): Wire.Message = checkNotNull(budget.pollLane(track, 1)).also {
            budget.beginWrite(it); sender.written(it); budget.endWrite(it)
        }
        sender.config(1, 1, Wire.obj("codec" to "h264"))
        sender.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
        for (track in 1..2) { finish(track); budget.ready(track, 1); sender.ready() }
        sender.packet(video(1_000_000, true)); finish(1)
        sender.keyProved(1, 1_000_000); sender.completed(1, 1, 1_000_000)
        sender.packet(audio(1_000_000)); finish(2)
        sender.request(1, 1); sender.request(2, 1)
        finish(1); finish(2)
        budget.ready(2, 2); sender.ready()
        sender.packet(audio(1_000_000))
        assertEquals(2, finish(2).generation)
        sender.completed(2, 2, 1_000_000)
        assertNull(budget.pollLane(1, 1))
        now.set(1_500_000_000)
        budget.ready(1, 2)
        assertTrue(sender.ready())
        sender.packet(video(1_500_000, true))
        assertEquals(2, finish(1).generation)
        sender.keyProved(2, 1_500_000); sender.completed(1, 2, 1_500_000)
        assertTrue(sender.isStreaming())
    }

    @Test fun remoteVideoDistinguishesSourceFilteringQueueAdmissionRemovalAndRecoveryDiscard() {
        val diagnostics = RemoteDiagnostics.recorder
        diagnostics.grantConsent()
        diagnostics.sessionStarted("sender", 73)
        val id = diagnostics.start("sender", 73, setOf("video.progress", "recovery"), 10000, 1000)
            .getString("captureId")
        mux.diagnosticSession = 73
        try {
            configure()
            recovery.packet(video(1_000_000))
            recovery.packet(video(1_020_000, true))
            assertEquals(1_020_000L, finishWrite(1).pts)
            recovery.packet(video(1_040_000))
            mux.discardMediaForRecovery(1)
            diagnostics.end(id)
            val all = ArrayList<org.json.JSONObject>()
            var cursor = 0L
            do {
                val page = diagnostics.fetch(id, cursor, 32)
                val records = page.getJSONArray("records")
                repeat(records.length()) { all.add(records.getJSONObject(it)) }
                cursor = page.getString("nextAfterSeq").toLong()
            } while (page.getBoolean("hasMore"))
            val progress = all.filter { it.getString("kind") == "VIDEO_PROGRESS" }
                .associate { it.getJSONObject("data").getJSONObject("metrics").let { metrics ->
                    metrics.getString("videoStage") to metrics
                } }
            assertEquals("1", progress.getValue("source_dropped").getString("count"))
            assertEquals("2", progress.getValue("queued").getString("count"))
            assertEquals("1", progress.getValue("queue_removed").getString("count"))
            assertEquals("1020000", progress.getValue("queue_removed").getString("lastPtsUs"))
            assertEquals("1", progress.getValue("queue_dropped").getJSONObject("reasons").getString("stale"))
            assertEquals("1040000", progress.getValue("queue_dropped").getString("lastPtsUs"))
        } finally {
            diagnostics.revoke()
            diagnostics.sessionEnded("sender", 73)
        }
    }
    @Test fun delayedRawReadinessReleasesFreshSuffixWithoutRestartingOrRebasingProofs() {
        activate()
        recovery.request(2, 1)
        val config = finishWrite(2)
        val cutoff = config.json().getString("recoveryPtsUs").toLong()
        repeat(50) { index ->
            now.set(1_000_000_000 + index * 20_000_000L)
            recovery.packet(audio(1_000_000 + index * 20_000L))
        }
        assertTrue(mux.firstQueuedAudioPts()!! - cutoff > 250_000)
        assertTrue(mux.queuedSpanUs(2) <= 500_000)
        mux.ready(2, 2)
        recovery.ready()
        val first = finishWrite(2)
        assertEquals(Wire.AUDIO_PACKET, first.type)
        assertEquals(2, first.generation)
        assertEquals(1_980_000L, first.pts)
        assertArrayEquals(audio(first.pts).payload, first.payload)
        assertNull("Only the fresh PCM suffix is released", mux.pollLane(2, 1))
        recovery.packet(video(1_980_000))
        assertEquals("Healthy video keeps its generation", 1, finishWrite(1).generation)
        assertEquals(cutoff, config.json().getString("recoveryPtsUs").toLong())
        assertThrows(IOException::class.java) { recovery.completed(2, 2, cutoff) }
        assertThrows(IOException::class.java) { recovery.completed(2, 2, first.pts + 20_000) }
        recovery.completed(2, 2, first.pts)
        now.set(11_000_000_000)
        recovery.checkDeadline()
    }

    @Test fun delayedRawReadinessDoesNotRestartOrExtendAnUnprovedRecovery() {
        activate()
        recovery.request(2, 1)
        finishWrite(2)
        repeat(50) { index ->
            now.set(1_000_000_000 + index * 20_000_000L)
            recovery.packet(audio(1_000_000 + index * 20_000L))
        }
        mux.ready(2, 2)
        recovery.ready()
        assertEquals(2, finishWrite(2).generation)
        now.set(10_999_999_999)
        recovery.checkDeadline()
        assertNull(mux.pollLane(2, 1))
        now.set(11_000_000_000)
        val error = assertThrows(RecoveryDeadlineException::class.java) { recovery.checkDeadline() }
        assertEquals(2, error.track)
        assertEquals(2, error.generation)
        assertEquals("WAIT_PROOF", error.phase)
        assertEquals("receiver", error.trigger)
        assertEquals(10_000_000_000L, error.elapsedNs)
        assertEquals(1, error.writtenAudioIntervals)
        val logs = mutableListOf<String>()
        SessionStopTrace(logs::add).firstFailure(error, SessionStopTrace.Phase.STREAMING,
            SessionOutcome.Origin.CAPTURE, 73, Settings())
        val retained = Wire.parseJson(logs.single().removePrefix("sender_session_failure ").toByteArray())
            .getJSONObject("recovery_deadline")
        assertEquals("WAIT_PROOF", retained.getString("phase"))
        assertEquals("receiver", retained.getString("last_trigger"))
        assertEquals("10000000000", retained.getString("elapsed_ns"))
    }

    @Test fun diagnosticsRetainRepeatedAacWindowRejectionsBeforeResetWithoutChangingRecovery() {
        val diagnostics = RemoteDiagnostics.recorder
        diagnostics.grantConsent()
        diagnostics.sessionStarted("sender", 73)
        val id = diagnostics.start("sender", 73, setOf("recovery", "audio.queue"), 10000, 1000).getString("captureId")
        mux.diagnosticSession = 73
        try {
            recovery.config(1, 1, Wire.obj("codec" to "h264"))
            recovery.config(2, 1, Wire.obj("codec" to "aac", "sampleRate" to 48000, "channels" to 2,
                "csd" to org.json.JSONArray().put("EZA=")))
            for (track in 1..2) { finishWrite(track); mux.ready(track, 1) }
            recovery.ready()
            recovery.request(2, 1)
            repeat(3) { index ->
                val config = finishWrite(2)
                assertEquals(index + 2, config.generation)
                mux.ready(2, config.generation)
                recovery.ready()
                recovery.packet(audio(now.get() / 1000 + 300_001))
                now.addAndGet(100_000_000)
            }
            val all = ArrayList<org.json.JSONObject>()
            var cursor = 0L
            repeat(4) {
                val page = diagnostics.fetch(id, cursor, 32)
                val records = page.getJSONArray("records")
                for (i in 0 until records.length()) all.add(records.getJSONObject(i))
                cursor = page.getString("nextAfterSeq").toLong()
            }
            val rejected = all.filter {
                it.getString("kind") == "RECOVERY" &&
                    it.getJSONObject("data").optString("reason") == "source_window_lost" &&
                    it.getJSONObject("data").optString("stage") == "rejected"
            }
            assertEquals(3, rejected.size)
            rejected.forEach {
                val data = it.getJSONObject("data")
                assertTrue(data.getString("ptsUs").toLong() - data.getString("cutoffUs").toLong() > 250_000)
                assertEquals("aac", data.getJSONObject("metrics").getString("codec"))
                assertEquals("21334", data.getJSONObject("metrics").getString("prerollUs"))
            }
        } finally {
            diagnostics.revoke()
            diagnostics.sessionEnded("sender", 73)
        }
    }
    private val now = AtomicLong(1_000_000_000)
    private val mux = MediaBudget(true, now::get, 1)
    private val recovery = StreamRecoverySender(73, mux, now::get)
    private fun video(pts: Long, key: Boolean = false, rotation: Int = 0) =
        Wire.Message(Wire.VIDEO_FRAME, (if (key) 1 else 0) or (rotation / 90 shl 1), 73, 1, 1, pts,
            byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41, 1))
    private fun audio(pts: Long) = Wire.Message(Wire.AUDIO_PACKET, 0, 73, 2, 1, pts, ByteArray(3840))
    private fun finishWrite(track: Int) = checkNotNull(mux.pollLane(track, 1)).also {
        mux.beginWrite(it)
        recovery.written(it)
        mux.endWrite(it)
    }
    private fun configure(opus: Boolean = false) {
        recovery.config(1, 1, Wire.obj("codec" to "h264", "width" to 720, "height" to 1280))
        recovery.config(2, 1, Wire.obj("codec" to if (opus) "opus" else "raw", "sampleRate" to 48000, "channels" to 2))
        for (track in 1..2) { finishWrite(track); mux.ready(track, 1) }
        assertTrue(recovery.ready())
    }
    private fun activate(opus: Boolean = false) {
        configure(opus)
        recovery.packet(video(1_000_000, true))
        finishWrite(1)
        recovery.keyProved(1, 1_000_000)
        recovery.completed(1, 1, 1_000_000)
    }

    @Test fun streamingTracksWireEpochsIndependentlyOfCaptureConfigurations() {
        activate()
        recovery.packet(audio(1_000_000))
        finishWrite(2)
        assertTrue(recovery.isStreaming())
        repeat(2) { index ->
            val generation = index + 2
            recovery.request(1, generation - 1)
            assertFalse(recovery.isStreaming())
            assertEquals(generation, finishWrite(1).generation)
            mux.ready(1, generation)
            recovery.ready()
            val pts = 1_000_000L + index * 10_000
            recovery.packet(video(pts, true))
            finishWrite(1)
            recovery.keyProved(generation, pts)
            recovery.completed(1, generation, pts)
            assertTrue(recovery.isStreaming())
        }
        recovery.config(1, 2, Wire.obj("codec" to "h264"))
        assertFalse(recovery.isStreaming())
        assertEquals(4, finishWrite(1).generation)
        mux.ready(1, 4)
        recovery.ready()
        val key = video(1_030_000, true).copy(generation = 2)
        recovery.packet(key)
        finishWrite(1)
        recovery.keyProved(4, key.pts)
        recovery.completed(1, 4, key.pts)
        assertTrue(recovery.isStreaming())
    }

    @Test fun audioOnlyReadyWithoutMediaKeepsInitialDeadline() {
        val clock = AtomicLong(1_000_000_000)
        val budget = MediaBudget(false, true, clock::get)
        val sender = StreamRecoverySender(73, budget, clock::get, withVideo = false)
        sender.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
        val config = checkNotNull(budget.pollLane(2, 1))
        budget.beginWrite(config); budget.endWrite(config)
        budget.ready(2, 1)
        sender.ready()
        clock.set(10_999_999_999)
        sender.checkDeadline()
        clock.set(11_000_000_000)
        val failure = assertThrows(RecoveryDeadlineException::class.java) { sender.checkDeadline() }
        assertEquals(2, failure.track)
        assertEquals("WAIT_SOURCE", failure.phase)
    }

    @Test fun initialAudioFlowsBeforeVideoProofButVideoDeadlineRemainsIndependent() {
        configure()
        recovery.packet(audio(1_000_000))
        assertEquals(Wire.AUDIO_PACKET, finishWrite(2).type)
        now.set(4_000_000_000)
        recovery.packet(audio(4_000_000))
        assertEquals(Wire.AUDIO_PACKET, finishWrite(2).type)
        now.set(11_000_000_000)
        val failure = assertThrows(RecoveryDeadlineException::class.java) { recovery.checkDeadline() }
        assertEquals(1, failure.track)
        assertEquals("WAIT_SOURCE", failure.phase)
    }

    @Test fun audioFirstReadinessCannotSendRecoveryBeforeInitialVideoIsReady() {
        recovery.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
        finishWrite(2); mux.ready(2, 1)
        assertFalse(recovery.ready())
        repeat(45) { index ->
            now.set(1_000_000_000 + index * 20_000_000L)
            recovery.packet(audio(1_000_000 + index * 20_000L))
            assertNull("Initial audio must not send media or another configuration", mux.pollLane(2, 1))
            assertTrue(mux.queuedSpanUs(2) <= 500_000)
            assertTrue(mux.queuedBytes() <= 512 * 1024)
        }
        now.set(1_900_000_000)
        recovery.config(1, 1, Wire.obj("codec" to "h264"))
        finishWrite(1); mux.ready(1, 1)
        assertTrue(recovery.ready())
        recovery.packet(video(1_900_000, true))
        assertEquals(1, finishWrite(1).generation)
        recovery.packet(audio(1_900_000))
        val first = finishWrite(2)
        assertEquals(Wire.AUDIO_PACKET, first.type)
        assertEquals(1, first.generation)
        assertEquals(1_900_000L, first.pts)
    }

    @Test fun videoFirstReadinessCannotRequestKeysOrRecoverBeforeInitialAudioIsReady() {
        recovery.config(1, 1, Wire.obj("codec" to "h264"))
        finishWrite(1); mux.ready(1, 1)
        assertFalse(recovery.ready())
        repeat(45) { index ->
            now.set(1_000_000_000 + index * 20_000_000L)
            recovery.packet(video(1_000_000 + index * 20_000L, key = true))
            assertNull(mux.pollLane(1, 1))
            assertFalse(recovery.retryKeyFrame())
        }
        now.set(1_900_000_000)
        recovery.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
        finishWrite(2); mux.ready(2, 1)
        assertTrue(recovery.ready())
        recovery.packet(video(1_900_000, true))
        assertEquals(1, finishWrite(1).generation)
    }

    @Test fun delayedInitialReadinessRetainsOnlyFreshOrderedOpusPreroll() {
        recovery.config(2, 1, Wire.obj("codec" to "opus", "sampleRate" to 48000, "channels" to 2))
        finishWrite(2); mux.ready(2, 1); recovery.ready()
        repeat(45) { index ->
            now.set(1_000_000_000 + index * 20_000_000L)
            recovery.packet(audio(1_000_000 + index * 20_000L).copy(payload = byteArrayOf(8, index.toByte())))
            assertNull(mux.pollLane(2, 1))
            assertTrue(mux.queuedSpanUs(2) <= 500_000)
        }
        now.set(1_900_000_000)
        recovery.config(1, 1, Wire.obj("codec" to "h264"))
        finishWrite(1); mux.ready(1, 1)
        assertTrue(recovery.ready())
        assertNull(mux.pollLane(2, 1))
        recovery.packet(audio(1_900_000).copy(payload = byteArrayOf(8, 45)))
        repeat(5) { index ->
            val packet = finishWrite(2)
            assertEquals(1, packet.generation)
            assertEquals(1_820_000 + index * 20_000L, packet.pts)
            assertArrayEquals(byteArrayOf(8, (41 + index).toByte()), packet.payload)
        }
        assertNull(mux.pollLane(2, 1))
    }

    @Test fun firstInitialOpusPacketAfterReadinessCollectsItsPrerollWithoutAnotherGeneration() {
        configure(opus = true)
        now.set(1_600_000_000)
        repeat(4) { index ->
            recovery.packet(audio(1_600_000 + index * 20_000L).copy(payload = byteArrayOf(8, index.toByte())))
            assertNull(mux.pollLane(2, 1))
        }
        recovery.packet(audio(1_680_000).copy(payload = byteArrayOf(8, 4)))
        repeat(5) { index -> assertEquals(1_600_000 + index * 20_000L, finishWrite(2).pts) }
        assertNull(mux.pollLane(1, 1))
    }

    @Test fun lostInitialOpusPrefixRestartsAudioOnlyAfterAllInitialTracksAreReady() {
        recovery.config(2, 1, Wire.obj("codec" to "opus", "sampleRate" to 48000, "channels" to 2))
        finishWrite(2); mux.ready(2, 1); recovery.ready()
        repeat(6) { index ->
            recovery.packet(audio(1_000_000 + index * 20_000L).copy(payload = byteArrayOf(8, index.toByte())))
        }
        now.set(1_900_000_000)
        assertNull(mux.pollLane(2, 1))
        recovery.config(1, 1, Wire.obj("codec" to "h264"))
        finishWrite(1); mux.ready(1, 1)
        assertTrue(recovery.ready())
        assertNull(mux.pollLane(2, 1))
        recovery.packet(audio(1_900_000).copy(payload = byteArrayOf(8, 6)))
        val restart = finishWrite(2)
        assertEquals(Wire.STREAM_CONFIG, restart.type)
        assertEquals(2, restart.generation)
        assertEquals("1980000", restart.json().getString("recoveryPtsUs"))
        assertNull(mux.pollLane(1, 1))
        mux.ready(2, 2)
        recovery.ready()
        repeat(5) { index ->
            recovery.packet(audio(1_900_000 + index * 20_000L).copy(payload = byteArrayOf(8, index.toByte())))
        }
        repeat(5) { assertEquals(2, finishWrite(2).generation) }
        recovery.completed(2, 2, 1_980_000)
    }

    @Test fun audioFlowsBeforeVideoKeyProofAndDoesNotWaitForVideoRecoveryReadiness() {
        configure()
        recovery.packet(audio(1_000_000))
        assertEquals(1, finishWrite(2).generation)
        assertNull(mux.pollLane(1, 1))
        recovery.packet(video(1_000_000, true))
        finishWrite(1)
        recovery.keyProved(1, 1_000_000)
        recovery.completed(1, 1, 1_000_000)
        recovery.request(1, 1)
        assertEquals(2, finishWrite(1).generation)
        recovery.packet(audio(1_020_000))
        assertEquals(1, finishWrite(2).generation)
        assertNull(mux.pollLane(1, 1))
    }

    @Test fun videoPressureDropsOnlyTheVideoChainAndRetainsAudioBytesAndPts() {
        activate()
        val original = audio(1_100_000)
        recovery.packet(original)
        recovery.packet(video(1_100_000))
        recovery.packet(video(1_600_000))
        recovery.packet(video(1_600_001))
        assertEquals(Wire.STREAM_CONFIG, finishWrite(1).type)
        val retained = finishWrite(2)
        assertEquals(original.pts, retained.pts)
        assertArrayEquals(original.payload, retained.payload)
        assertEquals(1, retained.generation)
        mux.ready(1, 2)
        now.set(1_800_000_000)
        assertTrue(recovery.ready())
        recovery.packet(video(1_799_999, true))
        assertNull(mux.pollLane(1, 1))
        recovery.packet(video(1_800_000, true, 270))
        val key = finishWrite(1)
        assertEquals(2, key.generation)
        assertEquals(7, key.flags)
        assertEquals(1_800_000L, key.pts)
        recovery.keyProved(2, key.pts)
        recovery.completed(1, 2, key.pts)
    }

    @Test fun fullVideoByteBudgetDoesNotRestartOrHoldHealthyAudio() {
        activate()
        repeat(2) { index -> recovery.packet(video(1_000_000 + index * 20_000L).copy(payload = ByteArray(4 * 1024 * 1024))) }
        val original = audio(1_000_000)
        recovery.packet(original)
        val sent = finishWrite(2)
        assertEquals(Wire.AUDIO_PACKET, sent.type)
        assertEquals(1, sent.generation)
        assertEquals(original.pts, sent.pts)
        assertArrayEquals(original.payload, sent.payload)
        assertEquals(8 * 1024 * 1024, mux.queuedBytes())
        recovery.packet(video(1_040_000))
        assertEquals(Wire.STREAM_CONFIG, finishWrite(1).type)
        recovery.packet(audio(1_020_000))
        assertEquals(1, finishWrite(2).generation)
    }

    @Test fun impossibleAudioCompletionCannotClearTheRecoveryDeadline() {
        activate()
        recovery.request(2, 1)
        finishWrite(2); mux.ready(2, 2); recovery.ready()
        recovery.packet(audio(1_000_000))
        assertThrows(IOException::class.java) { recovery.completed(2, 2, Long.MAX_VALUE) }
        now.set(11_000_000_000)
        assertThrows(IOException::class.java) { recovery.checkDeadline() }
    }

    @Test fun queuedButUnsentAudioCannotProveRecoveryCompletion() {
        activate()
        recovery.request(2, 1)
        finishWrite(2); mux.ready(2, 2); recovery.ready()
        recovery.packet(audio(1_000_000))
        assertThrows(IOException::class.java) { recovery.completed(2, 2, 1_000_000) }
        now.set(11_000_000_000)
        assertThrows(IOException::class.java) { recovery.checkDeadline() }
    }

    @Test fun anInFlightAudioProofWaitsForSuccessfulWriteCompletion() {
        activate()
        recovery.request(2, 1)
        finishWrite(2); mux.ready(2, 2); recovery.ready()
        recovery.packet(audio(1_000_000))
        val packet = checkNotNull(mux.pollLane(2, 1))
        assertThrows(IOException::class.java) { recovery.completed(2, 2, packet.pts) }
        mux.beginWrite(packet)
        assertThrows(IOException::class.java) { recovery.completed(2, 2, 1_020_000) }
        recovery.completed(2, 2, packet.pts)
        recovery.completed(2, 2, packet.pts)
        assertThrows(IOException::class.java) { recovery.completed(2, 2, packet.pts + 1) }
        recovery.written(packet)
        mux.endWrite(packet)
        now.set(11_000_000_000)
        recovery.checkDeadline()
    }

    @Test fun anInFlightProofCannotClearTheDeadlineWhenItsWriteNeverSucceeds() {
        activate()
        recovery.request(2, 1)
        finishWrite(2); mux.ready(2, 2); recovery.ready()
        recovery.packet(audio(1_000_000))
        val packet = checkNotNull(mux.pollLane(2, 1))
        mux.beginWrite(packet)
        recovery.completed(2, 2, packet.pts)
        mux.endWrite(packet)
        now.set(11_000_000_000)
        assertThrows(IOException::class.java) { recovery.checkDeadline() }
    }

    @Test fun staleAudioWriteCannotCompleteRecoveryForNewerLaneWrite() {
        activate()
        recovery.request(2, 1)
        finishWrite(2); mux.ready(2, 2); recovery.ready()
        recovery.packet(audio(1_000_000))
        val old = checkNotNull(mux.pollLane(2, 1))
        mux.beginWrite(old)
        recovery.completed(2, 2, old.pts)
        recovery.packet(audio(1_040_000))
        val current = checkNotNull(mux.pollLane(2, 1))
        mux.beginWrite(current)
        recovery.written(old)
        mux.endWrite(old)
        now.set(11_000_000_000)
        assertEquals(2, assertThrows(RecoveryDeadlineException::class.java) {
            recovery.checkDeadline()
        }.track)
        mux.endWrite(current)
    }

    @Test fun audioProofsCannotClaimHolesOrExclusiveEndsOfWrittenPackets() {
        activate()
        recovery.request(2, 1)
        finishWrite(2); mux.ready(2, 2); recovery.ready()
        recovery.packet(audio(1_000_000)); finishWrite(2)
        recovery.packet(audio(1_040_000)); finishWrite(2)
        for (pts in listOf(1_020_000L, 1_030_000L, 1_060_000L, Long.MAX_VALUE))
            assertThrows(IOException::class.java) { recovery.completed(2, 2, pts) }
        recovery.completed(2, 2, 1_040_000)
        now.set(11_000_000_000)
        recovery.checkDeadline()
    }

    @Test fun audioProofWindowIncludesOnlyTheAudiblePartOfAStraddlingPacket() {
        activate()
        recovery.request(2, 1)
        finishWrite(2); mux.ready(2, 2); recovery.ready()
        recovery.packet(audio(990_000)); finishWrite(2)
        assertThrows(IOException::class.java) { recovery.completed(2, 2, 999_999) }
        assertThrows(IOException::class.java) { recovery.completed(2, 2, 1_010_000) }
        recovery.completed(2, 2, 1_000_000)
    }

    @Test fun retiredGenerationWritesCannotProveNewAudioRecovery() {
        activate()
        recovery.request(2, 1)
        finishWrite(2); mux.ready(2, 2); recovery.ready()
        recovery.packet(audio(1_000_000))
        val old = checkNotNull(mux.pollLane(2, 1))
        mux.beginWrite(old)
        recovery.completed(2, 2, old.pts)
        recovery.request(2, 2)
        recovery.written(old)
        mux.endWrite(old)
        finishWrite(2); mux.ready(2, 3); recovery.ready()
        recovery.packet(audio(1_020_000))
        assertThrows(IOException::class.java) { recovery.completed(2, 3, 1_000_000) }
        finishWrite(2)
        recovery.completed(2, 3, 1_020_000)
    }

    @Test fun contiguousSentAudioDoesNotGrowProofHistoryAtPacketCadence() {
        activate()
        recovery.request(2, 1)
        finishWrite(2); mux.ready(2, 2); recovery.ready()
        repeat(5000) { index ->
            recovery.packet(audio(1_000_000 + index * 20L).copy(payload = ByteArray(4)))
            finishWrite(2)
        }
        recovery.completed(2, 2, 1_099_980)
    }

    @Test fun opusProofWindowUsesTheActualMultiFrameDuration() {
        activate(opus = true)
        recovery.request(2, 1)
        finishWrite(2); mux.ready(2, 2); recovery.ready()
        recovery.packet(audio(1_000_000).copy(payload = byteArrayOf(27, 2, 1, 1)))
        finishWrite(2)
        assertThrows(IOException::class.java) { recovery.completed(2, 2, 1_079_999) }
        assertThrows(IOException::class.java) { recovery.completed(2, 2, 1_120_000) }
        recovery.completed(2, 2, 1_119_999)
    }

    @Test fun disjointProofHistoryRetriesOnlyAudioUnderItsOriginalDeadline() {
        activate()
        recovery.request(2, 1)
        finishWrite(2); mux.ready(2, 2); recovery.ready()
        repeat(4096) { index ->
            recovery.packet(audio(1_000_000 + index * 40L).copy(payload = ByteArray(4)))
            finishWrite(2)
        }
        recovery.packet(audio(1_163_840).copy(payload = ByteArray(4)))
        val packet = checkNotNull(mux.pollLane(2, 1))
        mux.beginWrite(packet)
        recovery.written(packet)
        mux.endWrite(packet)
        assertEquals(3, finishWrite(2).generation)
        assertNull(mux.pollLane(1, 1))
        now.set(11_000_000_000)
        assertThrows(IOException::class.java) { recovery.checkDeadline() }
    }

    @Test fun audioPressureRestartsOnlyAudioAndVideoDoesNotNeedAnotherKey() {
        activate()
        recovery.packet(video(1_100_000))
        recovery.packet(audio(1_100_000))
        recovery.packet(audio(1_600_000))
        now.set(1_600_001_000)
        recovery.packet(audio(1_600_001))
        val reset = finishWrite(2)
        assertEquals(2, reset.generation)
        assertEquals("1600001", reset.json().getString("recoveryPtsUs"))
        assertEquals(1, finishWrite(1).generation)
        recovery.packet(video(1_620_000))
        val uninterrupted = finishWrite(1)
        assertEquals(1, uninterrupted.generation)
        assertEquals(0, uninterrupted.flags)
        mux.ready(2, 2)
        assertFalse(recovery.ready())
        recovery.packet(audio(1_620_000))
        val fresh = finishWrite(2)
        assertEquals(2, fresh.generation)
        recovery.completed(2, 2, fresh.pts)
        now.addAndGet(11_000_000_000)
        recovery.checkDeadline()
    }

    @Test fun audioRecoveryCollectsAndReleasesItsOwnOpusPrerollWithoutVideoProof() {
        activate(opus = true)
        recovery.request(2, 1)
        val reset = finishWrite(2)
        assertEquals("1080000", reset.json().getString("recoveryPtsUs"))
        mux.ready(2, 2)
        assertFalse(recovery.ready())
        val packets = (0..4).map { index ->
            audio(1_000_000 + index * 20_000L).copy(payload = byteArrayOf(8, index.toByte()))
        }
        packets.dropLast(1).forEach(recovery::packet)
        assertNull(mux.pollLane(2, 1))
        packets.last().also(recovery::packet)
        packets.forEach { original ->
            val released = finishWrite(2)
            assertEquals(2, released.generation)
            assertEquals(original.pts, released.pts)
            assertArrayEquals(original.payload, released.payload)
        }
        assertNull(mux.pollLane(1, 1))
        recovery.completed(2, 2, 1_080_000)
    }

    @Test fun concurrentRequestsAndProofsAreScopedToTheirOwnTrackGenerations() {
        activate()
        recovery.request(1, 1)
        recovery.request(2, 1)
        recovery.request(1, 1)
        recovery.request(2, 1)
        assertEquals(2, finishWrite(1).generation)
        assertEquals(2, finishWrite(2).generation)
        assertNull(mux.pollLane(1, 1))
        assertNull(mux.pollLane(2, 1))
        recovery.keyProved(1, 1_000_000)
        recovery.completed(1, 1, 1_000_000)
        assertThrows(IOException::class.java) { recovery.request(1, 3) }
        assertThrows(IOException::class.java) { recovery.request(3, 1) }
        for (track in 1..2) mux.ready(track, 2)
        now.addAndGet(500_000_000)
        assertTrue(recovery.ready())
        recovery.packet(video(1_500_000, true))
        recovery.packet(audio(1_000_000))
        finishWrite(1); finishWrite(2)
        recovery.keyProved(2, 1_500_000)
        recovery.completed(1, 2, 1_500_000)
        recovery.completed(2, 2, 1_000_000)
        now.addAndGet(11_000_000_000)
        recovery.checkDeadline()
    }

    @Test fun onlyUsableCompletionClearsEachTracksOriginalDeadline() {
        activate()
        recovery.request(1, 1)
        recovery.request(2, 1)
        finishWrite(1); finishWrite(2)
        mux.ready(1, 2); mux.ready(2, 2)
        now.set(10_900_000_000)
        assertTrue(recovery.ready())
        recovery.packet(video(10_900_000, true))
        finishWrite(1)
        recovery.keyProved(2, 10_900_000)
        recovery.completed(1, 2, 10_900_000)
        now.set(10_999_999_999)
        recovery.checkDeadline()
        now.incrementAndGet()
        val error = assertThrows(IOException::class.java) { recovery.checkDeadline() }
        assertTrue(error.message!!.contains("track 2"))
    }

    @Test fun repeatedResetsNeverExtendAStalledTracksDeadline() {
        activate()
        recovery.request(1, 1)
        finishWrite(1); mux.ready(1, 2)
        now.set(10_900_000_000)
        assertTrue(recovery.ready())
        recovery.packet(video(10_900_000, true))
        finishWrite(1)
        recovery.request(1, 2)
        assertEquals(3, finishWrite(1).generation)
        now.set(11_000_000_000)
        assertThrows(IOException::class.java) { recovery.checkDeadline() }
    }

    @Test fun proofsAreExactAndIdempotentWithoutCrossTrackFields() {
        activate()
        recovery.keyProved(1, 1_000_000)
        recovery.completed(1, 1, 1_000_000)
        assertThrows(IOException::class.java) { recovery.keyProved(1, 1_000_001) }
        assertThrows(IOException::class.java) { recovery.completed(1, 1, 1_000_001) }
        recovery.request(2, 1)
        finishWrite(2); mux.ready(2, 2); recovery.ready()
        recovery.packet(audio(1_000_000)); finishWrite(2)
        recovery.completed(2, 2, 1_000_000)
        recovery.completed(2, 2, 1_000_000)
        assertThrows(IOException::class.java) { recovery.completed(2, 2, 1_000_001) }
    }

    @Test fun keyFreshnessAndRequestCadenceRemainBounded() {
        configure()
        assertFalse(recovery.retryKeyFrame())
        now.addAndGet(499_999_999)
        assertFalse(recovery.retryKeyFrame())
        now.incrementAndGet()
        assertTrue(recovery.retryKeyFrame())
        recovery.packet(video(999_999, true))
        assertNull(mux.pollLane(1, 1))
        recovery.packet(video(1_250_000, true))
        assertEquals(1_250_000L, finishWrite(1).pts)
    }

    @Test fun malformedPacketsAndAudioFormatChangesRemainFatalDuringRecovery() {
        configure()
        recovery.packet(video(900_000))
        assertThrows(IOException::class.java) { recovery.packet(video(899_999)) }
        assertThrows(IOException::class.java) { recovery.packet(video(-1)) }
        assertThrows(IOException::class.java) { recovery.packet(video(1_000_000).copy(generation = 2)) }
        assertThrows(IOException::class.java) { recovery.packet(video(1_000_000).copy(session = 74)) }
        assertThrows(IOException::class.java) { recovery.config(2, 2, Wire.obj("codec" to "raw")) }
        assertThrows(org.screencopy.receiver.protocol.ProtocolException::class.java) {
            recovery.packet(video(1_000_000, true).copy(payload = byteArrayOf(0, 0, 1, 0x41, 1)))
        }
    }

    @Test fun videoOnlyRecoveryNeverCreatesAnAudioGeneration() {
        val budget = MediaBudget(false, now::get, 1)
        val sender = StreamRecoverySender(73, budget, now::get, withAudio = false)
        sender.config(1, 1, Wire.obj("codec" to "h264"))
        budget.endWrite(checkNotNull(budget.pollLane(1, 1))); budget.ready(1, 1)
        assertTrue(sender.ready())
        sender.packet(video(1_000_000, true, 180))
        val key = checkNotNull(budget.pollLane(1, 1))
        assertEquals(5, key.flags)
        sender.keyProved(1, key.pts)
        sender.completed(1, 1, key.pts)
        assertThrows(IOException::class.java) { sender.request(2, 1) }
        now.addAndGet(30_000_000_000)
        sender.checkDeadline()
    }

    @Test fun retainedOpusPacketsKeepEqualAndReversedPtsInAdmissionOrder() {
        activate(opus = true)
        recovery.request(2, 1)
        finishWrite(2); mux.ready(2, 2); recovery.ready()
        val original = listOf(1_000_000L, 1_020_000L, 1_020_000L, 1_019_551L, 1_040_000L, 1_060_000L, 1_080_000L)
            .mapIndexed { index, pts -> audio(pts).copy(payload = byteArrayOf(8, index.toByte())) }
        original.forEach(recovery::packet)
        original.forEach { packet ->
            val released = finishWrite(2)
            assertEquals(packet.pts, released.pts)
            assertArrayEquals(packet.payload, released.payload)
        }
    }

    @Test fun actualPrerollEvictionRetriesOnlyAudioWithoutExtendingItsDeadline() {
        activate(opus = true)
        recovery.request(2, 1)
        finishWrite(2)
        repeat(56) { index ->
            now.set(1_000_000_000 + index * 20_000_000L)
            recovery.packet(audio(1_000_000 + index * 20_000L).copy(payload = byteArrayOf(8, index.toByte())))
            assertTrue(mux.queuedSpanUs(2) <= 500_000)
        }
        mux.ready(2, 2); recovery.ready()
        val retry = finishWrite(2)
        assertEquals(3, retry.generation)
        assertNull(mux.pollLane(1, 1))
        now.set(11_000_000_000)
        assertThrows(IOException::class.java) { recovery.checkDeadline() }
    }

    @Test fun aMissingOpusPrerollGapWaitsWithoutInventingLossFromPtsOrder() {
        val timing = AudioPacketTiming("opus")
        configure(opus = true)
        mux.discardMediaForRecovery(2)
        for (pts in listOf(1_000_000L, 1_040_000L, 1_060_000L, 1_080_000L))
            assertNull(mux.holdRecoveryAudio(audio(pts).copy(payload = byteArrayOf(8, 1)), timing))
        assertEquals(RecoveryAudioCoverage.WAITING, mux.releaseRecoveryAudio(1_080_000, timing))
        assertNull(mux.pollLane(2, 1))
    }

    @Test fun aProvablyLostAacPrerollRestartsOnlyAudio() {
        val sender = StreamRecoverySender(73, mux, now::get)
        sender.config(1, 1, Wire.obj("codec" to "h264"))
        sender.config(2, 1, Wire.obj("codec" to "aac", "sampleRate" to 48000, "channels" to 2,
            "csd" to org.json.JSONArray().put("EZA=")))
        for (track in 1..2) { finishWrite(track); mux.ready(track, 1) }
        assertTrue(sender.ready())
        sender.packet(video(1_000_000, true)); finishWrite(1)
        sender.keyProved(1, 1_000_000); sender.completed(1, 1, 1_000_000)
        sender.request(2, 1)
        finishWrite(2); mux.ready(2, 2); sender.ready()
        sender.packet(audio(1_001_000).copy(payload = byteArrayOf(1)))
        assertEquals(3, finishWrite(2).generation)
        assertNull(mux.pollLane(1, 1))
        now.set(11_000_000_000)
        assertThrows(IOException::class.java) { sender.checkDeadline() }
    }
}
