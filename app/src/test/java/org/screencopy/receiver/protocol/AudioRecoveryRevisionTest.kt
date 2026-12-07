package org.screencopy.receiver.protocol

import dev.screencopy.sender.Wire as SenderWire
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import org.screencopy.receiver.net.ReceiverServer

class AudioRecoveryRevisionTest {
    private fun json(text: String) = StrictJson.decode(text.toByteArray())
    private val nonce = "0123456789abcdef0123456789abcdef"
    private fun commit(text: String = """{"incarnation":2,"readyNonce":"$nonce","recoveryPtsUs":"9223372036854775807","bootstrap":"initial"}""") =
        Message(Type.AUDIO_RECOVERY_COMMIT, 19, 2, 1, payload = text.toByteArray())

    @Test fun mandatoryRevisionRejectsCoercionsEvenWithoutAudio() {
        for (value in listOf("false", "true", "2.0", "2e0", "\"2\"", "0", "1", "null", "-1")) {
            val error = assertThrows(ProtocolException::class.java) {
                AudioRecoveryCommit.requireRevision(json("""{"audioRecoveryCommitRevision":$value}"""))
            }
            assertEquals(value, "VERSION", error.code)
        }
        assertEquals("VERSION", assertThrows(ProtocolException::class.java) {
            AudioRecoveryCommit.requireRevision(json("""{"versions":[4]}"""))
        }.code)
        AudioRecoveryCommit.requireRevision(json("""{"audioRecoveryCommitRevision":2}"""))
    }

