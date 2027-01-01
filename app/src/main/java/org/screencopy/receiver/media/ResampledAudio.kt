package org.screencopy.receiver.media

private fun maxSourcePcmFrames(rate: Int) = rate * 120 / 1000 + 256

// Same bounded source window, SWR estimate allowance and 2% expansion as JNI.
internal fun maxConvertedPcmFrames(rate: Int) = ((maxSourcePcmFrames(rate) + 21) * 50 + 48) / 49

/** sourceUnits are millionths of an original source sample, independent of output sample count. */
internal data class MappedPcm(val offsetFrames: Int, val frames: Int, val ptsUs: Long, val sourceUnits: Long,
    val originalStartUnits: Long?, val region: Long? = 0L,
    val stretched: StretchedSource? = null)

internal data class OriginalPcmInterval(val start: Long, val end: Long)

internal data class AccountedPcmInterval(val interval: OriginalPcmInterval, val frames: Int)

internal data class StretchedSource(
    val position: OriginalPcmInterval,
    val leftSupport: List<AccountedPcmInterval>,
    val accounted: List<AccountedPcmInterval>,
    val startsSplice: Boolean
) {
    val audibleSupport: List<OriginalPcmInterval> get() = leftSupport.map { it.interval } + position

    fun forwardThrough(frames: Int, outputFrames: Int) =
        position.start + frames * (position.end - position.start) / outputFrames

    // The oldest contributor bounds video pacing; the final blend frame uses only the right branch.
    fun schedulingThrough(frames: Int, outputFrames: Int): Long {
        var remaining = frames
        for ((interval, count) in leftSupport) {
            if (remaining <= count) return interval.start + remaining * (interval.end - interval.start) / count
            remaining -= count
        }
        return forwardThrough(frames, outputFrames)
    }

    fun accountedThrough(used: Int, outputFrames: Int): Long {
        var remaining = used.toLong() * accounted.sumOf { it.frames }
        var units = 0L
        for ((interval, frames) in accounted) {
            val full = outputFrames.toLong() * frames
            val take = minOf(full, remaining)
            units += take * (interval.end - interval.start) / full
            remaining -= take
            if (remaining == 0L) break
        }

        return units
    }
}

internal data class StretchedWrite(val source: StretchedSource, val offset: Int, val outputFrames: Int) {
    fun schedulingThrough(frames: Int) = source.schedulingThrough(offset + frames, outputFrames)
    fun continuityStart() = if (offset == 0 && source.startsSplice) schedulingThrough(0)
        else source.forwardThrough(offset, outputFrames)
    fun continuityEnd(frames: Int) = source.forwardThrough(offset + frames, outputFrames)
}

/** Carries original source anchors through filter lookahead and changing output sample counts. */
internal class ResampledAudioTimeline(private val rate: Int) {
    private data class Input(val frames: Int, val ptsUs: Long, val originalStartUnits: Long,
        val region: Long, var used: Int = 0)
    private val pending = ArrayDeque<Input>()
    private var accepted = 0L
    private var mapped = 0L
    val acceptedFrames: Long get() = accepted
    val mappedFrames: Long get() = mapped
    @Volatile var retainedFrames = 0
        private set

    fun offer(frames: Int, ptsUs: Long, originalStartUnits: Long = Math.multiplyExact(ptsUs, rate.toLong()),
        region: Long = 0) {
        require(frames > 0 && ptsUs >= 0)
        if (pending.size >= 256) throw PlaybackException("Resampler source history exceeded its bound", "CONGESTION")
        pending.add(Input(frames, ptsUs, originalStartUnits, region))
        accepted = Math.addExact(accepted, frames.toLong())
        retainedFrames = Math.toIntExact(accepted - mapped)
    }

    fun output(frames: Int, delayFrames: Int): List<MappedPcm> {
        require(frames >= 0 && delayFrames >= 0)
        if (delayFrames > rate * 120 / 1000)
            throw PlaybackException("Resampler filter delay exceeded 120 ms", "CONGESTION")
        if (frames == 0) return emptyList()
        val released = accepted - delayFrames - mapped
        if (released <= 0 || released > maxSourcePcmFrames(rate))
            throw PlaybackException("Resampler returned invalid source/output accounting")
        val result = mutableListOf<MappedPcm>()
        var consumed = 0L
        var output = 0
        var carryUnits = 0L
        var carryPts: Long? = null
        var carryStartUnits: Long? = null
        var carryInputs = 0
        var carryRegion: Long? = null
        while (consumed < released) {
            val input = pending.firstOrNull() ?: throw PlaybackException("Resampler exhausted source timestamp history")
            val take = minOf(released - consumed, (input.frames - input.used).toLong()).toInt()
            val first = input.used
            input.used += take
            consumed += take
            val end = (consumed * frames / released).toInt()
            val pts = Math.addExact(input.ptsUs, first * 1_000_000L / rate)
            carryUnits += take * 1_000_000L
            if (carryPts == null) {
                carryPts = pts
                carryStartUnits = Math.addExact(input.originalStartUnits, first * 1_000_000L)
                carryRegion = input.region
            }
            if (carryRegion != input.region) carryRegion = null
            carryInputs++
            if (end > output) {
                result.add(MappedPcm(output, end - output, checkNotNull(carryPts), carryUnits,
                    carryStartUnits.takeIf { carryInputs == 1 }, carryRegion))
                carryUnits = 0
                carryPts = null
                carryInputs = 0
            }
            output = end
            if (input.used == input.frames) pending.removeFirst()
        }
        mapped += released
        retainedFrames = Math.toIntExact(accepted - mapped)
        check(output == frames)
        check(carryUnits == 0L)
        return result
    }
}
