package org.screencopy.receiver.media

import org.screencopy.receiver.protocol.AudioPacketTiming
import org.screencopy.receiver.protocol.AudioRecoveryCommit.Bootstrap

/** Worker-local witness for decoded PCM; a fresh lane never inherits codec output evidence. */
internal class CodedPcmEvidence(private val format: AudioFormat, private val originUs: Long) {
    private val timing = AudioPacketTiming.from(format)
    private val inputs = ArrayDeque<Pair<Long, Int>>()
    private var previousEndFrame: Long? = null
    var valid = true
        private set

    fun aacInput(ptsUs: Long, bytes: ByteArray): Boolean {
        if (!valid) return false
        val frames = timing.packetFrames(bytes)
        if (frames == null || inputs.size >= 64) valid = false
        else inputs.addLast(ptsUs to frames)
        return valid
    }

    fun aacOutput(ptsUs: Long, frames: Int, bootstrap: Bootstrap? = null): Int? {
        if (!valid) return null
        if (inputs.removeFirstOrNull() != (ptsUs to frames)) {
            valid = false
            return null
        }
        return decoded(ptsUs, frames, bootstrap)
    }

    fun opusOutput(ptsUs: Long, frames: Int, bytes: ByteArray, bootstrap: Bootstrap? = null): Int? {
        if (!valid) return null
        if (timing.packetFrames(bytes) != frames) {
            valid = false
            return null
        }
        return decoded(ptsUs, frames, bootstrap)
    }

    // The wire uses floor(frame * 1e6 / rate), including negative priming offsets.
    private fun decoded(ptsUs: Long, frames: Int, bootstrap: Bootstrap?): Int? {
        val deltaUs = ptsUs - originUs
        val frame = sourceFrame(ptsUs)
        if (frame == null) {
            valid = false
            return null
        }
        val ordinal = frame + format.preSkip
        val expectedUs = Math.floorDiv(frame * 1_000_000, format.sampleRate.toLong())
        val aligned = ordinal >= 0 && ordinal % (if (format.codec == "aac") frames else 120) == 0L
        // Only the encoder's first AU may bypass replacement-decoder warmup.
        if (deltaUs != expectedUs || !aligned || previousEndFrame?.let { frame != it } == true ||
            previousEndFrame == null && bootstrap != null && (bootstrap == Bootstrap.INITIAL) != (ordinal == 0L)) {
            valid = false
            return null
        }
        previousEndFrame = frame + frames
        return (-frame).coerceIn(0L, frames.toLong()).toInt()
    }

    fun sourceUnits(ptsUs: Long, trimFrames: Int): Long? {
        if (!valid) return null
        val frame = sourceFrame(ptsUs) ?: return null
        return Math.addExact(originUs * format.sampleRate, (frame + trimFrames) * 1_000_000L)
    }

    private fun sourceFrame(ptsUs: Long): Long? {
        val deltaUs = ptsUs - originUs
        if (ptsUs > Long.MAX_VALUE / format.sampleRate - 1_000_000 || deltaUs < -200_000L) return null
        return -Math.floorDiv(-deltaUs * format.sampleRate, 1_000_000L)
    }
}