    @Test(timeout = 20000) fun receiverControlHandshakeRequiresRevisionBeforeAnyTrackSelection() {
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false).use { server ->
            server.start()
            val template = V4Fixtures.hello("sender", "test").toString()
            for (value in listOf(null, "false", "2.0", "2e0", "\"2\"", "1", "2")) {
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { socket ->
                    socket.soTimeout = 3000
                    val text = if (value == null)
                        V4Fixtures.hello("sender", "test").apply { remove("audioRecoveryCommitRevision") }.toString()
                    else template.replace("\"audioRecoveryCommitRevision\":2", "\"audioRecoveryCommitRevision\":$value")
                    WireV4.write(socket.outputStream, Message(Type.HELLO, payload = text.toByteArray()))
                    val response = V4Fixtures.readControl(socket)
                    if (value == "2") {
                        assertEquals(Type.HELLO, response.type)
                        assertEquals(2, response.json().getInt("audioRecoveryCommitRevision"))
                    } else {
                        assertEquals(Type.ERROR, response.type)
                        assertEquals("VERSION", response.json().getString("code"))
                    }
                }
            }
        }
    }

    @Test fun commitRoundTripsInBothEnginesWithExactHeaderAndInt64String() {
        val message = commit()
        val bytes = ByteArrayOutputStream().also { WireV4.write(it, message) }.toByteArray()
        assertEquals(16, bytes[7].toInt())
        val parsed = AudioRecoveryCommit.parse(WireV4.read(ByteArrayInputStream(bytes)))
        assertEquals(Long.MAX_VALUE, parsed.recoveryPtsUs)
        assertEquals(nonce, parsed.readyNonce)
        assertEquals(AudioRecoveryCommit.Bootstrap.INITIAL, parsed.bootstrap)
        val sender = SenderWire.read(ByteArrayInputStream(bytes))
        assertEquals(SenderWire.AUDIO_RECOVERY_COMMIT, sender.type)
        assertArrayEquals(bytes, ByteArrayOutputStream().also { SenderWire.write(it, sender) }.toByteArray())
        for (invalid in listOf(message.copy(track = 1), message.copy(flags = 1),
            message.copy(ptsUs = 0), message.copy(session = 0), message.copy(generation = 0))) {
            assertThrows(ProtocolException::class.java) {
                WireV4.write(ByteArrayOutputStream(), invalid)
            }
        }
    }

    @Test fun commitRejectsUnknownDuplicateMissingAndNoncanonicalFields() {
        val valid = commit().payload.toString(Charsets.UTF_8)
        val cases = listOf(
            valid.replace("\"incarnation\":2", "\"incarnation\":2.0"),
            valid.replace("\"incarnation\":2", "\"incarnation\":0"),
            valid.replace("\"incarnation\":2", "\"incarnation\":2,\"incarnation\":2"),
            valid.replace("\"incarnation\":2,", ""),
            valid.replace(",\"bootstrap\":\"initial\"", ""),
            valid.replace("\"bootstrap\":\"initial\"", "\"bootstrap\":\"unknown\""),
            valid.dropLast(1) + ""","extra":0}""",
            valid.replace(nonce, nonce.uppercase()),
            valid.replace(nonce, nonce.dropLast(1)),
            valid.replace("\"9223372036854775807\"", "\"9223372036854775808\""),
            valid.replace("\"9223372036854775807\"", "\"01\""),
            valid.replace("\"9223372036854775807\"", "\"-1\""),
            valid.replace("\"9223372036854775807\"", "1"),
            valid.replace("\"9223372036854775807\"", "\"1e3\"")
        )
        for (text in cases) {
            assertThrows(text, ProtocolException::class.java) {
                WireV4.write(ByteArrayOutputStream(), commit(text))
            }
            assertThrows(text, ProtocolException::class.java) {
                SenderWire.write(ByteArrayOutputStream(),
                    SenderWire.Message(16, 0, 19, 2, 1, -1, text.toByteArray()))
            }
        }
    }

    @Test fun deferredConfigDoesNotCommitCutoffOrChangeCodecIdentity() {
        for (codec in listOf("aac", "opus")) {
            val config = json("""{"codec":"$codec","incarnation":2,"audioRecovery":"deferred-v1"}""")
            WireV4.write(ByteArrayOutputStream(), Message.json(Type.STREAM_CONFIG, config, 19, 2, 1))
            config.put("recoveryPtsUs", "1")
            assertThrows(ProtocolException::class.java) {
                WireV4.write(ByteArrayOutputStream(), Message.json(Type.STREAM_CONFIG, config, 19, 2, 1))
            }
        }
    }

    @Test fun aerrP1UsesExactKeysCanonicalTokensAndUnicodeScalarBound() {
        fun error(text: String) = Message(Type.ERROR, 19, payload = text.toByteArray())
        val valid = """{"code":"AUDIO_FAILED","message":"mapping unavailable","fatal":false,"track":2,"generation":1,"incarnation":1}"""
        assertEquals(1, AudioTrackFailure.parse(error(valid)).generation)
        val cases = listOf(
            valid.replace("\"generation\":1", "\"generation\":0"),
            valid.replace("\"generation\":1", "\"generation\":-0"),
            valid.replace("\"generation\":1", "\"generation\":1.0"),
            valid.replace("\"generation\":1", "\"generation\":1e0"),
            valid.replace("\"generation\":1", "\"generation\":\"1\""),
            valid.replace("\"incarnation\":1", "\"incarnation\":0"),
            valid.replace("\"incarnation\":1", "\"incarnation\":1e0"),
            valid.replace("\"track\":2", "\"track\":2.0"),
            valid.replace("\"fatal\":false", "\"fatal\":0"),
            valid.replace("\"fatal\":false", "\"fatal\":true"),
            valid.replace("AUDIO_FAILED", "INTERNAL"),
            valid.replace("\"message\":\"mapping unavailable\"", "\"message\":\"\""),
            valid.replace("\"message\":\"mapping unavailable\"", "\"message\":\"\\ud800\""),
            valid.replace("\"incarnation\":1", "\"incarnation\":1,\"incarnation\":1"),
            valid.dropLast(1) + ""","unknown":1}"""
        )
        cases.forEach { text ->
            assertThrows(text, ProtocolException::class.java) { AudioTrackFailure.parse(error(text)) }
        }
        val pair = String(Character.toChars(0x1f600))
        AudioTrackFailure("TIMEOUT", pair.repeat(2048), Int.MAX_VALUE, Int.MAX_VALUE).message(19)
        assertThrows(ProtocolException::class.java) {
            AudioTrackFailure("TIMEOUT", pair.repeat(2048) + "a", 1, 1).message(19)
        }
        for (invalid in listOf("\uD800", "\uDC00", "\uDC00\uD800")) {
            assertThrows(ProtocolException::class.java) {
                AudioTrackFailure("TIMEOUT", invalid, 1, 1).message(19)
            }
        }
        assertThrows(ProtocolException::class.java) {
            AudioTrackFailure.parse(error(valid).copy(track = 2))
        }
    }
}
