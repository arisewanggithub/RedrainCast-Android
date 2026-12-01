package dev.redrain.cast.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.screencopy.receiver.protocol.StrictJson
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Draft-13 values and complete in-memory frames only. No negotiation, admission, clocks or I/O.
 * Validation does not establish authorization, timely delivery, pinning or terminal commitment.
 */
internal object LiveSummaryWire {
    const val FRAME_BYTES = 16_384
    const val SOURCE_BYTES = 2048
    const val SOURCE_DEPTH = 7
    const val LANE_DEPTH = 8
    const val COMMON_DEPTH = 11

    private val decimal = Regex("0|-?[1-9][0-9]*")
    private val identifierPattern = Regex("[A-Za-z0-9_-]{1,64}")
    private val metricPattern = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
    private val reasons = setOf("requested", "lease_expired", "owner_revoked", "session_ended", "source_error")
    private val stages = setOf("encoded", "source_dropped", "queued", "queue_removed", "queue_dropped",
        "write_started", "written", "write_failed", "received", "admitted", "rejected",
        "decoder_input", "decoded", "skipped", "released", "rendered")
    private val coverage = setOf("not_applicable", "unavailable", "source_error", "worker_changed",
        "baseline", "delta", "discontinuity", "no_new_sample", "size_error")

    fun signed(value: Any?): Long {
        require(value is String && decimal.matches(value)) { "Invalid signed decimal" }
        return requireNotNull(value.toLongOrNull()) { "Decimal overflow" }
    }

    fun nonnegative(value: Any?): Long = signed(value).also { require(it >= 0) }
    fun positive(value: Any?): Long = nonnegative(value).also { require(it > 0) }
    fun integer(value: Any?): Int = (value as? Int)?.also { require(it >= 0) }
        ?: throw IllegalArgumentException("Invalid JSON integer")
    fun identifier(value: Any?): String = (value as? String)?.also { require(identifierPattern.matches(it)) }
        ?: throw IllegalArgumentException("Invalid identifier")
    fun timestamp(value: Any?): Long? = if (value === JSONObject.NULL) null else signed(value)
    fun count(value: Any?): Long? = if (value === JSONObject.NULL) null else nonnegative(value)

    fun elapsed(fromNs: Long?, throughNs: Long?): Long? {
        if (fromNs == null || throughNs == null || throughNs < fromNs) return null
        return try { Math.subtractExact(throughNs, fromNs) } catch (_: ArithmeticException) { null }
    }

    fun sum(values: List<Long?>): Long? {
        var total = 0L
        for (value in values) {
            if (value == null || value < 0) return null
            total = try { Math.addExact(total, value) } catch (_: ArithmeticException) { return null }
        }
        return total
    }

    data class Binding(
        val pairId: String, val captureEpoch: Long, val session: Long,
        val captureId: String, val clockId: String, val role: String
    ) {
        init {
            identifier(pairId); identifier(captureId); identifier(clockId)
            require(captureEpoch > 0 && session > 0 && role in setOf("sender", "receiver"))
        }
    }

    data class TrackApplicability(val video: String, val audio: String) {
        init { require(video in applicability && audio in applicability) }
        fun json(): JSONObject = JSONObject().put("video", video).put("audio", audio)
    }

    private val applicability = setOf("enabled", "disabled", "unknown")

    fun tracks(value: JSONObject): TrackApplicability {
        keys(value, setOf("video", "audio"))
        return TrackApplicability(text(value, "video"), text(value, "audio"))
    }

    fun combineTracks(sender: TrackApplicability, receiver: TrackApplicability): TrackApplicability {
        fun combine(a: String, b: String): String {
            if (a == "unknown" || b == "unknown") return "unknown"
            require(a == b) { "Track applicability mismatch" }
            return a
        }
        return TrackApplicability(combine(sender.video, receiver.video), combine(sender.audio, receiver.audio))
    }

