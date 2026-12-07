package org.screencopy.receiver.media

import java.util.concurrent.atomic.AtomicReference

enum class VideoStreamFormat { Sdr, Hdr10 }
enum class VideoTransfer { Bt709, Pq }
enum class VideoPresentationOutput { Sdr, Hdr, SdrToneMapped }

data class DecodedVideoStatistics(
    val streamFormat: VideoStreamFormat?,
    val transfer: VideoTransfer?,
    val codecProfile: String?,
    val bitDepth: Int?
)

data class VideoPresentationStatistics(val output: VideoPresentationOutput)

internal data class VideoPathStatistics(
    val video: DecodedVideoStatistics?,
    val presentation: VideoPresentationStatistics?
)

/** Attribute callbacks to the format of the submitted picture, not the newest decoder format. */
internal class VideoPathStatisticsCache(initial: DecodedVideoStatistics? = null) {
    private data class Pending(val ptsUs: Long, val path: VideoPathStatistics)
    private data class State(
        val epoch: Long,
        val closed: Boolean = false,
        val pending: List<Pending> = emptyList(),
        val rendered: List<Long> = emptyList(),
        val highestScheduledPtsUs: Long? = null,
        val presentedAtNs: Long = Long.MIN_VALUE,
        val latest: VideoPathStatistics = VideoPathStatistics(null, null)
    )
    private val state = AtomicReference(State(1, latest = VideoPathStatistics(initial, null)))

    private inline fun update(epoch: Long, change: (State) -> State) {
        while (true) {
            val old = state.get()
            if (old.closed || epoch < old.epoch) return
            val current = if (epoch == old.epoch) old else State(epoch)
            if (state.compareAndSet(old, change(current))) return
        }
    }

    fun decoded(path: VideoPathStatistics, epoch: Long = 1L) = update(epoch) {
        it.copy(latest = VideoPathStatistics(path.video, it.latest.presentation))
    }

    fun scheduled(ptsUs: Long, path: VideoPathStatistics, epoch: Long = 1L) = update(epoch) {
        val pending = it.pending.toMutableList()
        // Once a PTS falls behind the high-water mark, an evicted occurrence may
        // still callback. Conservatively report unavailable rather than guess.
        val ambiguous = it.highestScheduledPtsUs?.let { highest -> ptsUs <= highest } == true
        val entry = Pending(ptsUs, if (ambiguous) VideoPathStatistics(null, null) else path)
        val index = pending.indexOfFirst { item -> item.ptsUs == ptsUs }
        if (index >= 0) pending[index] = entry else pending.add(entry)
        if (pending.size > 64) pending.removeAt(0)
        it.copy(pending = pending, rendered = if (ambiguous) it.rendered - ptsUs else it.rendered,
            highestScheduledPtsUs = maxOf(it.highestScheduledPtsUs ?: ptsUs, ptsUs))
    }

    fun rendered(ptsUs: Long, atNs: Long, epoch: Long = 1L) = update(epoch) {
        val pending = it.pending.toMutableList()
        val index = pending.indexOfFirst { item -> item.ptsUs == ptsUs }
        val path = if (index >= 0) pending.removeAt(index).path else null
        if (atNs < it.presentedAtNs || ptsUs in it.rendered) {
            it.copy(pending = pending)
        } else {
            val rendered = it.rendered.toMutableList()
            rendered.add(ptsUs)
            if (rendered.size > 64) rendered.removeAt(0)
            it.copy(pending = pending, rendered = rendered, presentedAtNs = atNs,
                latest = VideoPathStatistics(it.latest.video, path?.presentation))
        }
    }

    fun snapshot() = state.get().latest
    fun snapshot(epoch: Long): VideoPathStatistics {
        val observed = state.get()
        return if (epoch != 0L && observed.epoch == epoch) observed.latest
            else VideoPathStatistics(null, null)
    }

    fun close() {
        while (true) {
            val old = state.get()
            if (old.closed || state.compareAndSet(old, State(old.epoch, closed = true))) return
        }
    }
}
