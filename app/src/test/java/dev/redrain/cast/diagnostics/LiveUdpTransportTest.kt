package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Local proposed byte builders only: no socket, server fixture or wire readiness is used. */
class LiveUdpTransportTest {
    private val nonce = "0123456789abcdef0123456789abcdef"
    private val local = LiveInterfaceAssignment("fake-interface", 1, 0x0a000002, 1)
    private fun datagram(bytes: ByteArray, truncated: Boolean = false, reliable: Boolean = true) =
        LiveUdpCodec.Datagram(bytes, 0x0a000001, 50001, local, reliable, truncated)
    private fun padded(text: String): ByteArray {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 256)
        return ByteArray(256) { 0x20 }.also { bytes.copyInto(it) }
    }

    @Test fun exactPaddedRequestsAndUnpaddedRepliesRoundTripWithoutV2Fallback() {
        for (port in listOf(27185, 27186)) {
            val bytes = if (port == 27185) LiveUdpCodec.request(port, nonce, 50001, 27182)
                else LiveUdpCodec.request(port, nonce)
            assertEquals(256, bytes.size)
            val request = LiveUdpCodec.parseRequest(port, datagram(bytes))!!
            val reply = LiveUdpCodec.reply(port, request, 43210)
            assertTrue(reply.size <= bytes.size)
            assertEquals(if (port == 27185) 27185 else 43210,
                LiveUdpCodec.parseReply(port, datagram(reply), request))
            assertNull(LiveUdpCodec.parseRequest(port, datagram(bytes.copyOf(255))))
            assertNull(LiveUdpCodec.parseRequest(port, datagram(bytes.copyOf(257))))
            assertNull(LiveUdpCodec.parseRequest(port, datagram(bytes, truncated = true)))
            assertNull(LiveUdpCodec.parseRequest(port, datagram(bytes, reliable = false)))
            val nonSpacePadding = bytes.copyOf()
            nonSpacePadding[255] = '\n'.code.toByte()
            assertNull(LiveUdpCodec.parseRequest(port, datagram(nonSpacePadding)))
            assertNull(LiveUdpCodec.parseReply(port, datagram(reply, truncated = true), request))
            assertNull(LiveUdpCodec.parseReply(port, datagram(reply.copyOf(257)), request))
        }
        val legacy = padded("""{"protocol":"redraincast-diagnostics","version":2,"nonce":"$nonce"}""")
        assertNull(LiveUdpCodec.parseRequest(27186, datagram(legacy)))
    }

    @Test fun strictJsonRejectsDuplicatesTypesNoncanonicalNonceAndBadUtf8() {
        val fields = """"protocol":"redraincast-live-offer","version":1,"nonce":"$nonce","clientPort":50001,"serverPort":27182"""
        for (invalid in listOf(
            "{$fields,\"nonce\":\"$nonce\"}",
            "{$fields,\"unknown\":true}",
            "{$fields}{}",
            "{$fields}".replace("\"version\":1", "\"version\":1.0"),
            "{$fields}".replace("\"clientPort\":50001", "\"clientPort\":\"50001\""),
            "{$fields}".replace("\"serverPort\":27182", "\"serverPort\":0"),
            "{$fields}".replace(nonce, nonce.uppercase()),
        )) assertNull(invalid, LiveUdpCodec.parseRequest(27185, datagram(padded(invalid))))
        val badUtf8 = LiveUdpCodec.request(27185, nonce, 50001, 27182)
        badUtf8[0] = 0xff.toByte()
        assertNull(LiveUdpCodec.parseRequest(27185, datagram(badUtf8)))
    }

    @Test fun staleOrExtendedRepliesAndMalformedOffersRemainUnknown() {
        val request = LiveUdpCodec.Request(nonce, 50001, 27182)
        val reply = LiveUdpCodec.reply(27185, request, 43210)
        val text = reply.toString(Charsets.UTF_8)
        for (invalid in listOf(
            text.replace(nonce, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
            text.replace("50001", "50002"),
            text.replace("\"liveSummary\":{\"version\":1}", "\"liveSummary\":{\"version\":1,\"port\":43210}"),
            text.replace("\"version\":1", "\"version\":true"),
        )) assertNull(LiveUdpCodec.parseReply(27185, datagram(invalid.toByteArray(Charsets.UTF_8)), request))
        assertEquals(nonce, LiveUdpCodec.offeredNonce(LiveUdpCodec.offer(nonce, "sender_clock")))
        assertNull(LiveUdpCodec.offeredNonce(JSONObject().put("version", 1).put("probeNonce", nonce).put("extra", true)))
        assertNull(LiveUdpCodec.offeredNonce(JSONObject().put("version", 1)))
    }

    @Test fun invalidDatagramsConsumeBudgetBeforeParsingAndBindingUncertaintyIsOff() {
        val regulator = LiveUdpRegulator(27185, "fake-process", 0)
        assertTrue(regulator.configure(listOf(local), 0))
        val oversize = datagram(LiveUdpCodec.request(27185, nonce, 50001, 27182).copyOf(257))
        assertTrue(regulator.consume(local, 0))
        assertNull(LiveUdpCodec.parseRequest(27185, oversize))
        assertFalse(regulator.consume(local, 0))
        assertTrue(LiveUdpFeatureGate.ready(localOptIn = true, completeFeatureReady = true))
        assertFalse(LiveUdpFeatureGate.ready(localOptIn = false, completeFeatureReady = true))
        assertFalse(LiveUdpFeatureGate.ready(localOptIn = true, completeFeatureReady = false))
    }

    @Test fun enabledProbeInvokesChannelFactoryOnlyAfterOptInAndReadiness() {
        val tuple = LiveTcpTuple(Any(), Any(), local.address, 50001, 0x0a000001, 27182, 1)
        val state = LiveSenderSnapshot(tuple, LiveProbePolicy(1, 1, 1, true, true, true, true),
            castViable = true, socketOpen = true, noHelloBytes = true, independentDeadlineNs = 5_000_000_000)
        for ((policy, expectedOpen) in listOf(
            state.policy.copy(probeOptIn = false) to false,
            state.policy.copy(completeFeatureReady = false) to false,
            state.policy to true,
        )) {
            var openCalled = false
            val result = LiveUdpTransport().beginProbe(
                cast = LiveLogicalCastProbe(), hostFence = Any(), now = { 0 },
                current = { state.copy(policy = policy) }, open = { _, _ -> openCalled = true; null })
            assertNull(result)
            assertEquals(expectedOpen, openCalled)
        }
    }

    @Test fun offeredAdmissionCannotContainMalformedProbeNonce() {
        for (invalid in listOf("", nonce.uppercase(), nonce.dropLast(1), nonce + "0", "g".repeat(32))) {
            try {
                LiveHelloAdmission.Offered(Any(), invalid)
                fail("Malformed probe nonce accepted")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun offeredAdmissionIsSocketBoundAndWrongSocketOrReuseBurnsIt() {
        val socket = Any()
        val token = LiveHelloAdmission.Offered(socket, nonce)
        assertNull(token.takeNonce(Any()))
        assertNull(token.takeNonce(socket))
        val matching = LiveHelloAdmission.Offered(socket, nonce)
        assertEquals(nonce, matching.takeNonce(socket))
        assertNull(matching.takeNonce(socket))
    }
}
