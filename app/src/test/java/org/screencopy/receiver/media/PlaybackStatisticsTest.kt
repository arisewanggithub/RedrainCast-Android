package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test

class PlaybackStatisticsTest {
    @Test fun hiddenQueueObservationsAreNotRebuiltAndReopenRequiresNewAdmission() {
        val demand = java.util.concurrent.atomic.AtomicLong(1)
        val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), PlaybackClock(),
            { _, _ -> fail("not started") }, { Output() }).apply { useStatisticsDemand(demand) }
        val field = TrackWorker::class.java.getDeclaredField("queueObservation").apply { isAccessible = true }
        fun observation() = (field.get(player) as java.util.concurrent.atomic.AtomicReference<*>).get()
        try {
            player.offer(AccessUnit(0, ByteArray(4)))
            assertEquals(1, checkNotNull(player.panelQueueStatistics()).entries)
            val initial = checkNotNull(observation())
            demand.set(2)
            player.offer(AccessUnit(1000, ByteArray(4)))
            assertSame(initial, observation())
            demand.set(3)
            assertNull(player.panelQueueStatistics())
            player.offer(AccessUnit(2000, ByteArray(4)))
            assertNotSame(initial, observation())
            assertEquals(3, checkNotNull(player.panelQueueStatistics()).entries)
        } finally { player.close() }
    }

    @Test fun panelDemandStopsAudioObservationsButNotPlaybackOrLiveSummaryAndReopenIsFresh() {
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000_000)
        val demand = java.util.concurrent.atomic.AtomicLong(1)
        val output = Output()
        val clock = PlaybackClock(now::get) { now.addAndGet(it * 1_000_000) }
            .apply { audioExpected = true }
        val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), clock,
            { code, detail -> fail("$code $detail") }, { output }).apply { useStatisticsDemand(demand) }
        val step = AudioPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        val observation = AudioPlayer::class.java.getDeclaredField("audioObservation").apply { isAccessible = true }
        fun feed(index: Int) {
            player.offer(AccessUnit(1_000_000 + index * 20_000L, ByteArray(3840)))
            step.invoke(player)
            output.consume()
            now.addAndGet(20_000_000)
        }
        try {
            feed(0)
            val visible = checkNotNull(observation.get(player))
            assertNotNull(player.audioStatistics)
            demand.set(2)
            assertNull(player.audioStatistics)
            val request = checkNotNull(player.requestAudioSummarySample())
            repeat(10) { feed(it + 1) }
            assertSame("Hidden playback must not allocate panel observations", visible, observation.get(player))
            assertEquals(11 * 960L, player.sourceSubmittedFrames)
            assertTrue(output.samples.isNotEmpty())
            assertTrue(checkNotNull(player.latestAudioSummarySample()).requestId >= request)
            demand.set(3)
            assertNull("Reopening must not reuse the previous observation", player.audioStatistics)
            feed(11)
            assertNotSame(visible, observation.get(player))
            assertNotNull(player.freshAudioStatistics(now.get() / 1_000_000))
        } finally { player.close() }
    }

    @Test fun audioQueueAccepts250msOfRealisticPcmAndReportsActualLimits() {
        for (packetMs in listOf(20, 5)) {
            val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), PlaybackClock(),
                { _, _ -> fail("not started") }, { Output() }).apply { statisticsEnabled = true }
            try {
                val count = 250 / packetMs
                repeat(count + 1) { index ->
                    assertNull(player.tryOffer(AccessUnit(index * packetMs * 1000L,
                        ByteArray(packetMs * 48 * 4))))
                }
                val stats = player.queueStatistics()
                assertEquals(count + 1, stats.entries)
                assertEquals(count * packetMs * 1000L, stats.spanUs)
                assertEquals(250_000L, stats.maximumSpanUs)
                assertEquals(512, stats.maximumEntries)
                val overLimitUs = 250_000L + packetMs * 1000L
                val pressure = checkNotNull(player.tryOffer(AccessUnit(overLimitUs, ByteArray(packetMs * 48 * 4))))
                assertEquals(QueueLimit.PTS, pressure.limit)
                assertEquals(overLimitUs, pressure.spanUs)
                assertEquals(stats.maximumSpanUs, pressure.maxSpanUs)
                assertEquals(stats.maximumEntries, pressure.maxPackets)
            } finally { player.close() }
        }
    }

    @Test fun audioQueueConfigurationAndIndependentSafetyCapsRemainEnforced() {
        fun player(span: Long = DEFAULT_AUDIO_QUEUE_SPAN_US) =
            testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), PlaybackClock(),
                { _, _ -> fail("not started") }, { Output() }, audioQueueSpanUs = span)
        player(2_000_000).use {
            assertNull(it.tryOffer(AccessUnit(0, ByteArray(1))))
            assertNull(it.tryOffer(AccessUnit(2_000_000, ByteArray(1))))
            assertEquals(QueueLimit.PTS, checkNotNull(it.tryOffer(AccessUnit(2_000_001, ByteArray(1)))).limit)
            assertEquals(2_000_000L, it.queueStatistics().maximumSpanUs)
        }

        player().use {
            repeat(512) { _ -> assertNull(it.tryOffer(AccessUnit(0, ByteArray(1)))) }
            val pressure = checkNotNull(it.tryOffer(AccessUnit(0, ByteArray(1))))
            assertEquals(QueueLimit.PACKETS, pressure.limit)
            assertEquals(512, pressure.maxPackets)
        }
        player().use {
            repeat(4) { _ -> assertNull(it.tryOffer(AccessUnit(0, ByteArray(256 * 1024)))) }
            val pressure = checkNotNull(it.tryOffer(AccessUnit(0, ByteArray(1))))
            assertEquals(QueueLimit.BYTES, pressure.limit)
            assertEquals(1024 * 1024, pressure.maxBytes)
        }
    }

    @Test fun audioQueueAcceptsTwoSecondsOfRealisticPcmPacketStarts() {
        for (packetMs in listOf(5, 20)) {
            testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), PlaybackClock(),
                { _, _ -> fail("not started") }, { Output() }, audioQueueSpanUs = 2_000_000).use { player ->
                repeat(2000 / packetMs + 1) { index ->
                    assertNull(player.tryOffer(AccessUnit(index * packetMs * 1000L,
                        ByteArray(packetMs * 48 * 4))))
                }
                assertEquals(QueueLimit.PTS, checkNotNull(player.tryOffer(
                    AccessUnit(2_000_001, ByteArray(1)))).limit)
            }
        }
    }

    @Test fun audioQueueAccepts250msOfOpusPacketStarts() {
        val player = testAudioPlayer(AudioFormat("opus", 48000, 2, byteArrayOf()), PlaybackClock(),
            { _, _ -> fail("not started") }, { Output() }, opusFactory = {
                object : OpusPacketDecoder {
                    override fun decode(packet: ByteArray) = ShortArray(1920)
                    override fun close() {}
                }
            })
        try {
            repeat(13) { index ->
                assertNull(player.tryOffer(AccessUnit(index * 20_000L, ByteArray(200))))
            }
            val pressure = checkNotNull(player.tryOffer(AccessUnit(260_000, ByteArray(200))))
            assertEquals(QueueLimit.PTS, pressure.limit)
            assertEquals(260_000L, pressure.spanUs)
            assertEquals(13, player.queuedPackets())
        } finally { player.close() }
    }

    @Test fun cachedAudioObservationExpiresWhileNativeWriteIsBlockedWithoutQueryingIt() {
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000_000)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val native = Output()
        val output = object : AudioOutput by native {
            override fun write(samples: ShortArray, offset: Int, count: Int): Int {
                entered.countDown()
                check(release.await(3, java.util.concurrent.TimeUnit.SECONDS))
                return 0
            }
        }
        val clock = PlaybackClock(now::get) { now.addAndGet(it * 1_000_000) }
            .apply { audioExpected = true }
        val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), clock,
            { code, detail -> failures.add("$code $detail") }, { output }).apply { statisticsEnabled = true }
        try {
            player.offer(AccessUnit(1_000_000, ByteArray(3840)))
            player.start()
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val observedAt = now.get() / 1_000_000
            val queries = native.queries
            val cached = checkNotNull(player.freshAudioStatistics(observedAt))
            assertSame(cached, player.freshAudioStatistics(observedAt + 1000))
            assertNull(player.freshAudioStatistics(observedAt + 1001))
            assertEquals(queries, native.queries)
            assertTrue(failures.toString(), failures.isEmpty())
        } finally {
            release.countDown()
            player.close()
        }
    }

    @Test fun staleSnapshotRetainsHistoricalTotalsButNeverInventsLiveRatesOrNativeHealth() {
        val sampler = PlaybackStatisticsSampler()
        sampler.sample(1000, input(count = 1))
        val sampled = sampler.sample(2000, input(count = 61, observedMs = 2000))
        assertSame(sampled, sampled.forDisplay(4500))
        val stale = sampled.forDisplay(4501)
        assertEquals(61L, stale.input.video?.decoded)
        assertEquals("Statistics stale (2501 ms)", stale.input.state)
        assertEquals(2511L, stale.input.controlAgeMs)
        assertNull(stale.input.audio)
        assertNull(stale.input.videoQueue)
        assertNull(stale.input.rttMs)
        assertNull(stale.rxFps)
        assertNull(stale.decodedFps)
        assertNull(stale.presentedFps)
    }

    @Test fun enablingStatisticsPreservesAllSourceSamplesAndDoesNotAddNativeTimingQueries() {
        fun run(enabled: Boolean): Triple<ShortArray, Long, Int> {
            val now = java.util.concurrent.atomic.AtomicLong(1_000_000_000)
            val output = Output()
            val clock = PlaybackClock(now::get) { now.addAndGet(it * 1_000_000) }
                .apply { audioExpected = true }
            val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), clock,
                { code, detail -> fail("$code $detail") }, { output }).apply { statisticsEnabled = enabled }
            val step = AudioPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
            try {
                repeat(100) { index ->
                    val bytes = java.nio.ByteBuffer.allocate(3840).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    repeat(1920) { bytes.putShort((index * 1920 + it).toShort()) }
                    player.offer(AccessUnit(1_000_000 + index * 20_000L, bytes.array()))
                    step.invoke(player)
                    output.consume()
                    now.addAndGet(20_000_000)
                    clock.currentUs()
                }
                assertEquals(96000L, player.sourceSubmittedFrames)
                assertEquals(enabled, player.audioStatistics != null)
                return Triple(output.samples.toShortArray(), player.sourceSubmittedFrames, output.queries)
            } finally { player.close() }
        }
        val baseline = run(false)
        val observed = run(true)
        assertArrayEquals(baseline.first, observed.first)
        assertEquals(baseline.second, observed.second)
        assertEquals("Statistics must not add native timing queries", baseline.third, observed.third)
    }

    @Test fun cachedPlayedSourceReadsNeverQueryNativeOutputOrAdvanceTheSourceClock() {
        var now = 0L
        var queries = 0
        val clock = PlaybackClock({ now }, { now += it * 1_000_000 }).apply {
            audioExpected = true
        }
        assertNull(clock.cachedPlayedAudioSource())
        clock.prepareAudio(TrimmedAudio(0, 960, 1_000_000))
        now = 50_000_000
        clock.anchorAudio(1_000_000, 48000) { queries++; 10_000 }
        clock.audioWritten(20_000)
        assertNull(clock.cachedPlayedAudioSource())
        assertEquals(1_010_000L, clock.currentUs())
        val observation = checkNotNull(clock.cachedPlayedAudioObservation())
        assertEquals(1_010_000L, observation.ptsUs)
        assertEquals(now, observation.observedAtNs)
        assertEquals(1, queries)
        now += 90_000_000
        repeat(100) {
            assertEquals(1_010_000L, clock.cachedPlayedAudioSource())
            assertSame("Reading a cache must not refresh its observation time", observation, clock.cachedPlayedAudioObservation())
        }
        assertEquals(1, queries)
        clock.detachAudio()
        assertNull(clock.cachedPlayedAudioSource())
        assertNull(clock.cachedPlayedAudioObservation())
    }

    private fun input(generation: Long = 1, epoch: Long = 1, count: Long = 0, audio: Boolean = true,
        observedMs: Long = 1000) =
        PlaybackStatisticsInput(7, generation, epoch, "Playing", "h264", if (audio) "raw" else null,
            1920, 1080, 60, 8_000_000, if (audio) 192000 else null, 90, "auto",
            count, count, count * 1000, count * 100,
            VideoStatistics(count, count, count / 10, count, if (count > 0) 1_100_000 else null, observedMs * 1_000_000),
            if (audio) AudioStatistics(20.0, 50.0, 40.0, count.toDouble(), count / 2.0,
                1_000_000, 150.0, observedMs * 1_000_000) else null,
            EncodedQueueStatistics(1, 1000, 20000, 5, 8 * 1024 * 1024), null, null, 10)

    @Test fun firstSampleIsUnknownThenRollingDeltasAllowGenuineIdleZero() {
        val sampler = PlaybackStatisticsSampler()
        assertNull(sampler.sample(1000, input()).rxFps)
        val snapshot = sampler.sample(2000, input(count = 60, observedMs = 2000))
        assertEquals(60.0, snapshot.rxFps!!, 0.0)
        assertEquals(60.0, snapshot.presentedFps!!, 0.0)
        assertEquals(0.48, snapshot.videoMbps!!, 0.00001)
        assertEquals(600.0 / 66, snapshot.recentSkippedPercent!!, 0.00001)
        assertEquals(60.0, snapshot.recentSilenceMs!!, 0.0)
        assertEquals(0.0, sampler.sample(3000, input(count = 60)).rxFps!!, 0.0)
    }

    @Test fun silenceAndDiscardKeepTheirLastPositiveIncreaseIndependentlyAcrossIdleSamples() {
        val sampler = PlaybackStatisticsSampler()
        val owner = Any()
        fun sample(at: Long, silence: Double, discard: Double) = sampler.sample(at,
            input().copy(audio = checkNotNull(input().audio).copy(silenceMs = silence, discardedMs = discard)),
            audioOwner = owner)
        fun field(snapshot: PlaybackStatisticsSnapshot, id: String) =
            PlaybackStatisticsText.display(snapshot, 1, 1).audio.single { it.id == id }.value
        val first = sample(1000, 465.0, 10.0)
        assertNull(first.recentSilenceMs)
        assertNull(first.recentDiscardedMs)
        assertEquals("465.0 (last N/A) ms", field(first, "insertedSilence"))
        val idle = sample(2000, 465.0, 10.0)
        assertNull(idle.recentSilenceMs)
        assertNull(idle.recentDiscardedMs)
        assertEquals("10.0 (last N/A) ms", field(idle, "discardedPcm"))
        val increase = sample(3000, 470.0, 10.0)
        assertEquals(5.0, increase.recentSilenceMs!!, 0.0)
        assertNull(increase.recentDiscardedMs)
        assertEquals("470.0 (last +5.0) ms", field(increase, "insertedSilence"))
        val discard = sample(4000, 470.0, 12.5)
        assertEquals(5.0, discard.recentSilenceMs!!, 0.0)
        assertEquals(2.5, discard.recentDiscardedMs!!, 0.0)
        assertEquals("12.5 (last +2.5) ms", field(discard, "discardedPcm"))
        repeat(5) { index ->
            val held = sample(5000L + index * 1000, 470.0, 12.5)
            assertEquals(5.0, held.recentSilenceMs!!, 0.0)
            assertEquals(2.5, held.recentDiscardedMs!!, 0.0)
            assertEquals("470.0 (last +5.0) ms", field(held, "insertedSilence"))
        }
        val next = sample(10_000, 471.0, 12.5)
        assertEquals(1.0, next.recentSilenceMs!!, 0.0)
        assertEquals(2.5, next.recentDiscardedMs!!, 0.0)
        val small = sample(11_000, 471.02, 12.5)
        assertEquals(0.02, small.recentSilenceMs!!, 0.000001)
        assertEquals("471.0 (last +<0.1) ms", field(small, "insertedSilence"))
        assertEquals("471.0 (last +<0.1) ms", field(sample(12_000, 471.02, 12.5), "insertedSilence"))
        val stale = next.forDisplay(12_501)
        assertNull(stale.recentSilenceMs)
        assertNull(stale.recentDiscardedMs)
        assertEquals("N/A", field(stale, "insertedSilence"))
        assertEquals("N/A", field(stale, "discardedPcm"))
        assertEquals(5.0, increase.forDisplay(5500).recentSilenceMs!!, 0.0)
    }

    @Test fun audioIncreasesResetForInstanceOwnerCodecRegressionsAndExplicitReset() {
        fun source(silence: Double = 20.0, discard: Double = 15.0, epoch: Long = 1, codec: String? = "raw") =
            input(epoch = epoch).copy(audioCodec = codec, audio = checkNotNull(input().audio)
                .copy(silenceMs = silence, discardedMs = discard))
        fun assertUnknown(snapshot: PlaybackStatisticsSnapshot) {
            assertNull(snapshot.recentSilenceMs)
            assertNull(snapshot.recentDiscardedMs)
            val model = PlaybackStatisticsText.display(snapshot, 1, 1)
            assertTrue(model.audio.single { it.id == "insertedSilence" }.value.endsWith("(last N/A) ms"))
            assertTrue(model.audio.single { it.id == "discardedPcm" }.value.endsWith("(last N/A) ms"))
        }
        for (transition in listOf("epoch", "codec", "owner", "silence regression", "discard regression", "session", "reset")) {
            val sampler = PlaybackStatisticsSampler()
            val owner = Any()
            sampler.sample(1000, source(10.0, 10.0), audioOwner = owner)
            val positive = sampler.sample(2000, source(), audioOwner = owner)
            assertEquals(10.0, positive.recentSilenceMs!!, 0.0)
            assertEquals(5.0, positive.recentDiscardedMs!!, 0.0)
            if (transition == "reset") sampler.reset()
            val next = when (transition) {
                "epoch" -> source(epoch = 2)
                "codec" -> source(codec = "opus")
                "silence regression" -> source(silence = 1.0)
                "discard regression" -> source(discard = 1.0)
                "session" -> source().copy(session = 8)
                else -> source()
            }
            val nextOwner = if (transition == "owner") Any() else owner
            val unknown = sampler.sample(3000, next, audioOwner = nextOwner)
            assertUnknown(unknown)
            val newIncrease = sampler.sample(4000, next.copy(audio = next.audio?.copy(
                silenceMs = checkNotNull(next.audio).silenceMs + 2, discardedMs = checkNotNull(next.audio).discardedMs + 3)),
                audioOwner = nextOwner)
            assertEquals(2.0, newIncrease.recentSilenceMs!!, 0.0)
            assertEquals(3.0, newIncrease.recentDiscardedMs!!, 0.0)
        }
    }

    @Test fun absentAudioClearsDisplayButAnUnchangedOwnerCanResumeLastPositiveIncrease() {
        val sampler = PlaybackStatisticsSampler()
        val owner = Any()
        fun source(silence: Double, discard: Double) = input().copy(audio = checkNotNull(input().audio)
            .copy(silenceMs = silence, discardedMs = discard))
        sampler.sample(1000, source(10.0, 10.0), audioOwner = owner)
        val positive = sampler.sample(2000, source(15.0, 12.0), audioOwner = owner)
        assertEquals(5.0, positive.recentSilenceMs!!, 0.0)
        val absent = sampler.sample(3000, input().copy(audio = null), audioOwner = owner)
        assertNull(absent.recentSilenceMs)
        assertNull(absent.recentDiscardedMs)
        assertEquals("N/A", PlaybackStatisticsText.display(absent, 1, 1).audio.single { it.id == "insertedSilence" }.value)
        val returned = sampler.sample(4000, source(15.0, 12.0), audioOwner = owner)
        assertEquals(5.0, returned.recentSilenceMs!!, 0.0)
        assertEquals(2.0, returned.recentDiscardedMs!!, 0.0)
        sampler.sample(5000, input().copy(audio = null), audioOwner = Any())
        val replacement = sampler.sample(6000, source(15.0, 12.0), audioOwner = owner)
        assertNull(replacement.recentSilenceMs)
        assertNull(replacement.recentDiscardedMs)
    }

    @Test fun audioBitrateDisplaysKbpsWhileVideoAndConfiguredVideoRemainMbps() {
        fun field(snapshot: PlaybackStatisticsSnapshot, id: String) =
            PlaybackStatisticsText.display(snapshot, 1080, 1920).let { model ->
                (model.video + model.audio).single { it.id == id }.value
            }
        val sampler = PlaybackStatisticsSampler()
        val first = sampler.sample(1000, input())
        assertNull(first.audioMbps)
        assertEquals("N/A", field(first, "audioBitrate"))
        val snapshot = sampler.sample(2000, input(count = 60).copy(audioBytes = 16_000))
        assertEquals(0.128, checkNotNull(snapshot.audioMbps), 0.00001)
        assertEquals(0.48, checkNotNull(snapshot.videoMbps), 0.00001)
        assertEquals("128.0 kbps", field(snapshot, "audioBitrate"))
        assertEquals("0.5 Mbps", field(snapshot, "videoBitrate"))
        assertEquals("8.0 Mbps", field(snapshot, "configuredBitrate"))
        assertTrue(PlaybackStatisticsText.format(snapshot, 1080, 1920).contains("Audio bitrate: 128.0 kbps"))
        assertEquals("0.0 kbps", field(snapshot.copy(audioMbps = 0.0), "audioBitrate"))
        assertEquals("0.8 kbps", field(snapshot.copy(audioMbps = 0.0008), "audioBitrate"))
        assertEquals("1.3 kbps", field(snapshot.copy(audioMbps = 0.00126), "audioBitrate"))
        assertEquals("N/A", field(snapshot.copy(audioMbps = null), "audioBitrate"))
        assertEquals("N/A", field(snapshot.forDisplay(4501), "audioBitrate"))
        assertEquals("N/A", field(snapshot.forDisplay(4501), "videoBitrate"))
        assertEquals("8.0 Mbps", field(snapshot.forDisplay(4501), "configuredBitrate"))
        val configured = snapshot.copy(input = snapshot.input.copy(configuredVideoBps = 1_500_000))
        assertEquals("1.5 Mbps", field(configured, "configuredBitrate"))
        assertEquals("N/A", field(configured.copy(input = configured.input.copy(configuredVideoBps = 0)), "configuredBitrate"))
    }

    @Test fun uncappedCaptureLimitIsNotShownAsZeroFpsOrAsMeasuredThroughput() {
        val snapshot = PlaybackStatisticsSampler().sample(1000, input().copy(requestedFps = 0))
        val display = PlaybackStatisticsText.display(snapshot, 1080, 1920)
        assertEquals("Uncapped", display.video.first { it.id == "captureLimit" }.value)
        assertNull(snapshot.rxFps)
    }

    @Test fun audioOnlyStatisticsShowVideoAsUnavailableRatherThanZero() {
        val source = input(count = 4).copy(videoCodec = "", encodedWidth = null, encodedHeight = null,
            requestedFps = 0, configuredVideoBps = 0, receivedVideo = 0, videoBytes = 0,
            video = null, videoQueue = null, videoEnabled = false, audioCodec = "raw")
        val snapshot = PlaybackStatisticsSampler().sample(1000, source)
        assertNull(snapshot.rxFps)
        assertNull(snapshot.decodedFps)
        assertNull(snapshot.presentedFps)
        assertNull(snapshot.videoMbps)
        val display = PlaybackStatisticsText.display(snapshot, 1080, 1920)
        assertEquals("N/A", display.kpis.first { it.id == "receivedFps" }.value)
        assertEquals("N/A", display.kpis.first { it.id == "decodedFps" }.value)
        assertEquals("N/A", display.kpis.first { it.id == "presentedFps" }.value)
        assertEquals("N/A", display.video.first { it.id == "videoCodec" }.value)
        assertEquals("N/A", display.video.first { it.id == "encodedSize" }.value)
        assertEquals("N/A", display.video.first { it.id == "captureLimit" }.value)
        assertEquals("N/A", display.video.first { it.id == "videoBitrate" }.value)
    }

    @Test fun skippedPercentageUsesActualPresentedPlusSkippedRatherThanDecodedOrReceived() {
        val sampler = PlaybackStatisticsSampler()
        sampler.sample(1000, input())
        val snapshot = sampler.sample(2000, input(count = 200).copy(video = VideoStatistics(100, 80, 30, 70, 1_100_000)))
        assertEquals(30.0, snapshot.recentSkippedPercent!!, 0.0)
        assertEquals(80.0, snapshot.submittedFps!!, 0.0)
        assertEquals(3000.0 / 110, snapshot.recentRendererDiscardPercent!!, 0.00001)
    }

    @Test fun rendererDecisionsDoNotDependOnCallbackAvailabilityOrArrivalWindow() {
        val sampler = PlaybackStatisticsSampler()
        fun video(now: Long, decoded: Long, submitted: Long, discarded: Long, callbacks: Long?) =
            sampler.sample(now, input().copy(video = VideoStatistics(decoded, submitted, discarded, callbacks, null)))
        video(1000, 0, 0, 0, null)
        val noCallbacks = video(2000, 19, 12, 3, null)
        assertNull(noCallbacks.presentedFps)
        assertEquals(19.0, noCallbacks.decodedFps!!, 0.0)
        assertEquals(12.0, noCallbacks.submittedFps!!, 0.0)
        assertEquals(20.0, noCallbacks.recentRendererDiscardPercent!!, 0.0)
        assertNull(video(3000, 19, 12, 3, 5).recentRendererDiscardPercent)
        val callbackOnly = video(4000, 19, 12, 3, 12)
        assertEquals(7.0, callbackOnly.presentedFps!!, 0.0)
        assertEquals(0.0, callbackOnly.submittedFps!!, 0.0)
        assertNull(callbackOnly.recentRendererDiscardPercent)
        assertNull(video(4000, 20, 13, 3, 12).recentRendererDiscardPercent)
        assertEquals(0.0, video(5000, 21, 14, 3, 12).recentRendererDiscardPercent!!, 0.0)
        val discardedOnly = video(6000, 22, 14, 4, 12)
        assertEquals(100.0, discardedOnly.recentRendererDiscardPercent!!, 0.0)
        assertNull(discardedOnly.forDisplay(8501).recentRendererDiscardPercent)
        assertNull(discardedOnly.forDisplay(8501).submittedFps)
        val newGeneration = sampler.sample(7000, input(generation = 2, count = 100))
        assertNull(newGeneration.recentRendererDiscardPercent)
        assertNull(newGeneration.submittedFps)
    }

    @Test fun epochsGenerationsCounterRegressionsAndHiddenResetNeverAverageAcrossBaselines() {
        val sampler = PlaybackStatisticsSampler()
        sampler.sample(1000, input(count = 10))
        assertNull(sampler.sample(2000, input(generation = 2, count = 20)).rxFps)
        assertEquals(10.0, sampler.sample(3000, input(generation = 2, epoch = 2, count = 30)).rxFps!!, 0.0)
        assertNull(sampler.sample(4000, input(generation = 2, epoch = 2, count = 1)).rxFps)
        sampler.reset()
        assertNull(sampler.sample(5000, input(count = 50)).rxFps)
    }

    @Test fun replacementWorkersDoNotReuseOutputBaselinesWithinTheSameGeneration() {
        val sampler = PlaybackStatisticsSampler()
        val video = Any()
        val audio = Any()
        sampler.sample(1000, input(count = 10), video, audio)
        val replacement = sampler.sample(2000, input(count = 20), Any(), Any())
        assertNull(replacement.decodedFps)
        assertNull(replacement.presentedFps)
        assertNull(replacement.recentSkippedPercent)
        assertNull(replacement.submittedFps)
        assertNull(replacement.recentRendererDiscardPercent)
        assertNull(replacement.recentSilenceMs)
        assertNull(replacement.recentDiscardedMs)
        assertEquals(10.0, checkNotNull(replacement.rxFps), 0.0)
    }

    @Test fun unavailableAudioAndRenderedCallbacksAreHonestAndLabelsDoNotClaimLatencyOrNetworkLoss() {
        val sampler = PlaybackStatisticsSampler()
        val first = input(audio = false).copy(video = VideoStatistics(1, 1, 0, null, null))
        sampler.sample(1000, first)
        val snapshot = sampler.sample(2000, first)
        assertNull(snapshot.presentedFps)
        assertNull(snapshot.audioMbps)
        val text = PlaybackStatisticsText.format(snapshot, 1080, 1920)
        assertTrue(text.contains("N/A"))
        assertTrue(text.contains("not network loss"))
        assertTrue(text.contains("Video generation"))
        val model = PlaybackStatisticsText.display(snapshot, 1080, 1920)
        assertEquals("N/A", model.connections.last().rtt)
        assertEquals("Off", model.audio.first().value)
        assertEquals(listOf("state"), model.footer.map { it.id })
        assertEquals("Video generation", model.video.first { it.id == "generation" }.label)
        assertEquals("1", model.video.first { it.id == "scheduledFrames" }.value)
        assertEquals("Audio instance", model.audio.first { it.id == "audioEpoch" }.label)
        assertEquals("N/A", model.audio.first { it.id == "devicePlayed" }.value)
        assertTrue((model.video + model.audio + model.footer).none { it.id in setOf("playbackEpoch", "occluded") })
    }

    @Test fun commonLabelOrderFieldIdsUnitsAndNullSemanticsMatchGoldenDisplayManifest() {
        val fixture = javaClass.getResourceAsStream("/playback-statistics-display.json")!!.use {
            org.screencopy.receiver.protocol.StrictJson.decode(it.readBytes())
        }
        val model = PlaybackStatisticsText.display(PlaybackStatisticsSampler().sample(1000, input()), 1080, 1920)
        assertEquals(3, fixture.getInt("displayContractVersion"))
        assertFalse(fixture.getBoolean("wireContractChanged"))
        assertEquals(fixture.getString("header"), model.header)
        for ((group, fields) in listOf("kpis" to model.kpis, "totals" to model.totals,
            "video" to model.video, "audio" to model.audio, "footer" to model.footer,
            "diagnostics" to model.diagnostics)) {
            val expected = fixture.getJSONArray(group)
            assertEquals(expected.length(), fields.size)
            fields.forEachIndexed { index, field ->
                assertEquals(expected.getJSONObject(index).getString("id"), field.id)
                assertEquals(expected.getJSONObject(index).getString("label"), field.label)
                val entry = expected.getJSONObject(index)
                assertTrue(entry.optString("unit").isNotEmpty() || entry.optString("meaning").isNotEmpty())
            }
        }
        assertEquals(listOf("Channel", "Packets", "Span", "Size", "Last activity"), model.connectionHeaders)
        assertEquals(fixture.getString("connectionTitle"), model.connectionTitle)
        val visible = PlaybackStatisticsText.display(PlaybackStatisticsSampler().sample(1000, input().copy(rttMs = 0)), 1, 1)
        assertEquals((0 until fixture.getJSONArray("connectionHeaders").length()).map {
            fixture.getJSONArray("connectionHeaders").getString(it)
        }, visible.connectionHeaders)
        assertEquals(listOf("Video", "Audio", "Control"), model.connections.map { it.channel })
        assertEquals("Silence/discard: total (last positive increase)", model.notes.first())
        assertEquals(model.notes.first(), fixture.getJSONObject("semantics").getJSONArray("notes").getString(1))
        assertTrue(fixture.getJSONObject("semantics").getString("audioDeltaFormat").contains("total (last +increase) ms"))
        assertEquals("H.264", model.video.first().value)
        assertTrue(model.video.none { it.id == "networkLoss" })
        assertEquals("60 FPS", model.video.first { it.id == "captureLimit" }.value)
        for ((id, unit) in listOf("videoBitrate" to "payload Mbps", "configuredBitrate" to "configured video Mbps",
            "audioBitrate" to "payload kbps")) {
            val group = if (id == "audioBitrate") "audio" else "video"
            val entries = fixture.getJSONArray(group)
            assertEquals(unit, (0 until entries.length()).map { entries.getJSONObject(it) }
                .single { it.getString("id") == id }.getString("unit"))
        }
        val sharedFixture = javaClass.getResourceAsStream("/playback-statistics-display-contract.json")!!.use {
            org.screencopy.receiver.protocol.StrictJson.decode(it.readBytes())
        }
        assertEquals(listOf("Channel", "Queued", "Span", "Safety caps", "Last activity", "RTT"),
            (0 until sharedFixture.getJSONObject("connections").getJSONArray("columns").length()).map {
                sharedFixture.getJSONObject("connections").getJSONArray("columns").getString(it)
            })
        val shared = sharedFixture.getJSONArray("groups")
        val sharedVideo = shared.getJSONObject(0).getJSONArray("fields")
        val sharedAudio = shared.getJSONObject(1).getJSONArray("fields")
        fun sharedUnit(fields: org.json.JSONArray, id: String) = (0 until fields.length())
            .map { fields.getJSONObject(it) }.single { it.getString("id") == id }.getString("unit")
        assertEquals("Mbps", sharedUnit(sharedVideo, "videoBitrate"))
        assertEquals("Mbps", sharedUnit(sharedVideo, "configuredVideoBitrate"))
        assertEquals("kbps", sharedUnit(sharedAudio, "audioBitrate"))
        assertEquals(model.notes.first(), sharedFixture.getJSONArray("notes").getString(1))
        for (index in 5..6) assertTrue(sharedAudio.getJSONObject(index).getString("meaning").contains("last positive"))
        for ((raw, label) in listOf("h265" to "H.265 (HEVC)", "av1" to "AV1")) {
            val display = PlaybackStatisticsText.display(PlaybackStatisticsSampler().sample(1000, input().copy(videoCodec = raw)), 1, 1)
            assertEquals(label, display.video.first().value)
        }
        for ((raw, label) in listOf("raw" to "PCM", "pcm" to "PCM", "opus" to "Opus", "aac" to "AAC")) {
            val display = PlaybackStatisticsText.display(PlaybackStatisticsSampler().sample(1000, input().copy(audioCodec = raw)), 1, 1)
            assertEquals(label, display.audio.first().value)
        }
    }

    @Test fun renderTargetAndDisplayOutputNeverBorrowEncodedOrAppViewDimensions() {
        val snapshot = PlaybackStatisticsSampler().sample(1000, input().copy(encodedWidth = 2496, encodedHeight = 1664))
        val unknown = PlaybackStatisticsText.display(snapshot, 1920, 1080)
        assertTrue(unknown.video.none { it.id == "renderTarget" })
        assertEquals("N/A", unknown.diagnostics.first { it.id == "renderTarget" }.value)
        assertEquals("N/A", unknown.video.first { it.id == "displayOutput" }.value)
        assertTrue(unknown.video.none { it.id == "receiverCanvas" })
        assertEquals("1920 × 1080 px", unknown.diagnostics.first { it.id == "receiverCanvas" }.value)
        val active4k = PlaybackStatisticsText.display(snapshot, 1920, 1080,
            PlaybackDisplayMeasurements(displayOutput = PixelDimensions(3840, 2160)))
        assertEquals("3840 × 2160 px", active4k.video.first { it.id == "displayOutput" }.value)
        assertTrue(active4k.video.none { it.id == "renderTarget" })
        assertEquals("N/A", active4k.diagnostics.first { it.id == "renderTarget" }.value)
        assertEquals("2496 × 1664", active4k.video.first { it.id == "encodedSize" }.value)
        val measured = PlaybackStatisticsText.display(snapshot, 1920, 1080,
            PlaybackDisplayMeasurements(renderTarget = PixelDimensions(2560, 1440),
                displayOutput = PixelDimensions(3840, 2160)))
        assertTrue(measured.video.none { it.id == "renderTarget" })
        assertEquals("2560 × 1440 px", measured.diagnostics.first { it.id == "renderTarget" }.value)
        assertEquals("3840 × 2160 px", measured.video.first { it.id == "displayOutput" }.value)
        assertTrue(active4k.diagnostics.last().value.contains("not scanout proof"))
    }

    @Test fun displayRefreshUsesOnlyValidReportedModeRate() {
        val snapshot = PlaybackStatisticsSampler().sample(1000, input())
        fun value(rate: Float?) = PlaybackStatisticsText.display(snapshot, 1, 1,
            PlaybackDisplayMeasurements(displayRefreshHz = rate)).video.first { it.id == "displayRefreshHz" }.value
        assertEquals("59.94 Hz", value(59.94f))
        assertEquals("120.00 Hz", value(120f))
        for (rate in listOf(null, 0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY))
            assertEquals("N/A", value(rate))
    }

    @Test fun experimentalVideoClockRowDistinguishesSchedulingFromNegotiation() {
        fun value(state: VideoClockStatus?) = PlaybackStatisticsText.display(
            PlaybackStatisticsSampler().sample(1000, input().copy(videoClock = state)), 1, 1)
            .video.singleOrNull { it.id == "videoClock" }?.value
        assertEquals("Following audio", value(VideoClockStatus.FOLLOWING_AUDIO))
        assertEquals("Waiting for audio", value(VideoClockStatus.WAITING_FOR_AUDIO))
        assertEquals("Audio timing unavailable — video paused", value(VideoClockStatus.AUDIO_TIMING_UNAVAILABLE))
        assertEquals("Audio lost — video paused", value(VideoClockStatus.AUDIO_LOST))
        assertEquals("Independent (fallback)", value(VideoClockStatus.FALLBACK))
        assertEquals("Independent", value(VideoClockStatus.INDEPENDENT))
        assertNull(value(null))
    }

    @Test fun devicePlayedDisplaysCumulativeSecondsAndUnknownRemainsUnavailable() {
        fun value(source: PlaybackStatisticsInput) = PlaybackStatisticsText.display(
            PlaybackStatisticsSampler().sample(1000, source), 1, 1).audio.first { it.id == "devicePlayed" }.value
        val source = input()
        assertEquals("0.2 s", value(source))
        assertEquals("N/A", value(source.copy(audio = null)))
    }

    @Test fun pcmBufferShowsCurrentPeakAndAdaptiveTargetIncludingEqualValues() {
        val source = input()
        val audio = checkNotNull(source.audio)
        fun display(value: AudioStatistics?) = PlaybackStatisticsText.display(
            PlaybackStatisticsSampler().sample(1000, source.copy(audio = value)), 800, 900)
            .audio.single { it.id == "pcmBufferTarget" }.value
        assertEquals("12.0 (80.0) / 50.0 ms",
            display(audio.copy(bufferedMs = 12.0, bufferedPeakMs = 80.0, targetMs = 50.0)))
        assertEquals("0.0 (0.0) / 50.0 ms",
            display(audio.copy(bufferedMs = 0.0, bufferedPeakMs = 0.0, targetMs = 50.0)))
        assertEquals("N/A", display(null))
    }

    @Test fun arrivalJitterDisplaysExistingAudioStatisticAndPreservesZeroAndUnavailable() {
        val source = input()
        val audio = checkNotNull(source.audio)
        fun snapshot(audio: AudioStatistics?) = PlaybackStatisticsSampler().sample(1000, source.copy(audio = audio))
        fun field(snapshot: PlaybackStatisticsSnapshot) = PlaybackStatisticsText.display(snapshot, 1, 1)
            .audio.single { it.id == "arrivalJitterMs" }
        for ((jitter, expected) in listOf(12.34 to "12.3 (12.3) ms", 0.0 to "0.0 (0.0) ms",
            null to "N/A", Double.NaN to "N/A")) {
            val sample = snapshot(audio.copy(arrivalJitterMs = jitter))
            assertEquals(StatisticsField("arrivalJitterMs", "Arrival jitter", expected), field(sample))
            assertTrue(PlaybackStatisticsText.format(sample, 1, 1).contains("Arrival jitter: $expected"))
        }
        assertEquals(StatisticsField("arrivalJitterMs", "Arrival jitter", "N/A"), field(snapshot(null)))
        assertEquals("N/A", field(snapshot(audio.copy(arrivalJitterMs = 12.34)).forDisplay(3501)).value)
    }

    @Test fun arrivalJitterMaximumUsesRollingSamplesAndExpiresDuringUnavailablePeriods() {
        val sampler = PlaybackStatisticsSampler()
        val source = input()
        val audio = checkNotNull(source.audio)
        fun sample(at: Long, jitter: Double?) = sampler.sample(at,
            source.copy(audio = audio.copy(arrivalJitterMs = jitter)))
        fun value(sample: PlaybackStatisticsSnapshot) = PlaybackStatisticsText.display(sample, 1, 1)
            .audio.single { it.id == "arrivalJitterMs" }.value
        assertEquals("60.3 (60.3) ms", value(sample(1_000, 60.3)))
        assertEquals("43.2 (60.3) ms", value(sample(2_000, 43.2)))
        assertEquals("N/A", value(sample(30_000, null)))
        assertEquals("12.0 (60.3) ms", value(sample(30_999, 12.0)))
        assertEquals("0.0 (43.2) ms", value(sample(31_000, 0.0)))
        assertEquals("0.0 (12.0) ms", value(sample(32_000, 0.0)))
        assertEquals("0.0 (0.0) ms", value(sample(61_000, 0.0)))
        assertEquals("N/A", value(sample(62_000, Double.POSITIVE_INFINITY)))
        assertEquals("4.0 (4.0) ms", value(sample(63_000, 4.0)))
    }

    @Test fun arrivalJitterHistoryResetsForSessionAudioIdentityAndClockChanges() {
        val source = input()
        val audio = checkNotNull(source.audio)
        val owner = Any()
        val replacement = Any()
        val transitions = listOf<(PlaybackStatisticsInput) -> PlaybackStatisticsInput>(
            { it.copy(session = it.session + 1) },
            { it.copy(audioEpoch = it.audioEpoch + 1) },
            { it.copy(audioCodec = "opus") })
        for (transition in transitions) {
            val sampler = PlaybackStatisticsSampler()
            sampler.sample(1_000, source.copy(audio = audio.copy(arrivalJitterMs = 90.0)), audioOwner = owner)
            val absent = transition(source).copy(audio = null)
            sampler.sample(2_000, absent, audioOwner = owner)
            val next = sampler.sample(3_000, absent.copy(audio = audio.copy(arrivalJitterMs = 2.0)), audioOwner = owner)
            assertEquals(2.0, next.arrivalJitterMaxMs!!, 0.0)
        }
        val sampler = PlaybackStatisticsSampler()
        sampler.sample(1_000, source.copy(audio = audio.copy(arrivalJitterMs = 90.0)), audioOwner = owner)
        sampler.sample(2_000, source.copy(audio = null), audioOwner = replacement)
        val replaced = sampler.sample(3_000, source.copy(audio = audio.copy(arrivalJitterMs = 3.0)),
            audioOwner = replacement)
        assertEquals(3.0, replaced.arrivalJitterMaxMs!!, 0.0)
        val backwards = sampler.sample(2_500, source.copy(audio = audio.copy(arrivalJitterMs = 1.0)),
            audioOwner = replacement)
        assertEquals(1.0, backwards.arrivalJitterMaxMs!!, 0.0)
        sampler.reset()
        assertEquals(0.0, sampler.sample(4_000, source.copy(audio = audio.copy(arrivalJitterMs = 0.0)),
            audioOwner = replacement).arrivalJitterMaxMs!!, 0.0)
    }

    @Test fun opusPlayerPublishesUnavailableUntilAPairAndKeepsJitterAcrossValidPtsReordering() {
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000_000)
        val demand = java.util.concurrent.atomic.AtomicLong(1)
        val output = Output()
        val clock = PlaybackClock(now::get) { now.addAndGet(it * 1_000_000) }.apply { audioExpected = true }
        val player = testAudioPlayer(AudioFormat("opus", 48000, 2, byteArrayOf()), clock,
            { code, detail -> fail("$code $detail") }, { output }, opusFactory = {
                object : OpusPacketDecoder {
                    override fun decode(packet: ByteArray) = ShortArray(1920)
                    override fun close() {}
                }
            }).apply { useStatisticsDemand(demand) }
        val step = AudioPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        val pump = AudioPlayer::class.java.getDeclaredMethod("pumpOutput", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        fun feed(at: Long, pts: Long): Double? {
            now.set(at)
            player.offer(AccessUnit(pts, byteArrayOf(1)))
            step.invoke(player)
            output.consume()
            demand.addAndGet(2)
            pump.invoke(player, false)
            return checkNotNull(player.audioStatistics).arrivalJitterMs
        }
        try {
            assertNull(player.audioStatistics)
            assertNull(feed(1_000_000_000, 1_000_000))
            assertEquals(0.0, feed(1_020_000_000, 1_020_000)!!, 0.0)
            assertEquals(0.0, feed(1_040_000_000, 1_020_000)!!, 0.0)
            assertEquals(0.0, feed(1_060_000_000, 999_551)!!, 0.0)
            assertEquals(0.0, feed(1_080_000_000, 1_019_551)!!, 0.0)
            val jitter = feed(1_150_000_000, 1_039_551)!!
            assertTrue(jitter > 0)
            assertEquals(jitter, feed(1_170_000_000, 1_039_551)!!, 0.0)
            assertEquals(jitter, feed(1_190_000_000, 700_000)!!, 0.0)
            assertTrue(feed(1_210_000_000, 720_000)!! > 0)
            assertNull(feed(1_230_000_000, 1_220_001))
            assertNull(feed(1_250_000_000, 1_240_001))
            assertEquals(0.0, feed(1_270_000_000, 1_260_001)!!, 0.0)
        } finally { player.close() }
    }

    @Test fun queueAndSafetyCapBytesUseComparableKibibytes() {
        fun display(videoBytes: Int, audioBytes: Int, videoCap: Int, audioCap: Int): List<StatisticsConnection> {
            val sample = input().copy(
                videoQueue = EncodedQueueStatistics(2, videoBytes, 0, null, videoCap, 48),
                audioQueue = EncodedQueueStatistics(1, audioBytes, 0, null, audioCap, 256))
            return PlaybackStatisticsText.display(PlaybackStatisticsSampler().sample(1000, sample), 1, 1).connections
        }
        val small = display(0, 1, 102, 103)
        assertEquals("2 (2) / 48", small[0].queued)
        assertEquals("1 (1) / 256", small[1].queued)
        assertEquals("0.0 (0.0) / <0.1 KiB", small[0].limits)
        assertEquals("<0.1 (<0.1) / 0.1 KiB", small[1].limits)
        val typical = display(2_048, 3_840, 8 * 1024 * 1024, 512 * 1024)
        assertEquals("2 (2) / 48", typical[0].queued)
        assertEquals("1 (1) / 256", typical[1].queued)
        assertEquals("2.0 (2.0) / 8192.0 KiB", typical[0].limits)
        assertEquals("3.8 (3.8) / 512.0 KiB", typical[1].limits)
    }

    @Test fun currentAndIndependentPeaksAndLastPressureAreShownForBothMediaTracks() {
        fun queue(entries: Int, bytes: Int, span: Long, peakEntries: Int, peakBytes: Int, peakSpan: Long,
                  rejected: Boolean) = EncodedQueueStatistics(entries, bytes, span, null, 1024,
            peakEntries = peakEntries, peakBytes = peakBytes, peakSpanUs = peakSpan,
            lastPressure = QueuePressure(0, QueueLimit.PTS, entries, bytes, entries + 1, bytes + 1L,
                peakSpan, 48, 1024, 250_000, incomingPtsUs = 123), lastRejected = rejected)
        val sample = input().copy(videoQueue = queue(2, 2048, 20_000, 4, 4096, 60_000, true),
            audioQueue = queue(1, 1024, 0, 3, 3072, 40_000, false))
        val model = PlaybackStatisticsText.display(PlaybackStatisticsSampler().sample(1000, sample), 800, 900)
        assertEquals("2 (4) / 48", model.connections[0].queued)
        assertEquals("2.0 (4.0) / 1.0 KiB", model.connections[0].limits)
        assertEquals("20.0 (60.0) / 250.0 ms", model.connections[0].span)
        assertEquals("Rejected: PTS · queued 2 · incoming 123 us", model.connections[0].pressure)
        assertEquals("1 (3) / 48", model.connections[1].queued)
        assertEquals("1.0 (3.0) / 1.0 KiB", model.connections[1].limits)
        assertEquals("0.0 (40.0) / 250.0 ms", model.connections[1].span)
        assertEquals("Pressure: PTS · queued 1 · incoming 123 us", model.connections[1].pressure)
        assertEquals("—", model.connections[2].pressure)
        assertEquals("CONNECTIONS & QUEUES — current (peak) / ceiling", model.connectionTitle)
        val equal = PlaybackStatisticsText.display(PlaybackStatisticsSampler().sample(2000,
            sample.copy(videoQueue = EncodedQueueStatistics(2, 2048, 20_000, null, 1024))), 800, 900)
        assertEquals("2 (2) / 48", equal.connections[0].queued)
        assertEquals("2.0 (2.0) / 1.0 KiB", equal.connections[0].limits)
        assertEquals("20.0 (20.0) / 250.0 ms", equal.connections[0].span)
        assertTrue(PlaybackStatisticsText.format(PlaybackStatisticsSampler().sample(3000, sample), 800, 900)
            .contains("Video: Rejected: PTS"))
    }

    @Test fun lastPacketActivityNeverReusesQueueAdmissionAgeAndOnlyControlHasRtt() {
        val sample = input().copy(videoLastPacketAgeMs = 125, audioLastPacketAgeMs = 250, rttMs = 78)
        val model = PlaybackStatisticsText.display(PlaybackStatisticsSampler().sample(1000, sample), 1920, 1080)
        assertEquals("125 ms", model.connections[0].lastActivity)
        assertEquals("250 ms", model.connections[1].lastActivity)
        assertEquals("10 ms", model.connections[2].lastActivity)
        assertEquals("78 ms", model.connections[2].rtt)
        assertEquals(listOf("—", "—"), model.connections.take(2).map { it.rtt })
        assertEquals("—", model.connections[2].queued)
        assertEquals("—", model.connections[2].span)
        assertEquals(listOf("Channel", "Packets", "Span", "Size", "Last activity", "RTT"), model.connectionHeaders)
        val empty = model.copy(connections = PlaybackStatisticsText.display(
            PlaybackStatisticsSampler().sample(1000, input()), 1920, 1080).connections)
        assertEquals("N/A", empty.connections[0].lastActivity)
        assertEquals("N/A", empty.connections[1].lastActivity)
    }

    @Test fun rttColumnHidesWithoutControlRttAndReappearsWithoutInventingMediaRtt() {
        val base = input().copy(videoQueue = null, audioQueue = null)
        fun model(rtt: Long?) = PlaybackStatisticsText.display(
            PlaybackStatisticsSampler().sample(1000, base.copy(rttMs = rtt)), 1, 1)
        for (rtt in listOf(null, 0L, 78L, null)) {
            val model = model(rtt)
            assertEquals(rtt != null, model.rttVisible)
            assertEquals(rtt != null, model.connectionHeaders.contains("RTT"))
            assertEquals(if (rtt != null) 6 else 5, model.connections.first().columns(model.rttVisible).size)
            assertEquals(listOf("—", "—"), model.connections.take(2).map { it.rtt })
            assertEquals(if (rtt == null) "N/A" else "$rtt ms", model.connections.last().rtt)
            assertEquals(rtt != null, PlaybackStatisticsText.format(
                PlaybackStatisticsSampler().sample(1000, base.copy(rttMs = rtt)), 1, 1)
                .contains(" | RTT"))
        }
        assertEquals("N/A", model(null).copy(rttVisible = true).connections.last().rtt)
    }

    @Test fun sizeUsesTrackedBudgetNotEncodedBytesAndAlwaysShowsEqualPeaks() {
        val queue = EncodedQueueStatistics(0, 0, 0, null, 512 * 1024, 256, 500_000,
            peakEntries = 3, peakBytes = 0, peakSpanUs = 11_000,
            trackedBytes = 0, peakTrackedBytes = 8192)
        val sample = input().copy(audioQueue = queue)
        val model = PlaybackStatisticsText.display(PlaybackStatisticsSampler().sample(1000, sample), 1, 1)
        assertEquals("0 (3) / 256", model.connections[1].queued)
        assertEquals("0.0 (8.0) / 512.0 KiB", model.connections[1].limits)
        assertEquals("0.0 (11.0) / 500.0 ms", model.connections[1].span)
        val equal = PlaybackStatisticsText.display(PlaybackStatisticsSampler().sample(2000,
            sample.copy(audioQueue = queue.copy(peakEntries = 0, peakTrackedBytes = 0, peakSpanUs = 0))), 1, 1)
        assertEquals("0 (0) / 256", equal.connections[1].queued)
        assertEquals("0.0 (0.0) / 512.0 KiB", equal.connections[1].limits)
        assertEquals("0.0 (0.0) / 500.0 ms", equal.connections[1].span)
    }

    @Test fun trackCounterDiscontinuitiesResetOnlyTheirOwnMeasurementBaselines() {
        val sampler = PlaybackStatisticsSampler()
        sampler.sample(1000, input(count = 10))
        val audioRegression = input(count = 20).copy(receivedAudio = 1, audioBytes = 100)
        val sample = sampler.sample(2000, audioRegression)
        assertEquals(10.0, sample.rxFps!!, 0.0)
        assertEquals(0.08, sample.videoMbps!!, 0.00001)
        assertNull(sample.audioMbps)

        val recoveredAudio = input(count = 30).copy(receivedAudio = 2, audioBytes = 200)
        val recovery = sampler.sample(3000, recoveredAudio)
        assertEquals(10.0, recovery.rxFps!!, 0.0)
        assertEquals(0.08, recovery.videoMbps!!, 0.00001)
        assertEquals(0.0008, recovery.audioMbps!!, 0.00001)
    }

    private class Output : AudioOutput {
        override val underrunCount = 0
        private var submitted = 0L
        private var played = 0L
        var queries = 0
        val samples = mutableListOf<Short>()
        override fun play() {}
        override fun pause() {}
        override fun timing(): AudioOutputTiming {
            queries++
            return AudioOutputTiming(48000, 3921, submitted, played, played, 0, AudioClockSource.TIMESTAMP)
        }
        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
            val frames = minOf(count / 2, (3921 - submitted + played).toInt())
            repeat(frames * 2) { this.samples.add(samples[offset + it]) }
            submitted += frames
            return frames * 2
        }
        fun consume() { played = submitted }
        override fun setSpeed(speed: Float) = fail("Statistics must not change native rate")
        override fun close() {}
    }
}
