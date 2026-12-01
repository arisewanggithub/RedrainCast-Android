package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket

/** Socket construction is explicit; CastSocket never binds, connects or accesses a device. */
class LiveSenderCaptureCoordinatorTest {
    private var expected = LiveCastIdentity(9,
        LivePeerIdentity("sender_clock", "0123456789abcdef0123456789abcdef", "receiver_clock", "receiver_owner"))
    private val ip = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 2)) as Inet4Address
    private class CastSocket(private val ip: InetAddress) : Socket() {
        override fun isConnected() = true
        override fun isClosed() = false
        override fun getInetAddress() = ip
    }
    private val unusedWork = object : LiveSenderWork {
        override fun schedule(delayNs: Long, action: () -> Unit): LiveSenderWork.Ticket =
            throw AssertionError("Unexpected scheduling")
        override fun sample(action: () -> Unit): Boolean = throw AssertionError("Unexpected sample")
        override fun lane(action: () -> Unit): Boolean = throw AssertionError("Unexpected lane")
        override fun reader(action: () -> Unit): Boolean = throw AssertionError("Unexpected reader")
        override fun cleanup(action: () -> Unit): Boolean = throw AssertionError("Unexpected cleanup")
        override fun close() {}
    }
    private fun request(id: String, op: String, args: JSONObject =
        if (op == "ATTACH") JSONObject().put("expected", expected.json()) else JSONObject()) =
        JSONObject().put("v", 2).put("id", id).put("op", op).put("args", args)
            .toString().toByteArray(Charsets.UTF_8)

    private class OfflineWork : LiveSenderWork {
        val samples = ArrayList<() -> Unit>()
        val writes = ArrayList<() -> Unit>()
        val cleanups = ArrayList<() -> Unit>()
        override fun schedule(delayNs: Long, action: () -> Unit) =
            object : LiveSenderWork.Ticket { override fun cancel() {} }
        override fun sample(action: () -> Unit): Boolean {
            if (samples.size == 1) return false
            samples.add(action)
            return true
        }
        override fun lane(action: () -> Unit): Boolean {
            if (writes.size == 1) return false
            writes.add(action)
            return true
        }
        override fun reader(action: () -> Unit) = true
        override fun cleanup(action: () -> Unit): Boolean { cleanups.add(action); return true }
        override fun close() {}
    }

    private class OfflineLane : LiveSenderLane {
        val writes = ArrayList<ByteArray>()
        var closed = false
        private fun hello() = LiveSummaryWire.decodeHandshake(writes.first(), 9).payload
        override fun write(bytes: ByteArray, deadlineNs: Long) { writes.add(bytes.copyOf()) }
        override fun readHandshake(deadlineNs: Long): ByteArray {
            val hello = hello()
            return LiveSummaryWire.encodeHandshake(1, 9, JSONObject().put("role", "diagnostic-live")
                .put("version", 1).put("state", "reserved").put("pairId", hello.getString("pairId"))
                .put("captureEpoch", hello.getString("captureEpoch")))
        }
        override fun readFrame(deadlineNs: Long): ByteArray {
            val hello = hello()
            return LiveSummaryWire.encodeLengthFrame(JSONObject().put("v", 1).put("type", "READY")
                .put("session", "9").put("pairId", hello.getString("pairId"))
                .put("captureEpoch", hello.getString("captureEpoch")).put("captureId", "receiver")
                .put("clockId", "receiver_clock").put("leaseMs", 59_999)
                .put("bootstrap", JSONObject().put("kind", "late_attach").put("attachedNs", "100")
                    .put("tracks", JSONObject.NULL).put("trackApplicability",
                        LiveTrackApplicability("enabled", "disabled").json())))
        }
        override fun close() { closed = true }
    }

    private fun capability(socket: Socket, owner: Any, clockId: String,
                           receiverCastId: String = "receiver_owner",
                           receiverClockId: String = "receiver_clock"): LiveRemoteCapability {
        val model = LiveLogicalCastProbe()
        val tuple = LiveTcpTuple(socket, owner, 0xc0a80101L, 50001, 0xc0a80102L, 27182, 1)
        val initial = LiveSenderSnapshot(tuple, LiveProbePolicy(1, 1, 1, true, true, true, true),
            true, true, true, 10_000_000_000L)
        val nonce = "0123456789abcdef0123456789abcdef"
        val attempt = checkNotNull(model.enter(initial, 0))
        check(model.setNonce(attempt, nonce))
        check(model.confirm(attempt, initial, nonce, 100))
        val offer = model.admitHello(checkNotNull(model.prepareHello(initial)), initial, 101)
            as LiveHelloAdmission.Offered
        check(offer.takeNonce(socket) == nonce)
        val current = initial.copy(noHelloBytes = false)
        expected = LiveCastIdentity(9, LivePeerIdentity(clockId, nonce, receiverClockId, receiverCastId))
        return checkNotNull(model.finishHello(current,
            JSONObject().put("liveSummary", JSONObject().put("version", 1).put("port", 43210)
                .put("identity", expected.peer.json())), 102, { current }))
    }

    @Test fun actualLaneHandshakeCommitsSenderCaptureThenStopEnqueuesOnceWithoutCastWrites() {
        var now = 103L
        val sessions = LiveSenderSessions()
        val recorder = DiagnosticRecorder { now }
        recorder.sessionStarted("sender", 9)
        val owner = Any()
        val socket = CastSocket(ip)
        sessions.registerAdmitted(owner, socket, 9, "a".repeat(64), ip, capability(socket, owner, recorder.clockId),
            LiveSenderSessions.TrackEvidence.validated(true, false, setOf(1)), { null }, { true })
        val work = OfflineWork()
        val lane = OfflineLane()
        val transport = object : LiveSenderTransport {
            override fun connect(cast: LiveSenderSessions.Admitted, deadlineNs: Long, valid: () -> Boolean): LiveSenderLane {
                assertTrue(valid())
                assertSame(socket, cast.castSocket)
                return lane
            }
        }
        val events = ArrayList<LiveSenderCaptureState>()
        val coordinator = LiveSenderCaptureCoordinator(recorder, sessions, { true }, { now }, { true },
            work, transport, { events.add(it) })
        val engine = coordinator.protocol(now) { true }
        assertTrue(engine.completed(engine.handle(request("r1", "HELLO", JSONObject().put("liveSummary", true))), true))
        val attach = engine.handle(request("1", "ATTACH"))
        val snapshot = JSONObject(String(attach.bytes, Charsets.UTF_8)).getJSONObject("result")
        assertEquals("active", snapshot.getString("state"))
        assertEquals("60000", snapshot.get("leaseMs").toString())
        assertEquals(recorder.captureIdentity, snapshot.getJSONObject("sender").getString("captureId"))
        assertEquals(1, events.size)
        assertSame(owner, events.single().owner)
        assertEquals(snapshot.getString("captureEpoch").toLong(), events.single().captureEpoch)
        assertEquals(recorder.captureIdentity, events.single().captureId)
        assertTrue(events.single().collecting)
        assertTrue(engine.completed(attach, true))
        assertEquals(2, lane.writes.size)
        assertEquals("ATTACH", LiveSummaryWire.decodeLengthFrame(lane.writes[1]).getString("type"))
        val handle = JSONObject().put("pairId", snapshot.getString("pairId")).put("captureEpoch", snapshot.getString("captureEpoch"))
        // More than a source page remains unproxied when STOP fences routine admissions.
        repeat(34) {
            now += 5_000_000_000L
            assertTrue(engine.completed(engine.handle(request((10 + it).toString(), "STATUS", handle)), true))
            recorder.tick()
        }
        val stop = engine.handle(request("44", "STOP", handle))
        assertEquals(1, work.samples.size)
        assertEquals(1, work.writes.size)
        assertEquals(listOf(LiveSenderCaptureState.State.ACTIVE, LiveSenderCaptureState.State.DRAINING),
            events.map { it.state })
        assertTrue(engine.completed(stop, true))
        val repeated = engine.handle(request("45", "STOP", handle))
        assertTrue(engine.completed(repeated, true))
        assertEquals(1, work.samples.size)
        assertEquals(1, work.writes.size)
        assertEquals(2, events.size)
        work.samples.removeAt(0).invoke()
        work.writes.removeAt(0).invoke()
        assertEquals("STOP", LiveSummaryWire.decodeLengthFrame(lane.writes.last()).getString("type"))
        val fetchArgs = JSONObject(handle.toString()).put("afterSenderSeq", "0").put("afterReceiverSeq", "0").put("limit", 32)
        val fetch = engine.handle(request("46", "FETCH", fetchArgs))
        val roles = JSONObject(String(fetch.bytes, Charsets.UTF_8)).getJSONObject("result").getJSONObject("roles")
        assertTrue(roles.getJSONObject("sender").getBoolean("terminalConfirmed"))
        assertTrue(roles.getJSONObject("sender").isNull("pendingProducers"))
        assertTrue(engine.completed(fetch, true))
        sessions.retireOwner(owner)
        assertEquals(LiveSenderCaptureState.State.RETIRED, events.last().state)
        assertEquals(listOf(1, 2, 3), events.map { it.revision })
        assertFalse(lane.closed)
        assertEquals(1, work.cleanups.size)
        work.cleanups.removeAt(0).invoke()
        assertEquals(3, events.size)
        assertTrue(lane.closed)
        assertTrue(engine.closing)
        assertFalse(socket.isClosed)
        coordinator.close()
        now++
    }

    @Test fun noIdentityCapabilityCannotOpenLaneOrArmNextCastOrReserveAnEpoch() {
        var now = 1L
        var connects = 0
        val sessions = LiveSenderSessions()
        val recorder = DiagnosticRecorder { now }
        recorder.sessionStarted("sender", 9)
        val owner = Any()
        val admitted = sessions.registerAdmitted(owner, CastSocket(ip), 9, "a".repeat(64), ip, null,
            LiveSenderSessions.TrackEvidence.validated(true, false, setOf(1)), { null }, { true })
        val transport = object : LiveSenderTransport {
            override fun connect(cast: LiveSenderSessions.Admitted, deadlineNs: Long, valid: () -> Boolean): LiveSenderLane {
                connects++
                throw AssertionError("No capability")
            }
        }
        val coordinator = LiveSenderCaptureCoordinator(recorder, sessions, { true }, { now },
            { true }, unusedWork, transport)
        val engine = coordinator.protocol(now) { true }
        val hello = engine.handle(request("r1", "HELLO", JSONObject().put("liveSummary", true)))
        assertTrue(engine.completed(hello, true))
        val response = engine.handle(request("1", "ATTACH"))
        assertEquals("STATE_UNAVAILABLE", JSONObject(String(response.bytes, Charsets.UTF_8))
            .getJSONObject("error").getString("code"))
        assertTrue(engine.completed(response, true))
        assertEquals(0, connects)
        assertEquals(1L, admitted.epochs.reserveSenderAttempt())
        assertEquals("idle", recorder.status().getString("state"))
        now++
        engine.close()
        coordinator.close()
    }

    @Test fun ownedIdentityInspectionAndReplacementCannotAuthorizeAStaleConditionalCommit() {
        val sessions = LiveSenderSessions()
        val recorder = DiagnosticRecorder { 103L }
        recorder.sessionStarted("sender", 9)
        val socket = CastSocket(ip)
        val owner = Any()
        val tracks = LiveSenderSessions.TrackEvidence.validated(true, false, setOf(1))
        val first = sessions.registerAdmitted(owner, socket, 9, "a".repeat(64), ip,
            capability(socket, owner, recorder.clockId), tracks, { null }, { true })
        val coordinator = LiveSenderCaptureCoordinator(recorder, sessions, { true }, { 103L },
            { true }, unusedWork)
        val engine = coordinator.protocol(103L) { true }
        assertTrue(engine.completed(engine.handle(request("r1", "HELLO", JSONObject().put("liveSummary", true))), true))
        val inspection = engine.handle(request("1", "INSPECT"))
        val observed = LiveCastIdentity.parse(JSONObject(String(inspection.bytes, Charsets.UTF_8))
            .getJSONObject("result"))
        assertEquals(expected, observed)
        assertTrue(engine.completed(inspection, true))
        assertEquals("idle", recorder.status().getString("state"))
        val nextOwner = Any()
        val nextSocket = CastSocket(ip)
        sessions.registerAdmitted(nextOwner, nextSocket, 9, "b".repeat(64), ip,
            capability(nextSocket, nextOwner, recorder.clockId, "replacement"), tracks, { null }, { true })
        var committed = false
        assertThrows(DiagnosticError::class.java) {
            sessions.commitExpected(first, observed, recorder.clockId) { committed = true }
        }
        assertFalse(committed)
        val denied = engine.handle(request("2", "ATTACH", JSONObject().put("expected", observed.json())))
        assertEquals("SESSION_ENDED", JSONObject(String(denied.bytes, Charsets.UTF_8))
            .getJSONObject("error").getString("code"))
        assertTrue(engine.completed(denied, true))
        assertEquals("idle", recorder.status().getString("state"))
        coordinator.close()
    }

    @Test fun conditionalCollectorAttachTraversesRealReceiverRegistryBeforeEitherSourceStarts() {
        for (replacement in listOf(false, true)) {
            val now = 103L
            val sessions = LiveSenderSessions()
            val recorder = DiagnosticRecorder { now }
            recorder.sessionStarted("sender", 9)
            val socket = CastSocket(ip)
            val owner = Any()
            val receiver = ReceiverFixture().apply { this.now = now }
            val remote = capability(socket, owner, recorder.clockId,
                receiver.identity.receiverCastId, receiver.source.clockId)
            receiver.identity = checkNotNull(remote.identity).let {
                if (replacement) it.copy(receiverCastId = "different_actual_owner") else it
            }
            receiver.register()
            sessions.registerAdmitted(owner, socket, 9, receiver.token, ip, remote,
                LiveSenderSessions.TrackEvidence.validated(true, false, setOf(1)), { null }, { true })
            var reservation: LiveReceiverAdmissionRegistry.Reservation? = null
            var source: LiveReceiverSession? = null
            var rejection: String? = null
            val lane = object : LiveSenderLane {
                override fun write(bytes: ByteArray, deadlineNs: Long) {
                    if (reservation == null && rejection == null) {
                        try {
                            reservation = receiver.registry.reserve(LiveSummaryWire.decodeHandshake(bytes, 9),
                                receiver.diagnosticSocket, receiver.listener, now)
                        } catch (error: LiveReceiverAdmissionRegistry.Rejection) { rejection = error.code }
                    } else {
                        source = receiver.registry.commitAttach(checkNotNull(reservation),
                            LiveSummaryWire.decodeLengthFrame(bytes))
                    }
                }
                override fun readHandshake(deadlineNs: Long): ByteArray = rejection?.let {
                    LiveSummaryWire.encodeHandshake(5, 9, JSONObject().put("code", it)
                        .put("message", "diagnostic unavailable"))
                } ?: LiveSummaryWire.encodeHandshake(1, 9, checkNotNull(reservation).ack())
                override fun readFrame(deadlineNs: Long): ByteArray {
                    val current = checkNotNull(source)
                    current.prepareReady()
                    val ready = checkNotNull(current.nextWrite())
                    assertTrue(current.completeWrite(ready, true))
                    return ready.bytes
                }
                override fun close() { reservation?.let(receiver.registry::release) }
            }
            val transport = object : LiveSenderTransport {
                override fun connect(cast: LiveSenderSessions.Admitted, deadlineNs: Long,
                                     valid: () -> Boolean): LiveSenderLane {
                    assertTrue(valid())
                    assertEquals(0, receiver.producer.commits)
                    return lane
                }
            }
            val work = OfflineWork()
            val coordinator = LiveSenderCaptureCoordinator(recorder, sessions, { true }, { now },
                { true }, work, transport)
            val engine = coordinator.protocol(now) { true }
            assertTrue(engine.completed(engine.handle(request("r1", "HELLO", JSONObject().put("liveSummary", true))), true))
            val inspection = engine.handle(request("1", "INSPECT"))
            assertEquals(expected, LiveCastIdentity.parse(JSONObject(String(inspection.bytes, Charsets.UTF_8))
                .getJSONObject("result")))
            assertTrue(engine.completed(inspection, true))
            assertEquals(0, receiver.producer.reserves)
            val response = engine.handle(request("2", "ATTACH"))
            val result = JSONObject(String(response.bytes, Charsets.UTF_8))
            assertEquals(!replacement, result.getBoolean("ok"))
            assertEquals(if (replacement) 0 else 1, receiver.producer.commits)
            if (replacement) {
                assertEquals(0, receiver.producer.reserves)
                assertEquals("idle", recorder.status().getString("state"))
            } else {
                assertEquals(expected, LiveCastIdentity.parse(result.getJSONObject("result").getJSONObject("identity")))
            }
            assertTrue(engine.completed(response, true))
            coordinator.close()
            work.cleanups.toList().forEach { it() }
        }
    }

    @Test fun replacedOwnerAndStaleRetirementCannotTouchSuccessorOrCastSocket() {
        val sessions = LiveSenderSessions()
        val firstOwner = Any()
        val nextOwner = Any()
        val tracks = LiveSenderSessions.TrackEvidence.validated(true, null, null)
        val first = sessions.registerAdmitted(firstOwner, CastSocket(ip), 9, "a".repeat(64), ip,
            null, tracks, { null }, { true })
        val next = sessions.registerAdmitted(nextOwner, CastSocket(ip), 10, "b".repeat(64), ip,
            null, tracks, { null }, { true })
        sessions.retireOwner(firstOwner)
        assertFalse(sessions.isCurrent(first))
        assertTrue(sessions.isCurrent(next))
        assertSame(next, sessions.admitted())
        assertFalse(first.castSocket.isClosed)
        assertFalse(next.castSocket.isClosed)
    }

    @Test fun trackEvidencePreservesUnknownAndRejectsKnownAcceptedMismatch() {
        assertEquals("unknown", LiveSenderSessions.TrackEvidence.validated(true, false, null).applicability.video)
        val tracks = LiveSenderSessions.TrackEvidence.validated(true, false, setOf(1)).applicability
        assertEquals("enabled", tracks.video)
        assertEquals("disabled", tracks.audio)
        try {
            LiveSenderSessions.TrackEvidence.validated(true, false, setOf(1, 2))
            fail("Known request/accept mismatch")
        } catch (error: DiagnosticError) { assertEquals("PROTOCOL", error.code) }
    }

    @Test fun closedCoordinatorRemovesOnlyItsOwnRetirementSubscription() {
        val sessions = LiveSenderSessions()
        val recorder = DiagnosticRecorder { 0L }
        val first = LiveSenderCaptureCoordinator(recorder, sessions, { true }, suppliedWork = unusedWork)
        first.close()
        val next = LiveSenderCaptureCoordinator(recorder, sessions, { true }, suppliedWork = unusedWork)
        first.close()
        try {
            sessions.onRetirement {}
            fail("A stale close cannot unregister the successor")
        } catch (_: IllegalStateException) {}
        next.close()
        LiveSenderCaptureCoordinator(recorder, sessions, { true }, suppliedWork = unusedWork).close()
    }
}
