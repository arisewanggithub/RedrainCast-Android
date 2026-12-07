package org.screencopy.receiver.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException

class WireV4Test {
    private val fixture: JSONObject
        get() = checkNotNull(javaClass.classLoader?.getResourceAsStream("v4-lane.json")).use {
            StrictJson.decode(it.readBytes())
        }

    private fun encoded(message: Message) = ByteArrayOutputStream().also { WireV4.write(it, message) }.toByteArray()
    private fun parse(text: String) = StrictJson.decode(text.toByteArray(Charsets.UTF_8))
    private fun packet(type: Type, json: JSONObject, track: Int = 0, generation: Long = 0, session: Long = 19) =
        Message.json(type, json, session, track, generation)

    @Test fun laneHandshakeAndConfigurationRoundTrip() {
        val f = fixture
        val lane = LaneV4(f.integer("session").toLong(), 1, f.string("token"), f.integer("incarnation"))
        val generation = f.integer("generation").toLong()
        val hello = packet(Type.HELLO, f.obj("mediaHello"))
        val ack = packet(Type.HELLO, f.obj("attachmentAck"))
        val config = packet(Type.STREAM_CONFIG, f.obj("streamConfig"), 1, generation)
        val ready = packet(Type.STREAM_READY, f.obj("streamReady"), 1, generation)
        for (message in listOf(hello, ack, config, ready)) {
            val bytes = encoded(message)
            assertEquals(40 + message.payload.size, bytes.size)
            assertArrayEquals(byteArrayOf(0x53, 0x43, 0x50, 0x59, 0, 4), bytes.copyOfRange(0, 6))
            val decoded = WireV4.read(ByteArrayInputStream(bytes))
            assertArrayEquals(bytes, encoded(decoded))
            when (decoded.type) {
                Type.HELLO -> if (decoded.json().has("role")) lane.requireHello(decoded) else lane.requireAcknowledgement(decoded)
                Type.STREAM_CONFIG -> lane.requireConfig(decoded)
                Type.STREAM_READY -> lane.requireReady(decoded, generation)
                else -> fail("Unexpected type")
            }
        }
        // Socket incarnation is not the encoder generation.
        assertNotEquals(lane.incarnation.toLong(), generation)
    }

    @Test fun exactReadyFixture() {
        val text = checkNotNull(javaClass.classLoader?.getResourceAsStream("v4-ready.hex")).bufferedReader().use { it.readText().trim() }
        val bytes = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val message = WireV4.read(ByteArrayInputStream(bytes))
        assertEquals(Type.STREAM_READY, message.type)
        assertEquals(19L, message.session)
        assertEquals(1, message.track)
        assertEquals(7L, message.generation)
        assertEquals(2, message.json().integer("incarnation"))
        assertArrayEquals(bytes, encoded(message))
    }

