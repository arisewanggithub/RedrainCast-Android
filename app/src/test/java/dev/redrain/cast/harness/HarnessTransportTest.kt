package dev.redrain.cast.harness

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import dev.screencopy.sender.Wire
import org.json.JSONObject
import org.screencopy.receiver.net.ReceiverControlObservation
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.Type
import dev.redrain.cast.diagnostics.SessionTelemetryProtocol
import java.net.Socket
import dev.screencopy.sender.SenderIntakeObservation
import dev.redrain.cast.diagnostics.SenderTelemetrySession
import org.mockito.Mockito

class HarnessTransportTest {
    @Test fun senderEvidenceIsSeparateClosedSchemaWithGenuineUnselectedZeroAdmission() {
        for (selected in listOf(true, false)) {
            val emitted = mutableListOf<Pair<String, JSONObject>>()
            HarnessSenderEvidence(senderScope(selected)) { name, fields -> emitted.add(name to fields) }.publish()
            assertEquals(if (selected) 3 else 1, emitted.size)
            val fence = emitted.last().second
            assertEquals("sender-intake-evidence", emitted.last().first)
            assertTrue(fence.getBoolean("complete"))
            assertEquals(selected, fence.getBoolean("selected"))
            assertTrue(fence.getBoolean("readerSettlementSucceeded"))
            assertTrue(fence.getBoolean("producerCompleted"))
            assertEquals("senderReaderAndOuterRunSettlement", fence.getString("producerFence"))
            if (selected) {
                val value = emitted.first().second
                assertEquals(setOf("schema", "endpoint", "connectionOrdinal", "localAtNs", "direction",
                    "phase", "provenance", "validation", "issue", "controlType", "status", "terminal"),
                    value.keys().asSequence().toSet())
                assertEquals("locallyAdmitted", value.getString("phase"))
                assertEquals("sender", value.getString("endpoint"))
                assertEquals("redraincast.android-sender-intake.v1", value.getString("schema"))
            }
            assertFalse(emitted.joinToString { it.second.toString() }.contains("never-export"))
        }
    }

    @Test fun senderEvidenceRejectsPendingMissingFalseCleanupSkipAndHelperFailure() {
        val pending = SenderIntakeObservation().apply { startProducer(); endProducer(true) }
        val failed = senderScope(true).apply { fail() }
        val cases = listOf(pending, failed, senderScope(true, omitStatus = true),
            senderScope(true, JSONObject("""{"finalSeq":"1","cleanupSucceeded":false}""")),
            senderScope(true, JSONObject("""{"finalSeq":null,"cleanupSucceeded":true,"finalSkipReason":"UNAVAILABLE"}""")))
        cases.forEach { scope ->
            var fence: JSONObject? = null
            assertEquals("INCOMPLETE_SENDER_INTAKE_EVIDENCE", assertThrows(HarnessFailure::class.java) {
                HarnessSenderEvidence(scope) { name, fields ->
                    if (name == "sender-intake-evidence") fence = fields
                }.publish()
            }.code)
            assertFalse(checkNotNull(fence).getBoolean("complete"))
        }
    }

    private fun senderScope(selected: Boolean,
                            terminal: JSONObject = JSONObject("""{"finalSeq":"1","cleanupSucceeded":true,
                                "mediaToken":"never-export"}"""),
                            omitStatus: Boolean = false): SenderIntakeObservation {
        val scope = SenderIntakeObservation()
        val socket = Mockito.mock(Socket::class.java)
        Mockito.`when`(socket.isConnected).thenReturn(true)
        val helper = Mockito.mock(SenderTelemetrySession::class.java)
        scope.startProducer()
        scope.bind(socket, helper, selected, 41, true)
        scope.reserveReader()
        scope.enterReader(socket, helper)
        if (selected && !omitStatus)
            scope.status(socket, helper, Wire.control(Wire.STATUS, 41,
                JSONObject(String(finalTelemetry(), Charsets.UTF_8)).put("seq", "1"))) { true }
        scope.terminal(socket, helper, Wire.control(Wire.SESSION_END, 41, terminal)) { selected }
        scope.endReader(true)
        scope.endProducer(true)
        return scope
    }

