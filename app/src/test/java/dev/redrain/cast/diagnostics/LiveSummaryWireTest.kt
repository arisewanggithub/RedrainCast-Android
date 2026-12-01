package dev.redrain.cast.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** All fixtures are local, proposed draft-13 values, not interoperability evidence. */
class LiveSummaryWireTest {
    private val binding = LiveSummaryWire.Binding("p", 7, 9, "r", "cr", "receiver")
    private val enabled = LiveSummaryWire.TrackApplicability("enabled", "enabled")
    private val disabledAudio = LiveSummaryWire.TrackApplicability("enabled", "disabled")
    private val attachToken = "0123456789abcdef".repeat(4)

    @Test fun canonicalValuesDistinguishUnknownObservedZeroAndNegativeClocks() {
        assertEquals(Long.MIN_VALUE, LiveSummaryWire.signed(Long.MIN_VALUE.toString()))
        assertEquals(Long.MAX_VALUE, LiveSummaryWire.positive(Long.MAX_VALUE.toString()))
        assertEquals(-30L, LiveSummaryWire.timestamp("-30"))
        assertNull(LiveSummaryWire.timestamp(JSONObject.NULL))
        assertNull(LiveSummaryWire.count(JSONObject.NULL))
        assertEquals(0L, LiveSummaryWire.count("0"))
        for (bad in listOf("-0", "+1", "01", "-01", "", " 1", "9223372036854775808",
            "-9223372036854775809", 1, true, null))
            rejects { LiveSummaryWire.signed(bad) }
        rejects { LiveSummaryWire.nonnegative("-1") }
        rejects { LiveSummaryWire.positive("0") }
        for (bad in listOf("1", 1L, 1.0, true, -1, JSONObject.NULL))
            rejects { LiveSummaryWire.integer(bad) }
        assertEquals(0, LiveSummaryWire.integer(0))
        assertNull(LiveSummaryWire.elapsed(Long.MIN_VALUE, Long.MAX_VALUE))
        assertNull(LiveSummaryWire.elapsed(1, 0))
        assertNull(LiveSummaryWire.elapsed(null, 0))
        assertEquals(20L, LiveSummaryWire.elapsed(-30, -10))
        assertNull(LiveSummaryWire.sum(listOf(Long.MAX_VALUE, 1)))
        assertNull(LiveSummaryWire.sum(listOf(0, null)))
    }

    @Test fun exactTrackMasksCombineWithoutInferringDisabled() {
        assertEquals("unknown", LiveSummaryWire.combineTracks(enabled,
            LiveSummaryWire.TrackApplicability("unknown", "enabled")).video)
        assertEquals(disabledAudio, LiveSummaryWire.tracks(disabledAudio.json()))
        rejects { LiveSummaryWire.combineTracks(enabled, disabledAudio) }
        rejects { LiveSummaryWire.tracks(disabledAudio.json().put("other", "disabled")) }
        rejects { LiveSummaryWire.TrackApplicability("off", "disabled") }
        rejects { LiveSummaryWire.Binding("p", 0, 9, "r", "cr", "receiver") }
        rejects { LiveSummaryWire.identifier("non-ascii-é") }
    }

    @Test fun strictParserRejectsMalformedUtf8DuplicatesTrailingValuesAndExcessContainers() {
        for (bad in listOf(
            """{"v":1,"v":1}""", """{"v":NaN}""", """{"v":Infinity}""",
            """{"v":1}{}""", """{"v":"\ud800"}""", """{"v":01}""", """{"v":1,}"""
        )) rejects { LiveSummaryWire.decodeObject(bad.toByteArray()) }
        rejects { LiveSummaryWire.decodeObject(byteArrayOf(123, 34, -61, 34, 58, 48, 125)) }
        rejects { LiveSummaryWire.decodeObject(ByteArray(16_385)) }
        var nested = JSONObject().put("x", "v")
        repeat(6) { nested = JSONObject().put("x", nested) }
        LiveSummaryWire.encodeObject(nested, maxDepth = 7)
        rejects { LiveSummaryWire.encodeObject(JSONObject().put("x", nested), maxDepth = 7) }
    }

