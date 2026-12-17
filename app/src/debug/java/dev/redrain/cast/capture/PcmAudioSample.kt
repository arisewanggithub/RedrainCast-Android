package dev.redrain.cast.capture

import org.json.JSONObject
import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.AudioFormat
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal interface AudioSampleSink {
    fun start(format: AudioFormat)
    fun write(bytes: ByteArray, offset: Int, length: Int)
    fun silence(frames: Int)
    fun finish()
    fun discard()
}

/** Only ingress is concurrent: immutable packet references go into fixed, bounded queues. */
internal class PcmAudioSample(
    private val durationUs: Long, private val armedNs: Long, private val format: AudioFormat,
    private val sink: AudioSampleSink, private val queuePackets: Int = 64,
    private val queueBytes: Long = 1024 * 1024, private val packetLimit: Int = 9000,
    private val byteLimit: Long = 8 * 1024 * 1024
) {
    companion object {
        const val PACKET_WAIT_NS = 15_000_000_000L
        const val RECORDING_GRACE_NS = 5_000_000_000L
        const val MAX_PACKET_BYTES = 64 * 1024
    }

    private val queue = ConcurrentLinkedQueue<AccessUnit>()
    private val retainedBytes = AtomicLong()
    private val retainedPackets = AtomicInteger()
    private val totalBytes = AtomicLong()
    private val totalPackets = AtomicInteger()
    private val failure = AtomicReference<String?>()
    @Volatile var done = false
        private set
    var result: String? = null
        private set
    @Volatile private var firstPts = -1L
    private var firstNs = 0L
    private var lastPts = -1L
    private var lastFrames = 0
    private var packets = 0L
    private var silenceFrames = 0L
    private var written = 0L

    init { require(durationUs in 1_000_000..30_000_000) }

    fun fail(code: String) { failure.compareAndSet(null, code) }

    fun offer(packet: AccessUnit, receivedNs: Long) {
        if (done || failure.get() != null) return
        if (firstPts < 0 && receivedNs - armedNs >= PACKET_WAIT_NS) { fail("PACKET_TIMEOUT"); return }
        if (receivedNs - armedNs >= durationUs * 1000 + PACKET_WAIT_NS + RECORDING_GRACE_NS) {
            fail("STREAM_TIMEOUT"); return
        }
        if (totalPackets.incrementAndGet() > packetLimit) { fail("PACKET_COUNT_LIMIT"); return }
        val size = packet.bytes.size
        if (size == 0 || size > MAX_PACKET_BYTES) { fail("PACKET_LIMIT"); return }
        if (totalBytes.addAndGet(size.toLong()) > byteLimit) { fail("BYTE_LIMIT"); return }
        if (retainedPackets.incrementAndGet() > queuePackets) {
            retainedPackets.decrementAndGet(); fail("QUEUE_OVERFLOW"); return
        }
        if (retainedBytes.addAndGet(size.toLong()) > queueBytes) {
            retainedBytes.addAndGet(-size.toLong()); retainedPackets.decrementAndGet()
            fail("QUEUE_OVERFLOW"); return
        }
        queue.offer(packet)
        if (done || failure.get() != null) queue.remove(packet)
    }

    fun pump(nowNs: Long) {
        if (done) return
        try {
            failure.get()?.let { throw CaptureFailure(it) }
            if (firstPts < 0 && nowNs - armedNs >= PACKET_WAIT_NS) throw CaptureFailure("PACKET_TIMEOUT")
            repeat(queuePackets) {
                failure.get()?.let { throw CaptureFailure(it) }
                val packet = queue.poll() ?: return@repeat
                retainedBytes.addAndGet(-packet.bytes.size.toLong())
                retainedPackets.decrementAndGet()
                if (packet.ptsUs < 0) throw CaptureFailure("INVALID_PTS")
                val frameBytes = format.channels * 2
                if (packet.bytes.size % frameBytes != 0) throw CaptureFailure("UNALIGNED_PCM")
                if (firstPts < 0) {
                    firstPts = packet.ptsUs
                    firstNs = nowNs
                    sink.start(format)
                }
                val relativePts = packet.ptsUs - firstPts
                // Adjacent quantization can differ by one microsecond at fractional frame boundaries.
                if (lastPts >= 0 && (packet.ptsUs < lastPts ||
                    packet.ptsUs - lastPts < lastFrames * 1_000_000L / format.sampleRate &&
                    (!quantizedFramePts(written - lastFrames, lastPts - firstPts) ||
                        !quantizedFramePts(written, relativePts))))
                    throw CaptureFailure("UNSUPPORTED_PTS")
                if (relativePts >= durationUs) {
                    silence(durationUs * format.sampleRate / 1_000_000 - written)
                    finish(); return
                }
                // Anchor quantization to the first PTS, not each preceding packet's rounded endpoint.
                val position = (relativePts * format.sampleRate + 500_000L) / 1_000_000L
                if (position < written) throw CaptureFailure("UNSUPPORTED_PTS")
                if (position > written) silence(position - written)
                val frames = packet.bytes.size / frameBytes
                val remaining = durationUs * format.sampleRate / 1_000_000 - written
                val take = minOf(frames.toLong(), remaining).toInt()
                if (take > 0) sink.write(packet.bytes, 0, take * frameBytes)
                written += take
                packets++
                lastPts = packet.ptsUs
                lastFrames = frames
                if (written >= durationUs * format.sampleRate / 1_000_000) { finish(); return }
            }
            if (firstPts >= 0 && nowNs - firstNs >= durationUs * 1000 + RECORDING_GRACE_NS) {
                silence(durationUs * format.sampleRate / 1_000_000 - written)
                finish()
            }
        } catch (error: Exception) {
            result = (error as? CaptureFailure)?.code ?: "WRITE_FAILED"
            done = true
            try { sink.discard() } catch (_: Exception) { result = "CLEANUP_FAILED" }
            clear()
        }
    }

    private fun quantizedFramePts(frame: Long, pts: Long): Boolean {
        val scaled = frame * 1_000_000L
        val floor = scaled / format.sampleRate
        val ceil = (scaled + format.sampleRate - 1) / format.sampleRate
        return pts in floor..ceil
    }

    private fun silence(frames: Long) {
        val remaining = durationUs * format.sampleRate / 1_000_000 - written
        val count = minOf(frames, remaining).toInt()
        if (count > 0) {
            sink.silence(count)
            written += count
            silenceFrames += count
        }
    }

    private fun finish() {
        sink.finish()
        done = true
        result = "COMPLETE"
        clear()
    }

    private fun clear() { queue.clear(); retainedPackets.set(0); retainedBytes.set(0) }

    fun hasPackets() = packets > 0

    fun metadata() = JSONObject().put("packets", packets).put("silenceFrames", silenceFrames)
        .put("firstPtsUs", firstPts).put("lastPtsUs", lastPts)
}

