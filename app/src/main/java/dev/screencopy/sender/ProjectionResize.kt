package dev.screencopy.sender

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Encoder-owned requests/commits; native work acknowledges atomically, never via a wait. */
internal class ProjectionResize(
    initial: CaptureDisplay,
    private val current: () -> Boolean,
    private val post: (() -> Unit) -> Boolean,
    private val resizeBuffer: (CaptureDisplay) -> Unit,
    private val resizeDisplay: (CaptureDisplay) -> Unit,
    private val applied: (CaptureDisplay) -> Unit,
    private val failed: (Exception) -> Unit,
    private val clockNanos: () -> Long = System::nanoTime,
    private val timeoutNanos: Long = TimeUnit.SECONDS.toNanos(10),
    private val postDisplay: (() -> Unit) -> Boolean
) : Closeable {
    private data class Request(val generation: Long, val source: CaptureDisplay)
    private sealed interface Step
    private class Waiting(val request: Request) : Step
    private class Applying(val request: Request) : Step
    private class Ready(val request: Request, val error: Exception?) : Step
    private class DisplayWaiting(val request: Request) : Step
    private class DisplayApplying(val request: Request) : Step
    private class DisplayReady(val request: Request, val error: Exception?) : Step
    private object Retired : Step
    private class Flight(request: Request, val began: Long) {
        val step = AtomicReference<Step>(Waiting(request))
    }

    private val closed = AtomicBoolean()
    private val flight = AtomicReference<Flight?>()
    private var generation = 0L
    private var desired = initial
    private var committed = initial

    init { require(timeoutNanos > 0) }

    val pending: Boolean get() = flight.get() != null
    val nativeInFlight: Boolean get() = flight.get()?.step?.get() is DisplayApplying

    fun offer(source: CaptureDisplay) {
        if (!valid()) return
        desired = source
        val active = flight.get()
        if (active == null) {
            start()
            return
        }
        while (true) {
            val before = active.step.get() as? Waiting ?: return
            if (before.request.source == source || !owns(active)) return
            if (active.step.compareAndSet(before, Waiting(request(source)))) return
        }
    }

    private fun request(source: CaptureDisplay): Request {
        check(generation != Long.MAX_VALUE) { "Capture resize generation exhausted" }
        return Request(++generation, source)
    }

    private fun valid() = !closed.get() && current()
    private fun owns(value: Flight) = valid() && flight.get() === value
    private fun expired(value: Flight) = clockNanos() - value.began >= timeoutNanos

    private fun start() {
        if (!valid() || desired == committed) return
        val next = Flight(request(desired), clockNanos())
        if (!flight.compareAndSet(null, next)) return
        try {
            if (!post { execute(next) }) fail(IOException("CAPTURE_FAILED: GPU resize could not be scheduled"))
        } catch (error: Exception) { fail(error) }
    }

    private fun execute(value: Flight) {
        var applying: Applying
        while (true) {
            if (!owns(value) || expired(value)) return
            val before = value.step.get() as? Waiting ?: return
            applying = Applying(before.request)
            if (value.step.compareAndSet(before, applying)) break
        }
        val error = try {
            if (!owns(value) || expired(value)) return
            resizeBuffer(applying.request.source)
            null
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            error
        }
        value.step.compareAndSet(applying, Ready(applying.request, error))
    }

    /** Called by the existing capture drain loop, including when no new metadata arrives. */
    fun drain(advance: Boolean = true) {
        if (!valid()) { close(); return }
        val active = flight.get() ?: return
        if (expired(active)) {
            fail(IOException("TIMEOUT: capture surface resize did not complete"))
            return
        }
        when (val step = active.step.get()) {
            is Ready -> {
                step.error?.let { fail(it); return }
                val waiting = DisplayWaiting(step.request)
                if (!active.step.compareAndSet(step, waiting)) return
                try {
                    if (!postDisplay { executeDisplay(active, waiting) })
                        fail(IOException("CAPTURE_FAILED: native display resize could not be scheduled"))
                } catch (error: Exception) { fail(error) }
            }
            is DisplayReady -> {
                step.error?.let { fail(it); return }
                if (!active.step.compareAndSet(step, Retired) || !owns(active)) return
                try {
                    committed = step.request.source
                    applied(committed)
                    if (flight.compareAndSet(active, null) && advance) start()
                } catch (error: Exception) { fail(error) }
            }
            else -> Unit
        }
    }

    private fun executeDisplay(value: Flight, waiting: DisplayWaiting) {
        val applying = DisplayApplying(waiting.request)
        // Retirement and admission share this CAS: cleanup cannot miss admitted native work.
        if (!value.step.compareAndSet(waiting, applying)) return
        val error = try {
            if (owns(value) && !expired(value)) resizeDisplay(applying.request.source)
            null
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            error
        }
        value.step.set(DisplayReady(applying.request, error))
    }

    private fun fail(error: Exception) {
        if (closed.compareAndSet(false, true)) {
            retire()
            if (current()) failed(error)
        }
    }

    override fun close() {
        closed.set(true)
        retire()
    }

    private fun retire() {
        val value = flight.get() ?: return
        while (true) {
            val before = value.step.get()
            // Admitted work retains its resource fence until the native call really returns.
            if (before is DisplayApplying || before === Retired) return
            if (value.step.compareAndSet(before, Retired)) return
        }
    }
}