    data class Terminal(val seq: Long, val reason: String, val pendingProducers: Long?, val tailTruncated: Boolean?)
    data class Source(
        val seq: Long, val monoNs: Long, val kind: String, val terminal: Terminal?,
        val semanticCoverageUnknown: Boolean
    )
    data class Watermarks(
        val publishedSeq: Long?, val oldestRetainedSeq: Long?, val latestRetainedSeq: Long?,
        val admissionTotal: Long?
    )
    data class Fit(val bytes: ByteArray?, val omitted: Set<String>) {
        val oversized: Boolean get() = bytes == null
    }
    data class Handshake(val type: Int, val session: Long, val payload: JSONObject)

    fun decodeObject(bytes: ByteArray, limit: Int = FRAME_BYTES, maxDepth: Int = COMMON_DEPTH): JSONObject {
        require(limit in 1..FRAME_BYTES && maxDepth in 1..COMMON_DEPTH)
        require(bytes.size in 1..limit) { "Invalid JSON byte length" }
        return StrictJson.decode(bytes, maxDepth = maxDepth, trackSizes = true).also { depth(it, 1, maxDepth) }
    }

    fun encodeObject(value: JSONObject, limit: Int = FRAME_BYTES, maxDepth: Int = COMMON_DEPTH): ByteArray {
        require(limit in 1..FRAME_BYTES && maxDepth in 1..COMMON_DEPTH)
        depth(value, 1, maxDepth)
        val bytes = value.toString().toByteArray(Charsets.UTF_8)
        decodeObject(bytes, limit, maxDepth)
        return bytes
    }

    private fun depth(value: Any?, level: Int, maximum: Int) {
        when (value) {
            is JSONObject -> {
                require(level <= maximum) { "JSON container depth exceeded" }
                value.keys().forEach { depth(value.get(it), level + 1, maximum) }
            }
            is JSONArray -> {
                require(level <= maximum) { "JSON container depth exceeded" }
                repeat(value.length()) { depth(value.get(it), level + 1, maximum) }
            }
            is String -> {
                var i = 0
                while (i < value.length) {
                    val char = value[i++]
                    if (char.isHighSurrogate()) require(i < value.length && value[i++].isLowSurrogate())
                    else require(!char.isLowSurrogate())
                }
            }
            is Double -> require(value.isFinite())
            is Float -> require(value.isFinite())
        }
    }

