package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.screencopy.receiver.protocol.StrictJson
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.security.SecureRandom

/**
 * Defers to the central unavailable feature gate; local opt-in/readiness cannot bypass it.
 * No listener is created.
 */
internal object LiveUdpFeatureGate {
    fun ready(localOptIn: Boolean, completeFeatureReady: Boolean): Boolean =
        LiveSummaryFeature.available && localOptIn && completeFeatureReady
}

internal object LiveUdpCodec {
    const val OFFER_PROTOCOL = "redraincast-live-offer"
    const val DISCOVERY_PROTOCOL = "redraincast-live-summary-discovery"
    const val MAX_BYTES = 256
    const val RECEIVE_BYTES = 257

    data class Request(val nonce: String, val clientPort: Int? = null, val serverPort: Int? = null)

    /** visible bytes include the 257th byte; no prefix decoding of a larger datagram. */
    data class Datagram(
        val bytes: ByteArray,
        val sourceAddress: Long,
        val sourcePort: Int,
        val receiving: LiveInterfaceAssignment,
        val reliableTruncationDetection: Boolean,
        val truncated: Boolean = false,
        val verifiedUnicastEndpoints: Boolean = false,
    ) {
        fun bounded(exactRequest: Boolean): Boolean = reliableTruncationDetection && !truncated &&
            if (exactRequest) bytes.size == MAX_BYTES else bytes.size in 1..MAX_BYTES
    }

    fun request(port: Int, nonce: String, clientPort: Int? = null, serverPort: Int? = null): ByteArray {
        require(liveNonce(nonce))
        val value = JSONObject().put("protocol", protocol(port)).put("version", 1).put("nonce", nonce)
        if (port == 27185) {
            require(clientPort != null && clientPort in 1..65535 && serverPort != null && serverPort in 1..65535)
            value.put("clientPort", clientPort).put("serverPort", serverPort)
        } else require(clientPort == null && serverPort == null)
        val encoded = value.toString().toByteArray(Charsets.UTF_8)
        require(encoded.size <= MAX_BYTES)
        return ByteArray(MAX_BYTES) { 0x20 }.also { encoded.copyInto(it) }
    }

    fun parseRequest(port: Int, datagram: Datagram): Request? {
        if (!datagram.bounded(true)) return null
        var last = datagram.bytes.lastIndex
        while (last >= 0 && datagram.bytes[last] == 0x20.toByte()) last--
        if (last < 0 || datagram.bytes[last] != '}'.code.toByte()) return null
        return try {
            val value = decode(datagram.bytes)
            val fields = if (port == 27185) setOf("protocol", "version", "nonce", "clientPort", "serverPort")
                else setOf("protocol", "version", "nonce")
            if (!keys(value, fields) || value.opt("protocol") != protocol(port) ||
                value.opt("version") != 1) return null
            val nonce = value.opt("nonce") as? String ?: return null
            if (!liveNonce(nonce)) return null
            if (port == 27185) Request(nonce, portValue(value, "clientPort") ?: return null,
                portValue(value, "serverPort") ?: return null) else Request(nonce)
        } catch (_: IllegalArgumentException) { null }
    }

    fun reply(port: Int, request: Request, diagnosticPort: Int): ByteArray {
        require(liveNonce(request.nonce) && diagnosticPort in 1..65535)
        val value = JSONObject().put("protocol", protocol(port)).put("version", 1).put("nonce", request.nonce)
        if (port == 27185) {
            require(request.clientPort != null && request.clientPort in 1..65535 &&
                request.serverPort != null && request.serverPort in 1..65535)
            value.put("clientPort", request.clientPort).put("serverPort", request.serverPort)
        } else {
            value.put("diagnostic", JSONObject().put("version", 2).put("port", diagnosticPort).put("access", "lan"))
        }
        value.put("liveSummary", JSONObject().put("version", 1))
        return value.toString().toByteArray(Charsets.UTF_8).also { require(it.size <= MAX_BYTES) }
    }