    @Test fun lengthFramesAreExactUnsignedBoundedAndNeverAcceptExtraHeadersOrLf() {
        val lane = lane("STOP")
        val encoded = LiveSummaryWire.encodeLengthFrame(lane)
        assertEquals(lane.toString(), LiveSummaryWire.decodeLengthFrame(encoded).toString())
        for (size in listOf(0, -1, 16_385)) {
            val changed = encoded.copyOf()
            ByteBuffer.wrap(changed).order(ByteOrder.BIG_ENDIAN).putInt(size)
            rejects { LiveSummaryWire.decodeLengthFrame(changed) }
        }
        rejects { LiveSummaryWire.decodeLengthFrame(encoded.copyOf(encoded.size - 1)) }
        rejects { LiveSummaryWire.decodeLengthFrame(encoded + byteArrayOf(10)) }
        rejects { LiveSummaryWire.decodeLengthFrame(encoded + encoded) }
        val maximum = JSONObject().put("x", "a".repeat(16_376))
        assertEquals(16_384, LiveSummaryWire.encodeObject(maximum).size)
        assertEquals(16_388, LiveSummaryWire.encodeLengthFrame(maximum).size)
        rejects { LiveSummaryWire.encodeLengthFrame(maximum.put("x", "a".repeat(16_377))) }
    }

    @Test fun scpyDiagnosticHandshakeChecksEveryHeaderIdentityAndCredentialEncoding() {
        val hello = hello()
        val frame = LiveSummaryWire.encodeHandshake(1, 9, hello)
        val decoded = LiveSummaryWire.decodeHandshake(frame, 9)
        LiveSummaryWire.validateHandshakeBinding(decoded, binding)
        assertEquals(hello.toString(), decoded.payload.toString())
        for (offset in listOf(0, 4, 6, 8, 12, 16, 24, 28, 32)) {
            val bad = frame.copyOf()
            bad[offset] = (bad[offset].toInt() xor 1).toByte()
            rejects { LiveSummaryWire.decodeHandshake(bad, 9) }
        }
        rejects { LiveSummaryWire.decodeHandshake(frame, 10) }
        rejects { LiveSummaryWire.decodeHandshake(frame.copyOf(frame.size - 1), 9) }
        rejects { LiveSummaryWire.decodeHandshake(frame + byteArrayOf(0), 9) }
        rejects { LiveSummaryWire.encodeHandshake(1, 9, hello().put("attachToken", attachToken.uppercase())) }
        rejects { LiveSummaryWire.encodeHandshake(1, 9, hello().put("ownerToken", "g".repeat(64))) }
        assertTrue(LiveSummaryWire.tokensEqual("AB".repeat(32), "ab".repeat(32), false))
        assertFalse(LiveSummaryWire.tokensEqual("ab".repeat(32), "ac".repeat(32), true))
        val ack = JSONObject("""{"role":"diagnostic-live","version":1,"state":"reserved","pairId":"p","captureEpoch":"7"}""")
        assertFalse(LiveSummaryWire.decodeHandshake(LiveSummaryWire.encodeHandshake(1, 9, ack), 9).payload.has("attachToken"))
        rejects { LiveSummaryWire.encodeHandshake(1, 9, ack.put("ownerToken", "a".repeat(64))) }
        val rejection = JSONObject("""{"code":"BUSY","message":"diagnostic unavailable"}""")
        assertEquals(5, LiveSummaryWire.decodeHandshake(LiveSummaryWire.encodeHandshake(5, 9, rejection), 9).type)
        rejects { LiveSummaryWire.encodeHandshake(5, 9, rejection.put("message", "private failure")) }
    }

