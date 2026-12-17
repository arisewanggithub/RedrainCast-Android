package org.screencopy.receiver.protocol

import org.json.JSONObject

internal object StreamRecoveryProtocol {
    const val VERSION = 2
    const val REQUEST = "stream-recovery-request"
    const val KEY = "stream-recovery-key"
    const val COMPLETE = "stream-recovery-complete"
    private const val MAX_RECOVERY_DETAIL = 10_000_000_000L

    enum class RecoveryCause(val code: Int, val wireName: String) {
        Q1_PACKET_COUNT(1, "q1_packet_count"),
        Q1_BYTE_LIMIT(2, "q1_byte_limit"),
        Q1_PTS_SPAN(3, "q1_pts_span"),
        RETAINED_RESERVATION_BYTES(4, "retained_reservation_bytes"),
        DIAGNOSTIC_ISOLATION(5, "diagnostic_isolation"),
        SENDER_PRESSURE(6, "sender_pressure"),
        AUDIO_PREROLL_CAPACITY(7, "audio_preroll_capacity"),
        AUDIO_SOURCE_WINDOW_LOST(8, "audio_source_window_lost"),
        AUDIO_PROOF_CAPACITY(9, "audio_proof_capacity"),
        DEADLINE(10, "deadline"),
        SOURCE_CONFIGURATION(11, "source_configuration"),
        TRANSPORT(12, "transport");

        companion object {
            fun fromCode(code: Int): RecoveryCause = entries.firstOrNull { it.code == code }
                ?: throw ProtocolException("PROTOCOL", "Invalid recovery cause")
        }

    }

    data class RecoveryDetails(
        val queuedPackets: Int? = null,
        val queuedBytes: Int? = null,
        val attemptedPackets: Int? = null,
        val attemptedBytes: Long? = null,
        val ptsSpanUs: Long? = null,
        val maxPackets: Int? = null,
        val maxBytes: Int? = null,
        val maxSpanUs: Long? = null,
        val encodedBytes: Int? = null,
        val retainedDecodedBytes: Int? = null,
        val retainedInputBytes: Int? = null
    ) {
        init {
            listOf(queuedPackets, queuedBytes, attemptedPackets, maxPackets, maxBytes,
                encodedBytes, retainedDecodedBytes, retainedInputBytes).filterNotNull().forEach {
                require(it.toLong() in 0..MAX_RECOVERY_DETAIL) { "Out-of-range recovery detail" }
            }
            listOf(attemptedBytes, ptsSpanUs, maxSpanUs).filterNotNull().forEach {
                require(it in 0..MAX_RECOVERY_DETAIL) { "Out-of-range recovery detail" }
            }
        }

        fun json(): JSONObject = JSONObject().also { json ->
            queuedPackets?.let { json.put("queuedPackets", it) }
            queuedBytes?.let { json.put("queuedBytes", it) }
            attemptedPackets?.let { json.put("attemptedPackets", it) }
            attemptedBytes?.let { json.put("attemptedBytes", it) }
            ptsSpanUs?.let { json.put("ptsSpanUs", it) }
            maxPackets?.let { json.put("maxPackets", it) }
            maxBytes?.let { json.put("maxBytes", it) }
            maxSpanUs?.let { json.put("maxSpanUs", it) }
            encodedBytes?.let { json.put("encodedBytes", it) }
            retainedDecodedBytes?.let { json.put("retainedDecodedBytes", it) }
            retainedInputBytes?.let { json.put("retainedInputBytes", it) }
        }

        fun logFields(): String = buildList {
            queuedPackets?.let { add("queued_packets=$it") }
            queuedBytes?.let { add("queued_bytes=$it") }
            attemptedPackets?.let { add("attempted_packets=$it") }
            attemptedBytes?.let { add("attempted_bytes=$it") }
            ptsSpanUs?.let { add("pts_span_us=$it") }
            maxPackets?.let { add("max_packets=$it") }
            maxBytes?.let { add("max_bytes=$it") }
            maxSpanUs?.let { add("max_span_us=$it") }
            encodedBytes?.let { add("encoded_bytes=$it") }
            retainedDecodedBytes?.let { add("retained_decoded_bytes=$it") }
            retainedInputBytes?.let { add("retained_input_bytes=$it") }
        }.joinToString(" ")
    }

