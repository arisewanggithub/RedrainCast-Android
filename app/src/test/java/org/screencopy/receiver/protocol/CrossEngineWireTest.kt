package org.screencopy.receiver.protocol

import dev.screencopy.sender.Wire as SenderWire
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

class CrossEngineWireTest {
    private fun currentSessionFixture(): org.json.JSONObject =
        checkNotNull(javaClass.getResourceAsStream("/v3-current-session.json")).use {
            StrictJson.decode(it.readBytes())
        }

    private fun unhex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun historicalSessionIsRejectedAndItsPayloadCasesReplayInBothV4Codecs() {
        val cases = currentSessionFixture().array("cases")
        repeat(cases.length()) { index ->
            val case = cases.getJSONObject(index)
            val name = case.string("name")
            val historical = unhex(case.string("hex"))
            val bytes = if (case.string("name") == "unsupported-version") historical.copyOf().also {
                assertEquals(4, case.integer("version"))
                ByteBuffer.wrap(it).putShort(4, 5)
            } else HistoricalV3Fixtures.replayV4(historical)
            val payload = if (case.has("payloadUtf8")) case.string("payloadUtf8").toByteArray(Charsets.UTF_8)
                else unhex(case.string("payloadHex"))
            val header = ByteBuffer.wrap(bytes)
            assertEquals(name, Wire.MAGIC, header.int)
            assertEquals(name, if (name == "unsupported-version") 5 else 4, header.short.toInt())
            assertEquals(name, case.integer("type"), header.short.toInt())
            assertEquals(name, payload.size, header.int)
            assertEquals(name, case.integer("flags"), header.int)
            assertEquals(name, case.integer("session").toLong(), header.long)
            assertEquals(name, case.integer("track"), header.int)
            assertEquals(name, case.integer("generation"), header.int)
            assertEquals(name, case.string("ptsUs").toLong(), header.long)
            assertEquals(name, case.integer("payloadBytes"), payload.size)
            assertArrayEquals(name, payload, bytes.copyOfRange(header.position(), bytes.size))
            if (!case.boolean("valid")) {
                assertThrows(name, ProtocolException::class.java) { Wire.read(ByteArrayInputStream(bytes)) }
                assertThrows(name, IOException::class.java) { SenderWire.read(ByteArrayInputStream(bytes)) }
            } else {
                val received = Wire.read(ByteArrayInputStream(bytes))
                assertArrayEquals(name, payload, received.payload)
                assertArrayEquals(name, bytes,
                    ByteArrayOutputStream().also { Wire.write(it, received) }.toByteArray())
                val sent = SenderWire.read(ByteArrayInputStream(bytes))
                assertArrayEquals(name, payload, sent.payload)
                assertArrayEquals(name, bytes,
                    ByteArrayOutputStream().also { SenderWire.write(it, sent) }.toByteArray())
            }
        }
    }

