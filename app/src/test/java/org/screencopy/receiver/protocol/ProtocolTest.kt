package org.screencopy.receiver.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream

class ProtocolTest {
    @Test fun aacIsRejectedAtRequestAndActualConfigurationBoundaries() {
        val request = dev.screencopy.sender.Settings().request().apply {
            getJSONObject("audio").put("codec", "aac")
        }
        val requestError = assertThrows(ProtocolException::class.java) { Request.parse(request) }
        assertEquals("UNSUPPORTED_CONFIG", requestError.code)

        val config = org.json.JSONObject("""{"codec":"aac","sampleRate":48000,"channels":2,"csd":["EZA="]}""")
        val configError = assertThrows(ProtocolException::class.java) {
            Configuration.audio(config, Request("h264", "aac", 60, ""))
        }
        assertEquals("UNSUPPORTED_CONFIG", configError.code)
    }

    @Test fun receiverPreservesPeerProvidedCompressedAudioRates() {
        for (codec in listOf("opus")) {
            for (rate in listOf(1, 128_000, 192_000, 256_000, 320_000, 512_000)) {
                val request = dev.screencopy.sender.Settings().request().apply {
                    getJSONObject("audio").put("codec", codec).put("bitrate", rate)
                }
                val parsed = Request.parse(withQueueLimits(request),
                    negotiated = ReceiverOptionCapabilities(videoQueueLimitMs = true, audioQueueLimitMs = true),
                    videoClockNegotiated = true)
                assertEquals(codec, parsed.audioCodec)
                assertEquals(rate, parsed.audioBitrate)
            }
        }
    }

