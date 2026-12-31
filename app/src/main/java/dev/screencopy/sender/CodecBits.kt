package dev.screencopy.sender

import java.io.IOException

internal class CodecBits(private val bytes: ByteArray) {
    private var position = 0
    val remaining: Int get() = bytes.size * 8 - position
    fun read(count: Int): Int {
        if (count !in 0..31 || count > remaining) throw IOException("CAPTURE_FAILED: truncated codec configuration")
        var value = 0
        repeat(count) {
            value = (value shl 1) or ((bytes[position / 8].toInt() ushr (7 - position % 8)) and 1)
            position++
        }
        return value
    }
    fun skip(count: Int) { repeat(count) { read(1) } }
    fun uv(): Int {
        var zeros = 0
        while (read(1) == 0) if (++zeros > 30) throw IOException("CAPTURE_FAILED: invalid codec variable integer")
        return (1 shl zeros) - 1 + read(zeros)
    }
}
