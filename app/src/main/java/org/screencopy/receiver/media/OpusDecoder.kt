package org.screencopy.receiver.media

interface OpusPacketDecoder : AutoCloseable {
    fun decode(packet: ByteArray): ShortArray
}

internal inline fun <T> constructNativeOpusDecoder(create: () -> T): T = try {
    create()
} catch (error: IllegalArgumentException) {
    if (error.suppressed.isNotEmpty()) throw error
    throw PlaybackException(error.message ?: "Native Opus decoder construction failed", "AUDIO_FAILED")
        .also { it.initCause(error) }
}

class OpusDecoder(private val channels: Int, gainQ8: Int = 0) : OpusPacketDecoder {
    init {
        require(channels in 1..2) { "Opus requires one or two channels" }
        require(gainQ8 in Short.MIN_VALUE.toInt()..Short.MAX_VALUE.toInt()) { "Invalid Opus output gain" }
    }

    private var handle = constructNativeOpusDecoder { create(channels, gainQ8) }

    override fun decode(packet: ByteArray): ShortArray {
        check(handle != 0L) { "Opus decoder is closed" }
        return decodePacket(handle, packet, channels)
    }

    override fun close() {
        if (handle != 0L) destroy(handle)
        handle = 0
    }

    private external fun create(channels: Int, gainQ8: Int): Long
    private external fun decodePacket(handle: Long, packet: ByteArray, channels: Int): ShortArray
    private external fun destroy(handle: Long)

    companion object {
        init {
            System.loadLibrary("screencopy_opus")
        }
    }
}
