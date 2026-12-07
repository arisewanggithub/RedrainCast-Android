package org.screencopy.receiver.media

import java.util.concurrent.atomic.AtomicReference

data class ControlStatisticsSnapshot(val rttMs: Long?, val lastValidControlAgeMs: Long)

/** Observes the existing heartbeat only; peer PING never starts an RTT measurement. */
class ControlStatistics(validAtMs: Long) {
    private data class State(val pending: Pair<Int, Long>?, val rttMs: Long?, val validAtMs: Long)
    private val state = AtomicReference(State(null, null, validAtMs))

    fun sentPing(nonce: Int, nowMs: Long) {
        while (true) {
            val old = state.get()
            if (state.compareAndSet(old, old.copy(pending = nonce to nowMs))) return
        }
    }

    fun validControl(nowMs: Long) {
        while (true) {
            val old = state.get()
            if (state.compareAndSet(old, old.copy(validAtMs = nowMs))) return
        }
    }

    fun pong(nonce: Int, nowMs: Long) {
        while (true) {
            val old = state.get()
            val sent = old.pending ?: return
            if (sent.first != nonce || nowMs < sent.second) return
            if (state.compareAndSet(old, old.copy(pending = null, rttMs = nowMs - sent.second))) return
        }
    }

    fun snapshot(nowMs: Long): ControlStatisticsSnapshot {
        val observed = state.get()
        return ControlStatisticsSnapshot(observed.rttMs, (nowMs - observed.validAtMs).coerceAtLeast(0))
    }
}