    private fun fixture(name: String): ByteArray =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(name)).use { it.readBytes() }
    private fun hex(text: String) = text.trim().chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun json(text: String) = StrictJson.decode(text.toByteArray())
    private fun withQueueLimits(root: JSONObject): JSONObject {
        val video = !root.obj("video").has("enabled") || root.obj("video").boolean("enabled")
        val audio = root.obj("audio").boolean("enabled")
        ReceiverOptionProtocol.apply(root,
            ReceiverOptions(videoQueueLimitMs = 250.takeIf { video }, audioQueueLimitMs = 250.takeIf { audio }),
            videoEnabled = video, audioEnabled = audio)
        return VideoClockProtocol.apply(root, negotiated = true, video = video, audio = audio)
    }

    @Test fun receivedCallbackPrecedesJsonValidationButFollowsCompletePayload() {
        val bytes = ByteArrayOutputStream().also {
            Wire.write(it, Message(Type.HELLO, payload = """{"broken":}""".toByteArray()))
        }.toByteArray()
        var received: Type? = null
        assertThrows(ProtocolException::class.java) {
            Wire.read(ByteArrayInputStream(bytes), {}, { received = it })
        }
        assertEquals(Type.HELLO, received)
        received = null
        assertThrows(EOFException::class.java) {
            Wire.read(ByteArrayInputStream(bytes.copyOf(bytes.size - 1)), {}, { received = it })
        }
        assertNull(received)
    }

    @Test fun exactSharedWireFixtures() {
        val cases = StrictJson.decode(fixture("v3.json")).array("cases")
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val historical = hex(case.string("hex"))
            val bytes = if (historical.size >= 6 && java.nio.ByteBuffer.wrap(historical).int == Wire.MAGIC &&
                historical[4] == 0.toByte() && historical[5] == 3.toByte())
                HistoricalV3Fixtures.replayV4(historical) else historical
            if (case.boolean("valid")) {
                val packet = Wire.read(ByteArrayInputStream(bytes))
                val encoded = ByteArrayOutputStream().also { Wire.write(it, packet) }.toByteArray()
                assertArrayEquals(case.string("name"), bytes, encoded)
            } else {
                try {
                    Wire.read(ByteArrayInputStream(bytes))
                    fail("Accepted invalid shared fixture ${case.string("name")}")
                } catch (_: ProtocolException) {
                    // Invalid fields are rejected before payload allocation.
                } catch (_: EOFException) {
                    // Truncation must never become a valid packet.
                }
            }
        }
    }

    @Test fun readsAcrossEveryFragmentBoundaryAndCoalescedFrames() {
        val message = Message.json(Type.PING, JSONObject().put("nonce", 123), 23)
        val bytes = ByteArrayOutputStream().also { Wire.write(it, message); Wire.write(it, message) }.toByteArray()
        for (chunk in 1..bytes.size) {
            val input = object : InputStream() {
                val source = ByteArrayInputStream(bytes)
                override fun read(): Int = source.read()
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int = source.read(buffer, offset, minOf(length, chunk))
            }
            assertEquals(123, Wire.read(input).json().integer("nonce"))
            assertEquals(123, Wire.read(input).json().integer("nonce"))
            assertEquals(-1, input.read())
        }
    }

    @Test fun allTruncationsAreErrors() {
        val message = Message.json(Type.PING, JSONObject().put("nonce", 1), 1)
        val bytes = ByteArrayOutputStream().also { Wire.write(it, message) }.toByteArray()
        for (length in bytes.indices) {
            assertThrows("length=$length", EOFException::class.java) {
                Wire.read(ByteArrayInputStream(bytes.copyOf(length)))
            }
        }
    }

    @Test fun strictJsonRejectsAmbiguousAndCoercibleInput() {
        listOf(
            """{"x":1,"x":2}""", """{"x":{"a":1,"a":2}}""",
            """{"x":NaN}""", """{"x":01}""", """{"x":+1}""",
            """{"x":2147483648}""", """{"x":1,}""", """{'x':1}""",
            """{"x":"\ud800"}""", """{"x":1}garbage"""
        ).forEach { input ->
            assertThrows(input, ProtocolException::class.java) { json(input) }
        }
        assertThrows(ProtocolException::class.java) { json("""{"x":"1"}""").integer("x") }
        assertThrows(ProtocolException::class.java) { json("""{"x":1.0}""").integer("x") }
        assertThrows(ProtocolException::class.java) { json("""{"x":"true"}""").boolean("x") }
        assertThrows(ProtocolException::class.java) { StrictJson.decode(byteArrayOf(0xc3.toByte(), 0x28)) }
    }

    @Test fun sharedCodeFreeHelloDiscoveryAndInternalSessionSchema() {
        val session = StrictJson.decode(fixture("session.json"))
        val sender = session.obj("senderHello")
        val receiver = session.obj("receiverHello")
        assertEquals("sender", sender.string("role"))
        assertEquals("receiver", receiver.string("role"))
        assertEquals(3, sender.array("versions").getInt(0))
        assertEquals(3, receiver.array("versions").getInt(0))
        assertEquals(setOf("role", "versions", "name"), sender.keys().asSequence().toSet())
        assertEquals(setOf("role", "versions", "name"), receiver.keys().asSequence().toSet())
        assertTrue(session.integer("requestSessionId") > 0)
        assertEquals("BUSY", session.obj("busyReject").string("code"))
        val discovery = StrictJson.decode(fixture("discovery.json"))
        assertEquals("screencopy", discovery.string("protocol"))
        assertEquals(3, discovery.integer("version"))
        assertEquals(27184, discovery.integer("port"))
        assertEquals("available", discovery.string("state"))
        listOf("code", "sessionCode", "receiverId", "senderId", "pairingSecret", "credential", "fingerprint", "host").forEach {
            assertFalse(discovery.has(it))
        }
    }

    @Test fun obsoleteTlsMagicVersionAndAuthAreRejectedBeforeTheRestOfTheHeader() {
        val tlsClientHelloPrefix = byteArrayOf(0x16, 0x03, 0x01, 0x00)
        assertThrows(ProtocolException::class.java) { Wire.read(ByteArrayInputStream(tlsClientHelloPrefix)) }
        for (oldVersion in listOf("534350590001", "534350590002")) {
            val rejected = assertThrows(ProtocolException::class.java) { Wire.read(ByteArrayInputStream(hex(oldVersion))) }
            assertEquals("VERSION", rejected.code)
        }
        assertThrows(ProtocolException::class.java) { Wire.read(ByteArrayInputStream(hex("5343505900030002"))) }
    }

    @Test fun canonicalOpusHeadPreskipAndGain() {
        val bytes = hex(String(fixture("opus-head.hex")))
        assertEquals(312 to 0, Configuration.opusHead(bytes, 2))
        val gain = bytes.clone().apply { this[16] = 0x80.toByte(); this[17] = 0xff.toByte() }
        assertEquals(312 to -128, Configuration.opusHead(gain, 2))
        assertThrows(ProtocolException::class.java) { Configuration.opusHead(bytes, 1) }
        assertThrows(ProtocolException::class.java) { Configuration.opusHead(bytes + 0, 2) }
    }

    @Test fun maximumCaptureFpsAllowsUncappedZeroButRejectsInvalidOrCoercedValues() {
        for (fps in listOf(0, 1, 15, 60, 120, 240)) {
            val settings = dev.screencopy.sender.Settings().apply { maxFps = fps }
            settings.validate()
            val request = Request.parse(withQueueLimits(json(settings.request().toString())),
                negotiated = ReceiverOptionProtocol.IMPLEMENTED, videoClockNegotiated = true)
            assertEquals(fps, request.fps)
            assertEquals(fps == 0, request.summary.contains("uncapped capture FPS"))
            val format = Configuration.video(JSONObject().put("codec", "h264").put("width", 640).put("height", 360)
                .put("csd", org.json.JSONArray().put("AAAAAWdC")), request)
            assertEquals(fps, format.frameRate)
        }
        for (invalid in listOf(-1, 241, 0.5, "0", false, JSONObject.NULL)) {
            val request = dev.screencopy.sender.Settings().request()
            request.getJSONObject("video").put("maxFps", invalid)
            assertThrows(ProtocolException::class.java) {
                Request.parse(withQueueLimits(json(request.toString())),
                    negotiated = ReceiverOptionProtocol.IMPLEMENTED, videoClockNegotiated = true)
            }
        }
    }

    @Test fun audioOnlyRequiresNegotiatedCapabilityAndEnablesExactlyAudioTrack() {
        val settings = dev.screencopy.sender.Settings().apply {
            video = false
            audio = true
        }
        val requestJson = withQueueLimits(json(settings.request().toString()))
        val unsupported = assertThrows(ProtocolException::class.java) {
            Request.parse(requestJson, negotiated = ReceiverOptionProtocol.IMPLEMENTED)
        }
        assertEquals("UNSUPPORTED_CONFIG", unsupported.code)
        val request = Request.parse(requestJson, negotiated = ReceiverOptionProtocol.IMPLEMENTED, audioOnlyNegotiated = true)
        assertFalse(request.videoEnabled)
        assertEquals(listOf(2), request.tracks)
        assertTrue(request.summary.contains("Video disabled"))
        assertThrows(ProtocolException::class.java) {
            Configuration.video(json("""{"codec":"h264","width":640,"height":360,"csd":["AAAAAWdC"]}"""), request)
        }
        val invalidVideoEnabled = withQueueLimits(json(settings.request().toString())).apply {
            getJSONObject("video").put("enabled", JSONObject.NULL)
        }
        assertThrows(ProtocolException::class.java) {
            Request.parse(invalidVideoEnabled, negotiated = ReceiverOptionProtocol.IMPLEMENTED, audioOnlyNegotiated = true)
        }
        val oldRequest = JSONObject(settings.request().toString()).apply {
            getJSONObject("video").remove("enabled")
        }
        assertTrue(Request.parse(withQueueLimits(json(oldRequest.toString())),
            negotiated = ReceiverOptionProtocol.IMPLEMENTED, videoClockNegotiated = true).videoEnabled)
    }

    @Test fun enabledTrackSetsRejectNoTracksAndAudioOnlyWithoutAudio() {
        val base = dev.screencopy.sender.Settings().request()
        val audioOnly = JSONObject(base.toString()).apply {
            getJSONObject("video").put("enabled", false)
        }
        val noTracks = withQueueLimits(JSONObject(audioOnly.toString()).apply {
            getJSONObject("audio").put("enabled", false)
        })
        assertThrows(ProtocolException::class.java) {
            Request.parse(json(noTracks.toString()), negotiated = ReceiverOptionProtocol.IMPLEMENTED, audioOnlyNegotiated = true)
        }
    }

    @Test fun independentGenerationsAndStartupGate() {
        val state = TrackState(listOf(1, 2))
        state.configure(1, 1)
        state.ready(1)
        assertThrows(ProtocolException::class.java) { state.media(media(1, 1, 1_000_000)) }
        state.configure(2, 1)
        state.ready(2)
        state.media(media(1, 1, 1_000_000))
        state.media(media(2, 1, 1_006_500))
        state.configure(1, 2)
        state.media(media(2, 1, 1_026_500))
        assertThrows(ProtocolException::class.java) { state.media(media(1, 1, 1_033_333)) }
        state.ready(1)
        state.media(media(1, 2, 1_033_333))
        assertThrows(ProtocolException::class.java) { state.media(media(2, 1, 1_026_499)) }
        assertThrows(ProtocolException::class.java) { state.configure(1, 4) }
    }

    @Test fun negotiatedTrackLocalReadinessAdmitsOnlyTheReadyGeneration() {
        for (first in listOf(1, 2)) {
            val second = 3 - first
            val state = TrackState(listOf(1, 2), trackLocalStartup = true)
            state.configure(first, 1)
            assertThrows(ProtocolException::class.java) { state.media(media(first, 1, 10)) }
            state.ready(first)
            state.media(media(first, 1, 10))
            assertThrows(ProtocolException::class.java) { state.media(media(second, 1, 10)) }
            state.configure(first, 2)
            assertThrows(ProtocolException::class.java) { state.media(media(first, 1, 20)) }
            state.configure(second, 1)
            state.ready(second)
            assertTrue(state.allInitiallyReady())
            assertFalse(state.allReady())
            state.media(media(second, 1, 10))
            state.ready(first)
            state.media(media(first, 2, 20))
            assertTrue(state.allReady())
        }
    }

    @Test fun laneReplacementKeepsSourceGenerationAndTimestampFence() {
        val state = TrackState(listOf(1), trackLocalStartup = true)
        state.configureLane(1, 7, 1, "h264")
        state.readyLane(1, 1)
        state.mediaLane(media(1, 7, 10), 1)
        assertTrue(state.retireLane(1, 1))
        assertThrows(ProtocolException::class.java) { state.mediaLane(media(1, 7, 20), 1) }

        state.configureLane(1, 7, 2, "h264")
        state.readyLane(1, 2)
        state.mediaLane(media(1, 7, 20), 2)
        assertThrows(ProtocolException::class.java) { state.mediaLane(media(1, 7, 19), 2) }
        assertThrows(ProtocolException::class.java) { state.configureLane(1, 7, 3, "av1") }

        state.configureLane(1, 8, 3, "av1")
        state.readyLane(1, 3)
        state.mediaLane(media(1, 8, 1), 3)
        assertFalse(state.retireLane(1, 2))
    }

    @Test fun audioDisabledCannotAcquireAnAudioTrack() {
        val state = TrackState(listOf(1))
        assertThrows(ProtocolException::class.java) { state.configure(2, 1) }
    }

    @Test fun audioOnlyInitialReadyBarrierDoesNotRequireOrAcceptVideo() {
        val state = TrackState(listOf(2))
        assertThrows(ProtocolException::class.java) { state.configure(1, 1) }
        state.configure(2, 1, "raw")
        state.ready(2)
        assertTrue(state.allReady())
        state.media(media(2, 1, 10))
        assertThrows(ProtocolException::class.java) { state.media(media(1, 1, 10)) }
    }

    @Test fun opusDelayAndPcmFormatAreNotSilentlyChanged() {
        val request = Request("h264", "opus", 60, "")
        val config = json("""{"codec":"opus","sampleRate":48000,"channels":2,"csd":["T3B1c0hlYWQBAjgBgLsAAAAAAA=="],"codecDelayNs":6500000,"seekPrerollNs":80000000}""")
        assertEquals(312, Configuration.audio(config, request).preSkip)
        config.put("codecDelayNs", 6500001)
        assertThrows(ProtocolException::class.java) { Configuration.audio(config, request) }
        val raw = json("""{"codec":"raw","sampleRate":48000,"channels":2,"csd":[],"sampleFormat":"f32le"}""")
        assertThrows(ProtocolException::class.java) { Configuration.audio(raw, request.copy(audioCodec = "raw")) }
    }

    @Test fun exactWireLengthLimitsAndPreAllocationRejection() {
        val messages = listOf(
            Message(Type.VIDEO_FRAME, 1, 1, 1, 0, payload = ByteArray(4 * 1024 * 1024)),
            Message(Type.AUDIO_PACKET, 1, 2, 1, 0, payload = ByteArray(262144)),
            Message(Type.STATUS, 1, payload = """{"x":"${"a".repeat(65536 - 8)}"}""".toByteArray())
        )
        messages.forEach { message ->
            val encoded = ByteArrayOutputStream().also { Wire.write(it, message) }.toByteArray()
            assertEquals(message.payload.size, Wire.read(ByteArrayInputStream(encoded)).payload.size)
            val header = encoded.copyOf(40)
            java.nio.ByteBuffer.wrap(header).putInt(8, message.payload.size + 1)
            assertThrows(ProtocolException::class.java) { Wire.read(ByteArrayInputStream(header)) }
        }
    }

    @Test fun generationUsesSenderOwnedSigned32BitRange() {
        val packet = media(1, Int.MAX_VALUE.toLong(), 1)
        val encoded = ByteArrayOutputStream().also { Wire.write(it, packet) }.toByteArray()
        assertEquals(Int.MAX_VALUE.toLong(), Wire.read(ByteArrayInputStream(encoded)).generation)
        val header = encoded.copyOf(40)
        java.nio.ByteBuffer.wrap(header).putInt(28, Int.MIN_VALUE)
        assertThrows(ProtocolException::class.java) { Wire.read(ByteArrayInputStream(header)) }
    }

    @Test fun settingsAreAcceptedWithoutReceiverCropOrCodecSubstitution() {
        val requested = Request.parse(withQueueLimits(json("""{"video":{"codec":"h265","encoder":"","bitrate":8000000,"maxSize":0,"maxFps":60,"displayId":0,"orientation":"@90","crop":{"width":1280,"height":720,"x":10,"y":20},"codecOptions":""},"audio":{"enabled":false,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")),
            negotiated = ReceiverOptionProtocol.IMPLEMENTED)
        assertEquals(listOf(1), requested.tracks)
        val actual = Configuration.video(json("""{"codec":"h265","width":720,"height":1280,"csd":["AAAAAUAB"]}"""), requested)
        assertEquals(720, actual.width)
        assertEquals(1280, actual.height)
        assertEquals(0, actual.rotation)
        assertEquals("video/hevc", actual.mime)
        assertThrows(ProtocolException::class.java) {
            Configuration.video(json("""{"codec":"h264","width":720,"height":1280,"csd":["AAAAAUAB"]}"""), requested)
        }
    }

    @Test fun trackFramesRequirePositiveSessionBeforePayloadAllocation() {
        val messages = listOf(
            Message.json(Type.STREAM_CONFIG, JSONObject().put("codec", "h264"), 1, 1, 1),
            Message.json(Type.STREAM_READY, JSONObject().put("ok", true), 1, 2, 1),
            media(1, 1, 1_000_000),
            media(2, 1, 1_000_000)
        )
        messages.forEach { message ->
            val encoded = ByteArrayOutputStream().also { Wire.write(it, message) }.toByteArray()
            assertEquals(1L, Wire.read(ByteArrayInputStream(encoded)).session)
            assertThrows(ProtocolException::class.java) {
                Wire.write(ByteArrayOutputStream(), message.copy(session = 0))
            }
            val header = encoded.copyOf(40)
            java.nio.ByteBuffer.wrap(header).putLong(16, 0)
            assertThrows(ProtocolException::class.java) { Wire.read(ByteArrayInputStream(header)) }
        }
    }

    private fun fixtureVideoClockNegotiated(fixture: JSONObject): Boolean {
        val offer = fixture.obj("helloOffer")
        val ack = fixture.obj("helloAck")
        fun recoveryFields(hello: JSONObject): Pair<Boolean, Int?> {
            val enabled = if (hello.has("streamRecovery")) hello.boolean("streamRecovery") else false
            val version = if (hello.has("streamRecoveryVersion")) hello.integer("streamRecoveryVersion") else null
            protocolRequire(version == null || version > 0, "Invalid stream recovery version")
            return enabled to version
        }
        val (offeredRecovery, offeredVersion) = recoveryFields(offer)
        val (acknowledgedRecovery, acknowledgedVersion) = recoveryFields(ack)
        val recoveryAccepted = offeredRecovery && offeredVersion == StreamRecoveryProtocol.VERSION
        protocolRequire(!acknowledgedRecovery || acknowledgedVersion == StreamRecoveryProtocol.VERSION,
            "Incompatible stream recovery acknowledgement", "UNSUPPORTED_CONFIG")
        protocolRequire(!acknowledgedRecovery || recoveryAccepted, "Unsolicited stream recovery acknowledgement")
        val clockAccepted = VideoClockProtocol.acceptOffer(offer, recoveryAccepted)
        return VideoClockProtocol.acknowledge(ack, clockAccepted, acknowledgedRecovery)
    }

    @Test fun sharedTrackLifecycleFixtureAdmitsReadyTracksAndPreservesAudioOnRotation() {
        val fixture = StrictJson.decode(fixture("track-lifecycle.json"))
        fun assertNotNegotiated(value: JSONObject) {
            val negotiated = fixtureVideoClockNegotiated(value)
            assertFalse(negotiated)
            assertThrows(ProtocolException::class.java) {
                VideoClockProtocol.selection(value, negotiated, video = true, audio = true)
            }
        }
        for (field in listOf("streamRecovery", "streamRecoveryVersion")) {
            val missingOffer = JSONObject(fixture.toString()).apply {
                getJSONObject("helloOffer").remove(field)
                getJSONObject("helloAck").remove("streamRecovery")
                getJSONObject("helloAck").remove("streamRecoveryVersion")
                getJSONObject("helloAck").remove("videoClockVersion")
            }
            assertNotNegotiated(missingOffer)
        }
        val noRecoveryOffer = JSONObject(fixture.toString()).apply {
            getJSONObject("helloOffer").remove("streamRecovery")
            getJSONObject("helloOffer").remove("streamRecoveryVersion")
            getJSONObject("helloAck").remove("streamRecovery")
            getJSONObject("helloAck").remove("streamRecoveryVersion")
            getJSONObject("helloAck").remove("videoClockVersion")
        }
        assertNotNegotiated(noRecoveryOffer)
        val noRecoveryAck = JSONObject(fixture.toString()).apply {
            getJSONObject("helloAck").remove("streamRecovery")
            getJSONObject("helloAck").remove("videoClockVersion")
        }
        assertNotNegotiated(noRecoveryAck)
        val ackWithoutVersion = JSONObject(fixture.toString()).apply {
            getJSONObject("helloAck").remove("streamRecoveryVersion")
        }
        assertThrows(ProtocolException::class.java) { fixtureVideoClockNegotiated(ackWithoutVersion) }
        for (side in listOf("helloOffer", "helloAck")) {
            for ((field, value) in listOf("streamRecovery" to "true", "streamRecoveryVersion" to "2",
                "streamRecoveryVersion" to 0, "streamRecoveryVersion" to -1, "videoClockVersion" to "1")) {
                val malformed = JSONObject(fixture.toString()).apply { getJSONObject(side).put(field, value) }
                assertThrows(ProtocolException::class.java) { fixtureVideoClockNegotiated(malformed) }
            }
        }
        val incompatibleOffer = JSONObject(fixture.toString()).apply {
            getJSONObject("helloOffer").put("streamRecoveryVersion", 1)
            getJSONObject("helloAck").remove("streamRecovery")
            getJSONObject("helloAck").remove("streamRecoveryVersion")
            getJSONObject("helloAck").remove("videoClockVersion")
        }
        assertNotNegotiated(incompatibleOffer)
        val incompatibleAck = JSONObject(fixture.toString()).apply {
            getJSONObject("helloAck").put("streamRecoveryVersion", 1)
        }
        assertThrows(ProtocolException::class.java) { fixtureVideoClockNegotiated(incompatibleAck) }
        val noClockOffer = JSONObject(fixture.toString()).apply {
            getJSONObject("helloOffer").remove("videoClockVersion")
            getJSONObject("helloAck").remove("videoClockVersion")
        }
        assertNotNegotiated(noClockOffer)
        val noClockAck = JSONObject(fixture.toString()).apply { getJSONObject("helloAck").remove("videoClockVersion") }
        assertNotNegotiated(noClockAck)
        val session = fixture.integer("session").toLong()
        val sequence = fixture.array("sequence")
        val negotiated = fixtureVideoClockNegotiated(fixture)
        assertTrue(negotiated)
        VideoClockProtocol.selection(fixture, negotiated, video = true, audio = true)
        val state = TrackState(listOf(1, 2), trackLocalStartup = negotiated)
        val generations = mutableMapOf<Int, Long>()
        val requested = Request("h264", "opus", 60, "")
        for (index in 0 until sequence.length()) {
            val step = sequence.getJSONObject(index)
            when (step.string("direction") to step.string("type")) {
                "sender" to "STREAM_CONFIG" -> {
                    val track = step.integer("track")
                    val generation = step.integer("generation").toLong()
                    assertEquals(-1, step.integer("pts"))
                    val payload = step.obj("payload")
                    if (track == 1) Configuration.video(payload, requested)
                    else Configuration.audio(payload, requested)
                    val message = Message.json(Type.STREAM_CONFIG, payload, session, track, generation)
                    val bytes = ByteArrayOutputStream().also { Wire.write(it, message) }.toByteArray()
                    assertEquals(generation, Wire.read(ByteArrayInputStream(bytes)).generation)
                    state.configure(track, generation)
                    generations[track] = generation
                }
                "receiver" to "STREAM_READY" -> {
                    val track = step.integer("track")
                    assertEquals(generations[track], step.integer("generation").toLong())
                    assertTrue(step.obj("payload").boolean("ok"))
                    state.ready(track)
                }
                "assert" to "MEDIA_BLOCKED" -> {
                    val tracks = step.array("tracks")
                    repeat(tracks.length()) {
                        val track = tracks.getInt(it)
                        assertThrows(ProtocolException::class.java) {
                            state.media(media(track, checkNotNull(generations[track]), 1_000_000))
                        }
                    }
                }
                "assert" to "MEDIA_ALLOWED" -> {
                    val tracks = step.array("tracks")
                    repeat(tracks.length()) {
                        val track = tracks.getInt(it)
                        state.media(media(track, checkNotNull(generations[track]), 1_000_000))
                    }
                }
                else -> fail("Unsupported lifecycle fixture step")
            }
        }
        assertTrue(state.allReady())
        state.media(media(1, 2, 1_020_000))
        state.media(media(2, 1, 1_020_000))
        assertThrows(ProtocolException::class.java) { state.media(media(1, 1, 1_020_000)) }
    }

    private fun media(track: Int, generation: Long, pts: Long) =
        Message(if (track == 1) Type.VIDEO_FRAME else Type.AUDIO_PACKET, 1, track, generation, pts, payload = byteArrayOf(1))
}