internal class WavAudioSink(private val partial: File, private val output: File) : AudioSampleSink {
    private var file: RandomAccessFile? = null
    private var dataBytes = 0L
    private var frameBytes = 0
    private val zeros = ByteArray(4096)

    override fun start(format: AudioFormat) {
        val channels = format.channels
        val alignment = channels * 2
        frameBytes = alignment
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(0).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(channels.toShort()).putInt(format.sampleRate)
            .putInt(format.sampleRate * alignment).putShort(alignment.toShort()).putShort(16)
            .put("data".toByteArray()).putInt(0)
        val opened = RandomAccessFile(partial, "rw")
        file = opened
        opened.write(header.array())
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        checkNotNull(file).write(bytes, offset, length)
        dataBytes += length
    }

    override fun silence(frames: Int) {
        var remaining = frames.toLong() * frameBytes
        while (remaining > 0) {
            val count = minOf(zeros.size.toLong(), remaining).toInt()
            write(zeros, 0, count)
            remaining -= count
        }
    }

    override fun finish() {
        val opened = checkNotNull(file)
        opened.seek(4); opened.writeInt(Integer.reverseBytes((dataBytes + 36).toInt()))
        opened.seek(40); opened.writeInt(Integer.reverseBytes(dataBytes.toInt()))
        opened.close()
        file = null
        Files.move(partial.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    override fun discard() {
        try { file?.close() } finally {
            file = null
            Files.deleteIfExists(partial.toPath())
            Files.deleteIfExists(output.toPath())
        }
    }
}
