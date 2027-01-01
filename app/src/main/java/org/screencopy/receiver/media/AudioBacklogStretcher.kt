package org.screencopy.receiver.media

internal data class AudioPcmBatch(val samples: ShortArray, val spans: List<MappedPcm>)

/** Short waveform-aligned splices. Every window uses only source it accounts for in that window. */
internal class AudioBacklogStretcher(private val rate: Int, private val channels: Int) {
    private val hop = rate * 15 / 1000
    private val overlap = rate * 5 / 1000
    private val pcm = ShortArray(capacityFrames(rate) * channels)
    private data class Input(val span: MappedPcm, var used: Int, val end: Int)
    private val mapping = ArrayDeque<Input>()
    private var frames = 0
    private var fraction = 0
    val pendingUnits: Long get() = mapping.sumOf { input ->
        units(input.span, input.used, input.end).let { it.end - it.start }
    }

    companion object {
        private fun capacityFrames(rate: Int): Int {
            val hop = rate * 15 / 1000
            return hop + (hop + 9) / 10
        }

        fun retainedBytes(rate: Int, channels: Int) = capacityFrames(rate) * channels * 2
    }

    fun convert(batch: AudioPcmBatch, extraRate: Int): AudioPcmBatch {
        require(extraRate in 1..1000)
        val output = Builder(batch.samples.size / channels + frames)
        for (span in batch.spans) {
            require(span.originalStartUnits != null && span.region != null)
            var used = 0
            while (true) {
                val step = hop * extraRate + fraction
                val skip = step / 10_000
                val needed = hop + skip
                val count = minOf((needed - frames).coerceAtLeast(0), span.frames - used)
                if (count > 0) {
                    val offset = (span.offsetFrames + used) * channels
                    batch.samples.copyInto(pcm, frames * channels, offset, offset + count * channels)
                    mapping.add(Input(span, used, used + count))
                    frames += count
                    used += count
                }
                if (frames < needed) break
                fraction = step % 10_000
                if (skip == 0) output.copy(0, hop)
                else {
                    val splice = findSplice(skip)
                    output.copy(0, splice)
                    output.mix(splice, skip)
                    output.copy(splice + overlap + skip, hop - splice - overlap)
                }
                consume(needed)
                if (used == span.frames) break
            }
        }
        return output.batch()
    }

    fun drain(): AudioPcmBatch {
        val output = Builder(frames)
        output.copy(0, frames)
        consume(frames)
        return output.batch()
    }

    private fun findSplice(skip: Int): Int {
        val first = (hop - overlap) / 4
        val last = hop - overlap - first
        val stride = maxOf(1, rate / 8000)
        var best = first
        var lowest = Double.POSITIVE_INFINITY
        for (start in first..last step stride) {
            var error = 0L
            var energy = 1L
            for (frame in 0 until overlap step stride) {
                val offset = (start + frame) * channels
                for (ch in 0 until channels) {
                    val left = pcm[offset + ch].toLong()
                    val right = pcm[offset + skip * channels + ch].toLong()
                    val delta = left - right
                    error += delta * delta
                    energy += left * left + right * right
                }
            }
            val score = error.toDouble() / energy
            if (score < lowest) {
                lowest = score
                best = start
            }
        }
        return best
    }

    private fun consume(count: Int) {
        var remaining = count
        while (remaining > 0) {
            val input = mapping.first()
            val used = minOf(input.end - input.used, remaining)
            input.used += used
            remaining -= used
            if (input.used == input.end) mapping.removeFirst()
        }
        frames -= count
        if (frames > 0) pcm.copyInto(pcm, 0, count * channels, (count + frames) * channels)
    }

    private fun units(span: MappedPcm, start: Int, end: Int): OriginalPcmInterval {
        val origin = checkNotNull(span.originalStartUnits)
        return OriginalPcmInterval(origin + start * span.sourceUnits / span.frames,
            origin + end * span.sourceUnits / span.frames)
    }

    private fun slice(span: MappedPcm, start: Int, count: Int): MappedPcm {
        val interval = units(span, start, start + count)
        return MappedPcm(0, count, interval.start / rate, interval.end - interval.start,
            interval.start, span.region)
    }

    private inline fun visit(start: Int, count: Int, emit: (MappedPcm, Int, Int) -> Unit) {
        var offset = start
        var remaining = count
        for (input in mapping) {
            if (remaining == 0) break
            val available = input.end - input.used
            if (offset >= available) {
                offset -= available
                continue
            }
            val take = minOf(available - offset, remaining)
            emit(input.span, input.used + offset, take)
            remaining -= take
            offset = 0
        }
        check(remaining == 0)
    }

    private fun intervals(start: Int, count: Int) = buildList {
        visit(start, count) { span, offset, take ->
            add(AccountedPcmInterval(units(span, offset, offset + take), take))
        }
    }

    private inner class Builder(maxFrames: Int) {
        private val output = ShortArray(maxFrames * channels)
        private val spans = mutableListOf<MappedPcm>()
        private var frame = 0

        fun copy(start: Int, count: Int) {
            pcm.copyInto(output, frame * channels, start * channels, (start + count) * channels)
            visit(start, count) { span, offset, take ->
                spans.add(slice(span, offset, take).copy(offsetFrames = frame))
                frame += take
            }
        }

        fun mix(start: Int, skip: Int) {
            for (i in 0 until overlap) {
                val rightWeight = i + 1
                repeat(channels) { ch ->
                    val left = pcm[(start + i) * channels + ch].toInt()
                    val right = pcm[(start + skip + i) * channels + ch].toInt()
                    output[(frame + i) * channels + ch] =
                        ((left * (overlap - rightWeight) + right * rightWeight) / overlap).toShort()
                }
            }
            // Follow the forward waveform for PTS; its support and the consumed source window differ.
            var mixed = 0
            visit(start + skip, overlap) { span, offset, count ->
                val position = units(span, offset, offset + count)
                val left = intervals(start + mixed, minOf(count, overlap - 1 - mixed).coerceAtLeast(0))
                val from = mixed * (overlap + skip) / overlap
                val to = (mixed + count) * (overlap + skip) / overlap
                val accounted = intervals(start + from, to - from)
                spans.add(MappedPcm(frame + mixed, count, position.start / rate,
                    accounted.sumOf { it.interval.end - it.interval.start }, null, span.region,
                    StretchedSource(position, left, accounted, mixed == 0)))
                mixed += count
            }
            frame += overlap
        }

        fun batch() = AudioPcmBatch(
            if (frame * channels == output.size) output else output.copyOf(frame * channels), spans)
    }
}