    @Test fun attachReadyAndLaneValidateBindingExactKeysAndUnknownApplicability() {
        val attach = JSONObject().put("v", 1).put("type", "ATTACH").put("session", "9").put("pairId", "p")
            .put("captureEpoch", "7").put("attachToken", attachToken).put("leaseMs", 60000)
            .put("expected", identity().json())
        LiveSummaryWire.validateAttach(attach, binding, attachToken)
        rejects { LiveSummaryWire.validateAttach(attach, binding, "f".repeat(64)) }
        rejects { LiveSummaryWire.validateAttach(attach.put("captureEpoch", "8"), binding, attachToken) }
        val ready = JSONObject("""{"v":1,"type":"READY","session":"9","pairId":"p","captureEpoch":"7","captureId":"r","clockId":"cr","leaseMs":59000,"bootstrap":{"kind":"late_attach","attachedNs":"-30","tracks":[],"trackApplicability":{"video":"unknown","audio":"unknown"}}}""")
        assertEquals("unknown", LiveSummaryWire.validateReady(ready, binding).audio)
        val generations = ready.getJSONObject("bootstrap").getJSONArray("tracks")
        generations.put(JSONObject().put("track", 1).put("generation", 2))
        generations.put(JSONObject().put("track", 1).put("generation", 3))
        rejects { LiveSummaryWire.validateReady(ready, binding) }
        LiveSummaryWire.validateLane(lane("STOP"), binding, enabled)
        rejects { LiveSummaryWire.validateLane(lane("STOP").put("clockId", "cr"), binding, enabled) }
        rejects { LiveSummaryWire.validateLane(lane("HEARTBEAT").put("session", "10"), binding, enabled) }
        rejects { LiveSummaryWire.validateLane(lane("ENDED"), binding, enabled) }
        rejects { LiveSummaryWire.validateLane(lane("RECORD").put("record", summary().put("captureId", "s")), binding, enabled) }
    }

    @Test fun terminalIsExactAndLegacyCaptureEndedNeverBecomesTerminal() {
        val terminal = LiveSummaryWire.validateSource(terminal(), "receiver", 9, "r")
        assertEquals(2L, terminal.terminal?.seq)
        assertNull(terminal.terminal?.pendingProducers)
        assertEquals(true, terminal.terminal?.tailTruncated)
        rejects { LiveSummaryWire.validateSource(terminal().put("kind", "CAPTURE_ENDED"), binding, enabled) }
        rejects { LiveSummaryWire.validateSource(terminal().put("role", "sender"), binding, enabled) }
        rejects { LiveSummaryWire.validateSource(terminal().put("clockId", "cr"), binding, enabled) }
        rejects { LiveSummaryWire.validateSource(terminal().apply {
            getJSONObject("data").put("pendingProducers", 0)
        }, binding, enabled) }
        val loss = emptyLoss().put(1, "2").put(2, "2").put(3, "2")
        assertEquals(terminal.terminal, LiveSummaryWire.validateTerminalLink(loss, terminal))
        rejects { LiveSummaryWire.validateTerminalLink(emptyLoss(), terminal) }
        rejects { LiveSummaryWire.validateTerminalLink(loss.put(1, "3"), terminal) }
        rejects { LiveSummaryWire.validateTerminalLink(emptyLoss().put(1, "2"), terminal) }
        val reference = JSONObject().put("seq", "2").put("kind", "diagnostic_stopped")
        LiveSummaryWire.validateTerminalFacts(reference, true, JSONObject.NULL, true, terminal.terminal)
        rejects { LiveSummaryWire.validateTerminalFacts(reference, true, "0", false, terminal.terminal) }
        rejects { LiveSummaryWire.validateTerminalFacts(reference, true, JSONObject.NULL, true, null) }
        rejects { LiveSummaryWire.validateTerminalFacts(null, false, "0", false, null) }
        LiveSummaryWire.validateTerminalFacts(null, null, JSONObject.NULL, JSONObject.NULL, null)
    }

    @Test fun watermarkKnownEmptyUnknownBoundsAndObservedSignedAdmissionTimes() {
        assertEquals(0L, LiveSummaryWire.validateLoss(emptyLoss()).oldestRetainedSeq)
        val evicted = emptyLoss().put(1, "5")
        evicted.getJSONArray(6).put(0, JSONArray().put("5").put("1").put("5").put(true))
        assertEquals(0L, LiveSummaryWire.validateLoss(evicted).latestRetainedSeq)
        val unknown = emptyLoss().put(1, JSONObject.NULL).put(2, JSONObject.NULL).put(3, JSONObject.NULL)
        assertNull(LiveSummaryWire.validateLoss(unknown).publishedSeq)
        val admission = emptyLoss().put(4, "2")
        admission.getJSONArray(5).put(0, JSONArray().put("2").put("-30").put("0"))
        assertEquals(2L, LiveSummaryWire.validateLoss(admission).admissionTotal)
        admission.put(4, JSONObject.NULL).getJSONArray(5)
            .put(0, JSONArray().put(JSONObject.NULL).put("-30").put("-10"))
        assertNull(LiveSummaryWire.validateLoss(admission).admissionTotal)
    }

