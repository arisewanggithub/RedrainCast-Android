package dev.redrain.cast.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class LiveReceiverAdmissionRegistryTest {
    @Test fun targetedIdentityMismatchCannotReserveOrStartAnyReceiverProducer() {
        val peer = LivePeerIdentity("cs", "a".repeat(32), "cr", "receiver_owner")
        val identities = listOf(
            LiveCastIdentity(10, peer),
            LiveCastIdentity(9, peer.copy(senderClockId = "other_sender")),
            LiveCastIdentity(9, peer.copy(senderCastId = "b".repeat(32))),
            LiveCastIdentity(9, peer.copy(receiverClockId = "other_receiver")),
            LiveCastIdentity(9, peer.copy(receiverCastId = "other_cast")))
        for (expected in identities) {
            val f = ReceiverFixture()
            f.identity = peer
            val owner = f.register()
            assertThrows(LiveReceiverAdmissionRegistry.Rejection::class.java) {
                f.reserve(1, expected = expected)
            }
            assertEquals(0, f.producer.reserves)
            assertEquals(0, f.producer.commits)
            assertEquals(0L, owner.epoch)
        }
    }

    @Test fun missingOrChangedConditionalIdentityCannotCommitReceiverCollection() {
        val f = ReceiverFixture()
        f.register()
        assertThrows(IllegalArgumentException::class.java) { f.reserve(1, expected = null) }
        assertEquals(0, f.producer.reserves)
        val reserved = f.reserve(1)
        val changed = f.attach(1).put("expected",
            LiveCastIdentity(9, f.identity.copy(receiverCastId = "replacement")).json())
        assertThrows(LiveReceiverAdmissionRegistry.Rejection::class.java) {
            f.registry.commitAttach(reserved, changed)
        }
        assertEquals(0, f.producer.commits)
        f.registry.release(reserved)
    }

    @Test fun receiverReplacementCannotReuseAnInspectedSessionOrAReservedAttach() {
        val first = ReceiverFixture()
        val owner = first.register()
        val expected = LiveCastIdentity(9, first.identity)
        val reservation = first.reserve(1)
        first.registry.revoke(owner)
        val next = ReceiverFixture(first.registry)
        next.register()
        assertThrows(LiveReceiverAdmissionRegistry.Rejection::class.java) {
            next.reserve(1, expected = expected)
        }
        assertThrows(LiveReceiverAdmissionRegistry.Rejection::class.java) {
            first.registry.commitAttach(reservation, first.attach(1))
        }
        assertEquals(0, first.producer.commits)
        assertEquals(0, next.producer.reserves)
        assertEquals(0, next.producer.commits)
    }

    @Test fun unauthorizedHelloCannotConsumeEpochButValidBusyDoes() {
        val f = ReceiverFixture()
        val handle = f.register()
        assertThrows(IllegalArgumentException::class.java) { f.reserve(7, token = "ff".repeat(32)) }
        assertEquals(0L, handle.epoch)
        val first = f.reserve(7)
        val busy = assertThrows(LiveReceiverAdmissionRegistry.Rejection::class.java) { f.reserve(8) }
        assertEquals("BUSY", busy.code)
        assertEquals(8L, handle.epoch)
        assertTrue(f.registry.valid(first, first.attachDeadlineNs))
        assertEquals(1, f.producer.reserves)
        f.registry.release(first)
        assertThrows(IllegalArgumentException::class.java) { f.reserve(8) }
        val next = f.reserve(9)
        assertEquals(9L, next.epoch)
    }

    @Test fun actualSharedResourceBusyConsumesEpochAndReleasesOnlyLocalReservation() {
        val f = ReceiverFixture()
        val handle = f.register()
        f.producer.externalBusy = true
        val busy = assertThrows(LiveReceiverAdmissionRegistry.Rejection::class.java) { f.reserve(7) }
        assertEquals("BUSY", busy.code)
        assertEquals(7L, handle.epoch)
        assertEquals(0, f.producer.releases)
        f.producer.externalBusy = false
        val reserved = f.reserve(8)
        f.registry.release(reserved)
        assertEquals(1, f.producer.releases)
    }

    @Test fun epochMaxExecutesOnceWithoutWrappingOrInvalidatingExistingLane() {
        val f = ReceiverFixture()
        f.register()
        val reserved = f.reserve(Long.MAX_VALUE)
        val error = assertThrows(LiveReceiverAdmissionRegistry.Rejection::class.java) { f.reserve(Long.MAX_VALUE) }
        assertEquals("EPOCH_EXHAUSTED", error.code)
        assertTrue(f.registry.valid(reserved, reserved.attachDeadlineNs))
    }

    @Test fun attachExpiryEqualityAndClockRegressionNeverCommit() {
        val f = ReceiverFixture()
        f.register()
        val reserved = f.reserve(7)
        f.now = reserved.attachDeadlineNs
        assertThrows(LiveReceiverAdmissionRegistry.Rejection::class.java) {
            f.registry.commitAttach(reserved, f.attach(7))
        }
        assertEquals(0, f.producer.commits)
        f.registry.release(reserved)
        val regression = ReceiverFixture()
        regression.now = 100
        regression.register()
        val old = regression.reserve(1)
        regression.now = 99
        assertFalse(regression.registry.valid(old, old.attachDeadlineNs))
        regression.now = 101
        assertFalse(regression.registry.valid(old, old.attachDeadlineNs))
    }

    @Test fun revocationDuringActualReserveOrCommitCleansLateResourceExactlyOnce() {
        val f = ReceiverFixture()
        val handle = f.register()
        f.producer.onReserve = { f.registry.revoke(handle) }
        assertThrows(LiveReceiverAdmissionRegistry.Rejection::class.java) { f.reserve(7) }
        assertEquals(1, f.producer.releases)
        assertNull(f.producer.resource)
        val commit = ReceiverFixture()
        val owner = commit.register()
        val reserved = commit.reserve(7)
        commit.producer.onCommit = { commit.registry.revoke(owner) }
        assertThrows(LiveReceiverAdmissionRegistry.Rejection::class.java) {
            commit.registry.commitAttach(reserved, commit.attach(7))
        }
        assertEquals(1, commit.source.retired)
        assertEquals(1, commit.producer.releases)
    }

    @Test fun proofsOwnerAndMaskRetirementCannotBeReplacedByNumericReadiness() {
        val f = ReceiverFixture()
        f.register()
        f.listenerValid = false
        assertThrows(LiveReceiverAdmissionRegistry.Rejection::class.java) { f.reserve(1) }
        assertEquals(0, f.producer.reserves)
        val owner = ReceiverFixture()
        val handle = owner.register()
        val reserved = owner.reserve(1)
        owner.ownerValid = false
        assertFalse(owner.registry.valid(reserved, reserved.attachDeadlineNs))
        owner.registry.revoke(handle)
        assertEquals(1, owner.producer.releases)
        assertTrue(owner.proofRetired)
        assertThrows(IllegalArgumentException::class.java) { owner.registry.registerAdmitted(owner.admitted()) }
    }

    @Test fun oldReleaseCannotReleaseASuccessorAndNoOwnerIdentityRecycling() {
        val f = ReceiverFixture()
        val owner = f.register()
        val first = f.reserve(1)
        f.registry.revoke(owner)
        val next = ReceiverFixture(registry = f.registry)
        next.register()
        val successor = next.reserve(1)
        f.registry.release(first)
        assertTrue(next.registry.valid(successor, successor.attachDeadlineNs))
        assertEquals(0, next.producer.releases)
        assertThrows(IllegalArgumentException::class.java) { f.registry.registerAdmitted(f.admitted()) }
    }

    @Test fun recorderLeaseCannotSilentlyRestartAtLaterAttachCommit() {
        val f = ReceiverFixture()
        f.register()
        val reservation = f.reserve(7)
        f.now = 1_000_000_000L
        f.producer.onCommit = { f.source.initialLeaseDeadlineNs = 61_000_000_000L }
        assertThrows(LiveReceiverAdmissionRegistry.Rejection::class.java) {
            f.registry.commitAttach(reservation, f.attach(7))
        }
        assertEquals(1, f.source.retired)
        assertEquals(1, f.producer.releases)
    }

    @Test fun provisionalCapacityIsSharedAcrossListenerWorkersAndReleaseIsExact() {
        val f = ReceiverFixture()
        val first = Any()
        val second = Any()
        assertTrue(f.registry.claimConnection(first))
        assertFalse(f.registry.claimConnection(second))
        f.registry.releaseConnection(second)
        assertFalse(f.registry.claimConnection(second))
        f.registry.releaseConnection(first)
        assertTrue(f.registry.claimConnection(second))
    }

    @Test fun oneActiveAndOneProvisionalAreGlobalAndOldCloseCannotReleaseReplacement() {
        val f = ReceiverFixture()
        f.register()
        val first = f.reserve(1)
        val pending = Any()
        val extra = Any()
        assertTrue(f.registry.claimConnection(pending))
        assertFalse(f.registry.claimConnection(extra))
        f.registry.releaseConnection(first.socket)
        assertTrue(f.registry.valid(first, first.attachDeadlineNs))
        f.registry.release(first)
        val replacement = f.reserve(2, socket = pending)
        assertTrue(f.registry.claimConnection(extra))
        f.registry.releaseConnection(first.socket)
        assertTrue(f.registry.valid(replacement, replacement.attachDeadlineNs))
    }

    @Test fun overflowingLeaseConsumesEpochWithoutPublishingAnActiveConnection() {
        val f = ReceiverFixture()
        f.now = Long.MAX_VALUE - 10_000_000_000L
        val owner = f.register()
        val first = assertThrows(LiveReceiverAdmissionRegistry.Rejection::class.java) { f.reserve(1) }
        assertEquals("PROTOCOL", first.code)
        val second = assertThrows(LiveReceiverAdmissionRegistry.Rejection::class.java) {
            f.reserve(2, socket = Any())
        }
        assertEquals("PROTOCOL", second.code)
        assertEquals(2L, owner.epoch)
        assertEquals(0, f.producer.reserves)
    }
}

