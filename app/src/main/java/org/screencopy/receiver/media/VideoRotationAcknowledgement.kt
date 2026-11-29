package org.screencopy.receiver.media

/** A single layout request; late UI acknowledgements cannot authorize a newer picture. */
internal class VideoRotationAcknowledgement {
    private class Request(val rotation: Int, val atNs: Long) {
        var applied = false
    }
    private var pending: Request? = null

    fun ready(rotation: Int, nowNs: Long, alive: () -> Boolean,
        prepare: (Int, () -> Boolean, () -> Unit) -> Unit): Boolean {
        val (request, first) = synchronized(this) {
            pending?.takeIf { it.rotation == rotation }?.let { it to false }
                ?: Request(rotation, nowNs).also { pending = it }.let { it to true }
        }
        if (first) prepare(rotation, { synchronized(this) { pending === request } && alive() }, {
            synchronized(this) { if (pending === request && alive()) request.applied = true }
        })
        return synchronized(this) {
            if (pending !== request || !alive()) false
            else if (request.applied) true
            else {
                if (nowNs - request.atNs >= 3_000_000_000L)
                    throw PlaybackException("Video rotation layout was not acknowledged within three seconds", "DECODER_FAILED")
                false
            }
        }
    }

    @Synchronized fun cancel() { pending = null }
}