    @Test fun watermarkRejectsMarkerPairRangesFalseExactnessAndWrongTotals() {
        for ((published, oldest, latest) in listOf(
            Triple("0", JSONObject.NULL, JSONObject.NULL), Triple("2", "1", JSONObject.NULL),
            Triple("2", "1", "3"), Triple("2", "0", "1")
        )) rejects { LiveSummaryWire.validateLoss(emptyLoss().put(1, published).put(2, oldest).put(3, latest)) }
        for (range in listOf(
            JSONArray("""[null,"1",null,false]"""), JSONArray("""["0","1","1",false]"""),
            JSONArray("""["2","1","3",true]"""), JSONArray("""[null,"1","2",true]"""),
            JSONArray("""["2",null,null,true]""")
        )) rejects { LiveSummaryWire.validateLoss(emptyLoss().apply { getJSONArray(6).put(0, range) }) }
        rejects { LiveSummaryWire.validateLoss(emptyLoss().put(4, "1")) }
        rejects { LiveSummaryWire.validateLoss(emptyLoss().apply {
            getJSONArray(5).put(0, JSONArray("""["1","-10","-30"]"""))
        }) }
        val overflow = emptyLoss().put(4, JSONObject.NULL)
        overflow.getJSONArray(5).put(0, JSONArray().put(Long.MAX_VALUE.toString()).put(JSONObject.NULL).put(JSONObject.NULL))
        overflow.getJSONArray(5).put(1, JSONArray().put("1").put(JSONObject.NULL).put(JSONObject.NULL))
        assertNull(LiveSummaryWire.validateLoss(overflow).admissionTotal)
        rejects { LiveSummaryWire.validateLoss(overflow.put(4, "0")) }
        val proxy = JSONObject("""{"intake":{"count":null,"firstSeq":"1","lastSeq":"2","exactRange":false},"forced":null,"retention":null}""")
        LiveSummaryWire.validateProxyLoss(proxy)
        rejects { LiveSummaryWire.validateProxyLoss(proxy.apply { getJSONObject("intake").put("exactRange", true) }) }
    }

    @Test fun requiredNullableFieldsTrueOnlyFlagsAndMetricExtensionBoundaries() {
        assertTrue(LiveSummaryWire.validateSource(summary(), binding, enabled).semanticCoverageUnknown)
        rejects { LiveSummaryWire.validateSource(summary().apply { getJSONObject("data").remove("queue") }, binding, enabled) }
        rejects { LiveSummaryWire.validateSource(summary().apply {
            getJSONObject("data").put("audioStopNs", JSONObject.NULL)
        }, binding, enabled) }
        rejects { LiveSummaryWire.validateSource(summary().apply {
            getJSONObject("data").put("queueSizeOmitted", false)
        }, binding, enabled) }
        rejects { LiveSummaryWire.validateSource(summary().apply {
            getJSONObject("data").put("schema", "live_summary_v2")
        }, binding, enabled) }
        val extension = summary().apply { getJSONObject("data").put("futureMetric", "unknown") }
        assertTrue(LiveSummaryWire.validateSource(extension, binding, enabled).semanticCoverageUnknown)
        val stages = video().getJSONObject("stages").put("physical_display", "0")
        rejects { LiveSummaryWire.validateSource(summary().apply {
            getJSONObject("data").put("video", video().put("stages", stages))
        }, binding, enabled) }
        rejects { LiveSummaryWire.validateSource(summary().put("futureMetric", 0), binding, enabled) }
        val overflow = summary().apply {
            getJSONObject("data").put("video", video().put("counterOverflow", "1").apply {
                getJSONObject("stages").put("decoded", JSONObject.NULL)
            })
        }
        assertTrue(LiveSummaryWire.validateSource(overflow, binding, enabled).semanticCoverageUnknown)
    }