/** Test-only proofs and source; no Android, clocks, threads, files or network handles are obtained. */
internal class ReceiverFixture(registry: LiveReceiverAdmissionRegistry? = null) {
    var now: Long? = 0L
    val registry = registry ?: LiveReceiverAdmissionRegistry { now }
    val owner = Any()
    val connectionOwner = Any()
    val castSocket = Any()
    val diagnosticSocket = Any()
    val listenerIdentity = Any()
    var listenerValid = true
    var ownerValid = true
    var proofRetired = false
    val token = "ab".repeat(32)
    val attachToken = "cd".repeat(32)
    val mask = LiveTrackApplicability("enabled", "disabled")
    var identity = LivePeerIdentity.issue("cs", "a".repeat(32), "cr")
    val listener = object : LiveReceiverAdmissionRegistry.ListenerProof {
        override fun snapshot(nowNs: Long): LiveReceiverAdmissionRegistry.ListenerSnapshot? =
            if (listenerValid) LiveReceiverAdmissionRegistry.ListenerSnapshot(listenerIdentity, 0xc0a80101L,
                43210, 1, 1, 1) else null
        override fun retire() { listenerValid = false }
    }
    val proof = object : LiveReceiverAdmissionRegistry.CastProof {
        override fun matches(
            castSocket: Any, connectionOwner: Any,
            listener: LiveReceiverAdmissionRegistry.ListenerProof, nowNs: Long
        ): Boolean = !proofRetired && listenerValid && castSocket === this@ReceiverFixture.castSocket &&
            connectionOwner === this@ReceiverFixture.connectionOwner && listener === this@ReceiverFixture.listener
        override fun retire() { proofRetired = true }
    }
    val source = FakeSource()
    val producer = FakeProducer()
    fun admitted() = LiveReceiverAdmissionRegistry.AdmittedOwner(owner, connectionOwner, castSocket,
        9, token, mask, { listOf(LiveReceiverAdmissionRegistry.Generation(1, 1)) },
        producer, listener, proof, identity) { ownerValid }
    fun register(): LiveReceiverAdmissionRegistry.OwnerHandle = registry.registerAdmitted(admitted())
    fun reserve(
        epoch: Long, token: String = this.token, socket: Any = diagnosticSocket,
        expected: LiveCastIdentity? = LiveCastIdentity(9, identity)
    ): LiveReceiverAdmissionRegistry.Reservation {
        val payload = JSONObject().put("role", "diagnostic-live").put("version", 1)
            .put("pairId", "p").put("captureEpoch", epoch.toString()).put("ownerToken", token)
            .put("attachToken", attachToken).put("leaseMs", 60000)
        expected?.let { payload.put("expected", it.json()) }
        val handshake = LiveSummaryWire.decodeHandshake(LiveSummaryWire.encodeHandshake(1, 9, payload), 9)
        return registry.reserve(handshake, socket, listener, checkNotNull(now))
    }
    fun attach(epoch: Long) = JSONObject().put("v", 1).put("type", "ATTACH").put("session", "9")
        .put("pairId", "p").put("captureEpoch", epoch.toString()).put("attachToken", attachToken).put("leaseMs", 60000)
        .put("expected", LiveCastIdentity(9, identity).json())
    fun control(type: String, epoch: Long = 7) = JSONObject().put("v", 1).put("type", type)
        .put("session", "9").put("pairId", "p").put("captureEpoch", epoch.toString()).put("captureId", "r")
    fun open(): LiveReceiverSession {
        register()
        val reservation = reserve(7)
        val session = registry.commitAttach(reservation, attach(7))
        session.prepareReady()
        val ready = checkNotNull(session.nextWrite())
        check(session.completeWrite(ready, true))
        return session
    }
    inner class FakeProducer : LiveReceiverAdmissionRegistry.Producer {
        var reserves = 0
        var commits = 0
        var releases = 0
        var externalBusy = false
        var resource: Any? = null
        var captureOwner: AtomicBoolean? = null
        var onReserve: (() -> Unit)? = null
        var onCommit: (() -> Unit)? = null
        private var initialDeadline = 60_000_000_000L
        override fun reserve(owner: LiveReceiverAdmissionRegistry.AdmittedOwner, captureOwner: AtomicBoolean): Any {
            if (externalBusy || resource != null) throw DiagnosticError("CAPTURE_ACTIVE")
            this.captureOwner = captureOwner
            reserves++
            initialDeadline = Math.addExact(checkNotNull(now), 60_000_000_000L)
            val value = Any()
            resource = value
            onReserve?.invoke()
            return value
        }
        override fun commit(
            reservation: Any, owner: LiveReceiverAdmissionRegistry.AdmittedOwner,
            captureOwner: AtomicBoolean, nowNs: Long
        ): LiveReceiverAdmissionRegistry.Source {
            check(resource === reservation)
            commits++
            source.attached = nowNs
            source.initialLeaseDeadlineNs = initialDeadline
            onCommit?.invoke()
            return source
        }
        override fun releaseExact(reservation: Any) {
            if (resource === reservation) { releases++; resource = null }
        }
    }
    inner class FakeSource : LiveReceiverAdmissionRegistry.Source {
        override val captureId = "r"
        override val clockId = "cr"
        var attached = 0L
        override val attachedNs: Long get() = attached
        override var initialLeaseDeadlineNs = 60_000_000_000L
        val records = ArrayList<ByteArray>()
        var retired = 0
        var requests = 0
        var finishes = 0
        var ready = true
        var pinned = true
        var stopDeadline: Long? = null
        var renewed: Long? = null
        var afterSnapshot: (() -> Unit)? = null
        var beforeStop: (() -> Unit)? = null
        override fun snapshot(afterSeq: Long, limit: Int): LiveReceiverAdmissionRegistry.Snapshot {
            val all = records.map { LiveSummaryWire.decodeObject(it) }
            val selected = records.filter { LiveSummaryWire.positive(LiveSummaryWire.decodeObject(it).opt("seq")) > afterSeq }
                .take(limit).map { it.copyOf() }
            val oldest = all.firstOrNull()?.getString("seq") ?: "0"
            val latest = all.lastOrNull()?.getString("seq") ?: "0"
            val loss = emptyLoss().put(1, latest).put(2, oldest).put(3, latest)
            afterSnapshot?.invoke()
            return LiveReceiverAdmissionRegistry.Snapshot(selected, loss, pinned && finishes > 0)
        }
        override fun renew(committedNs: Long) { renewed = committedNs }
        override fun requestStop(frozenNs: Long, deadlineNs: Long) {
            beforeStop?.invoke()
            requests++
            stopDeadline = deadlineNs
        }
        override fun stopReady(): Boolean = ready
        override fun finish(reason: String) {
            finishes++
            val sequence = records.lastOrNull()?.let {
                LiveSummaryWire.positive(LiveSummaryWire.decodeObject(it).opt("seq")) + 1
            } ?: 1L
            val terminal = JSONObject().put("captureId", "r").put("seq", sequence.toString())
                .put("monoNs", checkNotNull(now).toString()).put("kind", "diagnostic_stopped")
                .put("data", JSONObject().put("reason", reason).put("pendingProducers", JSONObject.NULL)
                    .put("tailTruncated", JSONObject.NULL)).put("role", "receiver").put("session", "9")
            records.add(LiveSummaryWire.encodeObject(terminal))
        }
        override fun retireExact() { retired++ }
    }
    companion object {
        fun emptyLoss(): JSONArray {
            val admission = JSONArray()
            repeat(5) { admission.put(JSONArray().put("0").put(JSONObject.NULL).put(JSONObject.NULL)) }
            val retention = JSONArray()
            repeat(3) { retention.put(JSONArray().put("0").put(JSONObject.NULL).put(JSONObject.NULL).put(false)) }
            return JSONArray().put("live1").put("0").put("0").put("0").put("0").put(admission).put(retention)
        }
    }
}
