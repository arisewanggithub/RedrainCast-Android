package org.screencopy.receiver.protocol

import org.json.JSONObject

/** C-010940 / AERR-P1: permanent audio failure with an established positive identity. */
data class AudioTrackFailure(val code: String, val detail: String, val generation: Int, val incarnation: Int) {
    fun message(session: Long): Message {
        requireDetail(detail)
        val result = Message.json(Type.ERROR, JSONObject().put("code", code).put("message", detail)
            .put("fatal", false).put("track", 2).put("generation", generation)
            .put("incarnation", incarnation), session)
        parse(result)
        return result
    }

    companion object {
        fun parse(message: Message): AudioTrackFailure {
            Wire.validateMessage(message)
            protocolRequire(message.type == Type.ERROR && message.session > 0,
                "Invalid track-local audio ERROR header")
            val json = StrictJson.decode(message.payload,
                canonicalPositiveIntegers = setOf("track", "generation", "incarnation"))
            protocolRequire(json.keys().asSequence().toSet() ==
                setOf("code", "message", "fatal", "track", "generation", "incarnation"),
                "Invalid track-local audio ERROR fields")
            val code = json.string("code")
            val detail = json.string("message")
            requireDetail(detail)
            protocolRequire(code in setOf("AUDIO_FAILED", "TIMEOUT") && json.opt("fatal") == false &&
                json.opt("fatal") is Boolean && json.integer("track") == 2,
                "Invalid track-local audio ERROR")
            return AudioTrackFailure(code, detail, json.integer("generation"), json.integer("incarnation"))
        }

        private fun requireDetail(detail: String) {
            protocolRequire(detail.codePointCount(0, detail.length) in 1..2048 &&
                detail.indices.all { index ->
                    val char = detail[index]
                    when {
                        Character.isHighSurrogate(char) -> index + 1 < detail.length &&
                            Character.isLowSurrogate(detail[index + 1])
                        Character.isLowSurrogate(char) -> index > 0 &&
                            Character.isHighSurrogate(detail[index - 1])
                        else -> true
                    }
                }, "Invalid track-local audio ERROR message")
        }
    }
}
