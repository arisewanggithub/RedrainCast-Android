package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

class NativePcmSupportJniTest {
    @Before fun requireExplicitNativeQualification() {
        val mode = System.getProperty("redrain.resampler.nativeQualification")
        assumeTrue("Native resampler qualification requires explicit test-JVM opt-in", mode != null)
        assertEquals("required", mode)
    }

    @Test fun emptyConversionDoesNotDrainOrAdvanceTheNativeEpoch() {
        FfmpegPcmResampler(48000, 2).use { expected ->
            FfmpegPcmResampler(48000, 2).use { actual ->
                val pcm = ShortArray(1920) { ((it * 127 + 257) % 65536 - 32768).toShort() }
                assertArrayEquals(expected.convert(pcm, 0, 960), actual.convert(pcm, 0, 960))
                val delay = actual.delayFrames
                assertTrue(actual.convert(ShortArray(0), 0, 0).isEmpty())
                assertEquals(delay, actual.delayFrames)
                assertArrayEquals(expected.convert(pcm, 0, 960), actual.convert(pcm, 0, 960))
            }
        }
    }
}