    /** Returns the separate live-only port for discovery; offer reply only proves the hint. */
    fun parseReply(port: Int, datagram: Datagram, request: Request): Int? {
        if (!datagram.bounded(false) || !liveNonce(request.nonce)) return null
        return try {
            val value = decode(datagram.bytes)
            val fields = if (port == 27185)
                setOf("protocol", "version", "nonce", "clientPort", "serverPort", "liveSummary")
            else setOf("protocol", "version", "nonce", "diagnostic", "liveSummary")
            if (!keys(value, fields) || value.opt("protocol") != protocol(port) ||
                value.opt("version") != 1 || value.opt("nonce") != request.nonce) return null
            val capability = value.opt("liveSummary") as? JSONObject ?: return null
            if (!keys(capability, setOf("version")) || capability.opt("version") != 1) return null
            if (port == 27185) {
                if (portValue(value, "clientPort") != request.clientPort ||
                    portValue(value, "serverPort") != request.serverPort) return null
                27185
            } else {
                val diagnostic = value.opt("diagnostic") as? JSONObject ?: return null
                if (!keys(diagnostic, setOf("version", "port", "access")) ||
                    diagnostic.opt("version") != 2 || diagnostic.opt("access") != "lan") return null
                portValue(diagnostic, "port")
            }
        } catch (_: IllegalArgumentException) { null }
    }

    fun offer(nonce: String, senderClockId: String): JSONObject {
        require(liveNonce(nonce))
        LiveSummaryWire.identifier(senderClockId)
        return JSONObject().put("version", 1).put("probeNonce", nonce).put("senderClockId", senderClockId)
    }

    /** Malformed/unknown live offers are ignored, not interpreted as capability. */
    fun offeredNonce(value: Any?): String? {
        val offer = value as? JSONObject ?: return null
        if (!keys(offer, setOf("version", "probeNonce", "senderClockId"))) return null
        if (offer.opt("version") != 1) return null
        try { LiveSummaryWire.identifier(offer.opt("senderClockId")) }
        catch (_: IllegalArgumentException) { return null }
        return (offer.opt("probeNonce") as? String)?.takeIf { liveNonce(it) }
    }

    private fun protocol(port: Int): String = when (port) {
        27185 -> OFFER_PROTOCOL
        27186 -> DISCOVERY_PROTOCOL
        else -> throw IllegalArgumentException("Invalid live port")
    }
    private fun decode(bytes: ByteArray): JSONObject {
        require(bytes.size <= MAX_BYTES)
        return StrictJson.decode(bytes, maxDepth = 10, trackSizes = false)
    }
    private fun keys(value: JSONObject, fields: Set<String>): Boolean = value.keys().asSequence().toSet() == fields
    private fun portValue(value: JSONObject, key: String): Int? = (value.opt(key) as? Int)?.takeIf { it in 1..65535 }
}

/**
 * The host supplies already-bound, exclusive, verified channels; this code never creates/binds one.
 * Nonblocking datagram operations do not wait or retry. Schedule readiness externally, once per
 * outstanding probe; an absolute deadline callback must close the exact UDP handle.
 */