    fun encodeLengthFrame(value: JSONObject): ByteArray {
        val bytes = encodeObject(value, maxDepth = LANE_DEPTH)
        return ByteBuffer.allocate(4 + bytes.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(bytes.size).put(bytes).array()
    }

    fun decodeLengthFrame(frame: ByteArray): JSONObject {
        require(frame.size in 5..FRAME_BYTES + 4)
        val length = ByteBuffer.wrap(frame, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
        require(length in 1..FRAME_BYTES.toLong() && frame.size.toLong() == length + 4)
        return decodeObject(frame.copyOfRange(4, frame.size), maxDepth = LANE_DEPTH)
    }

    fun encodeHandshake(type: Int, session: Long, payload: JSONObject): ByteArray {
        require(session > 0 && type in setOf(1, 5))
        validateHandshakePayload(type, payload)
        val bytes = encodeObject(payload, maxDepth = LANE_DEPTH)
        return ByteBuffer.allocate(40 + bytes.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(0x53435059).putShort(3).putShort(type.toShort()).putInt(bytes.size)
            .putInt(0).putLong(session).putInt(0).putInt(0).putLong(-1).put(bytes).array()
    }

    fun decodeHandshake(frame: ByteArray, expectedSession: Long): Handshake {
        require(expectedSession > 0 && frame.size in 41..FRAME_BYTES + 40)
        val header = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN)
        require(header.int == 0x53435059 && header.short.toInt() == 3)
        val type = header.short.toInt() and 0xffff
        val length = header.int.toLong() and 0xffffffffL
        require(type in setOf(1, 5) && length in 1..FRAME_BYTES.toLong() && length + 40 == frame.size.toLong())
        require(header.int == 0 && header.long == expectedSession && header.int == 0 &&
            header.int == 0 && header.long == -1L) { "Invalid diagnostic SCPY identity" }
        val payload = decodeObject(frame.copyOfRange(40, frame.size), maxDepth = LANE_DEPTH)
        validateHandshakePayload(type, payload)
        return Handshake(type, expectedSession, payload)
    }

    private fun validateHandshakePayload(type: Int, value: JSONObject) {
        if (type == 5) {
            keys(value, setOf("code", "message"))
            require(text(value, "code") in setOf("SESSION_ENDED", "BUSY", "PROTOCOL", "EPOCH_EXHAUSTED"))
            require(text(value, "message") == "diagnostic unavailable")
            return
        }
        require(text(value, "role") == "diagnostic-live" && integer(value.opt("version")) == 1)
        identifier(value.opt("pairId")); positive(value.opt("captureEpoch"))
        if (value.has("state")) {
            keys(value, setOf("role", "version", "state", "pairId", "captureEpoch"))
            require(text(value, "state") == "reserved")
        } else {
            keys(value, setOf("role", "version", "pairId", "captureEpoch", "ownerToken", "attachToken", "leaseMs", "expected"))
            LiveCastIdentity.parse(value.opt("expected"))
            token(value.opt("ownerToken"), false); token(value.opt("attachToken"), true)
            require(integer(value.opt("leaseMs")) == 60000)
        }
    }

    fun validateHandshakeBinding(handshake: Handshake, binding: Binding) {
        require(handshake.session == binding.session)
        require(handshake.type == 1)
        validateHandshakePayload(1, handshake.payload)
        require(handshake.payload.opt("pairId") == binding.pairId &&
            positive(handshake.payload.opt("captureEpoch")) == binding.captureEpoch)
    }

    private fun token(value: Any?, lowercase: Boolean): ByteArray {
        require(value is String && value.length == 64)
        require(value.all { it in '0'..'9' || it in 'a'..'f' || (!lowercase && it in 'A'..'F') })
        return ByteArray(32) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun tokensEqual(actual: Any?, expected: Any?, lowercase: Boolean): Boolean =
        MessageDigest.isEqual(token(actual, lowercase), token(expected, lowercase))

    fun validateAttach(value: JSONObject, binding: Binding, expectedAttachToken: String) {
        keys(value, setOf("v", "type", "session", "pairId", "captureEpoch", "attachToken", "leaseMs", "expected"))
        LiveCastIdentity.parse(value.opt("expected"))
        require(integer(value.opt("v")) == 1 && text(value, "type") == "ATTACH")
        pairIdentity(value, binding)
        require(integer(value.opt("leaseMs")) == 60000 &&
            tokensEqual(value.opt("attachToken"), expectedAttachToken, true))
    }

    fun validateReady(value: JSONObject, binding: Binding): TrackApplicability {
        keys(value, setOf("v", "type", "session", "pairId", "captureEpoch", "captureId", "clockId",
            "leaseMs", "bootstrap"))
        require(integer(value.opt("v")) == 1 && text(value, "type") == "READY")
        pairIdentity(value, binding)
        require(value.opt("captureId") == binding.captureId && value.opt("clockId") == binding.clockId)
        require(integer(value.opt("leaseMs")) in 1..60000)
        val bootstrap = obj(value, "bootstrap")
        keys(bootstrap, setOf("kind", "attachedNs", "tracks", "trackApplicability"))
        require(text(bootstrap, "kind") == "late_attach")
        signed(bootstrap.opt("attachedNs"))
        if (bootstrap.opt("tracks") !== JSONObject.NULL) {
            val array = array(bootstrap, "tracks")
            require(array.length() <= 2)
            val seen = HashSet<Int>()
            repeat(array.length()) {
                val track = array.get(it) as? JSONObject ?: invalid()
                keys(track, setOf("track", "generation"))
                val id = integer(track.opt("track"))
                require(id in 1..2 && seen.add(id) && integer(track.opt("generation")) > 0)
            }
        }
        return tracks(obj(bootstrap, "trackApplicability"))
    }

    fun validateLane(value: JSONObject, binding: Binding, mask: TrackApplicability): Source? {
        require(binding.role == "receiver")
        require(StrictJson.encodedSize(value) in 1..FRAME_BYTES) { "Invalid encoded lane byte length" }
        val common = setOf("v", "type", "session", "pairId", "captureEpoch", "captureId")
        val type = text(value, "type")
        keys(value, common + when (type) {
            "HEARTBEAT", "STOP" -> emptySet()
            "LOSS" -> setOf("watermarks")
            "RECORD" -> setOf("record")
            else -> invalid()
        })
        require(integer(value.opt("v")) == 1)
        pairIdentity(value, binding)
        require(value.opt("captureId") == binding.captureId)
        encodeObject(value, maxDepth = LANE_DEPTH)
        return when (type) {
            "LOSS" -> { validateWatermarks(array(value, "watermarks")); null }
            "RECORD" -> validateSource(obj(value, "record"), binding, mask)
            else -> null
        }
    }

    private fun pairIdentity(value: JSONObject, binding: Binding) {
        require(value.opt("pairId") == binding.pairId &&
            positive(value.opt("captureEpoch")) == binding.captureEpoch &&
            positive(value.opt("session")) == binding.session) { "Binding mismatch" }
    }

    fun validateSource(value: JSONObject, binding: Binding, mask: TrackApplicability): Source {
        require(StrictJson.encodedSize(value) in 1..SOURCE_BYTES) { "Invalid encoded source byte length" }
        encodeObject(value, SOURCE_BYTES, SOURCE_DEPTH)
        return source(value, binding, mask)
    }

    fun validateSource(
        record: JSONObject, role: String, session: Long, captureId: String,
        mask: TrackApplicability = TrackApplicability("unknown", "unknown")
    ): Source = validateSource(record, Binding("validation", 1, session, captureId, "validation", role), mask)

    fun validateSource(
        record: JSONObject, role: String, session: Long, captureId: String,
        videoApplicability: String, audioApplicability: String
    ): Source = validateSource(record, role, session, captureId,
        TrackApplicability(videoApplicability, audioApplicability))

    fun validateLoss(watermarks: JSONArray): Watermarks = validateWatermarks(watermarks)

    private fun source(value: JSONObject, binding: Binding, mask: TrackApplicability): Source {
        keys(value, setOf("captureId", "seq", "monoNs", "kind", "data", "role", "session"))
        require(identifier(value.opt("captureId")) == binding.captureId &&
            text(value, "role") == binding.role && positive(value.opt("session")) == binding.session)
        val seq = positive(value.opt("seq"))
        val mono = signed(value.opt("monoNs"))
        val kind = text(value, "kind")
        val data = obj(value, "data")
        return when (kind) {
            "diagnostic_stopped" -> {
                keys(data, setOf("reason", "pendingProducers", "tailTruncated"))
                require(text(data, "reason") in reasons)
                Source(seq, mono, kind, Terminal(seq, text(data, "reason"),
                    count(data.opt("pendingProducers")), nullableBoolean(data.opt("tailTruncated"))), false)
            }
            "LIVE_SUMMARY" -> Source(seq, mono, kind, null, summary(data, binding.role, mask))
            else -> invalid()
        }
    }

    private fun summary(data: JSONObject, role: String, mask: TrackApplicability): Boolean {
        val final = boolean(data.opt("final"))
        val required = setOf("schema", "startedNs", "sampledAtNs", "final", "video", "audio", "queue",
            "videoProducersPending", "videoTailUnknown", "audioCoverage", "audioTailUnknown",
            "nativeTailUnknown", "admissionDrops") +
            if (final) setOf("audioStopNs", "audioFenceAcknowledged") else emptySet()
        if (!final) require(!data.has("audioStopNs") && !data.has("audioFenceAcknowledged"))
        var unknown = metrics(data, required, setOf("queueSizeOmitted", "videoSizeOmitted", "anomalies"))
        require(text(data, "schema") == "live_summary_v1")
        val started = signed(data.opt("startedNs"))
        val sampled = signed(data.opt("sampledAtNs"))
        if (elapsed(started, sampled) == null) unknown = true
        count(data.opt("videoProducersPending")); count(data.opt("admissionDrops"))
        val videoTail = boolean(data.opt("videoTailUnknown"))
        val audioTail = boolean(data.opt("audioTailUnknown"))
        val nativeTail = boolean(data.opt("nativeTailUnknown"))
        require(text(data, "audioCoverage") in coverage)
        trueFlags(data, "queueSizeOmitted", "videoSizeOmitted")
        if (data.has("queueSizeOmitted")) require(data.opt("queue") === JSONObject.NULL)
        if (data.has("videoSizeOmitted")) require(data.opt("video") === JSONObject.NULL && videoTail)
        if (final) {
            timestamp(data.opt("audioStopNs")); nullableBoolean(data.opt("audioFenceAcknowledged"))
        }
        if (mask.video == "disabled") require(data.opt("video") === JSONObject.NULL)
        if (mask.audio == "disabled" || role == "sender") {
            require(data.opt("audio") === JSONObject.NULL && text(data, "audioCoverage") == "not_applicable" &&
                !audioTail && !nativeTail)
            if (mask.audio == "disabled" && final)
                require(data.opt("audioStopNs") === JSONObject.NULL && data.opt("audioFenceAcknowledged") === JSONObject.NULL)
        } else {
            require(text(data, "audioCoverage") != "not_applicable")
        }
        val audio = nullableObject(data, "audio")
        if (audio != null) unknown = this.audio(audio, started) || unknown
        val video = nullableObject(data, "video")
        if (video != null) unknown = this.video(video) || unknown
        val queue = nullableObject(data, "queue")
        if (queue != null) {
            keys(queue, setOf("video", "audio"))
            for (track in listOf("video", "audio")) {
                val entry = nullableObject(queue, track)
                if ((if (track == "video") mask.video else mask.audio) == "disabled") require(entry == null)
                if (entry != null) unknown = this.queue(entry, role) || unknown
            }
        }
        if (data.has("anomalies") && data.opt("anomalies") !== JSONObject.NULL)
            anomalies(obj(data, "anomalies"), audio)
        if ((audio == null && role == "receiver" && mask.audio != "disabled") ||
            (video == null && mask.video != "disabled") ||
            (queue == null && (mask.audio != "disabled" || mask.video != "disabled")) || !data.has("anomalies") ||
            data.opt("anomalies") === JSONObject.NULL || mask.audio == "unknown" || mask.video == "unknown" ||
            audioTail || nativeTail || (videoTail && mask.video != "disabled") ||
            data.has("queueSizeOmitted") || data.has("videoSizeOmitted"))
            unknown = true
        return unknown
    }

    private fun audio(value: JSONObject, attachedNs: Long): Boolean {
        val required = setOf("producer", "epoch", "generation", "sampleId", "sampleRate", "mode",
            "fromNs", "toNs", "baselineNs", "partial", "missedSamples", "silenceFrames", "silenceEpisodes",
            "discardedFrames", "zeroWrites", "nativeAvailable", "nativeReadNs", "nativeBaselineNs",
            "nativeFromNs", "nativeToNs", "nativeUnderruns", "nativeResetsObserved")
        var unknown = metrics(value, required, setOf("attachGap", "nativeAttachGap", "workerChanged", "sourceError"))
        identifier(value.opt("producer")); positive(value.opt("epoch")); positive(value.opt("sampleId"))
        require(integer(value.opt("generation")) > 0 && integer(value.opt("sampleRate")) > 0)
        require(text(value, "mode") in setOf("playback_output", "virtual_discard"))
        boolean(value.opt("partial")); trueFlags(value, "attachGap", "nativeAttachGap", "workerChanged", "sourceError")
        val to = signed(value.opt("toNs"))
        val from = timestamp(value.opt("fromNs"))
        val baseline = timestamp(value.opt("baselineNs"))
        if (elapsed(from, to) == null || elapsed(attachedNs, baseline) == null) unknown = true
        listOf("missedSamples", "silenceFrames", "silenceEpisodes", "discardedFrames", "zeroWrites")
            .forEach { if (count(value.opt(it)) == null) unknown = true }
        val native = boolean(value.opt("nativeAvailable"))
        if (text(value, "mode") == "virtual_discard") require(!native)
        val nativeTimes = listOf("nativeReadNs", "nativeBaselineNs", "nativeFromNs", "nativeToNs")
        val nativeCounts = listOf("nativeUnderruns", "nativeResetsObserved")
        nativeTimes.forEach { timestamp(value.opt(it)) }
        nativeCounts.forEach { count(value.opt(it)) }
        if (!native) {
            require((nativeTimes + nativeCounts).all { value.opt(it) === JSONObject.NULL })
            unknown = true
        } else {
            val read = timestamp(value.opt("nativeReadNs"))
            require(read != null) { "Native availability requires an actual read" }
            val nativeBaseline = timestamp(value.opt("nativeBaselineNs"))
            if (elapsed(attachedNs, read) == null || elapsed(attachedNs, nativeBaseline) == null ||
                elapsed(timestamp(value.opt("nativeFromNs")), timestamp(value.opt("nativeToNs"))) == null ||
                timestamp(value.opt("nativeToNs")) != read || nativeCounts.any { count(value.opt(it)) == null })
                unknown = true
        }
        return unknown || boolean(value.opt("partial")) ||
            listOf("attachGap", "nativeAttachGap", "workerChanged", "sourceError").any { value.has(it) }
    }

    private fun video(value: JSONObject): Boolean {
        val required = setOf("generation", "baselineFromNs", "baselineThroughNs", "sampledFromNs",
            "sampledThroughNs", "partial", "previousGenerationTailUnknown", "replacements",
            "unsampledEarlierGenerationUnknown", "concurrentGenerationChange", "contentionDrops",
            "counterOverflow", "stages")
        var unknown = metrics(value, required, setOf("generationContentionDrops", "generationCoverageUnknown"))
        require(integer(value.opt("generation")) > 0)
        for (prefix in listOf("baseline", "sampled")) {
            if (elapsed(timestamp(value.opt("${prefix}FromNs")), timestamp(value.opt("${prefix}ThroughNs"))) == null)
                unknown = true
        }
        listOf("partial", "previousGenerationTailUnknown", "unsampledEarlierGenerationUnknown",
            "concurrentGenerationChange").forEach { if (boolean(value.opt(it))) unknown = true }
        listOf("replacements", "contentionDrops", "counterOverflow").forEach {
            if (count(value.opt(it)) != 0L) unknown = true
        }
        if (value.has("generationContentionDrops") && count(value.opt("generationContentionDrops")) != 0L) unknown = true
        trueFlags(value, "generationCoverageUnknown")
        if (value.has("generationCoverageUnknown")) unknown = true
        val stageValues = obj(value, "stages")
        stageValues.keys().forEach {
            require(it in stages) { "Unknown video stage" }
            if (count(stageValues.opt(it)) == null) unknown = true
        }
        return unknown || stageValues.length() == 0
    }

    private fun queue(value: JSONObject, role: String): Boolean {
        val status = text(value, "status")
        if (status in setOf("unavailable", "worker_changed", "source_error", "request_exhausted")) {
            keys(value, setOf("status"))
            return true
        }
        require(status in setOf("available", "stale"))
        val maximumBytes = if (role == "sender") "maxMediaBytes" else "maxBytes"
        val unknown = metrics(value, setOf("status", "generation", "observedAtNs", "ageNs", "requestId",
            "entries", "entryUnit", "bytes", "oldestAtNs", "maxEntries", maximumBytes), setOf("workerChanged"))
        require(integer(value.opt("generation")) > 0)
        signed(value.opt("observedAtNs")); positive(value.opt("requestId"))
        val age = count(value.opt("ageNs"))
        require(age == null || age < 5_000_000_000L || status == "stale")
        require(text(value, "entryUnit") == if (role == "sender") "messages" else "packets")
        listOf("entries", "bytes", "maxEntries", maximumBytes).forEach { nullableInteger(value.opt(it)) }
        timestamp(value.opt("oldestAtNs")); trueFlags(value, "workerChanged")
        return unknown || age == null || status == "stale" || value.has("workerChanged")
    }

    private fun anomalies(value: JSONObject, audio: JSONObject?) {
        keys(value, setOf("window", "examples", "suppressedExamples"))
        val examples = array(value, "examples")
        require(examples.length() <= 4)
        count(value.opt("suppressedExamples"))
        if (value.opt("window") === JSONObject.NULL) {
            require(examples.length() == 0 && value.opt("suppressedExamples") === JSONObject.NULL)
        } else {
            val window = obj(value, "window")
            keys(window, setOf("source", "producer", "epoch", "fromNs", "toNs"))
            require(text(window, "source") in setOf("audio", "video", "queue", "system"))
            identifier(window.opt("producer")); positive(window.opt("epoch"))
            require(elapsed(signed(window.opt("fromNs")), signed(window.opt("toNs"))) != null)
            if (text(window, "source") == "audio" && audio != null)
                require(window.opt("producer") == audio.opt("producer") && window.opt("epoch") == audio.opt("epoch"))
        }
        repeat(examples.length()) {
            val example = examples.get(it) as? JSONObject ?: invalid()
            keys(example, setOf("reason", "observedAtNs"))
            require(text(example, "reason") in setOf("source_error", "worker_changed", "native_counter_reset",
                "queue_pressure", "admission_drop"))
            timestamp(example.opt("observedAtNs"))
            encodeObject(example, 192, SOURCE_DEPTH)
        }
    }

    fun validateWatermarks(value: JSONArray): Watermarks {
        require(value.length() == 7 && value.opt(0) == "live1")
        val published = count(value.opt(1))
        val oldest = count(value.opt(2))
        val latest = count(value.opt(3))
        require((oldest == null) == (latest == null))
        if (oldest != null && latest != null) {
            require((oldest == 0L && latest == 0L) || (oldest > 0 && latest >= oldest))
            require(published == null || latest <= published)
        }
        if (published == 0L) require(oldest == 0L && latest == 0L)
        val total = count(value.opt(4))
        val admissions = value.opt(5) as? JSONArray ?: invalid()
        val retentions = value.opt(6) as? JSONArray ?: invalid()
        require(admissions.length() == 5 && retentions.length() == 3)
        val counts = ArrayList<Long?>(5)
        repeat(5) {
            val triple = admissions.opt(it) as? JSONArray ?: invalid()
            require(triple.length() == 3)
            val n = count(triple.opt(0))
            counts.add(n)
            val first = timestamp(triple.opt(1))
            val last = timestamp(triple.opt(2))
            paired(n, first, last, false)
        }
        require(total == sum(counts)) { "Admission total mismatch" }
        repeat(3) {
            val quadruple = retentions.opt(it) as? JSONArray ?: invalid()
            require(quadruple.length() == 4)
            sequenceLoss(count(quadruple.opt(0)), nullablePositive(quadruple.opt(1)),
                nullablePositive(quadruple.opt(2)), boolean(quadruple.opt(3)))
        }
        return Watermarks(published, oldest, latest, total)
    }

    fun validateProxyLoss(value: JSONObject) {
        keys(value, setOf("intake", "forced", "retention"))
        for (key in listOf("intake", "forced", "retention")) {
            val loss = nullableObject(value, key) ?: continue
            keys(loss, setOf("count", "firstSeq", "lastSeq", "exactRange"))
            sequenceLoss(count(loss.opt("count")), nullablePositive(loss.opt("firstSeq")),
                nullablePositive(loss.opt("lastSeq")), boolean(loss.opt("exactRange")))
        }
    }

    private fun paired(n: Long?, first: Long?, last: Long?, sequence: Boolean) {
        require((first == null) == (last == null))
        if (n == 0L) require(first == null && last == null)
        if (first != null && last != null) {
            require(first <= last)
            if (sequence) require(first > 0)
        }
    }

    private fun sequenceLoss(n: Long?, first: Long?, last: Long?, exact: Boolean) {
        paired(n, first, last, true)
        if (exact) {
            require(n != null && n > 0 && first != null && last != null)
            val width = try { Math.addExact(Math.subtractExact(last, first), 1L) }
                catch (_: ArithmeticException) { invalid() }
            require(width == n)
        }
    }

    /** Checks only the ordered LOSS's values; the caller must prove immediate ordering and pin/commit fences. */
    fun validateTerminalLink(watermarks: JSONArray, terminal: Source): Terminal {
        val facts = terminal.terminal ?: invalid()
        val loss = validateWatermarks(watermarks)
        require(loss.publishedSeq == facts.seq && loss.oldestRetainedSeq != null &&
            loss.latestRetainedSeq != null && loss.oldestRetainedSeq > 0 &&
            facts.seq in loss.oldestRetainedSeq..loss.latestRetainedSeq)
        return facts
    }

    fun validateTerminalFacts(
        terminal: JSONObject?, confirmed: Boolean?, pendingProducers: Any?, tailTruncated: Any?,
        matched: Terminal?
    ) {
        val pending = count(pendingProducers)
        val tail = nullableBoolean(tailTruncated)
        if (terminal != null) {
            keys(terminal, setOf("seq", "kind"))
            positive(terminal.opt("seq"))
            require(text(terminal, "kind") == "diagnostic_stopped")
        }
        if (confirmed == true) {
            require(terminal != null && matched != null &&
                positive(terminal.opt("seq")) == matched.seq &&
                pending == matched.pendingProducers && tail == matched.tailTruncated)
        } else {
            require(pending == null && tail == null)
        }
    }

    /** Fits a copy before a ticket exists; failure represents one possible admission failure, not a counted drop. */
    fun fitSource(value: JSONObject, binding: Binding, mask: TrackApplicability, ceiling: Int = SOURCE_BYTES): Fit {
        require(ceiling in 1..SOURCE_BYTES)
        val copy = decodeObject(encodeObject(value, maxDepth = SOURCE_DEPTH), maxDepth = SOURCE_DEPTH)
        source(copy, binding, mask)
        val omitted = LinkedHashSet<String>()
        fun fits(): ByteArray? {
            source(copy, binding, mask)
            val bytes = encodeObject(copy, maxDepth = SOURCE_DEPTH)
            return bytes.takeIf { it.size <= ceiling }
        }
        fits()?.let { return Fit(it, omitted.toSet()) }
        if (copy.opt("kind") != "LIVE_SUMMARY") return Fit(null, omitted)
        val data = obj(copy, "data")
        if (data.has("anomalies")) {
            data.remove("anomalies"); omitted.add("anomalies")
            fits()?.let { return Fit(it, omitted.toSet()) }
        }
        if (data.opt("queue") !== JSONObject.NULL) {
            data.put("queue", JSONObject.NULL).put("queueSizeOmitted", true); omitted.add("queue")
            fits()?.let { return Fit(it, omitted.toSet()) }
        }
        if (data.opt("video") !== JSONObject.NULL) {
            data.put("video", JSONObject.NULL).put("videoSizeOmitted", true).put("videoTailUnknown", true)
            omitted.add("video"); fits()?.let { return Fit(it, omitted.toSet()) }
        }
        if (data.opt("audio") !== JSONObject.NULL) {
            data.put("audio", JSONObject.NULL).put("audioCoverage", "size_error")
                .put("audioTailUnknown", true).put("nativeTailUnknown", true)
            omitted.add("audio"); fits()?.let { return Fit(it, omitted.toSet()) }
        }
        return Fit(null, omitted.toSet())
    }

    private fun metrics(value: JSONObject, required: Set<String>, optional: Set<String>): Boolean {
        require(required.all { value.has(it) }) { "Missing required metric" }
        val extensions = value.keys().asSequence().toSet() - required - optional
        require(extensions.all { metricPattern.matches(it) }) { "Unsupported metric extension name" }
        return extensions.isNotEmpty()
    }

    private fun keys(value: JSONObject, names: Set<String>) {
        require(value.keys().asSequence().toSet() == names) { "Unexpected or missing keys" }
    }
    private fun trueFlags(value: JSONObject, vararg names: String) {
        names.forEach { if (value.has(it)) require(boolean(value.opt(it))) }
    }
    private fun nullablePositive(value: Any?): Long? = if (value === JSONObject.NULL) null else positive(value)
    private fun nullableInteger(value: Any?): Int? = if (value === JSONObject.NULL) null else integer(value)
    private fun boolean(value: Any?): Boolean = value as? Boolean ?: invalid()
    private fun nullableBoolean(value: Any?): Boolean? = if (value === JSONObject.NULL) null else boolean(value)
    private fun text(value: JSONObject, key: String): String = value.opt(key) as? String ?: invalid()
    private fun obj(value: JSONObject, key: String): JSONObject = value.opt(key) as? JSONObject ?: invalid()
    private fun array(value: JSONObject, key: String): JSONArray = value.opt(key) as? JSONArray ?: invalid()
    private fun nullableObject(value: JSONObject, key: String): JSONObject? =
        if (value.opt(key) === JSONObject.NULL) null else obj(value, key)
    private fun invalid(): Nothing = throw IllegalArgumentException("Invalid live-summary value")
}