    @Test fun currentSessionSelectionAndOrderedGenerationsPreserveSourceProofs() {
        val fixture = currentSessionFixture()
        val cases = fixture.array("cases")
        val packets = (0 until cases.length()).map { cases.getJSONObject(it) }
            .filter { it.boolean("valid") }.associate { case ->
                case.string("name") to Wire.read(ByteArrayInputStream(
                    HistoricalV3Fixtures.replayV4(unhex(case.string("hex")))))
            }
        fun packet(name: String) = checkNotNull(packets[name])
        val sender = packet("sender-hello").json()
        val receiver = packet("receiver-hello").json()
        assertEquals("[3]", sender.array("versions").toString())
        assertEquals("[3]", receiver.array("versions").toString())
        assertTrue(receiver.string("name").isNotEmpty())
        assertTrue(sender.boolean("videoRotation") && receiver.boolean("videoRotation"))
        assertEquals(2, sender.integer("streamRecoveryVersion"))
        assertEquals(2, receiver.integer("streamRecoveryVersion"))
        assertTrue(VideoClockProtocol.acceptOffer(sender, recovery = sender.boolean("streamRecovery")))
        assertTrue(VideoClockProtocol.acknowledge(receiver, offered = true,
            recovery = receiver.boolean("streamRecovery")))
        val options = ReceiverOptionProtocol.capabilities(sender)
            .intersect(ReceiverOptionProtocol.capabilities(receiver))
        val requestJson = packet("session-request").json()
        val request = Request.parse(requestJson, negotiated = options, videoClockNegotiated = true)
        assertEquals(60, request.fps)
        assertEquals(640, requestJson.obj("video").integer("maxSize"))
        assertEquals("output", requestJson.obj("audio").string("source"))
        assertEquals("h264", request.videoCodec)
        assertEquals("raw", request.audioCodec)
        assertNull(request.audioBitrate)
        assertEquals(ReceiverOptions(videoQueueLimitMs = 250, audioQueueLimitMs = 250), request.receiverOptions)
        val accepted = packet("session-accept")
        assertEquals(fixture.integer("session").toLong(), accepted.session)
        assertEquals("[1,2]", accepted.json().array("tracks").toString())
        ReceiverOptionProtocol.accepted(accepted.json(), request.receiverOptions, true, true)
        for (channel in listOf("video", "audio")) {
            val hello = packet("$channel-attach")
            assertEquals(accepted.session, hello.session)
            assertEquals("media", hello.json().string("role"))
            assertEquals(channel, hello.json().string("channel"))
            assertEquals(accepted.json().string("mediaToken"), hello.json().string("token"))
            val acknowledgement = packet("$channel-ack")
            assertEquals(accepted.session, acknowledgement.session)
            assertEquals(setOf("channel"), acknowledgement.json().keys().asSequence().toSet())
            assertEquals(channel, acknowledgement.json().string("channel"))
        }
        val state = TrackState(listOf(1, 2), trackLocalStartup = true)
        val generations = mutableMapOf<Int, Long>()
        val keys = mutableMapOf<Long, Long>()
        val audioIntervals = mutableMapOf<Long, MutableList<LongRange>>()
        var videoFormat: org.screencopy.receiver.media.VideoFormat? = null
        var audioTiming: AudioPacketTiming? = null
        repeat(cases.length()) { index ->
            val case = cases.getJSONObject(index)
            if (!case.boolean("valid") || case.has("semanticError")) return@repeat
            val message = packet(case.string("name"))
            when (message.type) {
                Type.STREAM_CONFIG -> {
                    val configuration = message.json()
                    if (message.track == 1) videoFormat = Configuration.video(configuration, request)
                    else {
                        Configuration.audio(configuration, request)
                        audioTiming = AudioPacketTiming.fromConfig(configuration)
                        if (message.generation == 2L)
                            assertEquals(2_000_000L, StreamRecoveryProtocol.timestamp(configuration, "recoveryPtsUs"))
                    }
                    state.configure(message.track, message.generation, configuration.string("codec"))
                    generations[message.track] = message.generation
                }
                Type.STREAM_READY -> {
                    assertEquals(generations[message.track], message.generation)
                    assertEquals("control", case.string("lane"))
                    assertTrue(message.json().boolean("ok"))
                    state.ready(message.track)
                }
                Type.VIDEO_FRAME -> {
                    state.media(message)
                    if (message.flags and 1 != 0) {
                        RandomAccessPoint.verify(request.videoCodec, message.payload,
                            checkNotNull(videoFormat).configuration)
                        keys[message.generation] = message.ptsUs
                        if (message.generation == 1L) assertFalse(state.initiallyReady(2))
                    }
                }
                Type.AUDIO_PACKET -> {
                    state.media(message)
                    val end = checkNotNull(audioTiming).endPts(message.ptsUs, message.payload)
                    audioIntervals.getOrPut(message.generation) { mutableListOf() }.add(message.ptsUs until end)
                }
                Type.STATUS -> {
                    val proof = message.json()
                    val track = StreamRecoveryProtocol.track(proof)
                    val generation = proof.integer("generation").toLong()
                    assertEquals(generations[track], generation)
                    when (proof.string("state")) {
                        StreamRecoveryProtocol.KEY -> assertEquals(keys[generation],
                            StreamRecoveryProtocol.timestamp(proof, "keyPtsUs"))
                        StreamRecoveryProtocol.COMPLETE -> if (track == 1) {
                            assertEquals(keys[generation], StreamRecoveryProtocol.timestamp(proof, "keyPtsUs"))
                        } else {
                            assertEquals(2L, generation)
                            assertFalse(proof.has("keyPtsUs"))
                            val pts = StreamRecoveryProtocol.timestamp(proof, "audioPtsUs")
                            assertTrue(checkNotNull(audioIntervals[generation]).any { pts in it })
                        }
                        StreamRecoveryProtocol.REQUEST -> Unit
                        else -> fail("Unexpected recovery state")
                    }
                }
                else -> Unit
            }
        }
        val intervals = fixture.array("sourceIntervals")
        repeat(intervals.length()) { index ->
            val interval = intervals.getJSONObject(index)
            val message = packet(interval.string("case"))
            assertEquals(interval.integer("generation").toLong(), message.generation)
            assertEquals(interval.string("startPtsUs").toLong(), message.ptsUs)
            assertEquals(interval.integer("frames") * 4, message.payload.size)
            assertEquals(interval.string("endPtsUs").toLong(),
                AudioPacketTiming("raw").endPts(message.ptsUs, message.payload))
        }
        assertEquals(packet("ping").json().integer("nonce"), packet("pong").json().integer("nonce"))
        assertEquals(Type.STOP, packet("stop").type)
        assertEquals(Type.SESSION_END, packet("session-end").type)
        val stale = packet("post-config-stale-video")
        assertEquals("PROTOCOL", assertThrows(ProtocolException::class.java) { state.media(stale) }.code)
    }