internal class LiveNioUdpIo(
    private val binding: VerifiedUdpBinding,
) {
    internal val channel: DatagramChannel get() = binding.channel
    val assignment: LiveInterfaceAssignment get() = binding.network.assignment
    @Volatile private var cancelled = false
    private fun usable(): Boolean = !cancelled && binding.current(System.nanoTime())
    fun active(): Boolean = usable()

    fun matches(tuple: LiveTcpTuple): Boolean = usable() && assignment.address == tuple.localAddress &&
        assignment.networkGeneration == tuple.networkGeneration &&
        binding.peer == (tuple.remoteAddress to 27185)

    fun boundToPort(port: Int): Boolean = usable() &&
        binding.port == port

    fun send(bytes: ByteArray, address: Long, port: Int): Boolean {
        if (!LiveSummaryFeature.available || !usable() ||
            bytes.size !in 1..256 || !liveUnicastIpv4(address) || port !in 1..65535 ||
            !binding.network.unicast(address)) return false
        val raw = byteArrayOf((address ushr 24).toByte(), (address ushr 16).toByte(),
            (address ushr 8).toByte(), address.toByte())
        val target = InetSocketAddress(java.net.InetAddress.getByAddress(raw), port)
        if (!LiveSummaryFeature.available || !usable()) return false
        val sent = channel.send(ByteBuffer.wrap(bytes), target)
        return LiveSummaryFeature.available && usable() && sent == bytes.size
    }

    fun receive(): LiveUdpCodec.Datagram? {
        if (!LiveSummaryFeature.available || !usable()) return null
        val buffer = ByteBuffer.allocate(LiveUdpCodec.RECEIVE_BYTES)
        val source = channel.receive(buffer) as? InetSocketAddress ?: return null
        if (!LiveSummaryFeature.available || !usable()) return null
        val address = liveIpv4(source.address) ?: return null
        val bytes = ByteArray(buffer.position())
        buffer.flip()
        buffer.get(bytes)
        // A larger packet is truncated to 257, which is already oversized; it cannot look like 256.
        return LiveUdpCodec.Datagram(bytes, address, source.port, assignment, true,
            verifiedUnicastEndpoints = binding.network.unicast(address))
    }

    /** Cached cancellation only; the I/O worker performs descriptor cleanup outside host locks. */
    fun cancel() { cancelled = true }
    fun close() { channel.close() }
}

/** Only the actual wildcard owner can issue production reply handles with packet destination data. */
internal sealed class LiveUdpResponderIo private constructor() {
    abstract val assignment: LiveInterfaceAssignment
    abstract fun boundToPort(port: Int): Boolean
    abstract fun send(bytes: ByteArray, address: Long, port: Int): Boolean

    private class Issued(
        private val binding: LiveGlobalUdpBinding,
        private val packet: LiveGlobalUdpBinding.Packet,
    ) : LiveUdpResponderIo() {
        override val assignment get() = packet.network.assignment
        override fun boundToPort(port: Int) = binding.current() && binding.port == port &&
            packet.network.current(System.nanoTime())
        override fun send(bytes: ByteArray, address: Long, port: Int) =
            binding.reply(packet, bytes, address, port)
    }

    companion object {
        internal fun fromReceipt(binding: LiveGlobalUdpBinding, receipt: Any): LiveUdpResponderIo? =
            binding.takePacket(receipt)?.let { Issued(binding, it) }
    }
}

/** Dormant UDP orchestration. Host callbacks read metadata under fences, never perform I/O there. */
internal class LiveUdpTransport {
    class Probe internal constructor(
        internal val cast: LiveLogicalCastProbe,
        internal val attempt: LiveLogicalCastProbe.Attempt,
        internal val io: LiveNioUdpIo,
        internal val request: LiveUdpCodec.Request,
    )

