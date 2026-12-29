package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class AudioRefillPipelineTest {
    @Test fun qualifiedGeneratedPaddingRevokesVideoClockButSilentSourceKeepsIt() {
        Fixture(sourceClockQualified = true).use { f ->
            val pts = 1_000_000L
            val sourceEnd = pts + 10_000
            val led = AudioLedPresentation().apply { install(2, f.player) }
            f.player.audioLedPresentation = led
            val proofs = mutableListOf<Long>()
            f.player.onAudibleSource = { proofs.add(it) }
            fun mode() = led.schedule(sourceEnd, VideoSchedulingClock(0, f.now(), 0, sourceEnd),
                recovery = false, first = false).mode

            f.player.offer(AccessUnit(pts, ByteArray(480 * 4)))
            f.step()
            assertEquals(480L, f.player.sourceSubmittedFrames)
            f.output.mix(480)
            f.advance(10_000_000)
            f.output.provideAudibleProof = true
            f.pump(allowSilence = true)
            assertEquals(720L, f.output.submitted)
            assertEquals(AudioLedPresentation.Mode.AUDIO, mode())
            assertEquals(listOf(pts), proofs)

            f.output.mix(1)
            f.advance(20_834)
            f.output.provideAudibleProof = false
            f.pump()
            assertEquals(AudioLedPresentation.Mode.AUDIO, mode())

            f.output.provideAudibleProof = true
            f.pump()
            assertEquals(AudioLedPresentation.Mode.INDEPENDENT, mode())
            assertEquals(sourceEnd, f.clock.cachedAudioDiscardCutoffUs())
            assertEquals(listOf(pts), proofs)

            f.player.offer(AccessUnit(sourceEnd, ByteArray(480 * 4)))
            f.step()
            f.output.mix(240)
            f.advance(5_000_000)
            f.pump()
            assertEquals(AudioLedPresentation.Mode.AUDIO, mode())
        }
    }

    @Test fun recoveryExitBacklogUsesCapacityFreedDuringConversionNotProjectedPressure() {
        val cases = listOf(0 to false, 96 to false, 3000 to false, 0 to true)
        for ((drained, zeroOutput) in cases) Fixture(recovering = true).use { f ->
            f.player.recoveryCutoffUs = 1_000_000
            f.packet(2880)
            f.packet(5760, 1_060_000, 5760)
            f.step()
            f.step()
            assertTrue(f.player.preservingRecovery)
            assertEquals(4719, f.regulation().bufferedFrames)

            f.output.mix(3000)
            f.advance(62_500_000)
            f.packet(5760, 1_180_000, 17280)
            f.step()
            assertEquals(8640L, f.player.recoverySourceBoundary)
            assertTrue(f.player.preservingRecovery)
            assertEquals(7479, f.regulation().bufferedFrames)

            f.output.mix(1719)
            f.advance(35_812_500)
            f.pump()
            assertFalse(f.player.preservingRecovery)
            assertEquals(5760, f.regulation().bufferedFrames)
            assertEquals(8640L, f.player.sourceSubmittedFrames)
            f.pump() // First active head baseline after the recovery observation reset.

            f.output.mix(1)
            f.advance(20_833)
            val before = f.player.sourceSubmittedFrames
            f.duringConversion = {
                // The native mixer continues while the worker resamples. PRE refill can
                // service only one frame; POST refill services only the freed capacity.
                assertEquals(before + 1, f.player.sourceSubmittedFrames)
                assertEquals(5759, f.regulation().bufferedFrames)
                assertTrue(f.regulation().bufferedFrames > f.regulation().limitFrames)
                f.output.mix(drained)
                f.advance(drained * 1_000_000_000L / 48_000)
            }
            f.packet(960, 1_300_000, 28800)
            f.zeroNextConversion = zeroOutput
            f.step()
            val state = f.regulation()
            assertEquals(before + 1 + drained, f.player.sourceSubmittedFrames)
            assertEquals(if (zeroOutput) 960 else 0, f.player.retainedSourceFrames)
            assertEquals(if (drained == 3000 || zeroOutput) 2400 else 4800, state.targetFrames)
            assertEquals((if (zeroOutput) 5759 else 6719) - drained, state.bufferedFrames)
            assertEquals(0L, state.droppedFrames)
            assertEquals(0L, state.silenceFrames)
            assertEquals(0, f.output.underrunCount)
            assertEquals(f.player.processedSourceFrames,
                f.player.sourceSubmittedFrames + state.bufferedFrames + state.droppedFrames +
                    f.player.retainedSourceFrames)
            assertEquals((0 until f.player.sourceSubmittedFrames.toInt() * 2).map(Int::toShort),
                f.output.samples)
            assertTrue(f.output.speedChanges.isEmpty())
            assertTrue(f.output.maximumBuffered <= 3921)
        }
    }

    @Test fun availableNativeCapacityDoesNotTurnANormalConversionIntoPressure() {
        Fixture().use { f ->
            f.packet(2880)
            f.step()
            f.output.mix(2880)
            f.advance(20_000_000)
            f.packet(960, 1_060_000)
            f.step()
            f.output.mix(960)
            f.advance(20_000_000)
            f.packet(4800, 1_080_000)
            f.step()
            assertEquals(2400, f.regulation().targetFrames)
            assertEquals(879, f.regulation().bufferedFrames)
            assertEquals(0L, f.regulation().droppedFrames)
            assertEquals(0, f.output.underrunCount)
        }
    }

    @Test fun normalTwentyMillisecondCadenceKeepsStartupTargetWithFortyMillisecondHead() {
        Fixture().use { f ->
            f.packet(2880)
            f.step()
            f.output.mix(2880)
            f.advance(20_000_000)
            f.packet(960, 1_060_000)
            f.step()
            f.output.mix(960)
            f.advance(20_000_000)
            f.packet(3921, 1_080_000)
            f.step()
            repeat(40) { i ->
                if (i % 2 == 1) f.output.mix(1920)
                f.advance(20_000_000)
                f.packet(960, 1_161_687L + i * 20_000L)
                f.step()
                assertEquals(2400, f.regulation().targetFrames)
                assertEquals(if (i % 2 == 0) 960 else 0, f.regulation().bufferedFrames)
            }
            assertEquals(0L, f.regulation().droppedFrames)
            assertEquals(0L, f.regulation().silenceFrames)
            assertEquals(0, f.output.underrunCount)
        }
    }

    @Test fun regularTwentyMillisecondBatchesDoNotReboundAfterDownshift() {
        for (quantum in listOf(960, 1920)) Fixture().use { f ->
            f.packet(2880)
            f.step()
            f.output.mix(2880)
            f.advance(20_000_000)
            f.packet(960, 1_060_000, 5760)
            f.step()
            f.output.mix(960)
            f.advance(20_000_000)
            f.packet(5760, 1_080_000, 7680)
            f.step()
            assertEquals(1839, f.regulation().bufferedFrames)
            f.advance(20_000_000)
            f.packet(3840, 1_200_000, 19200)
            f.step()
            assertEquals(5679, f.regulation().bufferedFrames)
            f.output.mix(1920)
            f.advance(20_000_000)
            f.packet(940, 1_280_000, 26880)
            f.step()
            assertEquals(4800, f.regulation().targetFrames)
            assertEquals(4699, f.regulation().bufferedFrames)
            assertEquals(3921L, f.output.buffered)
            assertEquals(9681L, f.player.sourceSubmittedFrames)
            assertEquals(14_380L, f.player.processedSourceFrames)
            var downshifted = false
            var verifySoftPressure = false
            var sawSoftPressure = false
            repeat(1510) { i ->
                if (quantum == 960 || i % 2 == 1) {
                    if (quantum == 1920) assertEquals(5659, f.regulation().bufferedFrames)
                    f.output.mix(quantum)
                    assertEquals(3921L - quantum, f.output.buffered)
                }
                f.advance(20_000_000)
                f.packet(960, 1_299_583L + i * 20_000L, 28760 + i * 1920)
                f.step()
                val state = f.regulation()
                assertEquals(f.player.processedSourceFrames,
                    f.player.sourceSubmittedFrames + state.bufferedFrames + state.droppedFrames)
                if (verifySoftPressure) {
                    assertEquals(5659, state.bufferedFrames)
                    assertEquals(6840, state.limitFrames)
                    assertTrue(state.bufferedFrames < state.limitFrames)
                    assertTrue(state.bufferedFrames + 1200 > state.limitFrames)
                    assertEquals(3600, state.targetFrames)
                    sawSoftPressure = true
                    verifySoftPressure = false
                }
                if (!downshifted && state.targetFrames == 3600) {
                    assertEquals(4699, state.bufferedFrames)
                    downshifted = true
                    verifySoftPressure = quantum == 1920
                }
                if (downshifted) assertEquals(3600, f.regulation().targetFrames)
            }
            assertTrue(downshifted)
            if (quantum == 1920) assertTrue(sawSoftPressure)
            assertEquals(3600, f.regulation().targetFrames)
            assertEquals(4699, f.regulation().bufferedFrames)
            assertEquals(0L, f.regulation().droppedFrames)
            assertEquals(0L, f.regulation().silenceFrames)
            assertEquals(0, f.output.underrunCount)
            assertEquals(f.player.sourceSubmittedFrames * 2, f.output.samples.size.toLong())
            assertTrue(f.output.samples.indices.all { f.output.samples[it] == it.toShort() })
            assertTrue(f.output.speedChanges.isEmpty())
        }
    }

    @Test fun onlyConfirmedPartialOrZeroWritesReducePressure() {
        for (acceptedWrites in listOf(0, 2)) {
            Fixture(maximumWrite = 96).use { f ->
                f.packet(2880)
                f.step()
                f.output.mix(2880)
                f.advance(20_000_000)
                f.packet(960, 1_060_000)
                f.step()
                f.output.mix(960)
                f.advance(20_000_000)
                val before = f.player.sourceSubmittedFrames
                f.output.zeroAfter = f.output.calls + acceptedWrites
                f.packet(5760, 1_080_000)
                f.step()
                assertEquals(before + acceptedWrites * 96L, f.player.sourceSubmittedFrames)
                assertEquals(5760 - acceptedWrites * 96, f.regulation().bufferedFrames)
                assertEquals(4800, f.regulation().targetFrames)
                assertEquals(0L, f.regulation().droppedFrames)
            }
        }
    }

    @Test fun refillDecisionUsesCompletionTimeForHeadFreshness() {
        for (delay in listOf(100_000_000L, 100_000_001L)) {
            Fixture(maximumWrite = 96).use { f ->
                f.packet(2880)
                f.step()
                f.output.mix(2880)
                f.advance(20_000_000)
                f.packet(960, 1_060_000)
                f.step()
                f.output.mix(960)
                f.advance(20_000_000)
                val before = f.player.sourceSubmittedFrames
                f.output.zeroAfter = f.output.calls + 1
                f.output.delayNextWriteNs = delay
                f.packet(5760, 1_080_000)
                f.step()
                val stale = delay > 100_000_000L
                val state = f.regulation()
                assertEquals(before + 96, f.player.sourceSubmittedFrames)
                assertEquals(if (stale) 2400 else 4800, state.targetFrames)
                assertEquals(if (stale) 5520 else 5664, state.bufferedFrames)
                assertEquals(if (stale) 144L else 0L, state.droppedFrames)
                assertEquals(f.player.processedSourceFrames,
                    f.player.sourceSubmittedFrames + state.bufferedFrames + state.droppedFrames)
            }
        }
    }

    @Test fun fullNativeBufferAndBackToBackBurstsGrowAndTrimAtCap() {
        Fixture().use { f ->
            f.packet(2880)
            f.step()
            f.output.mix(2880)
            f.advance(20_000_000)
            f.packet(960, 1_060_000, 5760)
            f.step()
            f.output.mix(960)
            f.advance(20_000_000)
            f.packet(3921, 1_080_000, 7680)
            f.step()
            assertEquals(3921L, f.output.buffered)
            f.advance(20_000_000)
            f.packet(5760, 1_161_687, 15522)
            f.step()
            assertEquals(4800, f.regulation().targetFrames)
            assertEquals(5760, f.regulation().bufferedFrames)
            repeat(5) { index ->
                f.advance(20_000_000)
                f.packet(5760, 1_281_687L + index * 120_000L, 27042 + index * 11520)
                f.step()
            }
            assertEquals(24_000, f.regulation().targetFrames)
            assertEquals(29_280, f.regulation().limitFrames)
            assertEquals(29_280, f.regulation().bufferedFrames)
            assertEquals(5_280L, f.regulation().droppedFrames)
            f.output.mix(1920)
            f.advance(20_000_000)
            f.pump()
            assertEquals(27_360, f.regulation().bufferedFrames)
            assertEquals((26082 until 26082 + 3840).map(Int::toShort), f.output.samples.drop(15522))
            assertEquals(0, f.output.underrunCount)
        }
    }

    @Test fun staleNativeHeadWithZeroWritesStillBoundsTheFifo() {
        Fixture().use { f ->
            f.packet(2880)
            f.step()
            f.output.mix(2880)
            f.advance(20_000_000)
            f.packet(960, 1_060_000)
            f.step()
            f.output.mix(960)
            f.advance(20_000_000)
            f.output.positionAgeNs = 100_000_001
            f.output.zeroAfter = f.output.calls
            f.packet(5760, 1_080_000)
            f.step()
            assertEquals(2400, f.regulation().targetFrames)
            assertEquals(5520, f.regulation().bufferedFrames)
            assertEquals(240L, f.regulation().droppedFrames)
        }
    }

    @Test fun stagedCompensationUsesOccupancyAfterActualTrim() {
        Fixture().use { f ->
            val regulator = f.regulator()
            regulator.startAfterPreroll()
            regulator.offer(ShortArray(5000 * 2), TrimmedAudio(0, 5000, 0), observe = false)
            repeat(9) { regulator.converted(4800, 4800) }
            f.skipStartupCatchup()
            f.output.zeroAfter = 0

            f.packet(5760)
            f.step()

            val state = f.regulation()
            assertEquals(AudioCompensation(2400, 192000), f.resampler.compensations.single())
            assertEquals(2400, state.targetFrames)
            assertEquals(5520, state.bufferedFrames)
            assertEquals(5240L, state.droppedFrames)
            assertEquals(5000 + 5760L, state.bufferedFrames + state.droppedFrames)
        }
    }

    @Test fun isolationEntryResetsElevatedTargetAndMatureQualification() {
        for (enterIsolation in listOf(false, true)) Fixture().use { f ->
            f.packet(2880)
            f.step()
            f.output.mix(2880)
            f.advance(20_000_000)
            f.packet(960, 1_060_000, 5760)
            f.step()
            f.output.mix(960)
            f.advance(20_000_000)
            f.packet(3921, 1_080_000, 7680)
            f.step()
            f.advance(20_000_000)
            f.packet(5760, 1_161_687, 15522)
            f.step()
            assertEquals(4800, f.regulation().targetFrames)

            repeat(1550) { i ->
                f.output.mix(960)
                f.advance(20_000_000)
                f.packet(960, 1_281_687L + i * 20_000L, 27042 + i * 1920)
                f.step()
                assertEquals(4800, f.regulation().targetFrames)
            }
            assertEquals("The old backlog must exceed the 50 ms target's pressure limit",
                5760, f.regulation().bufferedFrames)

            if (!enterIsolation) {
                // The same history must already be eligible for a downshift.
                f.output.mix(1920)
                f.advance(40_000_000)
                f.packet(960, 32_281_687, 27042 + 1550 * 1920)
                f.step()
                assertEquals("Control must have a mature qualified cooldown", 3600, f.regulation().targetFrames)
            } else {
                var applied = false
                assertTrue(f.player.requestIsolationMode(AudioPlayer.IsolationMode.QUEUE_DROP, { true }, 1,
                    { applied = it }))
                f.step()
                assertTrue(applied)
                assertTrue(f.player.isolationActive())
                assertEquals("Isolation entry resets the target to 50 ms", 2400, f.regulation().targetFrames)

                // Isolation exit retires this player, so probe its regulator before another head observation.
                val regulator = f.regulator()
                fun offer(frames: Int) {
                    regulator.offerBatch(ShortArray(frames * 2),
                        listOf(MappedPcm(0, frames, 0, frames * 1_000_000L, 0)),
                        f.now(), active = true, preserve = false)
                }
                offer(1)
                assertEquals("Pre-isolation observations must not qualify pressure", 2400, f.regulation().targetFrames)
                regulator.observeHead(f.now(), f.output.timing(), active = true)
                offer(1)
                assertEquals("A baseline alone must not qualify pressure", 2400, f.regulation().targetFrames)
                f.output.mix(960)
                f.advance(20_000_000)
                regulator.observeHead(f.now(), f.output.timing(), active = true)
                offer(5760)
                assertTrue("Fresh advancing observations can qualify again", f.regulation().targetFrames > 2400)
            }
        }
    }

    @Test fun stagedCompensationUsesTargetAfterQualifiedDownshift() {
        Fixture().use { f ->
            f.packet(2880)
            f.step()
            f.output.mix(2880)
            f.advance(20_000_000)
            f.packet(960, 1_060_000, 5760)
            f.step()
            f.output.mix(960)
            f.advance(20_000_000)
            f.packet(3921, 1_080_000, 7680)
            f.step()
            assertEquals(3921L, f.output.buffered)
            f.advance(20_000_000)
            f.packet(5760, 1_161_687, 15522)
            f.step()
            assertEquals(4800, f.regulation().targetFrames)
            assertEquals(5760, f.regulation().bufferedFrames)

            var nextPtsUs = 1_281_687L
            var firstSample = 27042
            var index = 0
            while (index < 1550 ||
                48_000L - f.player.processedSourceFrames % 48_000L > 960L) {
                f.output.mix(960)
                f.advance(20_000_000)
                f.packet(960, nextPtsUs, firstSample)
                f.step()
                assertEquals(4800, f.regulation().targetFrames)
                assertEquals(5760, f.regulation().bufferedFrames)
                assertEquals(3921L, f.output.buffered)
                nextPtsUs += 20_000
                firstSample += 1920
                index++
            }

            val remainder = (f.player.processedSourceFrames % 48_000).toInt()
            val finalFrames = 48_000 - remainder
            assertTrue(finalFrames in 1..960)
            assertTrue(index >= 1550)
            val drainFrames = f.regulation().bufferedFrames + finalFrames - 4800
            assertTrue(drainFrames in 1..f.output.buffered.toInt())
            val compensationsBeforeDownshift = f.resampler.compensations.size
            f.output.mix(drainFrames)
            f.advance(drainFrames.toLong() * 1_000_000_000L / 48_000)
            f.packet(finalFrames, nextPtsUs, firstSample)
            f.step()

            val state = f.regulation()
            assertEquals("The checkpoint and qualified downshift must coincide", 3600, state.targetFrames)
            assertEquals(4800, state.bufferedFrames)
            assertEquals(compensationsBeforeDownshift + 1, f.resampler.compensations.size)
            assertEquals(0L, state.droppedFrames)
            val applied = f.resampler.compensations[compensationsBeforeDownshift]
            val expectedAtNewTarget =
                (state.targetFrames - state.averageFrames).coerceIn(-3840.0, 3840.0).toInt()
            val expectedAtOldTarget =
                (4800.0 - state.averageFrames).coerceIn(-3840.0, 3840.0).toInt()
            assertTrue("The transition correction must distinguish the new target from the old target",
                expectedAtNewTarget != expectedAtOldTarget)
            assertEquals(expectedAtNewTarget, applied.samples)
            assertEquals(192000, applied.distance)
            assertEquals(f.player.processedSourceFrames,
                f.player.sourceSubmittedFrames + state.bufferedFrames + state.droppedFrames)
            assertEquals(f.player.sourceSubmittedFrames, f.output.submitted)
            assertEquals(0, f.output.underrunCount)
        }
    }

    @Test fun startupBacklogAfterTheFirstNativeWriteDoesNotDiscardDecodedSourceFrames() {
        Fixture().use { fixture ->
            repeat(13) { index ->
                fixture.packet(960, 1_000_000 + index * 20_000L, index * 1920)
            }
            repeat(13) { fixture.step() }
            assertEquals(3921L, fixture.player.sourceSubmittedFrames)
            repeat(20) {
                fixture.output.mix(fixture.output.buffered.toInt())
                fixture.step()
            }
            assertEquals(13 * 960L, fixture.player.sourceSubmittedFrames)
            assertEquals((0 until 13 * 1920).map(Int::toShort),
                fixture.output.samples.take(13 * 1920))
            assertTrue(fixture.output.maximumBuffered <= 3921)
        }
    }

    @Test fun aHeldStartupBurstPreservesItsSourcePrefixUntilTheFirstNativeWrite() {
        Fixture(zeroAfter = 0).use { fixture ->
            val proofs = mutableListOf<Long>()
            fixture.player.onFirstSubmitted = proofs::add
            repeat(13) { index ->
                fixture.packet(960, 1_000_000 + index * 20_000L, index * 1920)
            }
            repeat(13) { fixture.step() }
            assertEquals(0L, fixture.player.sourceSubmittedFrames)
            assertTrue(proofs.isEmpty())

            fixture.output.zeroAfter = Int.MAX_VALUE
            repeat(20) {
                fixture.step()
                fixture.output.mix(fixture.output.buffered.toInt())
            }
            assertEquals(13 * 960L, fixture.player.sourceSubmittedFrames)
            assertEquals(listOf(1_000_000L), proofs)
            assertEquals((0 until 13 * 1920).map(Int::toShort),
                fixture.output.samples.take(13 * 1920))
            assertTrue(fixture.output.maximumBuffered <= 3921)
        }
    }

    @Test fun oneDecodeStepServicesAWholeFortyMillisecondMixerQuantum() {
        Fixture().use { fixture ->
            fixture.packet(2880)
            fixture.step()
            assertEquals(2880L, fixture.player.sourceSubmittedFrames)
            fixture.output.mix()
            assertEquals(0, fixture.output.underrunCount)
            assertEquals(960L, fixture.output.buffered)
            assertEquals((0 until 5760).map(Int::toShort), fixture.output.samples)
            assertTrue(fixture.output.maximumBuffered <= 3921)
        }
    }

    @Test fun refillSharesOnePlaybackStateObservationWithPresentation() {
        Fixture().use { fixture ->
            fixture.packet(2880)
            fixture.step()
            fixture.output.mix(2880)
            fixture.advance(20_000_000)
            fixture.step()
            for (state in listOf(true, false, null)) {
                fixture.output.active = state
                val before = fixture.output.playbackStateReads
                fixture.pump()
                assertEquals(1, fixture.output.playbackStateReads - before)
            }
        }
    }

    @Test fun pressureAdaptationContinuesAfterAudibleProofWithSharedPlaybackState() {
        Fixture().use { fixture ->
            val proofs = mutableListOf<Long>()
            fixture.player.onAudibleSource = proofs::add
            fixture.output.provideAudibleProof = true
            fixture.packet(2880)
            fixture.step()
            fixture.output.mix(2880)
            fixture.advance(20_000_000)
            fixture.packet(960, 1_060_000)
            fixture.step()
            assertEquals(1, proofs.size)
            fixture.output.mix(960)
            fixture.advance(20_000_000)
            val before = fixture.output.playbackStateReads
            fixture.pump()
            assertEquals(1, fixture.output.playbackStateReads - before)
            fixture.output.zeroAfter = fixture.output.calls
            fixture.packet(5760, 1_080_000)
            fixture.step()
            assertEquals(4800, fixture.regulation().targetFrames)
            assertEquals(1, proofs.size)
        }
    }

    @Test fun partialNativeWritesAreDrainedButAZeroWriteYieldsWithoutSpinning() {
        Fixture(maximumWrite = 96, zeroAfter = 3).use { fixture ->
            fixture.packet(2880)
            fixture.step()
            assertEquals(4, fixture.output.calls)
            assertEquals(288L, fixture.player.sourceSubmittedFrames)
            fixture.output.zeroAfter = Int.MAX_VALUE
            fixture.step()
            assertEquals(2880L, fixture.player.sourceSubmittedFrames)
            assertEquals((0 until 5760).map(Int::toShort), fixture.output.samples)
            assertTrue(fixture.output.maximumBuffered <= 3921)
        }
    }

    @Test fun anInputGapAddsAtMostOneFiveMillisecondSilenceBlock() {
        Fixture().use { fixture ->
            fixture.packet(1920)
            fixture.step()
            fixture.output.mix()
            val before = fixture.output.submitted
            fixture.step()
            assertEquals(240L, fixture.output.submitted - before)
            fixture.step()
            assertEquals(240L, fixture.output.submitted - before)
            assertEquals(1920L, fixture.player.sourceSubmittedFrames)
        }
    }

    @Test fun jitterAndNativeStarvationDoNotRaiseTargetOrDelayResumption() {
        Fixture().use { fixture ->
            fixture.packet(960)
            fixture.step()
            repeat(16) { index ->
                fixture.output.mix(1920)
                fixture.advance(600_000_000)
                fixture.packet(960, 1_020_000 + index * 20_000L, (index + 1) * 1920)
                fixture.step()
            }
            val adapted = fixture.regulation()
            assertTrue(adapted.adaptiveEnabled)
            assertEquals(2400, adapted.targetFrames)
            assertEquals(5520, adapted.limitFrames)
            assertTrue(adapted.arrivalJitterUs > 0)
            assertEquals(17 * 960L, fixture.player.sourceSubmittedFrames)
            assertEquals((0 until 17 * 1920).map(Int::toShort), fixture.output.samples)

            fixture.output.mix(fixture.output.buffered.toInt())
            val beforeBurst = fixture.player.sourceSubmittedFrames
            repeat(4) { index ->
                fixture.packet(960, 1_340_000 + index * 20_000L, (index + 17) * 1920)
            }
            repeat(4) { fixture.step() }
            assertEquals("A sub-target burst must not wait for a new preroll",
                beforeBurst + 3840, fixture.player.sourceSubmittedFrames)
            assertEquals(3840L, fixture.output.buffered)
            assertEquals((0 until 21 * 1920).map(Int::toShort), fixture.output.samples)
            assertEquals(0L, fixture.regulation().droppedFrames)

            fixture.output.mix(4800)
            fixture.advance(20_000_000)
            val beforeSilence = fixture.output.submitted
            fixture.step()
            assertEquals(beforeSilence + 240, fixture.output.submitted)
            assertEquals(21 * 960L, fixture.player.sourceSubmittedFrames)
            assertEquals(listOf((21 * 1920 - 2).toShort(), (21 * 1920 - 1).toShort()),
                fixture.output.samples.dropLast(480).takeLast(2))
            assertTrue(fixture.output.samples.takeLast(480).all { it == 0.toShort() })

            fixture.advance(20_000_000)
            fixture.packet(960, 1_420_000, 21 * 1920)
            fixture.step()
            assertEquals(22 * 960L, fixture.player.sourceSubmittedFrames)
            assertEquals((21 * 1920 until 22 * 1920).map(Int::toShort),
                fixture.output.samples.takeLast(1920))
            assertEquals(2400, fixture.regulation().targetFrames)
            assertEquals(240L, fixture.regulation().silenceFrames)
            assertTrue(fixture.output.maximumBuffered <= 3921)
            assertTrue(fixture.output.speedChanges.isEmpty())
        }
    }

    @Test fun zeroNativeWritesWithRecentNetworkJitterDoNotRaiseAdaptiveTarget() {
        Fixture().use { fixture ->
            fixture.packet(960)
            fixture.step()
            repeat(5) { index ->
                fixture.output.mix((fixture.output.buffered - 960).toInt())
                fixture.advance(600_000_000)
                fixture.packet(960, 1_020_000 + index * 40_000L)
                fixture.step()

                fixture.advance(20_000_000)
                fixture.output.zeroAfter = fixture.output.calls
                fixture.packet(960, 1_040_000 + index * 40_000L)
                fixture.step()
                assertEquals(960, fixture.regulation().bufferedFrames)
                assertEquals((index * 2 + 2) * 960L, fixture.player.sourceSubmittedFrames)
                assertTrue(fixture.regulation().arrivalJitterUs > 0)
                assertEquals(2400, fixture.regulation().targetFrames)
                assertEquals(0, fixture.regulation().stressEpisodes)

                fixture.output.zeroAfter = Int.MAX_VALUE
                fixture.advance(1_000_000)
                fixture.step()
                assertEquals((index * 2 + 3) * 960L, fixture.player.sourceSubmittedFrames)
            }
            assertEquals(0, fixture.output.underrunCount)
            assertEquals(0L, fixture.regulation().silenceFrames)
            assertEquals(2400, fixture.regulation().targetFrames)
        }
    }

    @Test fun queuedPcmDoesNotGetAnInventedSilencePrefixDuringPreRefill() {
        Fixture().use { fixture ->
            fixture.packet(960)
            fixture.step()
            fixture.output.mix(960)
            fixture.packet(960, 1_020_000)
            fixture.step()
            assertEquals(1920L, fixture.player.sourceSubmittedFrames)
            assertEquals(1920L, fixture.output.submitted)
            assertEquals(3840, fixture.output.samples.size)
        }

    }

    @Test fun diagnosticsCountNativeUnderrunsAndAcceptedSilenceWithoutChangingSourceWrites() {
        val logs = CopyOnWriteArrayList<String>()
        val reported = CountDownLatch(1)
        Fixture(diagnostic = {
            logs.add(it)
            if (it.contains("event=AUDIO_SERVICE_WINDOW")) reported.countDown()
        }).use { fixture ->
            fixture.packet(960)
            fixture.step()
            fixture.output.mix(1920)
            fixture.advance(5_000_000_000)
            fixture.step()
            assertTrue(reported.await(3, TimeUnit.SECONDS))
            val report = logs.single { it.contains("event=AUDIO_SERVICE_WINDOW") }
            assertTrue(logs.toString(), logs.any { it.contains("event=AUDIO_UNDERRUN_HISTORY") })
            assertTrue(logs.toString(), logs.any { it.contains(",dequeue,") })
            assertTrue(logs.toString(), logs.any { it.contains(",decode_end,") })
            assertTrue(logs.toString(), logs.any { it.contains(",refill,0,0") })
            assertTrue(report, report.contains("native_underruns=1 "))
            assertTrue(report, report.contains("inserted_silence_frames=240 "))
            assertTrue(report, report.contains("silence_episodes=1 "))
            assertTrue(report, report.contains("min_padding_us=0 "))
            assertEquals(960L, fixture.player.sourceSubmittedFrames)
            assertEquals((0 until 1920).map(Int::toShort), fixture.output.samples.take(1920))
            assertTrue(fixture.output.samples.drop(1920).all { it == 0.toShort() })
        }
    }

    @Test fun slowDiagnosticCallbackDoesNotBlockAudioOrPlayerRetirement() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stepDone = CountDownLatch(1)
        val closeDone = CountDownLatch(1)
        val finalSeen = CountDownLatch(1)
        val error = AtomicReference<Throwable>()
        val fixture = Fixture(diagnostic = {
            if (it.contains("event=AUDIO_UNDERRUN_HISTORY")) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            if (it.contains("event=AUDIO_SERVICE_WINDOW") && it.contains("final=true")) finalSeen.countDown()
        })
        try {
            fixture.packet(960)
            fixture.step()
            fixture.output.mix(1920)
            fixture.advance(5_000_000_000)
            val step = Thread {
                try { fixture.step() } catch (failure: Throwable) { error.set(failure) }
                finally { stepDone.countDown() }
            }
            step.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertTrue(stepDone.await(3, TimeUnit.SECONDS))
            step.join()
            fixture.advance(1)
            val closer = Thread {
                try { fixture.close() } catch (failure: Throwable) { error.set(failure) }
                finally { closeDone.countDown() }
            }
            closer.start()
            assertTrue(closeDone.await(3, TimeUnit.SECONDS))
            closer.join()
            assertNull(error.get())
            release.countDown()
            assertTrue(finalSeen.await(3, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
    }

    @Test fun decodedPcmIsRefilledBeforeWaitingOnInputAdmission() {
        Fixture().use { fixture ->
            fixture.packet(960)
            fixture.step()
            fixture.output.mix(720)
            fixture.packet(4800, 1_020_000)
            fixture.step()
            assertEquals(3921L, fixture.output.buffered)
            fixture.output.mix()
            val monitor = checkNotNull(TrackWorker::class.java.getDeclaredField("monitor")
                .apply { isAccessible = true }.get(fixture.player))
            val failure = AtomicReference<Throwable>()
            val worker = Thread({
                try { fixture.step() } catch (error: Throwable) { failure.set(error) }
            }, "refill-before-admission-test")
            try {
                synchronized(monitor) {
                    worker.start()
                    val deadline = System.nanoTime() + 2_000_000_000
                    while (fixture.player.sourceSubmittedFrames < 5760 && failure.get() == null &&
                        System.nanoTime() < deadline) Thread.sleep(1)
                    assertNull(failure.get())
                    assertEquals(5760L, fixture.player.sourceSubmittedFrames)
                    assertTrue(fixture.output.buffered >= 1920)
                }
            } finally {
                worker.join(2000)
                assertFalse("Refill test worker did not stop", worker.isAlive)
            }
            assertNull(failure.get())
        }
    }

    private class Fixture(maximumWrite: Int = Int.MAX_VALUE, zeroAfter: Int = Int.MAX_VALUE,
        recovering: Boolean = false,
        diagnostic: ((String) -> Unit)? = null,
        sourceClockQualified: Boolean = false) : AutoCloseable {
        private val time = AtomicLong(1_000_000_000)
        val output = QuantumOutput(maximumWrite, zeroAfter, time::get) { time.addAndGet(it) }
        val resampler = IdentityPcmResampler(2)
        var duringConversion: (() -> Unit)? = null
        var zeroNextConversion = false
        val clock = PlaybackClock(time::get) { time.addAndGet(it * 1_000_000) }
            .apply {
                audioExpected = true
                if (recovering) { audioOwnsPlayback = true; beginAudioRecovery() }
            }
        val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf(),
            sourceClockQualified = sourceClockQualified), clock,
            { code, detail -> fail("$code: $detail") }, { output },
            resamplerFactory = { _, _ -> object : PcmResampler {
                override val delayFrames get() = resampler.delayFrames
                override fun convert(samples: ShortArray, offsetFrames: Int, frames: Int): ShortArray {
                    duringConversion?.also { duringConversion = null }?.invoke()
                    if (zeroNextConversion) {
                        zeroNextConversion = false
                        return ShortArray(0)
                    }
                    return resampler.convert(samples, offsetFrames, frames)
                }
                override fun compensate(deltaFrames: Int, distanceFrames: Int) =
                    resampler.compensate(deltaFrames, distanceFrames)
                override fun close() = resampler.close()
            } }, onServiceDiagnostic = diagnostic).apply {
                if (recovering) onFirstSubmitted = { clock.endAudioRecovery() }
            }
        private val step = AudioPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        private val pump = AudioPlayer::class.java.getDeclaredMethod("pumpOutput", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        private val regulator = AudioPlayer::class.java.getDeclaredField("regulator").apply { isAccessible = true }
        private val startupCatchup = AudioPlayer::class.java.getDeclaredField("startupCatchup")
            .apply { isAccessible = true }
        fun packet(frames: Int, pts: Long = 1_000_000, firstSample: Int = 0) {
            val bytes = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
            repeat(frames * 2) { bytes.putShort((firstSample + it).toShort()) }
            player.offer(AccessUnit(pts, bytes.array()))
        }
        fun step() { step.invoke(player) }
        fun pump(allowSilence: Boolean = false) { pump.invoke(player, allowSilence) }
        fun regulator() = regulator.get(player) as AudioRegulator
        fun regulation() = regulator().diagnostic()
        fun skipStartupCatchup() { startupCatchup.setBoolean(player, false) }
        fun now() = time.get()
        fun advance(ns: Long) { time.addAndGet(ns) }
        override fun close() = player.close()
    }

    private class QuantumOutput(private val maximumWrite: Int, var zeroAfter: Int,
        private val now: () -> Long, private val advance: (Long) -> Unit) : AudioOutput {
        override var underrunCount = 0
        var active: Boolean? = false
        var playbackStateReads = 0
        var provideAudibleProof = false
        var positionAgeNs = 0L
        var delayNextWriteNs = 0L
        override val playbackActive: Boolean?
            get() {
                playbackStateReads++
                return active
            }
        var submitted = 0L
        private var consumed = 0L
        val buffered get() = submitted - consumed
        var maximumBuffered = 0L
        var calls = 0
        val samples = mutableListOf<Short>()
        val speedChanges = mutableListOf<Float>()
        override fun play() { active = true }
        override fun pause() { active = false }
        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
            if (calls++ >= zeroAfter) return 0
            val delay = delayNextWriteNs
            delayNextWriteNs = 0
            if (delay > 0) advance(delay)
            val frames = minOf(count / 2, maximumWrite, (3921 - buffered).toInt())
            for (index in offset until offset + frames * 2) this.samples.add(samples[index])
            submitted += frames
            maximumBuffered = maxOf(maximumBuffered, buffered)
            return frames * 2
        }
        fun mix(frames: Int = 1920) {
            if (buffered < frames) underrunCount++
            consumed += minOf(frames.toLong(), buffered)
        }
        override fun timing() = AudioOutputTiming(48000, 3921, submitted, consumed, consumed,
            0, AudioClockSource.TIMESTAMP, positionAtNs = now() - positionAgeNs,
            timestampAtNs = (now() - positionAgeNs).takeIf { provideAudibleProof },
            qualifiedTimestampFrames = consumed.takeIf { provideAudibleProof && it > 0 })
        override fun setSpeed(speed: Float) { speedChanges.add(speed) }
        override fun close() {}
    }
}
