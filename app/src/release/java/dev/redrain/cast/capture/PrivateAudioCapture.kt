@file:Suppress("UNUSED_PARAMETER")

package dev.redrain.cast.capture

import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.AudioFormat

/** Release builds have no private audio control, writer or media retention. */
object PrivateAudioCapture {
    fun configure(owner: Any, session: Long, generation: Long, format: AudioFormat, current: () -> Boolean) {}
    fun recover(owner: Any, session: Long, generation: Long, format: AudioFormat, current: () -> Boolean) {}
    fun invalidate(owner: Any) {}
    fun offer(owner: Any, session: Long, generation: Long, format: AudioFormat, packet: AccessUnit) {}
}
