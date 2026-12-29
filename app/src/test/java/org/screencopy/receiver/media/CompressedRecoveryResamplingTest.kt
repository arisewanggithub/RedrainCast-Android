package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.AudioRecoveryCommit
import java.lang.reflect.InvocationTargetException

class CompressedRecoveryResamplingTest {
    @Test fun rawRecoveryStillTrimsBeforeResamplingAndOrdinaryOpusStillUsesItsWholePacket() {
        Fixture(delay = 0, cutoff = 1_010_000, codec = "pcm").use { fixture ->
            fixture.feed(0)
            assertEquals(listOf(480), fixture.resampler.inputs.map { it.size / 2 })
            assertEquals(481.toShort(), fixture.resampler.inputs.single().first())
        }
        Fixture(delay = 0, cutoff = null).use { fixture ->
            fixture.feed(0)
            assertEquals(listOf(960), fixture.resampler.inputs.map { it.size / 2 })
            assertEquals(1.toShort(), fixture.resampler.inputs.single().first())
        }
    }

    @Test fun attestedOpusMidstreamOrdinalCannotClaimInitialBootstrap() {
        val origin = 3_000_000L
        Fixture(delay = 0, cutoff = null, preSkip = 312, sourcePcmOriginUs = origin).use { fixture ->
            fixture.commit(AudioRecoveryCommit.Bootstrap.INITIAL, origin + 13_500)
            val error = assertThrows(InvocationTargetException::class.java) {
                fixture.feed(0, origin + 13_500)
            }
            assertEquals("AUDIO_FAILED", (error.cause as PlaybackException).code)
            fixture.observeOutput()
            assertEquals(0, fixture.plays)
            assertTrue(fixture.written.isEmpty())
            assertTrue(fixture.audibleProofs.isEmpty())
        }
    }

    @Test fun attestedOpusInitialStartsAtOrdinalZeroAndMidstreamStillWarmsUp() {
        val origin = 3_000_000L
        Fixture(delay = 0, cutoff = null, preSkip = 312, sourcePcmOriginUs = origin).use { fixture ->
            val first = origin - 6_500
            fixture.commit(AudioRecoveryCommit.Bootstrap.INITIAL, first)
            fixture.feed(0, first)
            fixture.observeOutput()
            assertEquals(960 - 312, fixture.written.size)
            assertEquals(listOf(origin), fixture.audibleProofs)
            fixture.feed(1, origin + 13_500)
            assertEquals(2 * 960 - 312, fixture.written.size)
        }
        Fixture(delay = 0, cutoff = null, preSkip = 312, sourcePcmOriginUs = origin).use { fixture ->
            val first = origin + 13_500
            fixture.commit(AudioRecoveryCommit.Bootstrap.MIDSTREAM, first)
            repeat(4) { fixture.feed(it, first + it * 20_000) }
            fixture.observeOutput()
            assertTrue(fixture.written.isEmpty())
            assertTrue(fixture.audibleProofs.isEmpty())
            fixture.feed(4, first + 80_000)
            fixture.observeOutput()
            assertEquals(960, fixture.written.size)
            assertEquals(listOf(first + 80_000), fixture.audibleProofs)
        }
    }

    private class DelayedResampler(
        private val delay: Int, private val failConversion: Boolean, private val expanded: Boolean
    ) : PcmResampler {
        val inputs = mutableListOf<ShortArray>()
        var closed = false
        private val pending = ArrayDeque<Short>()
        override val delayFrames: Int get() = pending.size / 2
        override fun convert(samples: ShortArray, offsetFrames: Int, frames: Int): ShortArray {
            if (failConversion) throw IllegalStateException("prefix conversion failed")
            val input = samples.copyOfRange(offsetFrames * 2, (offsetFrames + frames) * 2)
            inputs.add(input)
            input.forEach(pending::addLast)
            val released = ShortArray((pending.size - delay * 2).coerceAtLeast(0)) { pending.removeFirst() }
            if (!expanded || released.isEmpty()) return released
            val sourceFrames = released.size / 2
            val outputFrames = sourceFrames + sourceFrames / 50
            return ShortArray(outputFrames * 2) { index ->
                released[(index / 2 * sourceFrames / outputFrames) * 2 + index % 2]
            }
        }
        override fun compensate(deltaFrames: Int, distanceFrames: Int) =
            fail("Short prefix fixtures must not activate drift compensation")
        override fun close() { closed = true; pending.clear() }
    }

