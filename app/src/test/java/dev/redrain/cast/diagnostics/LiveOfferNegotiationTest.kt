package dev.redrain.cast.diagnostics

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class LiveOfferNegotiationTest {
    private val nonce = "0123456789abcdef0123456789abcdef"
    private fun tuple(socket: Any = Any(), owner: Any = Any()) = LiveTcpTuple(
        socket, owner, 0x0a000002, 27182, 0x0a000001, 50001, 1)
    private fun state(tuple: LiveTcpTuple) = LiveReceiverFence(tuple, Any(), 1, 1, 43210, true, true, true)
    private fun register(gate: LiveOfferNegotiation, state: LiveReceiverFence, at: Long = 0,
                         value: String = nonce) =
        gate.register(state.tuple.remoteAddress, state.tuple.localAddress, state.tuple.remotePort,
            state.tuple.localPort, value, at) { state }

    @Test fun ordinaryHelloWinsPermanentlyWhetherQueuedOrPartialBeforeRegistration() {
        val gate = LiveOfferNegotiation()
        val state = state(tuple())
        assertTrue(gate.accepted(state.tuple))
        assertNull(gate.completeHello(state.tuple.socket, null, true, 0, state))
        assertNull(register(gate, state, 1))
        assertNull(gate.completeHello(state.tuple.socket, nonce, true, 2, state))

        val partialGate = LiveOfferNegotiation()
        val partial = state(tuple())
        assertTrue(partialGate.accepted(partial.tuple))
        // Partial input does not invoke completeHello or discard/splice the existing parser frame.
        assertNotNull(register(partialGate, partial))
        assertNull(partialGate.completeHello(partial.tuple.socket, null, true, 1, partial))
        assertNull(partialGate.completeHello(partial.tuple.socket, nonce, true, 2, partial))
        assertNull(register(partialGate, partial, 3))
    }

    @Test fun matchingNonceIsConsumedOnceAndCannotBeReplacedWhileUnexpired() {
        val gate = LiveOfferNegotiation()
        val state = state(tuple())
        assertTrue(gate.accepted(state.tuple))
        val pending = register(gate, state)!!
        assertNull(register(gate, state, 1, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))
        assertTrue(gate.replyStart(pending, 2, state))
        assertFalse(gate.replyStart(pending, 3, state))
        assertEquals(43210, gate.completeHello(state.tuple.socket, nonce, true, 4, state))
        assertNull(gate.completeHello(state.tuple.socket, nonce, true, 5, state))
        assertNull(register(gate, state, 6))
    }

    @Test fun wrongNonceExpiryAndRevocationNeverAckOrRetrofit() {
        for (case in 0..3) {
            val gate = LiveOfferNegotiation()
            val state = state(tuple())
            assertTrue(gate.accepted(state.tuple))
            val pending = register(gate, state)!!
            val current = if (case == 2) state.copy(policyGeneration = 2)
                else if (case == 3) state.copy(verifiedInterfaceAndExclusiveBinding = false) else state
            val at = if (case == 1) 5_000_000_000 else 1L
            if (case != 0) assertFalse(gate.replyStart(pending, at, current))
            assertNull(gate.completeHello(state.tuple.socket,
                if (case == 0) "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" else nonce, true, at, current))
            assertNull(register(gate, state, at + 1))
        }
    }

    @Test fun ambiguousOrRetiredSocketsAndClockFailureRemainBounded() {
        val gate = LiveOfferNegotiation()
        val first = state(tuple())
        assertTrue(gate.accepted(first.tuple))
        assertFalse(gate.accepted(first.tuple))
        val duplicate = state(tuple())
        assertTrue(gate.accepted(duplicate.tuple))
        assertNull(register(gate, first))
        gate.retire(duplicate.tuple.socket)
        val pending = register(gate, first, 1)!!
        gate.retire(first.tuple.socket)
        assertFalse(gate.replyStart(pending, 2, first))
        val replacement = state(tuple())
        assertTrue(gate.accepted(replacement.tuple))
        assertNotNull(register(gate, replacement, 3))
        assertNull(gate.completeHello(replacement.tuple.socket, nonce, true, 2, replacement))
        assertNull(register(gate, replacement, 4))
        assertFalse(gate.accepted(tuple()))
        val bounded = LiveOfferNegotiation()
        repeat(32) { i -> assertTrue(bounded.accepted(tuple().copy(remotePort = 50000 + i))) }
        assertFalse(bounded.accepted(tuple().copy(remotePort = 50100)))
    }

    @Test fun nonceClockOverflowLatchesRetainedPortAcrossGateReplacement() {
        val regulator = LiveUdpRegulator(27185, "fake-process", Long.MAX_VALUE - 10)
        val gate = LiveOfferNegotiation()
        assertTrue(gate.bindFailureLatch(regulator))
        val state = state(tuple())
        assertTrue(gate.accepted(state.tuple))
        assertNull(register(gate, state, Long.MAX_VALUE - 10))
        assertTrue(regulator.isFailed())
        assertFalse(LiveOfferNegotiation().bindFailureLatch(regulator))
        assertFalse(regulator.configure(emptyList(), Long.MAX_VALUE))
    }

    private fun sender(tuple: LiveTcpTuple = tuple()) = LiveSenderSnapshot(
        tuple, LiveProbePolicy(1, 1, 1, true, true, true, true),
        castViable = true, socketOpen = true, noHelloBytes = true,
        independentDeadlineNs = 10_000_000_000)

    private fun confirmed(cast: LiveLogicalCastProbe, current: LiveSenderSnapshot): LiveLogicalCastProbe.Attempt {
        val attempt = cast.enter(current, 0)!!
        assertTrue(cast.setNonce(attempt, nonce))
        assertTrue(cast.confirm(attempt, current, nonce, 100))
        return attempt
    }

    private fun offered(cast: LiveLogicalCastProbe, current: LiveSenderSnapshot): HelloPlan {
        confirmed(cast, current)
        return cast.prepareHello(current)!!
    }

    private fun assertOffered(admission: LiveHelloAdmission, current: LiveSenderSnapshot) {
        assertTrue(admission is LiveHelloAdmission.Offered)
        val token = admission as LiveHelloAdmission.Offered
        assertEquals(nonce, token.takeNonce(current.tuple.socket))
        assertNull(token.takeNonce(current.tuple.socket))
    }

    @Test fun actualPreflightHelloConsumesNonceThenReplacementIsOrdinaryWithoutAnotherProbe() {
        val cast = LiveLogicalCastProbe()
        val first = sender()
        val firstPlan = offered(cast, first)
        assertOffered(cast.admitHello(firstPlan, first, 101), first)
        cast.retireConnection(first.tuple.socket)
        val replacement = first.copy(tuple = first.tuple.copy(socket = Any()))
        assertNull(cast.enter(replacement, 102))
        val replacementPlan = cast.prepareHello(replacement)!!
        assertSame(LiveHelloAdmission.CastNotViable, cast.admitHello(firstPlan, replacement, 103))
        assertSame(LiveHelloAdmission.Ordinary, cast.admitHello(replacementPlan, replacement, 104))
        assertSame(LiveHelloAdmission.CastNotViable, cast.admitHello(replacementPlan, replacement, 105))
    }

    @Test fun ordinaryPreflightLeavesUnusedAttemptAvailableToReplacementConnection() {
        val cast = LiveLogicalCastProbe()
        val first = sender()
        val ordinaryPlan = cast.prepareHello(first)!!
        assertSame(LiveHelloAdmission.Ordinary, cast.admitHello(ordinaryPlan, first, null))
        cast.retireConnection(first.tuple.socket)
        val replacement = first.copy(tuple = first.tuple.copy(socket = Any()))
        val plan = offered(cast, replacement)
        assertOffered(cast.admitHello(plan, replacement, 101), replacement)
        assertNull(cast.enter(replacement, 102))
    }

    @Test fun localFailureOrCleanupNeverRegrantsTheLogicalCastAttempt() {
        for (mode in 0..4) {
            val cast = LiveLogicalCastProbe()
            val valid = sender()
            val failed = when (mode) {
                0 -> valid.copy(policy = valid.policy.copy(permitted = false))
                1 -> valid.copy(socketOpen = false)
                2 -> valid.copy(independentDeadlineNs = 0)
                else -> valid
            }
            val attempt = cast.enter(failed, if (mode == 3) null else 0)
            if (mode == 4) {
                assertNotNull(attempt)
                cast.discard(attempt!!)
            } else assertNull(attempt)
            val replacement = valid.copy(tuple = valid.tuple.copy(socket = Any()))
            assertNull(cast.enter(replacement, 1))
            val plan = cast.prepareHello(replacement)!!
            assertSame(LiveHelloAdmission.Ordinary, cast.admitHello(plan, replacement, 2))
        }
    }

    @Test fun preparedOfferRevalidatesEveryCurrentFenceAfterWriterWait() {
        val original = sender()
        val changed = listOf(
            original.copy(tuple = original.tuple.copy(owner = Any())),
            original.copy(tuple = original.tuple.copy(networkGeneration = 2)),
            original.copy(tuple = original.tuple.copy(localPort = 50002)),
            original.copy(tuple = original.tuple.copy(remoteAddress = 0x0a000010)),
            original.copy(policy = original.policy.copy(ownerGeneration = 2)),
            original.copy(policy = original.policy.copy(policyGeneration = 2)),
            original.copy(policy = original.policy.copy(cancellationGeneration = 2)),
            original.copy(policy = original.policy.copy(permitted = false)),
            original.copy(policy = original.policy.copy(verifiedInterfaceAndExclusiveBinding = false)),
            original.copy(policy = original.policy.copy(completeFeatureReady = false)),
            original.copy(castViable = false),
            original.copy(socketOpen = false),
            original.copy(noHelloBytes = false),
        )
        for (current in changed) {
            val cast = LiveLogicalCastProbe()
            val plan = offered(cast, original)
            assertSame(if (current.ordinaryViable()) LiveHelloAdmission.Ordinary else LiveHelloAdmission.CastNotViable,
                cast.admitHello(plan, current, 101))
            assertSame(LiveHelloAdmission.CastNotViable, cast.admitHello(plan, original, 102))
        }
    }

    @Test fun observedFalseThenTrueOrGenerationReturnCannotRevivePreparedProof() {
        for (mode in 0..2) {
            val cast = LiveLogicalCastProbe()
            val original = sender()
            val plan = offered(cast, original)
            val revoked = when (mode) {
                0 -> original.copy(policy = original.policy.copy(permitted = false))
                1 -> original.copy(policy = original.policy.copy(policyGeneration = 2))
                else -> original.copy(castViable = false)
            }
            assertNull(cast.prepareHello(revoked))
            assertSame(LiveHelloAdmission.Ordinary, cast.admitHello(plan, original, 101))
        }
    }

    @Test fun strictProbeDeadlineIncludesEntryWorkAndDoesNotExtendIndependentDeadlines() {
        val cast = LiveLogicalCastProbe()
        val current = sender()
        val attempt = cast.enter(current, 100)!!
        assertEquals(1_000_000_100L, attempt.deadlineNs)
        assertTrue(cast.setNonce(attempt, nonce))
        assertTrue(cast.confirm(attempt, current, nonce, 101))
        val plan = cast.prepareHello(current)!!
        assertSame(LiveHelloAdmission.Ordinary, cast.admitHello(plan, current, attempt.deadlineNs))
        assertNull(cast.enter(current.copy(tuple = current.tuple.copy(socket = Any())), 1_000_000_101))

        val shortened = LiveLogicalCastProbe()
        val shortCurrent = sender().copy(independentDeadlineNs = 500)
        val shortPlan = offered(shortened, shortCurrent)
        assertSame(LiveHelloAdmission.Ordinary, shortened.admitHello(shortPlan, shortCurrent, 500))
        val cancelled = LiveLogicalCastProbe()
        val cancelledPlan = offered(cancelled, shortCurrent)
        assertSame(LiveHelloAdmission.CastNotViable,
            cancelled.admitHello(cancelledPlan, shortCurrent.copy(castViable = false), 500))
    }

    @Test fun stalePlansAndOldProbeCallbacksCannotAdmitOrAlterSuccessorHello() {
        val cast = LiveLogicalCastProbe()
        val original = sender()
        val attempt = confirmed(cast, original)
        val originalPlan = cast.prepareHello(original)!!
        val replacement = original.copy(tuple = original.tuple.copy(socket = Any()))
        val replacementPlan = cast.prepareHello(replacement)!!
        assertSame(LiveHelloAdmission.CastNotViable, cast.admitHello(originalPlan, replacement, 101))
        assertFalse(cast.current(attempt, replacement, 99))
        assertFalse(cast.confirm(attempt, replacement, nonce, 99))
        cast.discard(attempt)
        cast.retireConnection(original.tuple.socket)
        assertSame(LiveHelloAdmission.Ordinary, cast.admitHello(replacementPlan, replacement, 102))
    }

    @Test fun preparedNonceIsDetachedFromCallbacksAndAdmissionIsSingleUse() {
        val cast = LiveLogicalCastProbe()
        val current = sender()
        val attempt = confirmed(cast, current)
        val plan = cast.prepareHello(current)!!
        cast.discard(attempt)
        assertFalse(cast.confirm(attempt, current, nonce, 101))
        assertOffered(cast.admitHello(plan, current, 102), current)
        assertSame(LiveHelloAdmission.CastNotViable, cast.admitHello(plan, current, 103))
        assertSame(LiveHelloAdmission.CastNotViable, cast.admitHello(null, current, 104))
        assertNull(cast.prepareHello(current))
    }

    @Test fun unknownOrRegressedLiveClockOnlyAllowsIndependentlyViableOrdinaryHello() {
        for (time in listOf(null, 99L)) for (viable in listOf(true, false)) {
            val cast = LiveLogicalCastProbe()
            val original = sender()
            val plan = offered(cast, original)
            assertSame(if (viable) LiveHelloAdmission.Ordinary else LiveHelloAdmission.CastNotViable,
                cast.admitHello(plan, original.copy(castViable = viable), time))
        }
        val cast = LiveLogicalCastProbe()
        val original = sender()
        val attempt = confirmed(cast, original)
        assertFalse(cast.current(attempt, original, 99))
        val plan = cast.prepareHello(original)!!
        assertSame(LiveHelloAdmission.Ordinary, cast.admitHello(plan, original, 101))
    }

    private fun acknowledgement(port: Any = 43210) =
        JSONObject().put("liveSummary", JSONObject().put("version", 1).put("port", port)
            .put("identity", LivePeerIdentity("sender_clock", nonce, "receiver_clock", "receiver_owner").json()))

    private fun acknowledgedSetup(): Pair<LiveLogicalCastProbe, LiveSenderSnapshot> {
        val cast = LiveLogicalCastProbe()
        val current = sender()
        assertOffered(cast.admitHello(offered(cast, current), current, 101), current)
        return cast to current.copy(noHelloBytes = false)
    }

    @Test fun opaqueAckCapabilityUsesSameConsumedSocketAndAllowsOutOfOrderCallerSamples() {
        val (cast, current) = acknowledgedSetup()
        val response = acknowledgement()
        val capability = cast.finishHelloPayload(current, response.toString().toByteArray(), response,
            102) { current }!!
        assertEquals(43210, capability.current(current.tuple.socket, current.tuple.owner, 110)!!.port)
        assertEquals(current.tuple.remoteAddress,
            capability.current(current.tuple.socket, current.tuple.owner, 105)!!.address)
        assertNull(cast.finishHello(current, response, 111) { current })
        cast.retireConnection(current.tuple.socket)
        assertNull(capability.current(current.tuple.socket, current.tuple.owner, 112))
    }

    @Test fun missingMalformedOrUnconsumedAckCannotBeRetrofittedLater() {
        val malformed = listOf(JSONObject(), acknowledgement(0), acknowledgement(65536),
            acknowledgement(43210.0), acknowledgement().apply {
                getJSONObject("liveSummary").put("extra", true)
            }, acknowledgement().apply {
                getJSONObject("liveSummary").remove("identity")
            }, acknowledgement().apply {
                getJSONObject("liveSummary").getJSONObject("identity").put("senderCastId", "f".repeat(32))
            }, acknowledgement().apply {
                getJSONObject("liveSummary").getJSONObject("identity").put("unexpected", true)
            })
        for (response in malformed) {
            val (cast, current) = acknowledgedSetup()
            assertNull(cast.finishHello(current, response, 102) { current })
            assertNull(cast.finishHello(current, acknowledgement(), 103) { current })
        }
        val cast = LiveLogicalCastProbe()
        val current = sender()
        val token = cast.admitHello(offered(cast, current), current, 101) as LiveHelloAdmission.Offered
        val received = current.copy(noHelloBytes = false)
        assertNull(cast.finishHello(received, acknowledgement(), 102) { received })
        assertEquals(nonce, token.takeNonce(current.tuple.socket))
        assertNull(cast.finishHello(received, acknowledgement(), 103) { received })
    }

    @Test fun originalPayloadSizeAndDepthCannotBeBypassedByReserializingValidatedObject() {
        for (payload in listOf(ByteArray(16_385) { 0x20 },
            ("[".repeat(12) + "0" + "]".repeat(12)).toByteArray())) {
            val (cast, current) = acknowledgedSetup()
            assertNull(cast.finishHelloPayload(current, payload, acknowledgement(), 102) { current })
            assertNull(cast.finishHello(current, acknowledgement(), 103) { current })
        }
        assertTrue(liveBoundedHelloPayload(JSONObject().put("text", "[[[{{{\\\"").toString().toByteArray()))
        assertFalse(liveBoundedHelloPayload("""{"text":"unterminated""".toByteArray()))
    }

    @Test fun revokingCurrentOwnerPolicyPermanentlyRetiresOpaqueCapability() {
        val (cast, initial) = acknowledgedSetup()
        var current = initial
        val capability = cast.finishHello(initial, acknowledgement(), 102) { current }!!
        assertNotNull(capability.current(initial.tuple.socket, initial.tuple.owner, 103))
        current = current.copy(policy = current.policy.copy(policyGeneration = 2))
        assertNull(capability.current(initial.tuple.socket, initial.tuple.owner, 104))
        current = initial
        assertNull(capability.current(initial.tuple.socket, initial.tuple.owner, 105))
    }

    @Test fun ackRequiresHelloCompletionCurrentCastAndOriginalDeadline() {
        for (case in 0..2) {
            val (cast, initial) = acknowledgedSetup()
            val current = when (case) {
                0 -> initial.copy(noHelloBytes = true)
                1 -> initial.copy(castViable = false)
                else -> initial.copy(independentDeadlineNs = 102)
            }
            assertNull(cast.finishHello(current, acknowledgement(), 102) { current })
        }
    }
}
