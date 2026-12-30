package org.screencopy.receiver.protocol

import org.screencopy.receiver.media.AudioFormat

/** Reconstructs an encoder ordinal only from an exact, supported Windows-v1 wire PTS. */
internal class WindowsCodedAudioTiming(format: AudioFormat) {
    private val origin = checkNotNull(format.sourcePcmOriginUs)
    private val rate = format.sampleRate.toLong()
    private val priming = format.preSkip
    val sourceFrameForAuZero = -priming.toLong()
    val framesPerAu = if (format.codec == "aac") AAC_FRAMES else 960

    fun supportsInitialMapping(): Boolean {
        val firstPts = origin + Math.floorDiv(-priming * FRAME_UNITS, rate)
        // The entire AU containing the first audible sample must fit the PCM span ledger.
        val audibleAu = priming / framesPerAu
        val endFrame = (audibleAu + 1L) * framesPerAu - priming
        return firstPts >= 0 && sourceUnits(endFrame) != null
    }

    fun sourceFrame(ptsUs: Long): Long? {
        if (ptsUs !in 0..Long.MAX_VALUE / rate) return null
        val delta = ptsUs - origin
        if (delta < -200_000) return null
        val frame = -Math.floorDiv(-delta * rate, FRAME_UNITS)
        val ordinal = frame + priming
        if (ordinal < 0 || ordinal % framesPerAu != 0L ||
            sourceUnits(frame + framesPerAu) == null ||
            Math.floorDiv(frame * FRAME_UNITS, rate) != delta) return null
        return frame
    }

    fun sourceUnits(frame: Long): Long? = try {
        Math.addExact(Math.multiplyExact(origin, rate), Math.multiplyExact(frame, FRAME_UNITS))
            .takeIf { it >= 0 }
    } catch (_: ArithmeticException) {
        null
    }

    companion object {
        private const val FRAME_UNITS = 1_000_000L
        const val AAC_FRAMES = 1024
    }
}