    /**
     * Entry precedes nonce/channel work, so the allowance includes all work and cleanup. open()
     * must use the exact TCP local address/interface and actual peer, never discovery/hostnames.
     * No cast cancellation token or cast TCP socket is changed or closed by this component.
     */
    fun beginProbe(
        cast: LiveLogicalCastProbe, hostFence: Any,
        now: () -> Long?, current: () -> LiveSenderSnapshot,
        open: (LiveTcpTuple, Long) -> LiveNioUdpIo?,
    ): Probe? {
        val initial = synchronized(hostFence) { current() }
        if (!LiveUdpFeatureGate.ready(initial.policy.probeOptIn, initial.policy.completeFeatureReady)) return null
        val attempt = synchronized(hostFence) {
            val state = current()
            cast.enter(state, now())
        } ?: return null
        var io: LiveNioUdpIo? = null
        var handedOff = false
        try {
            val random = ByteArray(16)
            SecureRandom().nextBytes(random)
            val hex = "0123456789abcdef"
            val nonce = buildString(32) { for (byte in random) {
                val value = byte.toInt() and 0xff
                append(hex[value ushr 4]); append(hex[value and 15])
            } }
            if (!cast.setNonce(attempt, nonce)) return null
            val request = LiveUdpCodec.Request(nonce, attempt.tuple.localPort, attempt.tuple.remotePort)
            val bytes = LiveUdpCodec.request(27185, nonce, request.clientPort, request.serverPort)
            if (!probeCurrent(cast, attempt, hostFence, now, current)) return null
            val opened = open(attempt.tuple, attempt.deadlineNs) ?: return null
            io = opened
            if (!opened.matches(attempt.tuple) || !probeCurrent(cast, attempt, hostFence, now, current)) return null
            if (!opened.send(bytes, attempt.tuple.remoteAddress, 27185) ||
                !probeCurrent(cast, attempt, hostFence, now, current)) return null
            return Probe(cast, attempt, opened, request).also { handedOff = true; io = null }
        } catch (_: Exception) {
            return null
        } finally {
            io?.let { channel -> try { channel.close() } catch (_: Exception) { } }
            if (!handedOff) cast.discard(attempt)
        }
    }

    /** A single nonblocking readiness callback. Invalid reply means unknown, never unsupported. */
    fun finishProbe(probe: Probe, hostFence: Any, now: () -> Long?, current: () -> LiveSenderSnapshot): Boolean {
        var validReply = false
        var cleanClose = false
        try {
            if (probeCurrent(probe.cast, probe.attempt, hostFence, now, current)) {
                val datagram = probe.io.receive()
                validReply = datagram != null &&
                    datagram.verifiedUnicastEndpoints &&
                    datagram.sourceAddress == probe.attempt.tuple.remoteAddress && datagram.sourcePort == 27185 &&
                    datagram.receiving.address == probe.attempt.tuple.localAddress &&
                    datagram.receiving.networkGeneration == probe.attempt.tuple.networkGeneration &&
                    LiveUdpCodec.parseReply(27185, datagram, probe.request) != null
            }
        } catch (_: Exception) {
            validReply = false
        } finally {
            // Cleanup is charged before confirming, not a hidden extra allowance after success.
            try { probe.io.close(); cleanClose = true } catch (_: Exception) { }
        }
        val valid = validReply && cleanClose && synchronized(hostFence) {
            val state = current()
            probe.cast.confirm(probe.attempt, state, probe.request.nonce, now())
        }
        if (!valid) probe.cast.discard(probe.attempt)
        return valid
    }

    /** UDP-only cancellation; cast retirement/revocation additionally fences prepared HELLO plans. */
    fun cancelProbe(probe: Probe) {
        probe.cast.discard(probe.attempt)
        try { probe.io.close() } catch (_: Exception) { }
    }

    private fun probeCurrent(cast: LiveLogicalCastProbe, attempt: LiveLogicalCastProbe.Attempt, hostFence: Any,
                             now: () -> Long?, current: () -> LiveSenderSnapshot): Boolean =
        synchronized(hostFence) {
            val state = current()
            cast.current(attempt, state, now())
        }

