package org.screencopy.receiver.protocol

import org.json.JSONArray
import org.json.JSONObject

data class ReceiverOptions(
    val playbackStats: Boolean = false,
    val videoQueueLimitMs: Int? = null,
    val audioQueueLimitMs: Int? = null
)

data class ReceiverOptionCapabilities(
    val playbackStats: Boolean = false,
    val videoQueueLimitMs: Boolean = false,
    val audioQueueLimitMs: Boolean = false
) {
    fun intersect(other: ReceiverOptionCapabilities) = ReceiverOptionCapabilities(
        playbackStats && other.playbackStats,
        videoQueueLimitMs && other.videoQueueLimitMs,
        audioQueueLimitMs && other.audioQueueLimitMs
    )
    fun select(enabled: Boolean) = ReceiverOptions(playbackStats && enabled)
    fun wireValue(): JSONObject = JSONObject().put("version", 1)
        .put("supported", JSONArray().apply {
            if (playbackStats) put("playbackStats")
            if (videoQueueLimitMs) put("videoQueueLimitMs")
            if (audioQueueLimitMs) put("audioQueueLimitMs")
        })
}

object ReceiverOptionProtocol {
    const val MAXIMUM_BYTES = 2048
    val IMPLEMENTED = ReceiverOptionCapabilities(true, true, true)

    private fun envelope(root: JSONObject): JSONObject? {
        if (!root.has("receiverOptions")) return null
        val value = root.obj("receiverOptions")
        protocolRequire(StrictJson.encodedSize(value) <= MAXIMUM_BYTES, "receiverOptions exceeds 2048 UTF-8 bytes")
        val keys = value.keys().asSequence().toList()
        protocolRequire(keys.size <= 16 && keys.all { it.length in 1..64 && it.none(Char::isISOControl) },
            "Invalid receiverOptions members")
        return value
    }

    private fun revision(value: JSONObject): Int = value.integer("version").also {
        protocolRequire(it > 0, "receiverOptions.version must be positive")
    }

    fun capabilities(root: JSONObject): ReceiverOptionCapabilities {
        val value = envelope(root) ?: return ReceiverOptionCapabilities()
        val version = revision(value)
        val supported = value.array("supported")
        protocolRequire(supported.length() <= 16, "Too many receiver option names")
        val names = HashSet<String>()
        repeat(supported.length()) {
            val name = supported.opt(it)
            protocolRequire(name is String && name.length in 1..64 && name.none(Char::isISOControl) &&
                names.add(name), "Invalid or duplicate receiver option name")
        }
        return ReceiverOptionCapabilities(version == 1 && "playbackStats" in names,
            version == 1 && "videoQueueLimitMs" in names,
            version == 1 && "audioQueueLimitMs" in names)
    }

    fun selection(root: JSONObject, negotiated: ReceiverOptionCapabilities,
                  videoEnabled: Boolean = false, audioEnabled: Boolean = false): ReceiverOptions {
        val value = envelope(root) ?: run {
            protocolRequire(!videoEnabled && !audioEnabled,
                "Input queue limits are not supported by this sender; update the sender", "UNSUPPORTED_CONFIG")
            return ReceiverOptions()
        }
        val version = revision(value)
        val enabled = if (value.has("playbackStats")) value.boolean("playbackStats") else false
        val videoLimit = if (value.has("videoQueueLimitMs")) {
            protocolRequire(videoEnabled, "videoQueueLimitMs is only valid when video is enabled")
            protocolRequire(negotiated.videoQueueLimitMs, "Receiver does not support a video input queue limit; update the receiver",
                "UNSUPPORTED_CONFIG")
            queueLimit(value.integer("videoQueueLimitMs"))
        } else null
        val audioLimit = if (value.has("audioQueueLimitMs")) {
            protocolRequire(audioEnabled, "audioQueueLimitMs is only valid when audio is enabled")
            protocolRequire(negotiated.audioQueueLimitMs, "Receiver does not support an audio input queue limit; update the receiver",
                "UNSUPPORTED_CONFIG")
            queueLimit(value.integer("audioQueueLimitMs"))
        } else null
        if (videoEnabled)
            protocolRequire(version == 1 && negotiated.videoQueueLimitMs && videoLimit != null,
                "Receiver does not support a video input queue limit; update the receiver", "UNSUPPORTED_CONFIG")
        if (audioEnabled)
            protocolRequire(version == 1 && negotiated.audioQueueLimitMs && audioLimit != null,
                "Receiver does not support an audio input queue limit; update the receiver", "UNSUPPORTED_CONFIG")
        return ReceiverOptions(version == 1 && negotiated.playbackStats && enabled, videoLimit, audioLimit)
    }

    fun apply(root: JSONObject, options: ReceiverOptions,
              videoEnabled: Boolean = options.videoQueueLimitMs != null,
              audioEnabled: Boolean = options.audioQueueLimitMs != null): JSONObject = root.apply {
        if (!options.playbackStats && !videoEnabled && !audioEnabled) return@apply
        put("receiverOptions", JSONObject().put("version", 1).apply {
            if (videoEnabled) put("videoQueueLimitMs", queueLimit(options.videoQueueLimitMs))
            if (audioEnabled) put("audioQueueLimitMs", queueLimit(options.audioQueueLimitMs))
            if (options.playbackStats) put("playbackStats", true)
        })
    }

    fun accepted(root: JSONObject, options: ReceiverOptions, videoEnabled: Boolean, audioEnabled: Boolean) {
        val value = envelope(root) ?: throw ProtocolException("PROTOCOL", "SESSION_ACCEPT omitted receiverOptions")
        protocolRequire(revision(value) == 1, "SESSION_ACCEPT receiverOptions revision mismatch")
        fun verify(key: String, enabled: Boolean, expected: Int?) {
            if (enabled) {
                protocolRequire(expected != null && value.has(key) && value.integer(key) == expected,
                    "SESSION_ACCEPT $key confirmation mismatch")
            } else protocolRequire(!value.has(key), "SESSION_ACCEPT selected a disabled track queue limit")
        }
        verify("videoQueueLimitMs", videoEnabled, options.videoQueueLimitMs)
        verify("audioQueueLimitMs", audioEnabled, options.audioQueueLimitMs)
        protocolRequire((value.has("playbackStats") && value.boolean("playbackStats")) == options.playbackStats,
            "SESSION_ACCEPT playbackStats confirmation mismatch")
    }

    private fun queueLimit(value: Int?): Int {
        protocolRequire(value != null && value in QUEUE_LIMITS,
            "Input queue limit must be one of 250, 500, 750, 1000, or 2000 ms")
        return checkNotNull(value)
    }

    private val QUEUE_LIMITS = setOf(250, 500, 750, 1000, 2000)
}
