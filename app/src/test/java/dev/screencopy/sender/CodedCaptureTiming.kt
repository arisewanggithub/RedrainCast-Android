package dev.screencopy.sender

import org.json.JSONObject
import org.screencopy.receiver.protocol.AudioPacketTiming

/** Models coded epochs from a peer with separately verified capture continuity. */
internal class CodedCaptureTiming(
    private val codec: String, val originUs: Long, form: JSONObject, val delayFrames: Int
) {
    private val timing = AudioPacketTiming.fromConfig(form)
    private var nextFrame = 0L

    fun decodedStartUs(bytes: ByteArray, codecPtsUs: Long, inputFrames: Long): Long? {
        val frames = timing.packetFrames(bytes) ?: return null
        val end = nextFrame + frames
        if (end > inputFrames) return null
        // AOSP C2SoftOpusEnc reports processed-sample end; AAC must report input start.
        val ordinal = if (codec == "opus") end else nextFrame
        val expectedPts = originUs + ordinal * 1_000_000 / 48000
        if (codecPtsUs !in expectedPts - 1..expectedPts + 1) return null
        val decodedStart = originUs + Math.floorDiv((nextFrame - delayFrames) * 1_000_000, 48000L)
        if (decodedStart < 0) return null
        nextFrame = end
        return decodedStart
    }

    fun attest(config: JSONObject): JSONObject = config.put("sourceClockQualified", true)
        .put("sourcePcmOriginUs", originUs.toString())
        .apply { if (codec == "aac") put("sourcePrimingFrames", delayFrames) }
}
