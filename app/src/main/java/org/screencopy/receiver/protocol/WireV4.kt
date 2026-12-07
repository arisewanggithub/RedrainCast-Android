package org.screencopy.receiver.protocol

import java.io.InputStream
import java.io.OutputStream

/**
 * V4 codec with incarnation-aware payload validation; it never accepts v3 frames.
 */
object WireV4 {
    const val VERSION = 4

    fun read(input: InputStream, started: () -> Unit = {}, received: (Type) -> Unit = {}): Message =
        Wire.readVersion(input, VERSION, started, received).also(LaneV4::validatePayload)

    fun write(output: OutputStream, message: Message) {
        if (message.type != Type.VIDEO_FRAME && message.type != Type.AUDIO_PACKET) message.json()
        LaneV4.validatePayload(message)
        Wire.writeVersion(output, message, VERSION)
    }
}

/** Identity of one media socket, scoped to an accepted session and track. */
data class LaneV4(val session: Long, val track: Int, val token: String, val incarnation: Int) {
    init {
        protocolRequire(session > 0 && track in 1..2 && incarnation > 0 &&
            token.matches(Regex("[0-9a-fA-F]{64}")), "Invalid media lane identity")
    }

    fun requireHello(message: Message) {
        Wire.validateMessage(message)
        protocolRequire(message.type == Type.HELLO && message.session == session, "Invalid media HELLO session")
        val json = message.json()
        protocolRequire(json.string("role", 16) == "media" &&
            channelTrack(json.string("channel", 16)) == track &&
            json.string("token", 64) == token && incarnation(json) == incarnation,
            "Media HELLO identity mismatch")
    }

    fun requireAcknowledgement(message: Message) {
        Wire.validateMessage(message)
        protocolRequire(message.type == Type.HELLO && message.session == session, "Invalid media acknowledgement session")
        val json = message.json()
        protocolRequire(channelTrack(json.string("channel", 16)) == track && incarnation(json) == incarnation,
            "Media acknowledgement identity mismatch")
    }

    fun requireConfig(message: Message) = requireTrackMessage(message, Type.STREAM_CONFIG)

    fun requireReady(message: Message, generation: Long) {
        requireTrackMessage(message, Type.STREAM_READY)
        protocolRequire(generation in 1..Int.MAX_VALUE.toLong() && message.generation == generation,
            "STREAM_READY generation mismatch")
    }

    private fun requireTrackMessage(message: Message, type: Type) {
        Wire.validateMessage(message)
        protocolRequire(message.type == type && message.session == session && message.track == track &&
            message.generation in 1..Int.MAX_VALUE.toLong(), "Track message identity mismatch")
        val json = message.json()
        protocolRequire(incarnation(json) == incarnation, "Track message incarnation mismatch")
        if (type == Type.STREAM_READY) protocolRequire(json.boolean("ok"), "STREAM_READY is not ready")
    }

    companion object {
        private fun channelTrack(channel: String): Int = when (channel) {
            "video" -> 1
            "audio" -> 2
            else -> throw ProtocolException("PROTOCOL", "Invalid media channel")
        }

        private fun incarnation(json: org.json.JSONObject): Int = json.integer("incarnation").also {
            protocolRequire(it > 0, "Invalid lane incarnation")
        }

        internal fun validatePayload(message: Message) {
            when (message.type) {
                Type.HELLO -> {
                    val json = message.json()
                    if (json.opt("role") == "media") {
                        protocolRequire(message.session > 0, "Media HELLO requires a session")
                        channelTrack(json.string("channel", 16))
                        protocolRequire(json.string("token", 64).matches(Regex("[0-9a-fA-F]{64}")),
                            "Invalid media token")
                        incarnation(json)
                    } else if (!json.has("role") && json.has("channel")) {
                        protocolRequire(message.session > 0, "Media acknowledgement requires a session")
                        channelTrack(json.string("channel", 16))
                        incarnation(json)
                    }
                }
                Type.STREAM_CONFIG, Type.STREAM_READY -> {
                    val json = message.json()
                    incarnation(json)
                    if (message.type == Type.STREAM_CONFIG && json.has("audioRecovery")) {
                        protocolRequire(message.track == 2, "Audio recovery on non-audio track")
                        AudioRecoveryCommit.deferred(json)
                    }
                    if (message.type == Type.STREAM_CONFIG && json.opt("codec") in setOf("aac", "opus"))
                        protocolRequire(!json.has("recoveryPtsUs"), "V4 CONFIG cannot commit an audio cutoff")
                    if (message.type == Type.STREAM_READY && json.has("readyNonce")) {
                        protocolRequire(message.track == 2, "Audio nonce on non-audio track")
                        AudioRecoveryCommit.requireNonce(json)
                    }
                    if (message.type == Type.STREAM_READY) protocolRequire(json.boolean("ok"), "STREAM_READY is not ready")
                }
                Type.AUDIO_RECOVERY_COMMIT -> AudioRecoveryCommit.parse(message)
                else -> Unit
            }
        }
    }
}