    @Test fun historicalWindowsWriterPayloadsReplayExactlyInBothV4AndroidEngines() {
        data class Expected(val type: Int, val session: Long = 73, val track: Int = 0,
            val generation: Int = 0, val pts: Long = -1, val flags: Int = 0)
        val fixtures = mutableMapOf(
            "hello" to Expected(1, session = 0),
            "accept" to Expected(4),
            "attach" to Expected(1),
            "config" to Expected(6, track = 1, generation = 1),
            "ready" to Expected(7, track = 1, generation = 1),
            "frame" to Expected(8, track = 1, generation = 1, pts = 123456789, flags = 1),
            "pcm" to Expected(9, track = 2, generation = 1, pts = 123456789),
            "stop" to Expected(14),
            "rotation-sender-hello" to Expected(1, session = 0),
            "rotation-receiver-hello" to Expected(1, session = 0)
        )
        for (flags in 0..7) fixtures["rotation-frame-$flags"] =
            Expected(8, track = 1, generation = 1, pts = 123456789, flags = flags)
        assertEquals(18, fixtures.size)
        for ((name, expected) in fixtures) {
            val bytes = HistoricalV3Fixtures.replayV4(windowsFixture(name))
            val header = ByteBuffer.wrap(bytes)
            assertEquals(name, 0x53435059, header.int)
            assertEquals(name, 4, header.short.toInt())
            assertEquals(name, expected.type, header.short.toInt())
            assertEquals(name, bytes.size - 40, header.int)
            assertEquals(name, expected.flags, header.int)
            assertEquals(name, expected.session, header.long)
            assertEquals(name, expected.track, header.int)
            assertEquals(name, expected.generation, header.int)
            assertEquals(name, expected.pts, header.long)
            assertEquals(name, 40, header.position())
            val receiverInput = ByteArrayInputStream(bytes)
            val received = Wire.read(receiverInput)
            assertEquals(name, -1, receiverInput.read())
            assertEquals(name, expected.type, received.type.number)
            assertEquals(name, expected.session, received.session)
            assertEquals(name, expected.track, received.track)
            assertEquals(name, expected.generation.toLong(), received.generation)
            assertEquals(name, expected.pts, received.ptsUs)
            assertEquals(name, expected.flags, received.flags)
            assertArrayEquals(name, bytes, ByteArrayOutputStream().also { Wire.write(it, received) }.toByteArray())
            val senderInput = ByteArrayInputStream(bytes)
            val sent = SenderWire.read(senderInput)
            assertEquals(name, -1, senderInput.read())
            assertEquals(name, expected.type, sent.type)
            assertEquals(name, expected.session, sent.session)
            assertEquals(name, expected.track, sent.track)
            assertEquals(name, expected.generation, sent.generation)
            assertEquals(name, expected.pts, sent.pts)
            assertEquals(name, expected.flags, sent.flags)
            assertArrayEquals(name, received.payload, sent.payload)
            assertArrayEquals(name, bytes, ByteArrayOutputStream().also { SenderWire.write(it, sent) }.toByteArray())
            if (name.startsWith("rotation-frame-")) {
                assertEquals(name, expected.flags / 2 * 90, (received.flags ushr 1) * 90)
                assertEquals(name, expected.flags and 1, sent.flags and 1)
            }
            if (name == "rotation-sender-hello" || name == "rotation-receiver-hello") {
                assertTrue(name, received.json().getBoolean("videoRotation"))
                assertTrue(name, sent.json().getBoolean("videoRotation"))
                assertEquals(name, if (name == "rotation-sender-hello") "sender" else "receiver",
                    received.json().getString("role"))
            }
        }
    }