    @Test fun receiverEvidenceRequiresActualScopedJoinAndCompleteSelectedOrFallbackStages() {
        for (selected in listOf(true, false)) {
            val emitted = mutableListOf<Pair<String, JSONObject>>()
            val scope = receiverScope(selected)
            HarnessReceiverEvidence(scope, selected) { name, fields -> emitted.add(name to fields) }.publish()
            assertTrue(emitted.last().second.getBoolean("complete"))
            assertTrue(emitted.last().second.getBoolean("producerJoined"))
            assertEquals("receiverAllRegisteredControlProducersJoined",
                emitted.last().second.getString("producerFence"))
            assertEquals(if (selected) 10 else 9, emitted.size)
            val text = emitted.joinToString { it.second.toString() }
            assertFalse(text.contains("never-export"))
            assertFalse(text.contains("mediaToken"))
            assertEquals(setOf("schema", "endpoint", "connectionOrdinal", "localAtNs", "stage", "phase",
                "direction", "provenance", "controlType", "validation", "issue", "capability", "status", "terminal"),
                emitted.first().second.keys().asSequence().toSet())
        }
    }

    @Test fun receiverEvidenceRejectsPendingMissingTerminalFalseCleanupAndProjectionLoss() {
        val pending = ReceiverControlObservation()
        val root = checkNotNull(pending.producer())
        pending.seal()
        val cases = listOf(pending, receiverScope(true, null), receiverScope(true, statusBeforeAccept = true),
            receiverScope(true, JSONObject("""{"finalSeq":"1","cleanupSucceeded":false}""")),
            receiverScope(true, JSONObject("""{"finalSeq":null,"cleanupSucceeded":true,"finalSkipReason":"UNAVAILABLE"}""")))
        try {
            cases.forEach { scope ->
                var fence: JSONObject? = null
                assertEquals("INCOMPLETE_RECEIVER_CONTROL_EVIDENCE", assertThrows(HarnessFailure::class.java) {
                    HarnessReceiverEvidence(scope, true) { name, fields ->
                        if (name == "receiver-control-evidence") fence = fields
                    }.publish()
                }.code)
                assertFalse(checkNotNull(fence).getBoolean("complete"))
            }
        } finally { root.close() }
        val failed = receiverScope(true)
        failed.fail()
        assertThrows(HarnessFailure::class.java) {
            HarnessReceiverEvidence(failed, true) { _, _ -> }.publish()
        }
    }

    private fun receiverScope(selected: Boolean,
                              terminal: JSONObject? = if (selected) JSONObject("""{"finalSeq":"1","cleanupSucceeded":true}""")
                                  else JSONObject(),
                              statusBeforeAccept: Boolean = false): ReceiverControlObservation {
        val scope = ReceiverControlObservation()
        val root = checkNotNull(scope.producer())
        Socket().use { socket ->
            val connection = scope.connection(socket)
            fun body() = JSONObject().put("mediaToken", "never-export-token").also {
                if (selected) it.put("sessionTelemetry", SessionTelemetryProtocol.capability())
            }
            val hello = Message.json(Type.HELLO, body(), 0)
            val request = Message.json(Type.SESSION_REQUEST, body(), 41)
            connection.handshake("helloOffer", "readCompleted", hello)
            connection.handshake("helloOffer", "validated", hello)
            connection.written(socket, Message.json(Type.HELLO, body(), 0))
            connection.handshake("sessionRequest", "readCompleted", request)
            connection.handshake("sessionRequest", "validated", request, selected)
            connection.handshake("sessionRequest", "accepted", request, selected)
            fun status() = connection.written(socket,
                Message.json(Type.STATUS, JSONObject(String(finalTelemetry(), Charsets.UTF_8)).put("seq", "1"), 41))
            if (selected && statusBeforeAccept) status()
            connection.written(socket, Message.json(Type.SESSION_ACCEPT, body(), 41))
            if (selected && !statusBeforeAccept) status()
            terminal?.let { connection.written(socket, Message.json(Type.SESSION_END, it, 41)) }
        }
        scope.seal()
        root.close()
        return scope
    }

    @Test fun commandsRejectMalformedUtf8AndUnterminatedAndOversizedLines() {
        fun code(bytes: ByteArray) = assertThrows(HarnessFailure::class.java) {
            HarnessCommands(ByteArrayInputStream(bytes)).next()
        }.code
        assertEquals("INVALID_UTF8", code(byteArrayOf(0xc3.toByte(), 10)))
        assertEquals("TRUNCATED_COMMAND", code("{}".toByteArray()))
        assertEquals("LINE_OVERFLOW", code(ByteArray(HarnessCommands.MAX_LINE_BYTES + 1) { 32 }))
    }

