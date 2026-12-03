package dev.redrain.cast.capture

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import org.screencopy.receiver.media.VideoFormat
import java.io.File
import java.nio.ByteBuffer

internal class Mp4SampleSink(private val partial: File, private val output: File) : SampleSink {
    private var muxer: MediaMuxer? = null
    private var track = -1

    override fun start(format: VideoFormat, rotation: Int) {
        val config = configuration(format)
        val media = MediaFormat.createVideoFormat(format.mime, format.width, format.height)
        fun annex(nal: ByteArray) = byteArrayOf(0, 0, 0, 1) + nal
        if (format.mime == "video/avc") {
            media.setByteBuffer("csd-0", ByteBuffer.wrap(annex(config.getValue(7))))
            media.setByteBuffer("csd-1", ByteBuffer.wrap(annex(config.getValue(8))))
        } else {
            media.setByteBuffer("csd-0", ByteBuffer.wrap(
                annex(config.getValue(32)) + annex(config.getValue(33)) + annex(config.getValue(34))))
        }
        val created = MediaMuxer(partial.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer = created
        created.setOrientationHint(rotation)
        track = created.addTrack(media)
        created.start()
    }

    override fun write(bytes: ByteArray, ptsUs: Long, key: Boolean) {
        val info = MediaCodec.BufferInfo().apply {
            set(0, bytes.size, ptsUs, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        }
        checkNotNull(muxer).writeSampleData(track, ByteBuffer.wrap(bytes), info)
    }

    override fun finish(durationUs: Long) {
        val writer = checkNotNull(muxer)
        // Android muxer's empty EOS sample specifies the final sample's exact end time.
        writer.writeSampleData(track, ByteBuffer.allocate(0), MediaCodec.BufferInfo().apply {
            set(0, 0, durationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        })
        try { writer.stop() } finally { writer.release(); muxer = null }
        if (partial.length() > EncodedSample.MAX_BYTES + 1024 * 1024 ||
            !partial.renameTo(output)) throw CaptureFailure("FINALIZE_FAILED")
    }

    override fun discard() {
        try { muxer?.release() } finally {
            muxer = null
            val partialDeleted = !partial.exists() || partial.delete()
            val outputDeleted = !output.exists() || output.delete()
            if (!partialDeleted || !outputDeleted) throw CaptureFailure("CLEANUP_FAILED")
        }
    }
}