    @Test fun reservedVideoFlagsAndAllNonvideoFlagsAreRejectedByBothReadersAndWriters() {
        var cases = 0
        for (type in Type.entries) {
            val fixture = when (type) {
                Type.VIDEO_FRAME -> "rotation-frame-0"
                Type.AUDIO_PACKET -> "pcm"
                Type.STREAM_CONFIG -> "config"
                Type.STREAM_READY -> "ready"
                else -> "stop"
            }
            val bytes = if (type == Type.AUDIO_RECOVERY_COMMIT) ByteArrayOutputStream().also {
                Wire.write(it, Message.json(type, org.json.JSONObject().put("incarnation", 1)
                    .put("readyNonce", "a".repeat(32)).put("recoveryPtsUs", "1000000")
                    .put("bootstrap", "initial"), 73, 2, 1))
            }.toByteArray() else HistoricalV3Fixtures.replayV4(windowsFixture(fixture)).also {
                ByteBuffer.wrap(it).putShort(6, type.number.toShort())
            }
            val receiver = Wire.read(ByteArrayInputStream(bytes))
            val sender = SenderWire.read(ByteArrayInputStream(bytes))
            val invalidFlags = if (type == Type.VIDEO_FRAME) listOf(8, Int.MIN_VALUE, -1)
                else listOf(1, 2, 7, 8, Int.MIN_VALUE, -1)
            for (flags in invalidFlags) {
                val malformed = bytes.copyOf().also { ByteBuffer.wrap(it).putInt(12, flags) }
                val receiverReadError = assertThrows(ProtocolException::class.java) {
                    Wire.read(ByteArrayInputStream(malformed))
                }
                assertEquals("PROTOCOL", receiverReadError.code)
                assertEquals("Reserved message flags", receiverReadError.message)
                assertEquals("PROTOCOL: reserved flags", assertThrows(IOException::class.java) {
                    SenderWire.read(ByteArrayInputStream(malformed))
                }.message)
                val receiverOutput = ByteArrayOutputStream()
                val receiverWriteError = assertThrows(ProtocolException::class.java) {
                    Wire.write(receiverOutput, receiver.copy(flags = flags))
                }
                assertEquals("PROTOCOL", receiverWriteError.code)
                assertEquals("Reserved message flags", receiverWriteError.message)
                assertEquals(0, receiverOutput.size())
                val senderOutput = ByteArrayOutputStream()
                assertEquals("PROTOCOL: reserved flags", assertThrows(IOException::class.java) {
                    SenderWire.write(senderOutput, sender.copy(flags = flags))
                }.message)
                assertEquals(0, senderOutput.size())
                cases++
            }
        }
        assertEquals(87, cases)
    }