    @Test fun disabledAudioRequiresNullSourceQueueNativeAndStopFields() {
        val valid = summary(true).apply {
            getJSONObject("data").put("audioCoverage", "not_applicable")
                .put("audioTailUnknown", false).put("nativeTailUnknown", false)
                .put("audioStopNs", JSONObject.NULL)
        }
        LiveSummaryWire.validateSource(valid, binding, disabledAudio)
        LiveSummaryWire.validateSource(valid, "receiver", 9, "r", "enabled", "disabled")
        rejects { LiveSummaryWire.validateSource(valid, "receiver", 9, "r", "enabled", "unknown") }
        rejects { LiveSummaryWire.validateSource(valid, "receiver", 9, "r", "enabled", "off") }
        rejects { LiveSummaryWire.validateSource(valid, binding, enabled) }
        rejects { LiveSummaryWire.validateSource(summary(), binding, disabledAudio) }
        rejects { LiveSummaryWire.validateSource(valid.apply {
            getJSONObject("data").put("audioStopNs", "0")
        }, binding, disabledAudio) }
    }

    @Test fun nativeUnavailableAndVirtualDiscardCannotInventHealthyZero() {
        val record = summary().apply { getJSONObject("data").put("audio", audio()) }
        LiveSummaryWire.validateSource(record, binding, enabled)
        val data = record.getJSONObject("data").getJSONObject("audio")
        rejects { LiveSummaryWire.validateSource(record.apply { data.put("nativeUnderruns", "0") }, binding, enabled) }
        data.put("nativeUnderruns", JSONObject.NULL).put("mode", "virtual_discard")
        LiveSummaryWire.validateSource(record, binding, enabled)
        rejects { LiveSummaryWire.validateSource(record.apply { data.put("nativeAvailable", true) }, binding, enabled) }
        data.put("nativeReadNs", "-40").put("nativeBaselineNs", "-40")
            .put("nativeFromNs", "-40").put("nativeToNs", "-40").put("nativeUnderruns", "0")
            .put("nativeResetsObserved", "0").put("mode", "playback_output")
        assertTrue(LiveSummaryWire.validateSource(record, binding, enabled).semanticCoverageUnknown)
    }

    @Test fun queueStatusOnlyExactnessRoleUnitsAndFreshnessRemainStrict() {
        fun record(entry: JSONObject) = summary().apply {
            getJSONObject("data").put("queue", JSONObject().put("video", entry).put("audio", JSONObject.NULL))
        }
        LiveSummaryWire.validateSource(record(queue()), binding, enabled)
        LiveSummaryWire.validateSource(record(queue().put("ageNs", JSONObject.NULL)), binding, enabled)
        rejects { LiveSummaryWire.validateSource(record(queue().put("ageNs", "5000000000")), binding, enabled) }
        LiveSummaryWire.validateSource(record(queue().put("status", "stale").put("ageNs", "5000000000")), binding, enabled)
        rejects { LiveSummaryWire.validateSource(record(JSONObject().put("status", "unavailable").put("entries", 0)),
            binding, enabled) }
        rejects { LiveSummaryWire.validateSource(record(queue().put("entryUnit", "messages")), binding, enabled) }
        val sender = record(queue().put("entryUnit", "messages").put("maxMediaBytes", 65536).apply { remove("maxBytes") })
            .put("captureId", "s").put("role", "sender").apply {
                getJSONObject("data").put("audioCoverage", "not_applicable")
                    .put("audioTailUnknown", false).put("nativeTailUnknown", false)
            }
        LiveSummaryWire.validateSource(sender, "sender", 9, "s", enabled)
    }

    @Test fun anomaliesHaveBoundedExactExamplesAndNoInventedUnknownWindowCounts() {
        fun record(anomaly: JSONObject) = summary().apply { getJSONObject("data").put("anomalies", anomaly) }
        LiveSummaryWire.validateSource(record(unknownAnomalies()), binding, enabled)
        rejects { LiveSummaryWire.validateSource(record(unknownAnomalies().put("suppressedExamples", "0")), binding, enabled) }
        val anomaly = anomalies()
        repeat(5) { anomaly.getJSONArray("examples").put(JSONObject().put("reason", "queue_pressure").put("observedAtNs", "-10")) }
        rejects { LiveSummaryWire.validateSource(record(anomaly), binding, enabled) }
        rejects { LiveSummaryWire.validateSource(record(anomalies().apply {
            getJSONObject("window").put("toNs", "-40")
        }), binding, enabled) }
        rejects { LiveSummaryWire.validateSource(record(anomalies().apply {
            getJSONArray("examples").put(JSONObject().put("reason", "queue_pressure")
                .put("observedAtNs", "-10").put("extra", "secret"))
        }), binding, enabled) }
    }