    @Test fun commandCountIsBoundedAndCorrelationIsValidated() {
        val commands = HarnessCommands(ByteArrayInputStream("{}\n".repeat(65).toByteArray()))
        repeat(64) { assertNotNull(commands.next()) }
        assertEquals("COMMAND_OVERFLOW", assertThrows(HarnessFailure::class.java) { commands.next() }.code)
        assertEquals("INVALID_COMMAND", assertThrows(HarnessFailure::class.java) {
            HarnessIdentity.from(org.json.JSONObject("""{"run":"bad\nid","scenario":"baseline","id":"1"}"""))
        }.code)
    }

    @Test fun queueOverflowStillEmitsExactlyOneCorrelatedTerminal() {
        val output = ByteArrayOutputStream()
        val events = HarnessEvents(output, 1)
        val identity = HarnessIdentity("run", "baseline", "1")
        events.offer(identity.event("proof"))
        events.offer(identity.event("proof"))
        assertEquals("EVENT_QUEUE_OVERFLOW", events.failure.get())
        events.terminal(identity, false, checkNotNull(events.failure.get()))
        events.terminal(identity, true, "OK")
        val lines = output.toString("UTF-8").trim().lines()
        assertEquals(1, lines.size)
        val terminal = org.json.JSONObject(lines.single())
        assertEquals("terminal", terminal.getString("event"))
        assertEquals("run", terminal.getString("run"))
        assertFalse(terminal.getBoolean("ok"))
    }

    @Test fun telemetryFinalRequiresObservedStatusMatchingTerminalAndCleanup() {
        fun verify(sequence: String, cleanup: Boolean, includeStatus: Boolean): String? {
            val telemetry = HarnessTelemetry("sender", true) { _, _ -> }
            if (includeStatus) telemetry.observe(Wire.STATUS, finalTelemetry(), false)
            telemetry.observe(Wire.SESSION_END, JSONObject().put("finalSeq", sequence)
                .put("cleanupSucceeded", cleanup).toString().toByteArray(), false)
            return try { telemetry.verifyFinal(); null } catch (error: HarnessFailure) { error.code }
        }
        assertNull(verify("7", true, true))
        assertEquals("INCOMPLETE_TELEMETRY_FINAL", verify("8", true, true))
        assertEquals("INCOMPLETE_TELEMETRY_FINAL", verify("7", false, true))
        assertEquals("INCOMPLETE_TELEMETRY_FINAL", verify("7", true, false))
    }

    @Test fun telemetryEvidenceWhitelistsFieldsAndRejectsFallbackFinalMetadata() {
        val emitted = mutableListOf<JSONObject>()
        val telemetry = HarnessTelemetry("sender", false) { _, fields -> emitted.add(fields) }
        telemetry.observe(Wire.HELLO, """{"channel":"audio"}""".toByteArray(), false)
        assertTrue(emitted.isEmpty())
        telemetry.observe(Wire.HELLO, JSONObject().put("role", "sender").put("name", "never-export-peer-text")
            .put("mediaToken", "never-export-token").toString().toByteArray(), true)
        assertEquals(setOf("stage", "direction", "supported"), emitted.single().keys().asSequence().toSet())
        assertFalse(emitted.single().getBoolean("supported"))
        val unsupported = HarnessTelemetry("receiver", false) { _, fields ->
            assertFalse(fields.getBoolean("supported"))
        }
        unsupported.observe(Wire.HELLO,
            """{"role":"sender","sessionTelemetry":{"version":1}}""".toByteArray(), false)
        assertThrows(org.screencopy.receiver.protocol.ProtocolException::class.java) {
            unsupported.observe(Wire.HELLO,
                """{"role":"sender","sessionTelemetry":{"version":2}}""".toByteArray(), false)
        }
        telemetry.observe(Wire.SESSION_END, """{"reason":"stopped"}""".toByteArray(), false)
        telemetry.verifyFinal()
        val invalid = HarnessTelemetry("receiver", false) { _, _ -> }
        assertEquals("UNNEGOTIATED_TERMINAL_TELEMETRY", assertThrows(HarnessFailure::class.java) {
            invalid.observe(Wire.SESSION_END, """{"finalSeq":null}""".toByteArray(), true)
        }.code)
    }

    private fun finalTelemetry() = """{"state":"session-telemetry","message":"metadata","version":2,
        "seq":"7","atNs":"100","final":true,"current":[],"events":[],"firstPressure":null,
        "firstFailure":null,"dropped":"0","coalesced":"0","omitted":"0","unsent":"0"}""".toByteArray()
}
