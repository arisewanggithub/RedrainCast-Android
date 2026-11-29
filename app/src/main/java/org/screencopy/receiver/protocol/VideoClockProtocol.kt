package org.screencopy.receiver.protocol

import org.json.JSONObject

object VideoClockProtocol {
    const val VERSION = 1
    const val IMPLEMENTED = true
    private const val CAPABILITY = "videoClockVersion"
    private const val SELECTION = "videoClock"

    fun offer(root: JSONObject, implemented: Boolean = IMPLEMENTED) {
        if (implemented) root.put(CAPABILITY, VERSION)
    }

    private fun version(root: JSONObject): Int? {
        if (!root.has(CAPABILITY)) return null
        return root.integer(CAPABILITY).also {
            protocolRequire(it > 0, "Invalid videoClockVersion")
        }
    }

    fun acceptOffer(root: JSONObject, recovery: Boolean, implemented: Boolean = IMPLEMENTED): Boolean =
        version(root) == VERSION && recovery && implemented

    fun acknowledge(root: JSONObject, offered: Boolean, recovery: Boolean): Boolean {
        val version = version(root) ?: return false
        protocolRequire(offered, "Unsolicited videoClockVersion acknowledgement")
        protocolRequire(version == VERSION, "Incompatible video clock protocol", "UNSUPPORTED_CONFIG")
        protocolRequire(recovery, "Video clock requires negotiated stream recovery")
        return true
    }

    fun requireSelection(negotiated: Boolean, video: Boolean, audio: Boolean) {
        protocolRequire(!video || !audio || negotiated,
            "Independent video/audio playback is not supported by this receiver; update the receiver", "UNSUPPORTED_CONFIG")
    }

    fun apply(root: JSONObject, negotiated: Boolean, video: Boolean, audio: Boolean): JSONObject {
        requireSelection(negotiated, video, audio)
        if (negotiated && video && audio)
            root.put(SELECTION, JSONObject().put("version", VERSION).put("mode", "independent"))
        return root
    }

    fun selection(root: JSONObject, negotiated: Boolean, video: Boolean, audio: Boolean) {
        if (!root.has(SELECTION)) {
            requireSelection(negotiated, video, audio)
            protocolRequire(!video || !audio, "Negotiated independent videoClock selection is missing",
                "UNSUPPORTED_CONFIG")
            return
        }
        val value = root.obj(SELECTION)
        val keys = value.keys().asSequence().toSet()
        protocolRequire(keys == setOf("version", "mode"), "Invalid videoClock members")
        val version = value.integer("version")
        protocolRequire(version == VERSION, "Incompatible video clock selection", "UNSUPPORTED_CONFIG")
        val mode = value.string("mode")
        protocolRequire(video && audio, "videoClock requires both tracks")
        protocolRequire(negotiated, "Video clock was not negotiated", "UNSUPPORTED_CONFIG")
        protocolRequire(mode == "independent",
            "Audio-led playback is no longer supported; update the sender for independent playback", "UNSUPPORTED_CONFIG")
    }
}