    @Test fun fittingExactly2048AcceptsOnceAnd2049TrimsWithoutMutatingOrCountingDrops() {
        val record = summary().apply { getJSONObject("data").put("anomalies", anomalies()) }
        val data = record.getJSONObject("data")
        data.put("futureMetric", "")
        val base = record.toString().toByteArray(Charsets.UTF_8).size
        data.put("futureMetric", "x".repeat(2048 - base))
        assertEquals(2048, record.toString().toByteArray(Charsets.UTF_8).size)
        val exact = LiveSummaryWire.fitSource(record, binding, enabled)
        assertEquals(2048, exact.bytes?.size)
        assertTrue(exact.omitted.isEmpty())
        data.put("futureMetric", data.getString("futureMetric") + "x")
        assertEquals(2049, record.toString().toByteArray(Charsets.UTF_8).size)
        rejects { LiveSummaryWire.validateSource(record, binding, enabled) }
        val before = record.toString()
        val trimmed = LiveSummaryWire.fitSource(record, binding, enabled)
        assertEquals(setOf("anomalies"), trimmed.omitted)
        val result = LiveSummaryWire.decodeObject(checkNotNull(trimmed.bytes))
        assertEquals("0", result.getJSONObject("data").getString("admissionDrops"))
        assertEquals(data.getString("futureMetric"), result.getJSONObject("data").getString("futureMetric"))
        assertTrue(LiveSummaryWire.validateSource(result, binding, enabled).semanticCoverageUnknown)
        assertFalse(result.getJSONObject("data").has("anomalies"))
        assertEquals(before, record.toString())
        assertTrue(LiveSummaryWire.fitSource(record, binding, enabled, ceiling = 1).oversized)
    }