    private class Fixture(
        delay: Int, cutoff: Long?, preSkip: Int = 0, val codec: String = "opus", failConversion: Boolean = false,
        private val maxWriteFrames: Int = Int.MAX_VALUE, expanded: Boolean = false,
        private val sourcePcmOriginUs: Long? = null
    ) : AutoCloseable {
        val resampler = DelayedResampler(delay, failConversion, expanded)
        val written = mutableListOf<Short>()
        var plays = 0
        val audibleProofs = mutableListOf<Long>()
        private var submitted = 0L
        private var now = 1_000_000_000L
        private val clock = PlaybackClock({ now }) { now += it * 1_000_000 }.apply {
            audioExpected = true
            audioOwnsPlayback = true
        }
        private val output = object : AudioOutput {
            override val underrunCount = 0
            override val playbackActive: Boolean? get() = (plays > 0).takeIf { sourcePcmOriginUs != null }
            override fun play() { plays++ }
            override fun pause() {}
            override fun write(samples: ShortArray, offset: Int, count: Int): Int {
                val accepted = minOf(count / 2, maxWriteFrames) * 2
                for (index in offset until offset + accepted step 2) written.add(samples[index])
                submitted += accepted / 2
                return accepted
            }
            override fun timing(): AudioOutputTiming =
                if (sourcePcmOriginUs == null)
                    AudioOutputTiming(48000, 6240, submitted, submitted, submitted, null,
                        AudioClockSource.HEAD_UNAVAILABLE)
                else AudioOutputTiming(48000, 6240, submitted, submitted, submitted, 0, AudioClockSource.TIMESTAMP,
                    timestampAtNs = now, qualifiedTimestampFrames = submitted.takeIf { it > 0 })
            override fun setSpeed(speed: Float) = fail("AudioTrack must remain nominal")
            override fun close() {}
        }
        val player = testAudioPlayer(AudioFormat(codec, 48000, 2, byteArrayOf(), preSkip,
            sourceClockQualified = sourcePcmOriginUs != null, sourcePcmOriginUs = sourcePcmOriginUs), clock,
            { code, detail -> fail("$code: $detail") }, { output },
            opusFactory = { object : OpusPacketDecoder {
                override fun decode(packet: ByteArray) = pcm(packet.last().toInt())
                override fun close() {}
            } }, resamplerFactory = { _, _ -> resampler }).apply {
                recoveryCutoffUs = cutoff
                onAudibleSource = { audibleProofs.add(it) }
            }
        private val step = AudioPlayer::class.java.getDeclaredMethod("serviceStep").apply { isAccessible = true }
        fun commit(bootstrap: AudioRecoveryCommit.Bootstrap, cutoff: Long) {
            player.armDeferredCommit(10_000)
            assertTrue(player.applyAudioCommit(AudioRecoveryCommit.Commit(1, "0".repeat(32), cutoff, bootstrap)))
        }
        fun observeOutput() {
            AudioPlayer::class.java.getDeclaredMethod("pumpOutput", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(player, false)
        }
        fun service() { step.invoke(player) }
        fun feed(id: Int, ptsUs: Long = 1_000_000 + id * 20_000L) {
            val payload = if (codec == "opus") {
                if (sourcePcmOriginUs != null) byteArrayOf(0xf8.toByte(), id.toByte()) else byteArrayOf(id.toByte())
            } else {
                val samples = pcm(id)
                ByteArray(samples.size * 2) { index ->
                    (samples[index / 2].toInt() ushr ((index % 2) * 8)).toByte()
                }
            }
            assertNull(player.tryOffer(AccessUnit(ptsUs, payload)))
            service()
        }
        override fun close() = player.close()
        private fun pcm(id: Int) = ShortArray(1920) { (id * 960 + it / 2 + 1).toShort() }
    }
}