    @Test fun existingV3FixturesRemainUnchanged() {
        val cases = checkNotNull(javaClass.classLoader?.getResourceAsStream("v3.json")).use {
            StrictJson.decode(it.readBytes()).array("cases")
        }
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val bytes = case.string("hex").trim().chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            if (case.boolean("valid")) {
                assertEquals("VERSION", assertThrows(ProtocolException::class.java) {
                    Wire.read(ByteArrayInputStream(bytes))
                }.code)
                assertEquals("VERSION", assertThrows(ProtocolException::class.java) {
                    WireV4.read(ByteArrayInputStream(bytes))
                }.code)
            } else {
                try {
                    Wire.read(ByteArrayInputStream(bytes))
                    fail("Accepted invalid v3 fixture ${case.string("name")}")
                } catch (_: ProtocolException) {
                } catch (_: EOFException) {
                }
                try {
                    WireV4.read(ByteArrayInputStream(bytes))
                    fail("V4 accepted invalid v3 fixture ${case.string("name")}")
                } catch (_: ProtocolException) {
                } catch (_: EOFException) {
                }
            }
        }
    }

    @Test fun rejectsWrongVersionWithoutFallbackAndTruncation() {
        val bytes = encoded(packet(Type.HELLO, fixture.obj("mediaHello")))
        for (version in listOf(1, 2, 3, 5)) {
            val changed = bytes.clone().apply { this[5] = version.toByte() }
            assertEquals("VERSION", assertThrows(ProtocolException::class.java) {
                WireV4.read(ByteArrayInputStream(changed))
            }.code)
        }
        assertEquals(Type.HELLO, Wire.read(ByteArrayInputStream(bytes)).type)
        for (length in bytes.indices) assertThrows("length=$length", EOFException::class.java) {
            WireV4.read(ByteArrayInputStream(bytes.copyOf(length)))
        }
    }

    @Test fun rejectsMissingMalformedAndOutOfRangeIncarnations() {
        val values = listOf("0", "-1", "2147483648", "1.0", "\"1\"", "null", "true")
        for (value in values) {
            for (type in listOf(Type.STREAM_CONFIG, Type.STREAM_READY)) {
                val json = """{"incarnation":$value,"ok":true}"""
                assertThrows("$type $value", ProtocolException::class.java) {
                    encoded(Message(type, 19, 1, 1, payload = json.toByteArray()))
                }
            }
        }
        for (json in listOf("""{"ok":true}""", """{"incarnation":1,"incarnation":2,"ok":true}""")) {
            assertThrows(ProtocolException::class.java) { encoded(packet(Type.STREAM_READY, parse(json), 1, 1)) }
        }
        assertThrows(ProtocolException::class.java) {
            encoded(packet(Type.HELLO, fixture.obj("mediaHello").apply { remove("incarnation") }))
        }
        assertThrows(ProtocolException::class.java) {
            encoded(packet(Type.HELLO, fixture.obj("attachmentAck").apply { remove("incarnation") }))
        }
        val maximum = packet(Type.STREAM_READY, parse("""{"ok":true,"incarnation":2147483647}"""), 1, 1)
        assertEquals(Int.MAX_VALUE, WireV4.read(ByteArrayInputStream(encoded(maximum))).json().integer("incarnation"))
    }

    @Test fun validatesIdentityAgainstCurrentLaneAndGeneration() {
        val f = fixture
        val lane = LaneV4(19, 1, f.string("token"), 2)
        val hello = packet(Type.HELLO, f.obj("mediaHello"))
        val ack = packet(Type.HELLO, f.obj("attachmentAck"))
        val config = packet(Type.STREAM_CONFIG, f.obj("streamConfig"), 1, 7)
        val ready = packet(Type.STREAM_READY, f.obj("streamReady"), 1, 7)
        val otherLanes = listOf(
            LaneV4(20, 1, lane.token, 2), LaneV4(19, 2, lane.token, 2),
            LaneV4(19, 1, "b".repeat(64), 2), LaneV4(19, 1, lane.token, 3)
        )
        otherLanes.forEach { other ->
            assertThrows(ProtocolException::class.java) { other.requireHello(hello) }
        }
        for (other in listOf(otherLanes[0], otherLanes[1], otherLanes[3])) {
            assertThrows(ProtocolException::class.java) { other.requireAcknowledgement(ack) }
            assertThrows(ProtocolException::class.java) { other.requireConfig(config) }
            assertThrows(ProtocolException::class.java) { other.requireReady(ready, 7) }
        }
        assertThrows(ProtocolException::class.java) { lane.requireReady(ready, 8) }
        assertThrows(ProtocolException::class.java) { lane.requireReady(ready, 0) }
        assertThrows(ProtocolException::class.java) { lane.requireConfig(config.copy(generation = 0)) }
        assertThrows(ProtocolException::class.java) { LaneV4(19, 1, "short", 1) }
        assertThrows(ProtocolException::class.java) { LaneV4(19, 1, lane.token, 0) }
    }

    @Test fun incomingPayloadValidationRejectsMissingIdentity() {
        val legacyConfig = packet(Type.STREAM_CONFIG, parse("""{"codec":"h264"}"""), 1, 1)
        val bytes = ByteArrayOutputStream().also { Wire.write(it, legacyConfig) }.toByteArray().apply { this[5] = 4 }
        assertThrows(ProtocolException::class.java) { WireV4.read(ByteArrayInputStream(bytes)) }
        assertThrows(ProtocolException::class.java) {
            encoded(packet(Type.STREAM_READY, parse("""{"incarnation":1,"ok":false}"""), 1, 1))
        }
        val badHello = fixture.obj("mediaHello").apply { put("token", "x".repeat(64)) }
        assertThrows(ProtocolException::class.java) { encoded(packet(Type.HELLO, badHello)) }
        badHello.put("token", fixture.string("token")).put("channel", "other")
        assertThrows(ProtocolException::class.java) { encoded(packet(Type.HELLO, badHello)) }
        badHello.put("channel", "video")
        assertThrows(ProtocolException::class.java) { encoded(packet(Type.HELLO, badHello, session = 0)) }
        assertThrows(ProtocolException::class.java) {
            encoded(Message(Type.PING, payload = """{"broken":}""".toByteArray()))
        }
    }
}