    @Test fun sourceByteLimitCountsOriginalWhitespaceNotOnlyReserializedSize() {
        val compact = summary().toString()
        val oversized = compact.dropLast(1) + " ".repeat(2048) + "}"
        val parsed = LiveSummaryWire.decodeObject(oversized.toByteArray())
        rejects { LiveSummaryWire.validateSource(parsed, binding, enabled) }
        val sourceInLane = lane("RECORD").toString().dropLast(1) + ",\"record\":" + oversized + "}"
        val parsedLane = LiveSummaryWire.decodeObject(sourceInLane.toByteArray(), maxDepth = 8)
        rejects { LiveSummaryWire.validateLane(parsedLane, binding, enabled) }
        val payload = sourceInLane.toByteArray(Charsets.UTF_8)
        val rawFrame = ByteBuffer.allocate(4 + payload.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(payload.size).put(payload).array()
        rejects { LiveSummaryWire.validateLane(LiveSummaryWire.decodeLengthFrame(rawFrame), binding, enabled) }
    }

    @Test fun fittingDropsCategoriesInContractOrderAndMarksMissingAudioTail() {
        val record = summary().apply {
            getJSONObject("data").put("anomalies", anomalies()).put("queue",
                JSONObject().put("video", queue()).put("audio", JSONObject.NULL))
                .put("video", video()).put("audio", audio())
        }
        val minimal = summary()
        val target = minimal.toString().toByteArray().size + 120
        val fit = LiveSummaryWire.fitSource(record, binding, enabled, target)
        assertFalse(fit.oversized)
        assertEquals(listOf("anomalies", "queue", "video", "audio"), fit.omitted.toList())
        val data = LiveSummaryWire.decodeObject(checkNotNull(fit.bytes)).getJSONObject("data")
        assertEquals("size_error", data.getString("audioCoverage"))
        assertTrue(data.getBoolean("audioTailUnknown"))
        assertTrue(data.getBoolean("nativeTailUnknown"))
        assertEquals("0", data.getString("admissionDrops"))
    }

    private fun summary(final: Boolean = false): JSONObject {
        val data = JSONObject().put("schema", "live_summary_v1").put("startedNs", "-30")
            .put("sampledAtNs", "-10").put("final", final).put("video", JSONObject.NULL)
            .put("audio", JSONObject.NULL).put("queue", JSONObject.NULL).put("videoProducersPending", "0")
            .put("videoTailUnknown", true).put("audioCoverage", "unavailable").put("audioTailUnknown", true)
            .put("nativeTailUnknown", true).put("admissionDrops", "0")
        if (final) data.put("audioStopNs", "-10").put("audioFenceAcknowledged", JSONObject.NULL)
        return JSONObject().put("captureId", "r").put("seq", "1").put("monoNs", "-10")
            .put("kind", "LIVE_SUMMARY").put("data", data).put("role", "receiver").put("session", "9")
    }

    private fun terminal(): JSONObject = JSONObject().put("captureId", "r").put("seq", "2").put("monoNs", "-9")
        .put("kind", "diagnostic_stopped").put("data", JSONObject().put("reason", "requested")
            .put("pendingProducers", JSONObject.NULL).put("tailTruncated", true))
        .put("role", "receiver").put("session", "9")

    private fun hello(): JSONObject = JSONObject().put("role", "diagnostic-live").put("version", 1)
        .put("pairId", "p").put("captureEpoch", "7").put("ownerToken", "AB".repeat(32))
        .put("attachToken", attachToken).put("leaseMs", 60000)
        .put("expected", identity().json())

    private fun identity() = LiveCastIdentity(9, LivePeerIdentity("cs", "a".repeat(32), "cr", "receiver"))

    private fun lane(type: String): JSONObject = JSONObject().put("v", 1).put("type", type)
        .put("session", "9").put("pairId", "p").put("captureEpoch", "7").put("captureId", "r")

    private fun emptyLoss(): JSONArray {
        val admissions = JSONArray()
        repeat(5) { admissions.put(JSONArray().put("0").put(JSONObject.NULL).put(JSONObject.NULL)) }
        val retentions = JSONArray()
        repeat(3) { retentions.put(JSONArray().put("0").put(JSONObject.NULL).put(JSONObject.NULL).put(false)) }
        return JSONArray().put("live1").put("0").put("0").put("0").put("0").put(admissions).put(retentions)
    }

    private fun video(): JSONObject = JSONObject("""{"generation":1,"baselineFromNs":"-30","baselineThroughNs":"-20","sampledFromNs":"-20","sampledThroughNs":"-10","partial":false,"previousGenerationTailUnknown":false,"replacements":"0","unsampledEarlierGenerationUnknown":false,"concurrentGenerationChange":false,"contentionDrops":"0","counterOverflow":"0","stages":{"decoded":"3"}}""")

    private fun audio(): JSONObject = JSONObject("""{"producer":"a","epoch":"1","generation":1,"sampleId":"2","sampleRate":48000,"mode":"playback_output","fromNs":"-20","toNs":"-10","baselineNs":"-20","partial":true,"missedSamples":"0","silenceFrames":"0","silenceEpisodes":"0","discardedFrames":"0","zeroWrites":"0","nativeAvailable":false,"nativeReadNs":null,"nativeBaselineNs":null,"nativeFromNs":null,"nativeToNs":null,"nativeUnderruns":null,"nativeResetsObserved":null}""")

    private fun queue(): JSONObject = JSONObject("""{"status":"available","generation":1,"observedAtNs":"-10","ageNs":"0","requestId":"1","entries":1,"entryUnit":"packets","bytes":null,"oldestAtNs":null,"maxEntries":64,"maxBytes":65536}""")

    private fun unknownAnomalies(): JSONObject = JSONObject("""{"window":null,"examples":[],"suppressedExamples":null}""")
    private fun anomalies(): JSONObject = JSONObject("""{"window":{"source":"queue","producer":"q","epoch":"1","fromNs":"-30","toNs":"-10"},"examples":[],"suppressedExamples":"0"}""")

    private fun rejects(block: () -> Unit) {
        assertThrows(IllegalArgumentException::class.java) { block() }
    }
}
