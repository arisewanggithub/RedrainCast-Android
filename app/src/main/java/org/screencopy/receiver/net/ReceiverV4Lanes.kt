package org.screencopy.receiver.net

import org.json.JSONArray
import org.json.JSONObject
import org.screencopy.receiver.protocol.LaneV4
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.ProtocolException
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.Wire
import org.screencopy.receiver.protocol.integer
import org.screencopy.receiver.protocol.protocolRequire
import org.screencopy.receiver.protocol.string

/**
 * Isolated v4 ownership foundation, not advertised by ReceiverServer.
 * Caller owns sockets/workers: fence first, then cancel/retire outside these short track locks.
 * Factories, output, clock observation, diagnostics and wire writes must never run in a lane lock.
 */
internal class ReceiverV4Lanes(
    private val session: Long,
    private val token: String,
    enabledTracks: Set<Int>,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    class Lease internal constructor(val identity: LaneV4)
    data class Retirement(val lease: Lease, val sourceGeneration: Long, val worker: Any?)
    data class Claim(val lease: Lease, val replaced: Retirement?)
    enum class Proof { KEY, COMPLETE }
    data class ProofReceipt(val session: Long, val track: Int, val incarnation: Int,
                            val sourceGeneration: Long, val proof: Proof, val ptsUs: Long) {
        fun message(): Message = Message.json(Type.STATUS, JSONObject()
            .put("state", if (proof == Proof.KEY) "stream-recovery-key" else "stream-recovery-complete")
            .put("track", track).put("generation", sourceGeneration).put("incarnation", incarnation)
            .put(if (track == 1) "keyPtsUs" else "audioPtsUs", ptsUs.toString()), session)
    }
    private enum class Phase { ACK, CONFIG, CONSTRUCT, INSTALLED, READY, ACTIVE }
    private data class State(
        val lease: Lease, val phase: Phase, val deadline: Long,
        val configuration: Message? = null, val worker: Any? = null,
        val keyPts: Long? = null, val protectedPts: Long? = null,
        val presentedPts: Long? = null, val completed: Boolean = false
    )
    private class Slot(val enabled: Boolean) {
        val lock = Any()
        @Volatile var current: State? = null
        @Volatile var disabled = false
        @Volatile var lastIncarnation = 0
        @Volatile var lastSourceGeneration = 0L
        var sourceConfiguration: String? = null
    }
    private val slots = Array(2) { Slot(it + 1 in enabledTracks) }
    @Volatile private var stopped = false

    init {
        require(enabledTracks.isNotEmpty() && enabledTracks.all { it in 1..2 })
        LaneV4(session, 1, token, 1)
    }

    fun claim(hello: Message): Claim {
        val json = hello.json()
        val track = when (json.string("channel", 16)) {
            "video" -> 1
            "audio" -> 2
            else -> throw ProtocolException("PROTOCOL", "Invalid media channel")
        }
        val identity = LaneV4(session, track, token, json.integer("incarnation"))
        identity.requireHello(hello)
        val slot = slot(track)
        protocolRequire(slot.enabled, "Media track is not enabled")
        val lease = Lease(identity)
        val deadline = deadline(clock(), 2000)
        return synchronized(slot.lock) {
            protocolRequire(!stopped && !slot.disabled, "Media track has stopped")
            protocolRequire(identity.incarnation > slot.lastIncarnation, "Media incarnation must advance")
            val replaced = slot.current?.retirement()
            slot.lastIncarnation = identity.incarnation
            slot.current = State(lease, Phase.ACK, deadline)
            Claim(lease, replaced)
        }
    }

    fun acknowledgement(lease: Lease): Message? {
        val identity = lease.identity
        val message = Message.json(Type.HELLO, JSONObject()
            .put("channel", if (identity.track == 1) "video" else "audio")
            .put("incarnation", identity.incarnation), session)
        return message.takeIf { state(lease)?.phase == Phase.ACK }
    }

    /** Commit only after the socket owner has actually written the acknowledgement. */
    fun acknowledged(lease: Lease): Boolean {
        val deadline = deadline(clock(), 10_000)
        val slot = slot(lease.identity.track)
        return synchronized(slot.lock) {
            val current = state(lease) ?: return false
            if (current.phase != Phase.ACK) return false
            slot.current = current.copy(phase = Phase.CONFIG, deadline = deadline)
            true
        }
    }

    fun configure(lease: Lease, message: Message): Boolean {
        val configuration = message.copy(payload = message.payload.copyOf())
        lease.identity.requireConfig(configuration)
        val source = configuration.json().also { it.remove("incarnation"); it.remove("recoveryPtsUs") }
        val canonical = canonical(source)
        val deadline = deadline(clock(), 10_000)
        val slot = slot(lease.identity.track)
        return synchronized(slot.lock) {
            val current = state(lease) ?: return false
            protocolRequire(current.phase == Phase.CONFIG, "One configuration is required per incarnation")
            protocolRequire(message.generation >= slot.lastSourceGeneration, "Source generation regressed")
            protocolRequire(message.generation != slot.lastSourceGeneration ||
                canonical == slot.sourceConfiguration, "Source configuration changed without a new generation")
            slot.lastSourceGeneration = message.generation
            slot.sourceConfiguration = canonical
            slot.current = current.copy(phase = Phase.CONSTRUCT, deadline = deadline, configuration = configuration)
            true
        }
    }

    /** Construct outside the registry, then install only the exact still-current attempt. */
    fun install(lease: Lease, sourceGeneration: Long, worker: Any): Boolean {
        val slot = slot(lease.identity.track)
        return synchronized(slot.lock) {
            val current = state(lease, sourceGeneration) ?: return false
            if (current.phase != Phase.CONSTRUCT) return false
            slot.current = current.copy(phase = Phase.INSTALLED, worker = worker)
            true
        }
    }

    fun ready(lease: Lease, sourceGeneration: Long, worker: Any): Message? {
        val message = Message.json(Type.STREAM_READY, JSONObject()
            .put("ok", true).put("incarnation", lease.identity.incarnation),
            session, lease.identity.track, sourceGeneration)
        lease.identity.requireReady(message, sourceGeneration)
        val deadline = deadline(clock(), 10_000)
        val slot = slot(lease.identity.track)
        return synchronized(slot.lock) {
            val current = state(lease, sourceGeneration, worker) ?: return null
            if (current.phase != Phase.INSTALLED) return null
            slot.current = current.copy(phase = Phase.READY, deadline = deadline)
            message
        }
    }

    fun current(lease: Lease, sourceGeneration: Long, worker: Any? = null): Boolean =
        state(lease, sourceGeneration, worker) != null

    fun current(lease: Lease): Boolean = state(lease) != null

    /** Serialize only short in-memory owner-state updates with lane replacement. */
    fun <T : Any> withCurrent(lease: Lease, sourceGeneration: Long,
                              worker: Any? = null, update: () -> T): T? {
        val slot = slot(lease.identity.track)
        return synchronized(slot.lock) {
            if (state(lease, sourceGeneration, worker) == null) null else update()
        }
    }

    fun configuration(lease: Lease): Message? = state(lease)?.configuration?.let {
        it.copy(payload = it.payload.copyOf())
    }

    fun accepts(lease: Lease, message: Message, worker: Any): Boolean {
        Wire.validateMessage(message)
        protocolRequire(message.type == if (lease.identity.track == 1) Type.VIDEO_FRAME else Type.AUDIO_PACKET,
            "Media message is on the wrong lane")
        protocolRequire(message.session == session && message.track == lease.identity.track,
            "Media message identity mismatch")
        val current = state(lease, message.generation, worker) ?: return false
        return current.phase == Phase.READY || current.phase == Phase.ACTIVE
    }

    /** Call only after real decoding and successful protection of the usable recovery picture. */
    fun decodedRecoveryKey(lease: Lease, sourceGeneration: Long, worker: Any,
                           keyPtsUs: Long, decodedPtsUs: Long, protected: Boolean): List<ProofReceipt> {
        require(lease.identity.track == 1 && keyPtsUs >= 0 && decodedPtsUs >= keyPtsUs)
        if (!protected) return emptyList()
        return proof(lease, sourceGeneration, worker) { current ->
            if (current.keyPts != null) current to emptyList() else {
                val complete = current.presentedPts?.let { it >= decodedPtsUs } == true
                current.copy(phase = if (complete) Phase.ACTIVE else Phase.READY,
                    keyPts = keyPtsUs, protectedPts = decodedPtsUs,
                    completed = complete) to listOfNotNull(receipt(lease, sourceGeneration, Proof.KEY, keyPtsUs),
                    if (complete) receipt(lease, sourceGeneration, Proof.COMPLETE, keyPtsUs) else null)
            }
        }
    }

    /** Real presentation is not a substitute for the protected decoded-key proof. */
    fun presented(lease: Lease, sourceGeneration: Long, worker: Any, ptsUs: Long): List<ProofReceipt> {
        require(lease.identity.track == 1 && ptsUs >= 0)
        return proof(lease, sourceGeneration, worker) { current ->
            val complete = !current.completed && current.protectedPts?.let { ptsUs >= it } == true
            current.copy(phase = if (complete) Phase.ACTIVE else current.phase,
                presentedPts = maxOf(current.presentedPts ?: -1, ptsUs),
                completed = current.completed || complete) to
                if (complete) listOf(receipt(lease, sourceGeneration, Proof.COMPLETE, checkNotNull(current.keyPts)))
                else emptyList()
        }
    }

    /** Actual audible PCM submission, after codec preroll/cutoff trim, including the initial lane. */
    fun audiblySubmitted(lease: Lease, sourceGeneration: Long, worker: Any, ptsUs: Long): List<ProofReceipt> {
        require(lease.identity.track == 2 && ptsUs >= 0)
        return proof(lease, sourceGeneration, worker) { current ->
            if (current.completed) current to emptyList()
            else current.copy(phase = Phase.ACTIVE, completed = true) to
                listOf(receipt(lease, sourceGeneration, Proof.COMPLETE, ptsUs))
        }
    }

    fun retire(lease: Lease): Retirement? = remove(lease, disable = false)
    fun disable(lease: Lease): Retirement? = remove(lease, disable = true)
    fun exhausted(track: Int): Boolean = slot(track).lastIncarnation == Int.MAX_VALUE
    fun sourceGeneration(track: Int): Long = slot(track).lastSourceGeneration

    fun expire(now: Long): List<Retirement> = slots.mapNotNull { slot ->
        synchronized(slot.lock) {
            val current = slot.current ?: return@mapNotNull null
            if (current.phase == Phase.ACTIVE || now < current.deadline) null
            else current.retirement().also { slot.current = null }
        }
    }

    fun stop(): List<Retirement> {
        stopped = true
        return slots.mapNotNull { slot ->
            synchronized(slot.lock) { slot.current?.retirement().also { slot.current = null } }
        }
    }

    private fun remove(lease: Lease, disable: Boolean): Retirement? {
        val slot = slot(lease.identity.track)
        return synchronized(slot.lock) {
            val current = state(lease) ?: return null
            if (disable) slot.disabled = true
            slot.current = null
            current.retirement()
        }
    }

    private fun proof(lease: Lease, generation: Long, worker: Any,
                      update: (State) -> Pair<State, List<ProofReceipt>>): List<ProofReceipt> {
        val slot = slot(lease.identity.track)
        return synchronized(slot.lock) {
            val current = state(lease, generation, worker) ?: return emptyList()
            if (current.phase != Phase.READY && current.phase != Phase.ACTIVE) return emptyList()
            val (next, receipts) = update(current)
            slot.current = next
            receipts
        }
    }

    private fun state(lease: Lease, generation: Long? = null, worker: Any? = null): State? {
        if (stopped) return null
        val slot = slot(lease.identity.track)
        val current = slot.current ?: return null
        return current.takeIf { it.lease === lease && !slot.disabled && !stopped &&
            (generation == null || it.configuration?.generation == generation) &&
            (worker == null || it.worker === worker) }
    }

    private fun receipt(lease: Lease, generation: Long, proof: Proof, pts: Long) =
        ProofReceipt(session, lease.identity.track, lease.identity.incarnation, generation, proof, pts)
    private fun State.retirement() = Retirement(lease, configuration?.generation ?: 0, worker)
    private fun slot(track: Int): Slot { require(track in 1..2); return slots[track - 1] }
    private fun deadline(now: Long, delay: Long) = if (now > Long.MAX_VALUE - delay) Long.MAX_VALUE else now + delay
    private fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") {
            JSONObject.quote(it) + ":" + canonical(value.get(it))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        null, JSONObject.NULL -> "null"
        else -> value.toString()
    }
}
