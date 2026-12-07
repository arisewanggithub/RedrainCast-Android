@file:Suppress("UNUSED_PARAMETER")

package dev.redrain.cast.capture

import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.VideoFormat

/** Release builds have no control component, writer, media retention or private-media export. */
object PrivateVideoCapture {
    class PreparedConfiguration internal constructor()
    fun prepareConfiguration(owner: Any, session: Long, generation: Long, format: VideoFormat,
                             current: () -> Boolean): PreparedConfiguration = PreparedConfiguration()
    fun bind(prepared: PreparedConfiguration) {}
    fun publishConfiguration(prepared: PreparedConfiguration) {}
    fun configure(owner: Any, session: Long, generation: Long, format: VideoFormat, current: () -> Boolean) {}
    fun invalidate(owner: Any) {}
    fun offer(owner: Any, session: Long, generation: Long, format: VideoFormat, packet: AccessUnit) {}
}
