package dev.screencopy.sender

import org.json.JSONObject
import org.screencopy.receiver.protocol.AudioPacketTiming
import kotlin.math.abs

/** Android encoder PTS conventions are checked against input frame ordinals, not inferred from TOC/ASC alone. */
internal class EstimatedCodedTiming(
    private val codec: String, private val captureOriginUs: Long, config: JSONObject,
    private val primingFrames: Int
) {
    private val timing = AudioPacketTiming.fromConfig(config)
    private var ordinal = 0L
    private var endPts = false
    private var mappedOriginUs: Long? = null
    private var decided = false
    /** Null means this packet must not be sent under an estimated configuration. */
    fun packet(config: JSONObject?, bytes: ByteArray, ptsUs: Long, submittedFrames: Long): Long? {
        val frames = timing.packetFrames(bytes)
        if (!decided) {
            decided = true
            if (frames != null && frames <= submittedFrames) {
                val origin = when {
                    codec == "opus" && abs(ptsUs - captureOriginUs) <= 1 -> captureOriginUs
                    codec == "opus" && abs(ptsUs - captureOriginUs - frameUs(frames.toLong())) <= 1 ->
                        captureOriginUs.also { endPts = true }
                    codec == "aac" && primingFrames > 0 && abs(ptsUs - captureOriginUs) <= 1 -> captureOriginUs
                    // This is the observed AU time, not a guessed encoder priming offset.
                    codec == "aac" && primingFrames == 0 && abs(ptsUs - captureOriginUs) <= 40_000 -> ptsUs
                    else -> null
                }
                if (origin != null && origin + frameUs(-primingFrames.toLong()) > 0) {
                    mappedOriginUs = origin
                    checkNotNull(config).put("estimatedSourcePcmOriginUs", origin.toString())
                    if (codec == "aac" && primingFrames > 0) config.put("sourcePrimingFrames", primingFrames)
                }
            }
        }
        val origin = mappedOriginUs ?: return null
        if (frames == null) return null
        val end = ordinal + frames
        val expected = origin + frameUs(if (endPts) end else ordinal)
        if (abs(ptsUs - expected) > 1 || end > submittedFrames) return null
        val pcmPts = origin + frameUs(ordinal - primingFrames)
        ordinal = end
        return pcmPts
    }

    private fun frameUs(frames: Long): Long = Math.floorDiv(frames * 1_000_000L, 48_000L)
}
