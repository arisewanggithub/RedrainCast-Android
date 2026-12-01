package dev.redrain.cast.diagnostics

import java.util.UUID

/**
 * Draft-13 process budgets, independent of listener/owner lifetime. Never replace a failed instance.
 * This singleton is not evidence of exclusive cross-process binding.
 */
internal object LiveUdpRegulators {
    private val processIdentity = UUID.randomUUID().toString()
    val offer = LiveUdpRegulator(27185, processIdentity, System.nanoTime())
    val discovery = LiveUdpRegulator(27186, processIdentity, System.nanoTime())

    fun retentionOrProcessIdentityUncertain(port: Int) {
        when (port) {
            27185 -> offer.fail()
            27186 -> discovery.fail()
        }
    }
}

internal data class LiveInterfaceAssignment(
    val identity: String,
    val index: Int,
    val address: Long,
    val networkGeneration: Long,
) {
    fun valid(): Boolean = identity.isNotEmpty() && index > 0 && liveUnicastIpv4(address)
}

internal fun liveUnicastIpv4(address: Long): Boolean {
    if (address !in 1L..0xffffffffL) return false
    val first = address ushr 24
    return first in 1L..223L && first != 127L && (address and 0xffL) != 0xffL
}

/** Integer nanosecond-token units; no source-address table or floating-point refill. */
internal class LiveUdpRegulator internal constructor(
    val port: Int,
    val processIdentity: String,
    startNs: Long,
) {
    init { require(port == 27185 || port == 27186); require(processIdentity.isNotEmpty()) }

    private class Bucket(var units: Long, var atNs: Long, val rate: Long, val capacity: Long)
    private class Slot(val assignment: LiveInterfaceAssignment, val bucket: Bucket)
    private val global = Bucket(32 * TOKEN, startNs, 16, 32 * TOKEN)
    private val slots = arrayOfNulls<Slot>(4)
    private var lastNs = startNs
    private var failed = false

    @Synchronized fun fail() { failed = true }
    @Synchronized fun isFailed(): Boolean = failed
    @Synchronized fun checkClock(nowNs: Long): Boolean = advance(nowNs)

    /**
     * Host supplies only verified permitted interface/address metadata.
     * Ambiguous identities/index/address ties are excluded; excess interfaces remain silent.
     * Calling with the same assignments (including policy/listener churn) never regrants tokens.
     */
    @Synchronized fun configure(permitted: List<LiveInterfaceAssignment>, nowNs: Long): Boolean {
        if (!advance(nowNs)) return false
        if (permitted.size > MAX_INTERFACE_CANDIDATES) {
            for (i in slots.indices) slots[i] = null
            return false
        }
        val lowest = permitted.filter { it.valid() }.groupBy { it.identity }.values.mapNotNull { addresses ->
            val first = addresses.first()
            if (addresses.any { it.index != first.index || it.networkGeneration != first.networkGeneration })
                null else addresses.minByOrNull { it.address }
        }
        val chosen = lowest.filter { candidate ->
            lowest.count { it.index == candidate.index } == 1
        }.sortedWith(compareBy<LiveInterfaceAssignment> { it.address }.thenBy { it.index }).take(4)
        for (i in slots.indices) if (slots[i]?.assignment !in chosen) slots[i] = null
        for (assignment in chosen) {
            if (slots.any { it?.assignment == assignment }) continue
            val free = slots.indexOfFirst { it == null }
            if (free < 0) return false
            slots[free] = Slot(assignment, Bucket(if (port == 27185) TOKEN else 0, nowNs, 4, 8 * TOKEN))
        }
        return true
    }

    /** Call under current policy/socket fence, before inspecting JSON or scanning connections. */
    @Synchronized fun consume(assignment: LiveInterfaceAssignment, nowNs: Long): Boolean {
        if (!advance(nowNs)) return false
        val slot = slots.firstOrNull { it?.assignment == assignment } ?: return false
        if (global.units < TOKEN || slot.bucket.units < TOKEN) return false
        global.units -= TOKEN
        slot.bucket.units -= TOKEN
        return true
    }

    private fun advance(nowNs: Long): Boolean {
        if (failed) return false
        try {
            if (nowNs < lastNs) throw ArithmeticException()
            Math.subtractExact(nowNs, lastNs)
            refill(global, nowNs)
            for (slot in slots) if (slot != null) refill(slot.bucket, nowNs)
            lastNs = nowNs
            return true
        } catch (_: ArithmeticException) {
            failed = true
            return false
        }
    }

    private fun refill(bucket: Bucket, nowNs: Long) {
        val elapsed = Math.subtractExact(nowNs, bucket.atNs)
        if (elapsed < 0) throw ArithmeticException()
        val missing = bucket.capacity - bucket.units
        // Saturate before multiplication: arbitrarily long representable inactivity is ordinary refill.
        val toFull = (missing + bucket.rate - 1) / bucket.rate
        bucket.units = if (elapsed >= toFull) bucket.capacity
            else Math.addExact(bucket.units, Math.multiplyExact(elapsed, bucket.rate))
        bucket.atNs = nowNs
    }

    companion object {
        private const val TOKEN = 1_000_000_000L
        private const val MAX_INTERFACE_CANDIDATES = 64
    }
}