    data class RequestCause(
        val cause: RecoveryCause?,
        val details: RecoveryDetails = RecoveryDetails()
    ) {
        fun reason(): String = cause?.wireName ?: "receiver"
        fun logFields(): String = listOf(reason(), details.logFields()).filter { it.isNotEmpty() }.joinToString(" ")
    }

    fun request(track: Int, generation: Long, cause: RecoveryCause,
                details: RecoveryDetails = RecoveryDetails()): JSONObject {
        protocolRequire(track in 1..2 && generation in 1..Int.MAX_VALUE.toLong(),
            "Invalid recovery request fields")
        return JSONObject().put("state", REQUEST).put("track", track).put("generation", generation.toInt())
            .put("recoveryCause", cause.code).put("recoveryDetail", details.json())
    }

    fun requestCause(json: JSONObject): RequestCause {
        val code = json.opt("recoveryCause")
        val cause = if (code is Int) RecoveryCause.entries.firstOrNull { it.code == code } else null
        val detail = if (!json.has("recoveryDetail")) null else {
            val value = json.opt("recoveryDetail")
            protocolRequire(value is JSONObject, "Invalid recovery detail")
            value as JSONObject
        }
        if (cause == null) return RequestCause(null)
        if (detail == null) return RequestCause(cause)
        return RequestCause(cause, RecoveryDetails(
            queuedPackets = nonNegativeInt(detail, "queuedPackets"),
            queuedBytes = nonNegativeInt(detail, "queuedBytes"),
            attemptedPackets = nonNegativeInt(detail, "attemptedPackets"),
            attemptedBytes = nonNegativeLong(detail, "attemptedBytes"),
            ptsSpanUs = nonNegativeLong(detail, "ptsSpanUs"),
            maxPackets = nonNegativeInt(detail, "maxPackets"),
            maxBytes = nonNegativeInt(detail, "maxBytes"),
            maxSpanUs = nonNegativeLong(detail, "maxSpanUs"),
            encodedBytes = nonNegativeInt(detail, "encodedBytes"),
            retainedDecodedBytes = nonNegativeInt(detail, "retainedDecodedBytes"),
            retainedInputBytes = nonNegativeInt(detail, "retainedInputBytes")
        ))
    }

    private fun nonNegativeInt(json: JSONObject, name: String): Int? {
        if (!json.has(name)) return null
        val value = json.opt(name)
        protocolRequire(value is Int && value.toLong() in 0..MAX_RECOVERY_DETAIL,
            "Invalid recovery detail $name")
        return value as Int
    }

    private fun nonNegativeLong(json: JSONObject, name: String): Long? {
        if (!json.has(name)) return null
        val value = json.opt(name)
        protocolRequire(value is Int && value.toLong() in 0..MAX_RECOVERY_DETAIL ||
            value is Long && value in 0..MAX_RECOVERY_DETAIL,
            "Invalid recovery detail $name")
        return if (value is Int) value.toLong() else value as Long
    }

    fun timestamp(json: JSONObject, name: String): Long {
        val text = json.string(name, 20)
        protocolRequire(text.matches(Regex("0|[1-9][0-9]*")), "Invalid canonical $name")
        return text.toLongOrNull() ?: throw ProtocolException("PROTOCOL", "$name exceeds int64")
    }

    fun track(json: JSONObject): Int = json.integer("track").also {
        protocolRequire(it in 1..2, "Invalid recovery track")
    }

    fun status(state: String, track: Int, generation: Long, pts: Long): JSONObject {
        protocolRequire(state in setOf(KEY, COMPLETE) && track in 1..2 &&
            (state != KEY || track == 1) &&
            generation in 1..Int.MAX_VALUE.toLong() && pts >= 0,
            "Invalid recovery proof fields")
        return JSONObject().put("state", state).put("message", "Track $track recovery $state")
            .put("track", track).put("generation", generation.toInt())
            .put(if (track == 1) "keyPtsUs" else "audioPtsUs", pts.toString())
    }

}