    private fun windowsFixture(name: String): ByteArray {
        val hex = checkNotNull(javaClass.getResourceAsStream("/windows-v3-$name.hex"))
            .use { it.readBytes().toString(Charsets.US_ASCII).trim() }
        return hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    @Test fun sharedHelloMediaConfigurationReadinessAndRotationStatusBytesCrossBothRealEngines() {
        val fixture = checkNotNull(javaClass.getResourceAsStream("/cross-engine.json"))
            .use { StrictJson.decode(it.readBytes()) }
        val session = fixture.getLong("session")
        assertTrue(session > 0)
        val packets = fixture.getJSONArray("packets")
        repeat(packets.length()) { index ->
            val case = packets.getJSONObject(index)
            val name = case.getString("name")
            val type = case.getInt("type")
            val caseSession = case.optLong("session", session)
            val track = case.optInt("track", 0)
            val generation = case.optInt("generation", 0)
            val pts = case.optString("ptsUs", "-1").toLong()
            val flags = case.optInt("flags", 0)
            val payload = if (case.has("hex")) case.getString("hex").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                else case.getJSONObject("body").toString().toByteArray(Charsets.UTF_8)

            val senderMessage = SenderWire.Message(type, flags, caseSession, track, generation, pts, payload)
            val senderBytes = ByteArrayOutputStream().also { SenderWire.write(it, senderMessage) }.toByteArray()
            val receiverMessage = Wire.read(ByteArrayInputStream(senderBytes))
            assertEquals(name, type, receiverMessage.type.number)
            assertEquals(name, caseSession, receiverMessage.session)
            assertEquals(name, track, receiverMessage.track)
            assertEquals(name, generation.toLong(), receiverMessage.generation)
            assertEquals(name, pts, receiverMessage.ptsUs)
            assertEquals(name, flags, receiverMessage.flags)
            assertArrayEquals(name, payload, receiverMessage.payload)

            val receiverBytes = ByteArrayOutputStream().also { Wire.write(it, receiverMessage) }.toByteArray()
            assertArrayEquals(name, senderBytes, receiverBytes)
            val senderRead = SenderWire.read(ByteArrayInputStream(receiverBytes))
            assertEquals(name, senderMessage.type, senderRead.type)
            assertEquals(name, senderMessage.session, senderRead.session)
            assertEquals(name, senderMessage.track, senderRead.track)
            assertEquals(name, senderMessage.generation, senderRead.generation)
            assertEquals(name, senderMessage.pts, senderRead.pts)
            assertEquals(name, senderMessage.flags, senderRead.flags)
            assertArrayEquals(name, payload, senderRead.payload)

            if (name == "rotation-video") {
                assertEquals(270, (receiverMessage.flags ushr 1) * 90)
                assertTrue(receiverMessage.flags and 1 != 0)
                assertEquals(8_000_000_123_456L, senderRead.pts)
            }
            if (name.endsWith("-hello")) assertTrue(receiverMessage.json().getBoolean("videoRotation"))
            if (name == "rotation-status-envelope") {
                assertEquals(0, senderRead.track)
                assertEquals(-1L, senderRead.pts)
                assertEquals("Capturing", senderRead.json().getString("state"))
                assertTrue(senderRead.json().getString("message").contains("270"))
            }
        }
    }
}
