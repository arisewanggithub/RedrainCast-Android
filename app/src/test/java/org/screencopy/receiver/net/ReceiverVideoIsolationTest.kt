package org.screencopy.receiver.net

import android.media.MediaCodec
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.media.PlaybackClock
import org.screencopy.receiver.media.VideoDecoder
import org.screencopy.receiver.media.VideoFormat
import org.screencopy.receiver.media.VideoOutput
import org.screencopy.receiver.media.VideoPlayer
import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.VideoFault
import org.screencopy.receiver.media.VideoPlaybackException
import org.screencopy.receiver.media.RenderCallbackFence
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ReceiverVideoIsolationTest {
    @Test fun callbackFenceDrainsEnteredCallbackAndRejectsLateCallbacks() {
        val fence = RenderCallbackFence()
        val drained = AtomicInteger()
        assertTrue(fence.enter())
        fence.close { drained.incrementAndGet() }
        assertFalse(fence.enter())
        assertEquals(0, drained.get())
        fence.leave()
        assertEquals(1, drained.get())
        assertFalse(fence.enter())
    }

    @Test(timeout = 10000) fun v4FenceWaitsForCallbacksAndReleasesHeldIndexBeforeFlush() {
        val decoder = TestDecoder()
        val entered = CountDownLatch(1)
        val completion = AtomicReference<() -> Unit>()
        decoder.fenceAction = { done -> completion.set(done); entered.countDown() }
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { code, detail -> fail("$code: $detail") }, decoder)
        val applied = CountDownLatch(1)
        try {
            VideoPlayer::class.java.getDeclaredField("heldOutput").apply { isAccessible = true }.setInt(player, 7)
            VideoPlayer::class.java.getDeclaredField("decodedOutputIndex").apply { isAccessible = true }.setInt(player, 7)
            VideoPlayer::class.java.getDeclaredField("decodedOutputPtsUs").apply { isAccessible = true }.setLong(player, 123)
            assertTrue(player.requestIsolationMode(VideoPlayer.IsolationMode.QUEUE_DROP, { true },
                fenceBeforeCut = true, applied = { assertTrue(it); applied.countDown() }))
            player.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertNull(decoder.operations.poll())
            assertEquals(1L, applied.count)
            checkNotNull(completion.get()).invoke()
            assertTrue(applied.await(3, TimeUnit.SECONDS))
            assertEquals("release:7", decoder.operations.poll(3, TimeUnit.SECONDS))
            assertEquals("flush", decoder.operations.poll(3, TimeUnit.SECONDS))
            assertFalse(player.protectRecoveryPicture(123))
        } finally {
            completion.get()?.invoke()
            player.close()
        }
    }

    @Test(timeout = 10000) fun v4FlushFailureDoesNotApplyCut() {
        val decoder = TestDecoder()
        decoder.failFlush = true
        val failure = CountDownLatch(1)
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> failure.countDown() }, decoder)
        val applied = AtomicBoolean()
        try {
            assertTrue(player.requestIsolationMode(VideoPlayer.IsolationMode.QUEUE_DROP, { true },
                fenceBeforeCut = true, applied = { applied.set(it) }))
            player.start()
            assertTrue(failure.await(3, TimeUnit.SECONDS))
            assertFalse(applied.get())
            assertTrue(player.isolationWorkerFaulted)
        } finally {
            player.close()
        }
    }

    @Test(timeout = 10000) fun stoppingDuringCallbackFenceCannotClaimCleanupSucceeded() {
        val decoder = TestDecoder()
        val entered = CountDownLatch(1)
        val completion = AtomicReference<() -> Unit>()
        decoder.fenceAction = { done -> completion.set(done); entered.countDown() }
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> }, decoder)
        try {
            assertTrue(player.requestIsolationMode(VideoPlayer.IsolationMode.QUEUE_DROP, { true },
                fenceBeforeCut = true, applied = {}))
            player.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            player.halt()
            try {
                player.close()
                fail("Unsettled rendered callback fence must not report successful cleanup")
            } catch (error: IllegalStateException) {
                assertTrue(checkNotNull(error.message).contains("callback fence"))
            }
        } finally {
            completion.get()?.invoke()
            player.close()
        }
    }

    @Test(timeout = 10000) fun v4DecodeCutWaitsForKeyAndLeaseExpiryRetiresOwner() {
        val decoder = TestDecoder()
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360,
            listOf(byteArrayOf(0, 0, 0, 1, 0x67)), 30),
            PlaybackClock(), { code, detail -> fail("$code: $detail") }, decoder)
        val timer = ScheduledThreadPoolExecutor(1)
        val recovery = CountDownLatch(1)
        val controller = ReceiverVideoIsolation(83, { true }, { player }, { it === player }, timer,
            recover = {
                assertTrue(it.workerRetirementComplete)
                recovery.countDown()
                true
            }, v4Handoff = true)
        val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        try {
            player.offer(AccessUnit(100, byteArrayOf(0, 0, 0, 1, 0x65), true))
            step.invoke(player)
            controller.setMode(command(83, 1, "DECODE_DROP"))
            step.invoke(player)
            player.offer(AccessUnit(200, byteArrayOf(0, 0, 0, 1, 0x41)))
            step.invoke(player)
            assertEquals(1, decoder.inputCount.get())
            assertTrue(controller.status().getBoolean("pending"))
            assertEquals("unknown", controller.status().getString("coverage"))
            val deadline = controller.status().getString("leaseDeadlineNs").toLong()
            ReceiverVideoIsolation::class.java.getDeclaredMethod("leaseExpired",
                Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(controller, 1L, deadline)
            player.start()
            assertTrue(recovery.await(3, TimeUnit.SECONDS))
            assertFalse(controller.status().getBoolean("normalRecoveryConfirmed"))
        } finally {
            timer.shutdownNow()
            player.close()
        }
    }

    @Test(timeout = 10000) fun expiredEntryFenceCannotArmAfterDelayedCallbackDrains() {
        val decoder = TestDecoder()
        val entered = CountDownLatch(1)
        val completion = AtomicReference<() -> Unit>()
        decoder.fenceAction = { done -> completion.set(done); entered.countDown() }
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { code, detail -> fail("$code: $detail") }, decoder)
        val timer = ScheduledThreadPoolExecutor(1)
        val recovery = CountDownLatch(1)
        val controller = ReceiverVideoIsolation(84, { true }, { player }, { it === player }, timer,
            recover = { recovery.countDown(); true }, v4Handoff = true)
        try {
            player.start()
            controller.setMode(command(84, 1, "QUEUE_DROP"))
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            ReceiverVideoIsolation::class.java.getDeclaredMethod("transitionTimedOut", Long::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(controller, 1L)
            checkNotNull(completion.get()).invoke()
            assertTrue(recovery.await(3, TimeUnit.SECONDS))
            assertNull("expired fence must not flush or arm", decoder.operations.poll())
            assertFalse(controller.status().getBoolean("normalRecoveryConfirmed"))
        } finally {
            completion.get()?.invoke()
            timer.shutdownNow()
            player.close()
        }
    }

    @Test(timeout = 10000) fun expiredEntryFenceCannotArmAfterDelayedFlushReturns() {
        val decoder = TestDecoder()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        decoder.flushAction = {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
        }
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { code, detail -> fail("$code: $detail") }, decoder)
        val timer = ScheduledThreadPoolExecutor(1)
        val recovery = CountDownLatch(1)
        val controller = ReceiverVideoIsolation(85, { true }, { player }, { it === player }, timer,
            recover = { recovery.countDown(); true }, v4Handoff = true)
        try {
            player.start()
            controller.setMode(command(85, 1, "QUEUE_DROP"))
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            ReceiverVideoIsolation::class.java.getDeclaredMethod("transitionTimedOut", Long::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(controller, 1L)
            release.countDown()
            assertTrue(recovery.await(3, TimeUnit.SECONDS))
            assertFalse(controller.status().getBoolean("normalRecoveryConfirmed"))
            assertNotEquals("QUEUE_DROP", controller.status().getString("effectiveMode"))
        } finally {
            release.countDown()
            timer.shutdownNow()
            player.close()
        }
    }

    @Test(timeout = 10000) fun v4LeaseAndDisconnectRequireFreshEpochBoundProof() {
        for (leaseExpiry in listOf(false, true)) {
            val timer = ScheduledThreadPoolExecutor(1)
            val decoder = TestDecoder()
            val now = AtomicLong(100)
            val player = VideoPlayer(VideoFormat("video/avc", 640, 360,
                listOf(byteArrayOf(0, 0, 0, 1, 0x67)), 30),
                PlaybackClock(now::get), { code, detail -> fail("$code: $detail") }, decoder)
            val controller = ReceiverVideoIsolation(79, { true }, { player }, { it === player }, timer,
                v4Handoff = true)
            val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
            try {
                player.offer(AccessUnit(100, byteArrayOf(1), true))
                step.invoke(player)
                controller.setMode(command(79, 1, "DECODE_DROP"))
                step.invoke(player)
                assertEquals("unknown", controller.status().getString("coverage"))
                now.addAndGet(1_000_000_000L)
                player.offer(AccessUnit(200, byteArrayOf(0, 0, 0, 1, 0x65), true))
                step.invoke(player)
                assertEquals("video_decode_input_output", controller.status().getString("coverage"))
                controller.restore(99)
                assertFalse(controller.status().getBoolean("pending"))
                if (leaseExpiry) {
                    val deadline = controller.status().getString("leaseDeadlineNs").toLong()
                    ReceiverVideoIsolation::class.java.getDeclaredMethod("leaseExpired",
                        Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
                        .apply { isAccessible = true }.invoke(controller, 1L, deadline)
                } else controller.restore(1)
                assertFalse(controller.status().getBoolean("normalRecoveryConfirmed"))
                assertNotNull(controller.v4ProofEpoch())
            } finally {
                timer.shutdownNow()
                player.close()
            }
        }
    }

    @Test fun v4HandoffRejectsDelayedWritesFromRetiredOwnersAndStoppedSessions() {
        val timer = ScheduledThreadPoolExecutor(1)
        val format = VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(0, 0, 0, 1, 0x67)), 30)
        val first = VideoPlayer(format,
            PlaybackClock(), { _, _ -> }, TestDecoder(), generation = 1)
        val second = VideoPlayer(format,
            PlaybackClock(), { _, _ -> }, TestDecoder(), generation = 1)
        val third = VideoPlayer(format,
            PlaybackClock(), { _, _ -> }, TestDecoder(), generation = 2)
        val owner = AtomicReference(first)
        val active = AtomicBoolean(true)
        val controller = ReceiverVideoIsolation(80, active::get, owner::get, { it === owner.get() }, timer,
            v4Handoff = true)
        val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        try {
            controller.setMode(command(80, 1, "DECODE_DROP"))
            step.invoke(first)
            first.offer(AccessUnit(100, byteArrayOf(0, 0, 0, 1, 0x65), true))
            step.invoke(first)
            controller.setMode(command(80, 2, "NORMAL"))
            val firstEpoch = checkNotNull(controller.v4ProofEpoch())
            controller.v4ProofWritten(first, firstEpoch)
            assertTrue(controller.status().getBoolean("pending"))
            owner.set(second)
            controller.v4OwnerRetired(first)
            controller.v4ProofWritten(first, firstEpoch)
            assertFalse(controller.status().getBoolean("normalRecoveryConfirmed"))
            controller.v4ProofWritten(second, firstEpoch - 1)
            assertFalse(controller.status().getBoolean("normalRecoveryConfirmed"))
            controller.v4ProofWritten(second, firstEpoch)
            assertTrue(controller.status().getBoolean("normalRecoveryConfirmed"))
            controller.setMode(command(80, 3, "DECODE_DROP"))
            step.invoke(second)
            second.offer(AccessUnit(200, byteArrayOf(0, 0, 0, 1, 0x65), true))
            step.invoke(second)
            controller.setMode(command(80, 4, "NORMAL"))
            val secondEpoch = checkNotNull(controller.v4ProofEpoch())
            owner.set(third)
            controller.v4OwnerRetired(second)
            controller.v4ProofWritten(second, secondEpoch)
            controller.v4ProofWritten(third, firstEpoch)
            assertFalse(controller.status().getBoolean("normalRecoveryConfirmed"))
            active.set(false)
            controller.v4ProofWritten(third, secondEpoch)
            assertFalse(controller.status().getBoolean("normalRecoveryConfirmed"))
        } finally {
            timer.shutdownNow()
            first.close()
            second.close()
            third.close()
        }
    }

    @Test fun predecodeCutsRequireNegotiatedRecoveryAndRetriesDoNotReexecute() {
        val controller = ReceiverVideoIsolation(71, { true }, { null }, { true },
            predecodeSupported = { false })
        val request = command(71, 1, "RECEIVE_DROP")
        val first = controller.setMode(request)
        val retry = controller.setMode(JSONObject(request.toString()))

        assertEquals("unsupported", first.getString("status"))
        assertFalse(first.getBoolean("pending"))
        assertEquals(first.toString(), retry.toString())
        assertTrue(first.getString("detail").contains("negotiated video stream recovery"))
        assertEquals("STALE_SEQUENCE", controller.setMode(command(71, 1, "QUEUE_DROP"))
            .getString("code"))
        assertEquals("INVALID_ARGUMENT", controller.setMode(command(71, 0, "NORMAL"))
            .getString("code"))
    }

    @Test(timeout = 10_000) fun predecodeCutsRetireOnOwnerBeforeRecoveryAndNeverDecodeDependentPictures() {
        for (cut in listOf("RECEIVE_DROP", "QUEUE_DROP")) {
            val decoder = TestDecoder(noOutput = true)
            val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
                PlaybackClock(), { code, detail -> fail("$code: $detail") }, decoder)
            val recovery = CountDownLatch(1)
            val retiredOn = AtomicReference<String>()
            val enabled = AtomicBoolean(true)
            decoder.onClose = { retiredOn.set(Thread.currentThread().name) }
            val controller = ReceiverVideoIsolation(81, { true }, { player }, { enabled.get() && it === player },
                recover = {
                    assertTrue(it.workerRetirementComplete)
                    assertEquals("ScreenCopy-video", retiredOn.get())
                    recovery.countDown()
                    true
                })
            try {
                val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
                val startupInputs = if (cut == "RECEIVE_DROP") 1 else 0
                if (startupInputs == 1) {
                    player.offer(AccessUnit(900_000, byteArrayOf(1), true))
                    step.invoke(player)
                }
                controller.setMode(command(81, 1, cut))
                player.offer(org.screencopy.receiver.media.AccessUnit(1_000_000, byteArrayOf(1), true))
                step.invoke(player)
                assertEquals(cut, controller.status().getString("effectiveMode"))
                assertEquals(startupInputs, decoder.inputCount.get())
                assertEquals(1, checkNotNull(player.isolationSnapshot()).predecodeDiscards)
                assertEquals(1, checkNotNull(player.isolationSnapshot()).dequeuedUnits)
                // The normal packet budget still rejects actual pressure while the cut is active.
                repeat(512) { index ->
                    assertNull(player.tryOffer(org.screencopy.receiver.media.AccessUnit(
                        1_033_333L + index, byteArrayOf(1))))
                }

                assertNotNull(player.tryOffer(org.screencopy.receiver.media.AccessUnit(1_033_900, byteArrayOf(1))))
                enabled.set(false)
                if (cut == "RECEIVE_DROP") {
                    val deadline = controller.status().getString("leaseDeadlineNs").toLong()
                    ReceiverVideoIsolation::class.java.getDeclaredMethod("leaseExpired",
                        Long::class.javaPrimitiveType, Long::class.javaPrimitiveType)
                        .apply { isAccessible = true }.invoke(controller, 1L, deadline)
                } else controller.restore(1)
                assertTrue(controller.status().getBoolean("pending"))
                player.start()
                assertTrue(recovery.await(3, TimeUnit.SECONDS))
                assertEquals(startupInputs, decoder.inputCount.get())
                assertTrue("accepted recovery is not completed recovery", controller.status().getBoolean("pending"))
            } finally {
                player.close()
            }
        }
    }

    @Test(timeout = 10_000) fun handoffConfirmsNormalOnlyAfterNewGenerationRecoveryProof() {
        val timer = ScheduledThreadPoolExecutor(1)
        val first = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> }, TestDecoder(), generation = 1)
        val second = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> }, TestDecoder(), generation = 2)
        val owner = AtomicReference(first)
        val recoveryRequested = CountDownLatch(1)
        val proofObserved = CountDownLatch(1)
        val proof = AtomicBoolean()
        val controller = ReceiverVideoIsolation(82, { true }, owner::get, { it === owner.get() }, timer,
            recover = {
                assertTrue(it.workerRetirementComplete)
                owner.set(second)
                recoveryRequested.countDown()
                true
            }, recovered = { previous ->
                assertEquals(1L, previous)
                if (proof.get()) { proofObserved.countDown(); true } else false
            })
        try {
            controller.setMode(command(82, 1, "QUEUE_DROP"))
            VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(first)
            controller.setMode(command(82, 2, "NORMAL"))
            first.start()
            assertTrue(recoveryRequested.await(3, TimeUnit.SECONDS))
            assertTrue(controller.status().getBoolean("pending"))
            assertFalse(controller.status().getBoolean("normalRecoveryConfirmed"))
            proof.set(true)
            assertTrue(proofObserved.await(3, TimeUnit.SECONDS))
            timer.submit {}.get(3, TimeUnit.SECONDS)
            assertEquals("NORMAL", controller.status().getString("effectiveMode"))
            assertTrue(controller.status().getBoolean("normalRecoveryConfirmed"))
            assertFalse(controller.status().getBoolean("pending"))
            assertNull(second.isolationSnapshot())
        } finally {
            timer.shutdownNow()
            first.close()
            second.close()
        }
    }

    @Test(timeout = 10_000) fun stuckNativeRetirementNeverRequestsReplacementOrClaimsNormal() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val active = AtomicBoolean(true)
        val decoder = TestDecoder().apply {
            onClose = { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
        }
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> }, decoder)
        val controller = ReceiverVideoIsolation(83, active::get, { player }, { it === player },
            recover = { requests.incrementAndGet(); true })
        try {
            player.offer(AccessUnit(1_000_000, byteArrayOf(1), true))
            VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(player)
            controller.setMode(command(83, 1, "RECEIVE_DROP"))
            VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(player)
            controller.restore(1)
            player.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertEquals(0, requests.get())
            ReceiverVideoIsolation::class.java.getDeclaredMethod("transitionTimedOut", Long::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(controller, 2L)
            assertEquals("BLOCKED", controller.status().getString("state"))
            assertEquals("UNKNOWN", controller.status().getString("effectiveMode"))
            assertFalse(player.workerRetirementComplete)
        } finally {
            active.set(false)
            release.countDown()
            player.close()
        }
        assertEquals(0, requests.get())
    }

    @Test(timeout = 10_000) fun timedOutNormalStillRestoresWhenWorkerResumes() {
        val timer = DeadlineTimer()
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> }, TestDecoder())
        val controller = ReceiverVideoIsolation(86, { true }, { player }, { it === player }, timer)
        val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        try {
            controller.setMode(command(86, 1, "DECODE_DROP"))
            player.offer(AccessUnit(1_000_000, byteArrayOf(1), true))
            step.invoke(player)
            controller.restore(1)
            timer.fireDeadline()
            assertEquals("BLOCKED", controller.status().getString("state"))
            assertFalse(controller.status().getBoolean("pending"))
            player.offer(AccessUnit(1_033_333, byteArrayOf(1)))
            step.invoke(player)
            assertEquals("NORMAL", controller.status().getString("effectiveMode"))
            assertEquals("BLOCKED", controller.status().getString("state"))
            assertTrue(controller.status().getBoolean("normalRecoveryConfirmed"))
            assertEquals(IsolationExperimentOutcome.RESTORED, controller.experimentOutcome(1))
            controller.setMode(command(86, 2, "DECODE_DROP"))
            player.offer(AccessUnit(1_066_666, byteArrayOf(1)))
            step.invoke(player)
            ReceiverVideoIsolation::class.java.getDeclaredMethod("transitionApplied",
                Long::class.javaPrimitiveType, String::class.java, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(controller, 2L, "NORMAL", true)
            assertEquals("DECODE_DROP", controller.status().getString("effectiveMode"))
        } finally {
            timer.shutdownNow()
            player.close()
        }
    }

    @Test(timeout = 10_000) fun timedOutPredecodeRetirementRecoversOnlyAfterLateProof() {
        val timer = DeadlineTimer()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requested = CountDownLatch(1)
        val proofObserved = CountDownLatch(1)
        val proof = AtomicBoolean()
        val active = AtomicBoolean(true)
        val first = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> }, TestDecoder().apply {
                onClose = { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
            }, generation = 1)
        val second = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> }, TestDecoder(), generation = 2)
        val owner = AtomicReference(first)
        val controller = ReceiverVideoIsolation(87, active::get, owner::get, { it === owner.get() }, timer,
            recover = { owner.set(second); requested.countDown(); true },
            recovered = {
                if (proof.get()) { proofObserved.countDown(); true } else false
            })
        try {
            controller.setMode(command(87, 1, "QUEUE_DROP"))
            VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(first)
            controller.restore(1)
            first.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            timer.fireDeadline()
            assertEquals("BLOCKED", controller.status().getString("state"))
            assertFalse(controller.status().getBoolean("pending"))
            assertEquals(1L, requested.count)
            release.countDown()
            assertTrue(requested.await(3, TimeUnit.SECONDS))
            assertFalse(controller.status().getBoolean("normalRecoveryConfirmed"))
            proof.set(true)
            assertTrue(proofObserved.await(3, TimeUnit.SECONDS))
            timer.submit {}.get(3, TimeUnit.SECONDS)
            assertEquals("NORMAL", controller.status().getString("effectiveMode"))
            assertEquals("BLOCKED", controller.status().getString("state"))
            assertTrue(controller.status().getBoolean("normalRecoveryConfirmed"))
        } finally {
            active.set(false)
            release.countDown()
            timer.shutdownNow()
            first.close()
            second.close()
        }
    }

    @Test fun receiveCutWaitsForQueuedStartupKeyBeforeValidatingDependentPackets() {
        val decoder = TestDecoder(noOutput = true)
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> }, decoder)
        val controller = ReceiverVideoIsolation(85, { true }, { player }, { it === player })
        val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        try {
            controller.setMode(command(85, 1, "RECEIVE_DROP"))
            step.invoke(player)
            assertTrue(controller.status().getBoolean("pending"))
            assertNull(player.isolationIngress)
            player.offer(AccessUnit(100, byteArrayOf(1), true))
            player.offer(AccessUnit(101, byteArrayOf(1)))
            decoder.inputAvailable = false
            step.invoke(player)
            assertTrue(controller.status().getBoolean("pending"))
            assertNull(player.isolationIngress)
            assertEquals(0, decoder.inputCount.get())
            decoder.inputAvailable = true
            step.invoke(player)
            assertTrue(controller.status().getBoolean("pending"))
            assertNull(player.isolationIngress)
            assertEquals(1, decoder.inputCount.get())
            step.invoke(player)
            val ingress = checkNotNull(player.isolationIngress)
            assertFalse(controller.status().getBoolean("pending"))
            assertTrue(player.receiveIsolationCurrent(ingress))
            assertEquals(1, checkNotNull(player.isolationSnapshot()).predecodeDiscards)
            val noKey = AccessUnit(102, byteArrayOf(1))
            ingress.validate(noKey)
            ingress.validate(noKey.copy(ptsUs = 103))
            assertTrue(assertThrows(org.screencopy.receiver.media.PlaybackException::class.java) {
                ingress.validate(noKey.copy(ptsUs = 102))
            }.message!!.contains("INPUT_PTS"))
            assertThrows(org.screencopy.receiver.media.PlaybackException::class.java) {
                ingress.validate(noKey.copy(ptsUs = -1))
            }
            player.offer(noKey.copy(ptsUs = 102))
            step.invoke(player)
            ingress.validate(noKey.copy(ptsUs = 104))
            assertEquals(1, decoder.inputCount.get())
        } finally { player.close() }
    }

    @Test fun receiveOnlyCoverageRejectsObservedAdmissionsOrDequeuesAfterEmptyBoundary() {
        for (admission in listOf(true, false)) {
            val now = AtomicLong(100)
            val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
                PlaybackClock(now::get), { _, _ -> }, TestDecoder(noOutput = true))
            val controller = ReceiverVideoIsolation(86, { true }, { player }, { it === player })
            val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
            try {
                player.offer(AccessUnit(100, byteArrayOf(1), true))
                step.invoke(player)
                controller.setMode(command(86, 1, "RECEIVE_DROP"))
                step.invoke(player)
                val ingress = checkNotNull(player.isolationIngress)
                val packet = AccessUnit(101, byteArrayOf(1))
                ingress.validate(packet)
                ingress.validated(packet)
                if (admission) assertNull(player.tryOffer(packet))
                ingress.completed(admission = if (admission) true else null, intentional = !admission)
                assertEquals(0, controller.status().getInt("boundaryQueuedUnits"))
                if (admission) {
                    // Keep the worker snapshot clean: admission alone must disqualify coverage.
                    assertEquals(0, controller.status().getLong("queueDequeuedUnits"))
                    assertEquals(1, controller.status().getLong("queueAdmissions"))
                } else {
                    assertEquals("video_validated_receive", controller.status().getString("coverage"))
                    // Exercise the real queue without recording a receive-lane admission.
                    assertNull(player.tryOffer(packet))
                    now.addAndGet(1_000_000_000L)
                    step.invoke(player)
                    assertEquals(1, controller.status().getLong("queueDequeuedUnits"))
                }
                assertFalse(controller.status().getBoolean("receiveTransitionOverlap"))
                assertEquals("unknown", controller.status().getString("coverage"))
                assertTrue(controller.status().isNull("pendingQueueOffers"))
                ingress.validated(packet)
                assertTrue(controller.status().isNull("pendingQueueOffers"))
            } finally { player.close() }
        }
    }

    @Test fun queueCoverageBecomesUnknownOnTransitionOverlap() {
        val now = AtomicLong(100)
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(now::get), { _, _ -> }, TestDecoder(noOutput = true))
        val controller = ReceiverVideoIsolation(87, { true }, { player }, { it === player })
        val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        try {
            player.offer(AccessUnit(100, byteArrayOf(1), true))
            step.invoke(player)
            controller.setMode(command(87, 1, "QUEUE_DROP"))
            step.invoke(player)
            controller.status()
            now.addAndGet(1_000_000_000L)
            player.offer(AccessUnit(101, byteArrayOf(1)))
            step.invoke(player)
            assertEquals("video_validated_receive_queue", controller.status().getString("coverage"))
            controller.ingressOverlap(checkNotNull(player.isolationIngress))
            val overlapped = controller.status()
            assertTrue(overlapped.getBoolean("receiveTransitionOverlap"))
            assertEquals("unknown", overlapped.getString("coverage"))
        } finally { player.close() }
    }

    @Test(timeout = 10_000) fun recoveryExceptionIsVisibleAndLaterTimerProofCannotOverwriteBlockedState() {
        val timer = ScheduledThreadPoolExecutor(1)
        val reported = CountDownLatch(1)
        val event = AtomicReference<String>()
        val proof = AtomicBoolean()
        val requests = AtomicInteger()
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> }, TestDecoder())
        val controller = ReceiverVideoIsolation(84, { true }, { player }, { it === player }, timer,
            recover = { requests.incrementAndGet(); throw IllegalStateException("fixture") },
            recovered = { proof.get() },
            reportFailure = { event.set(it); reported.countDown() })
        try {
            controller.setMode(command(84, 1, "QUEUE_DROP"))
            VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(player)
            controller.setMode(command(84, 2, "NORMAL"))
            player.start()
            assertTrue(reported.await(3, TimeUnit.SECONDS))
            assertTrue(event.get().contains("event=VIDEO_ISOLATION_RECOVERY_FAILED"))
            val blocked = controller.status()
            assertEquals("BLOCKED", blocked.getString("state"))
            assertTrue(blocked.getString("failureDetail").contains("IllegalStateException"))
            assertEquals("UNKNOWN", blocked.getString("effectiveMode"))
            proof.set(true)
            ReceiverVideoIsolation::class.java.getDeclaredMethod("armHandoff",
                Long::class.javaPrimitiveType, VideoPlayer::class.java)
                .apply { isAccessible = true }.invoke(controller, 2L, player)
            val later = timer.schedule(java.util.concurrent.Callable { controller.status() },
                100, TimeUnit.MILLISECONDS).get(3, TimeUnit.SECONDS)
            assertEquals("BLOCKED", later.getString("state"))
            assertFalse(controller.setMode(command(84, 2, "NORMAL")).getBoolean("pending"))
            assertEquals(1, requests.get())
        } finally {
            timer.shutdownNow()
            player.close()
        }
    }

    @Test(timeout = 10_000) fun decodeDropFeedsCodecAndDiscardsPicturesThenRestoresNormal() {
        val decoder = TestDecoder()
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { code, detail -> fail("$code: $detail") }, decoder)
        val controller = ReceiverVideoIsolation(72, { true }, { player }, { it === player })
        val drop = command(72, 1, "DECODE_DROP")
        try {
            assertTrue(controller.setMode(drop).getBoolean("pending"))
            player.start()
            player.offer(org.screencopy.receiver.media.AccessUnit(1_000_000, byteArrayOf(1), true))
            assertTrue("native decoded output did not reach the discard boundary",
                decoder.discarded.await(3, TimeUnit.SECONDS))
            val effective = controller.setMode(JSONObject(drop.toString()))
            assertEquals("accepted", effective.getString("status"))
            assertEquals("DECODE_DROP", effective.getString("effectiveMode"))
            assertEquals("effective", effective.getJSONObject("metrics").getString("state"))
            assertEquals(1, decoder.inputCount.get())

            val restore = command(72, 2, "NORMAL")
            assertTrue(controller.setMode(restore).getBoolean("pending"))
            repeat(3) { index ->
                player.offer(org.screencopy.receiver.media.AccessUnit(1_033_333L + index * 33_333L,
                    byteArrayOf((index + 2).toByte())))
            }
            assertTrue("NORMAL did not resume rendered output", decoder.rendered.await(3, TimeUnit.SECONDS))
            assertEquals("NORMAL", controller.setMode(JSONObject(restore.toString())).getString("effectiveMode"))
        } finally {
            player.close()
        }
    }

    @Test(timeout = 10_000) fun nativeReleaseFailureRemainsAPlaybackFailureAndIsCounted() {
        val decoder = TestDecoder(failRelease = true)
        val failure = CountDownLatch(1)
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> failure.countDown() }, decoder)
        val controller = ReceiverVideoIsolation(73, { true }, { player }, { it === player })
        try {
            controller.setMode(command(73, 1, "DECODE_DROP"))
            player.start()
            player.offer(org.screencopy.receiver.media.AccessUnit(1_000_000, byteArrayOf(1), true))
            assertTrue("codec release failure was suppressed", failure.await(3, TimeUnit.SECONDS))
            assertEquals(1, checkNotNull(player.isolationSnapshot()).releaseFailures)
            assertEquals(1, checkNotNull(player.isolationSnapshot()).nonRenderReleaseAttempts)
            assertEquals(0, checkNotNull(player.isolationSnapshot()).nonRenderReleaseSuccesses)
            assertEquals(1, decoder.releaseAttempts.get())
            val status = controller.setMode(command(73, 1, "DECODE_DROP"))
            assertEquals("UNKNOWN", status.getString("effectiveMode"))
            assertEquals("BLOCKED:WORKER_FAILED", status.getJSONObject("metrics").getString("state"))
        } finally {
            player.close()
        }
    }

    @Test fun progressingDecodeDropDoesNotTripOutputWatchdog() {
        val now = AtomicLong(1_000_000_000L)
        val decoder = TestDecoder()
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(now::get), { code, detail -> fail("$code: $detail") }, decoder)
        try {
            assertTrue(player.requestIsolationMode(VideoPlayer.IsolationMode.DECODE_DROP, { true }) {})
            val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
            repeat(5) { index ->
                player.isolationSnapshot()
                player.offer(org.screencopy.receiver.media.AccessUnit(1_000_000L + index * 33_333,
                    byteArrayOf(1), index == 0))
                step.invoke(player)
                now.addAndGet(1_000_000_000L)
            }
            assertEquals(5, checkNotNull(player.isolationSnapshot()).discardedPictures)
        } finally {
            player.close()
        }
    }

    @Test fun malformedOrEosOutputIsReleasedOnceBeforeFailureDuringCut() {
        for (output in listOf(VideoOutput(1, 1_000_000, -1, 0), VideoOutput(1, -1, 1, 0),
                VideoOutput(1, 1_000_000, 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM))) {
            val decoder = TestDecoder(output = output)
            val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
                PlaybackClock(), { _, _ -> }, decoder)
            try {
                assertTrue(player.requestIsolationMode(VideoPlayer.IsolationMode.DECODE_DROP, { true }) {})
                player.offer(org.screencopy.receiver.media.AccessUnit(1_000_000, byteArrayOf(1), true))
                val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
                assertThrows(java.lang.reflect.InvocationTargetException::class.java) { step.invoke(player) }
                assertEquals(1, decoder.releaseAttempts.get())
            } finally {
                player.close()
            }
        }
    }

    @Test fun codecConfigAndEmptyBuffersAreReleasedButNotCountedAsPictures() {
        for (output in listOf(VideoOutput(1, 1_000_000, 1, MediaCodec.BUFFER_FLAG_CODEC_CONFIG),
                VideoOutput(1, 1_000_000, 0, 0))) {
            val decoder = TestDecoder(output = output)
            val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
                PlaybackClock(), { _, _ -> }, decoder)
            try {
                assertTrue(player.requestIsolationMode(VideoPlayer.IsolationMode.DECODE_DROP, { true }) {})
                player.offer(org.screencopy.receiver.media.AccessUnit(1_000_000, byteArrayOf(1), true))
                VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(player)
                assertEquals(1, decoder.releaseAttempts.get())
                assertEquals(1, checkNotNull(player.isolationSnapshot()).outputBuffers)
                assertEquals(0, checkNotNull(player.isolationSnapshot()).pictures)
                assertEquals(1, checkNotNull(player.isolationSnapshot()).nonRenderReleaseAttempts)
                assertEquals(1, checkNotNull(player.isolationSnapshot()).nonRenderReleaseSuccesses)
            } finally {
                player.close()
            }
        }
    }

    @Test fun writerPublishesCoherentInputAndOutputSnapshotsOnRequest() {
        val now = AtomicLong(100)
        val decoder = TestDecoder()
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(now::get), { code, detail -> fail("$code: $detail") }, decoder)
        val controller = ReceiverVideoIsolation(76, { true }, { player }, { it === player })
        val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        try {
            val command = command(76, 1, "DECODE_DROP")
            controller.setMode(command)
            player.offer(org.screencopy.receiver.media.AccessUnit(1_000_000, byteArrayOf(1, 2), true))
            step.invoke(player)
            val first = controller.setMode(command).getJSONObject("metrics")
            assertEquals("writer_boundary", first.getString("snapshotConsistency"))
            assertEquals(1, first.getLong("codecInputBuffers"))
            assertEquals(1, first.getLong("outputBuffers"))
            assertEquals(1, first.getLong("intentionalDiscards"))
            now.set(1_000_000_250L)
            player.offer(org.screencopy.receiver.media.AccessUnit(1_050_000, byteArrayOf(1, 2, 3)))
            step.invoke(player)
            val second = controller.setMode(command).getJSONObject("metrics")
            assertEquals("video_decode_input_output", second.getString("coverage"))
            assertEquals(2, second.getLong("codecInputBuffers"))
            assertEquals(5, second.getLong("codecInputBytes"))
            assertEquals(3, second.getLong("maxCodecInputBytes"))
            assertEquals(1, second.getLong("codecInputKeyFrames"))
            assertEquals(50_000, second.getLong("maxInputSourcePtsGapUs"))
            assertEquals(2, second.getLong("decodedPictures"))
            assertEquals(2, second.getLong("nonRenderReleaseAttempts"))
            assertEquals(2, second.getLong("nonRenderReleaseSuccesses"))
            assertEquals(5, second.getLong("outputBytes"))
            assertEquals(50_000, second.getLong("maxSourcePtsGapUs"))
            assertEquals("1000000250", second.getString("snapshotAtNs"))
            assertEquals("1000000250", second.getString("lastInputLocalProgressAtNs"))
            assertEquals("1000000250", second.getString("lastLocalProgressAtNs"))
            assertEquals("1000000150", second.getString("maxInputLocalProgressGapNs"))
            assertEquals("1000000150", second.getString("maxOutputLocalProgressGapNs"))
        } finally {
            player.close()
        }
    }

    @Test fun snapshotRequestsAreCoalescedToOnePerSecond() {
        val now = AtomicLong(100)
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(now::get), { code, detail -> fail("$code: $detail") }, TestDecoder())
        val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        try {
            assertTrue(player.requestIsolationMode(VideoPlayer.IsolationMode.DECODE_DROP, { true }) {})
            player.offer(org.screencopy.receiver.media.AccessUnit(1_000_000, byteArrayOf(1), true))
            step.invoke(player)
            val first = checkNotNull(player.isolationSnapshot())
            now.addAndGet(100_000_000L)
            player.offer(org.screencopy.receiver.media.AccessUnit(1_033_333, byteArrayOf(1)))
            step.invoke(player)
            assertSame(first, player.isolationSnapshot())
            now.addAndGet(900_000_000L)
            player.offer(org.screencopy.receiver.media.AccessUnit(1_066_666, byteArrayOf(1)))
            step.invoke(player)
            assertEquals(3, checkNotNull(player.isolationSnapshot()).inputBuffers)
        } finally {
            player.close()
        }
    }

    @Test(timeout = 10_000) fun mediaTransitionNeverSchedulesOrCancelsTimer() {
        val timerThreads = ConcurrentLinkedQueue<String>()
        val leaseScheduled = CountDownLatch(1)
        val schedules = AtomicInteger()
        val leaseDelayNs = AtomicLong()
        val timer = object : ScheduledThreadPoolExecutor(1, { task ->
            Thread(task, "isolation-test-timer").apply { isDaemon = true }
        }) {
            override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
                timerThreads.add(Thread.currentThread().name)
                schedules.incrementAndGet()
                if (Thread.currentThread().name == "isolation-test-timer") {
                    leaseDelayNs.set(unit.toNanos(delay))
                    leaseScheduled.countDown()
                }
                return super.schedule(command, delay, unit)
            }
            override fun remove(task: Runnable): Boolean {
                timerThreads.add(Thread.currentThread().name)
                return super.remove(task)
            }
        }
        timer.removeOnCancelPolicy = true
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { code, detail -> fail("$code: $detail") }, TestDecoder())
        val controller = ReceiverVideoIsolation(78, { true }, { player }, { it === player }, timer)
        val media = Executors.newSingleThreadExecutor { task -> Thread(task, "isolation-test-media") }
        try {
            val drop = command(78, 1, "DECODE_DROP")
            assertTrue(controller.setMode(drop).getBoolean("pending"))
            player.offer(org.screencopy.receiver.media.AccessUnit(1_000_000, byteArrayOf(1), true))
            media.submit {
                VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(player)
            }.get(3, TimeUnit.SECONDS)
            assertEquals("DECODE_DROP", controller.setMode(drop).getString("effectiveMode"))
            repeat(3) { assertEquals("DECODE_DROP", controller.setMode(drop).getString("effectiveMode")) }
            assertEquals(1, schedules.get())
            assertFalse(timerThreads.contains("isolation-test-media"))
            timer.execute {
                ReceiverVideoIsolation::class.java.getDeclaredMethod("transitionTimedOut", Long::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(controller, 1L)
            }
            assertTrue("control timer did not arm the effective lease", leaseScheduled.await(3, TimeUnit.SECONDS))
            assertTrue(leaseDelayNs.get() in 1..30_000_000_000L)
            assertFalse(timerThreads.contains("isolation-test-media"))
            assertTrue(controller.setMode(command(78, 2, "NORMAL")).getBoolean("pending"))
            player.offer(org.screencopy.receiver.media.AccessUnit(1_033_333, byteArrayOf(1)))
            media.submit {
                VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(player)
            }.get(3, TimeUnit.SECONDS)
            assertEquals("NORMAL", controller.setMode(command(78, 2, "NORMAL")).getString("effectiveMode"))
            assertFalse(timerThreads.contains("isolation-test-media"))
        } finally {
            media.shutdownNow()
            timer.shutdownNow()
            player.close()
        }
    }

    @Test(timeout = 10_000) fun staleRestoreDoesNotCancelTimerOnMediaThread() {
        val timerThreads = ConcurrentLinkedQueue<String>()
        val timerRemoved = CountDownLatch(1)
        val timer = object : ScheduledThreadPoolExecutor(1, { task -> Thread(task, "stale-restore-timer") }) {
            override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
                timerThreads.add(Thread.currentThread().name)
                return super.schedule(command, delay, unit)
            }
            override fun remove(task: Runnable): Boolean {
                timerThreads.add(Thread.currentThread().name)
                if (Thread.currentThread().name == "stale-restore-timer") timerRemoved.countDown()
                return super.remove(task)
            }
        }
        timer.removeOnCancelPolicy = true
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { code, detail -> fail("$code: $detail") }, TestDecoder())
        val controller = ReceiverVideoIsolation(79, { true }, { player }, { it === player }, timer)
        val media = Executors.newSingleThreadExecutor { task -> Thread(task, "stale-restore-media") }
        val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        try {
            controller.setMode(command(79, 1, "DECODE_DROP"))
            player.offer(org.screencopy.receiver.media.AccessUnit(1_000_000, byteArrayOf(1), true))
            media.submit { step.invoke(player) }.get(3, TimeUnit.SECONDS)
            assertEquals("DECODE_DROP", controller.status().getString("effectiveMode"))

            controller.restore(1)
            assertTrue(controller.status().getBoolean("pending"))
            // Reserve the transition before the queued request checks current().
            val claim = ReceiverVideoIsolation::class.java.getDeclaredMethod("requestCurrent",
                Long::class.javaPrimitiveType, VideoPlayer::class.java, Long::class.javaObjectType,
                Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            assertEquals(true, claim.invoke(controller, 2L, player, player.generation, true))
            media.submit { step.invoke(player) }.get(3, TimeUnit.SECONDS)

            assertFalse("a stale restore touched the timer on the media thread",
                timerThreads.contains("stale-restore-media"))
            assertEquals("BLOCKED", controller.status().getString("state"))
            assertEquals("UNKNOWN", controller.status().getString("effectiveMode"))
            assertFalse(controller.status().getBoolean("pending"))
            timer.execute {
                ReceiverVideoIsolation::class.java.getDeclaredMethod("transitionTimedOut", Long::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(controller, 2L)
            }
            assertTrue("the control timer did not remove the completed transition",
                timerRemoved.await(3, TimeUnit.SECONDS))
            assertFalse(timerThreads.contains("stale-restore-media"))
        } finally {
            media.shutdownNow()
            timer.shutdownNow()
            player.close()
        }
    }

    @Test(timeout = 10_000) fun readerNeverSeesPartiallyUpdatedWorkerSnapshot() {
        val now = AtomicLong(100)
        val decoder = TestDecoder(blockReleaseAt = 2)
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(now::get), { code, detail -> fail("$code: $detail") }, decoder)
        val controller = ReceiverVideoIsolation(77, { true }, { player }, { it === player })
        val firstPublished = CountDownLatch(1)
        val secondPublished = CountDownLatch(1)
        player.onPlaybackStep = {
            if (decoder.releaseAttempts.get() == 1) firstPublished.countDown()
            if (decoder.releaseAttempts.get() >= 2) secondPublished.countDown()
        }
        try {
            val command = command(77, 1, "DECODE_DROP")
            controller.setMode(command)
            player.start()
            player.offer(org.screencopy.receiver.media.AccessUnit(1_000_000, byteArrayOf(1), true))
            assertTrue(firstPublished.await(3, TimeUnit.SECONDS))
            val first = controller.setMode(command).getJSONObject("metrics")
            assertEquals(1, first.getLong("codecInputBuffers"))
            assertEquals(1, first.getLong("intentionalDiscards"))
            now.addAndGet(1_000_000_000L)
            player.offer(org.screencopy.receiver.media.AccessUnit(1_033_333, byteArrayOf(2)))
            assertTrue(decoder.releaseBlocked.await(3, TimeUnit.SECONDS))
            val during = controller.setMode(command).getJSONObject("metrics")
            assertEquals(1, during.getLong("codecInputBuffers"))
            assertEquals(1, during.getLong("decodedPictures"))
            assertEquals(1, during.getLong("intentionalDiscards"))
            decoder.resumeRelease.countDown()
            assertTrue(secondPublished.await(3, TimeUnit.SECONDS))
            val after = controller.setMode(command).getJSONObject("metrics")
            assertEquals(2, after.getLong("codecInputBuffers"))
            assertEquals(2, after.getLong("decodedPictures"))
            assertEquals(2, after.getLong("intentionalDiscards"))
        } finally {
            decoder.resumeRelease.countDown()
            player.close()
        }
    }

    @Test fun missingDecodeOutputStillTripsWatchdogDuringCut() {
        val now = AtomicLong(1_000_000_000L)
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(now::get), { _, _ -> }, TestDecoder(noOutput = true))
        try {
            assertTrue(player.requestIsolationMode(VideoPlayer.IsolationMode.DECODE_DROP, { true }) {})
            val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
            player.offer(org.screencopy.receiver.media.AccessUnit(1_000_000, byteArrayOf(1), true))
            step.invoke(player)
            now.addAndGet(3_000_000_001L)
            player.offer(org.screencopy.receiver.media.AccessUnit(1_033_333, byteArrayOf(1)))
            val error = assertThrows(java.lang.reflect.InvocationTargetException::class.java) { step.invoke(player) }
            assertEquals(VideoFault.OUTPUT_STALL, (error.cause as VideoPlaybackException).diagnostic.fault)
        } finally {
            player.close()
        }
    }

    @Test fun staleCleanupIsFencedAndWorkerReplacementReportsUnknown() {
        val first = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> }, TestDecoder())
        val second = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> }, TestDecoder())
        val current = AtomicReference(first)
        val controller = ReceiverVideoIsolation(74, { true }, { current.get() }, { it === current.get() })
        val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        fun advance(player: VideoPlayer, pts: Long, key: Boolean = false) {
            player.offer(org.screencopy.receiver.media.AccessUnit(pts, byteArrayOf(1), key))
            step.invoke(player)
        }
        try {
            controller.setMode(command(74, 1, "DECODE_DROP"))
            advance(first, 1_000_000, true)
            controller.setMode(command(74, 2, "NORMAL"))
            advance(first, 1_033_333)
            controller.setMode(command(74, 3, "DECODE_DROP"))
            advance(first, 1_066_666)
            controller.restore(1)
            val active = controller.setMode(command(74, 3, "DECODE_DROP"))
            assertEquals("DECODE_DROP", active.getString("effectiveMode"))
            assertEquals("unknown", active.getJSONObject("metrics").getString("coverage"))
            assertTrue(active.getJSONObject("metrics").getLong("boundaryHeldPictures") > 0)
            assertEquals("writer_boundary", active.getJSONObject("metrics").getString("snapshotConsistency"))

            current.set(second)
            val lost = controller.setMode(command(74, 3, "DECODE_DROP"))
            assertEquals("UNKNOWN", lost.getString("effectiveMode"))
            assertEquals("BLOCKED:OWNER_CHANGED", lost.getJSONObject("metrics").getString("state"))
            controller.restore(3)
            advance(first, 1_099_999)
            assertEquals("NORMAL", controller.setMode(command(74, 3, "DECODE_DROP")).getString("effectiveMode"))
            assertNull(second.isolationSnapshot())
        } finally {
            first.close()
            second.close()
        }
    }

    @Test fun timedOutActivationCannotApplyAfterRestorationIsQueued() {
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> }, TestDecoder())
        val controller = ReceiverVideoIsolation(75, { true }, { player }, { it === player })
        try {
            assertTrue(controller.setMode(command(75, 1, "DECODE_DROP")).getBoolean("pending"))
            ReceiverVideoIsolation::class.java.getDeclaredMethod("transitionTimedOut", Long::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(controller, 1L)
            player.offer(org.screencopy.receiver.media.AccessUnit(1_000_000, byteArrayOf(1), true))
            VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }.invoke(player)
            val retry = controller.setMode(command(75, 1, "DECODE_DROP"))
            assertEquals("NORMAL", retry.getString("effectiveMode"))
            assertEquals("effective", retry.getJSONObject("metrics").getString("state"))
            assertNull(player.isolationSnapshot())
        } finally {
            player.close()
        }
    }

    private fun command(session: Long, sequence: Long, cut: String) =
        JSONObject().put("session", session.toString()).put("sequence", sequence.toString())
            .put("track", 1).put("cut", cut)

    private class DeadlineTimer : ScheduledThreadPoolExecutor(1) {
        private val deadline = AtomicReference<Runnable>()
        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            if (unit.toNanos(delay) == 5_000_000_000L) deadline.set(command)
            return super.schedule(command, delay, unit)
        }
        fun fireDeadline() = checkNotNull(deadline.getAndSet(null)).run()
    }

    private class TestDecoder(private val failRelease: Boolean = false, private val output: VideoOutput? = null,
                              private val noOutput: Boolean = false, private val blockReleaseAt: Int = 0) : VideoDecoder {
        private val outputs = ConcurrentLinkedQueue<VideoOutput>()
        private val nextIndex = AtomicInteger()
        val inputCount = AtomicInteger()
        val releaseAttempts = AtomicInteger()
        val discarded = CountDownLatch(1)
        val rendered = CountDownLatch(1)
        val releaseBlocked = CountDownLatch(1)
        val resumeRelease = CountDownLatch(1)
        var inputAvailable = true
        var onClose: () -> Unit = {}
        var fenceAction: ((() -> Unit) -> Unit)? = null
        var flushAction: () -> Unit = {}
        var failFlush = false
        val operations = LinkedBlockingQueue<String>()
        private var renderedListener: (Long, Long) -> Unit = { _, _ -> }
        override fun renderedStatistics(listener: (Long, Long) -> Unit) { renderedListener = listener }
        fun renderedCallback(ptsUs: Long) = renderedListener(ptsUs, System.nanoTime())
        override fun fenceRenderedCallbacks(drained: () -> Unit) {
            val action = fenceAction
            if (action == null) drained() else action(drained)
        }
        override fun flushForIsolation() {
            operations.add("flush")
            flushAction()
            if (failFlush) error("synthetic flush failure")
            outputs.clear()
        }
        override val description = "test decoder"
        override fun dequeueInput(): Int = if (inputAvailable) 0 else -1
        override fun input(index: Int): ByteBuffer = ByteBuffer.allocate(16)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            inputCount.incrementAndGet()
            if (!noOutput) outputs.add(output ?: VideoOutput(nextIndex.incrementAndGet(), ptsUs, size, 0))
        }
        override fun dequeueOutput(): VideoOutput? = outputs.poll()
        override fun releaseOutput(index: Int, renderAtNs: Long?) {
            operations.add("release:$index")
            val attempt = releaseAttempts.incrementAndGet()
            if (attempt == blockReleaseAt) {
                releaseBlocked.countDown()
                check(resumeRelease.await(3, TimeUnit.SECONDS))
            }
            if (failRelease) error("native release failed")
            if (renderAtNs == null) discarded.countDown() else rendered.countDown()
        }
        override fun close() { onClose() }
    }
}