    /**
     * Intake and reply-start use the same connection fence as completeHello(). Tokens are debited
     * before size/JSON checks or the bounded accepted-connection scan, including invalid input.
     * intakePermitted must check complete readiness, verified current listener/interface/exclusive
     * binding and current permission/network policy, including directed-broadcast exclusions.
     */
    fun respondOffer(
        datagram: LiveUdpCodec.Datagram, io: LiveUdpResponderIo, gate: LiveOfferNegotiation,
        now: () -> Long, intakePermitted: () -> Boolean,
        current: (LiveTcpTuple) -> LiveReceiverFence?,
    ): Boolean {
        if (!LiveSummaryFeature.available) return false
        if (!io.boundToPort(27185)) return false
        val regulator = LiveUdpRegulators.offer
        if (!gate.bindFailureLatch(regulator)) return false
        val admitted = synchronized(gate.fence) {
            intakePermitted() && datagram.receiving == io.assignment &&
                regulator.consume(datagram.receiving, now())
        }
        if (!admitted) return false
        if (!datagram.reliableTruncationDetection) { regulator.fail(); return false }
        if (!datagram.verifiedUnicastEndpoints || !liveUnicastIpv4(datagram.sourceAddress) ||
            datagram.sourcePort !in 1..65535) return false
        val request = LiveUdpCodec.parseRequest(27185, datagram) ?: return false
        val pending = gate.register(datagram.sourceAddress, datagram.receiving.address,
            request.clientPort!!, request.serverPort!!, request.nonce, now(), current) ?: return false
        val bytes = LiveUdpCodec.reply(27185, request, pending.state.diagnosticPort)
        val start = synchronized(gate.fence) {
            val state = current(pending.state.tuple)
            intakePermitted() && state != null && regulator.checkClock(now()) &&
                gate.replyStart(pending, now(), state)
        }
        if (!start) return false
        return try {
            val sent = io.send(bytes, datagram.sourceAddress, datagram.sourcePort)
            synchronized(gate.fence) {
                val state = current(pending.state.tuple)
                sent && intakePermitted() && state != null && gate.replyComplete(pending, now(), state) &&
                    regulator.checkClock(now())
            }
        } catch (_: Exception) { false }
    }

    data class DiscoveryState(
        val owner: Any, val listener: Any, val listenerGeneration: Long, val policyGeneration: Long,
        val assignment: LiveInterfaceAssignment, val diagnosticPort: Int,
        val consent: Boolean, val permitted: Boolean, val verifiedExclusiveBinding: Boolean,
        val completeFeatureReady: Boolean,
    ) {
        fun eligible(): Boolean = consent && permitted && verifiedExclusiveBinding && completeFeatureReady &&
            assignment.valid() && diagnosticPort in 1..65535
        fun same(other: DiscoveryState): Boolean = owner === other.owner && listener === other.listener &&
            listenerGeneration == other.listenerGeneration && policyGeneration == other.policyGeneration &&
            assignment == other.assignment && diagnosticPort == other.diagnosticPort && eligible() && other.eligible()
    }

    fun respondDiscovery(datagram: LiveUdpCodec.Datagram, io: LiveUdpResponderIo, hostFence: Any,
                         now: () -> Long, current: () -> DiscoveryState): Boolean {
        if (!LiveSummaryFeature.available) return false
        if (!io.boundToPort(27186)) return false
        val regulator = LiveUdpRegulators.discovery
        val snapshot = synchronized(hostFence) {
            current().takeIf { it.eligible() && it.assignment == datagram.receiving &&
                it.assignment == io.assignment && regulator.consume(it.assignment, now()) }
        } ?: return false
        if (!datagram.reliableTruncationDetection) { regulator.fail(); return false }
        if (!datagram.verifiedUnicastEndpoints || !liveUnicastIpv4(datagram.sourceAddress) ||
            datagram.sourcePort !in 1..65535) return false
        val request = LiveUdpCodec.parseRequest(27186, datagram) ?: return false
        val bytes = LiveUdpCodec.reply(27186, request, snapshot.diagnosticPort)
        if (!synchronized(hostFence) {
            snapshot.same(current()) && regulator.checkClock(now()) && !regulator.isFailed()
        }) return false
        return try {
            val sent = io.send(bytes, datagram.sourceAddress, datagram.sourcePort)
            synchronized(hostFence) {
                sent && snapshot.same(current()) && regulator.checkClock(now()) && !regulator.isFailed()
            }
        } catch (_: Exception) { false }
    }
}
