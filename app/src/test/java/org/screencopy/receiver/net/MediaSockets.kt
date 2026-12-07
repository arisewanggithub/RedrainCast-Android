package org.screencopy.receiver.net

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.Wire
import java.net.InetAddress
import java.net.Socket

internal class MediaSockets private constructor(
    private val server: ReceiverServer,
    private val session: Long,
    private val token: String,
    private var videoSocket: Socket?,
    private var audioSocket: Socket?
) : AutoCloseable {
    val video: Socket get() = checkNotNull(videoSocket) { "Video was not enabled" }
    val audio: Socket get() = checkNotNull(audioSocket) { "Audio was not enabled" }
    private val incarnations = intArrayOf(0, 1, 1)
    private val configured = mutableSetOf<Int>()

    fun write(message: Message) {
        if (message.type != Type.STREAM_CONFIG) {
            Wire.write(output(message.track), message)
            return
        }
        @Suppress("UNCHECKED_CAST")
        val slots = ReceiverV4NativeAttempts::class.java.getDeclaredField("slots")
            .apply { isAccessible = true }.get(ReceiverV4NativeAttempts.process) as
            Array<java.util.concurrent.atomic.AtomicReference<ReceiverV4NativeAttempts.Attempt?>>
        val previous = slots[message.track - 1].get().takeIf { message.track in configured }
        configure(message) {
            if (previous != null) {
                org.junit.Assert.assertTrue("Previous native incarnation did not retire",
                    previous.await(java.util.concurrent.TimeUnit.SECONDS.toNanos(2)))
            }
        }
    }

    fun configure(message: Message, beforeWrite: () -> Unit = {}) {
        require(message.type == Type.STREAM_CONFIG && message.session == session)
        val track = message.track
        if (!configured.add(track)) {
            val old = if (track == 1) video else audio
            val replacement = connect(server, session, token, if (track == 1) "video" else "audio",
                ++incarnations[track])
            if (track == 1) videoSocket = replacement else audioSocket = replacement
            old.close()
        }
        beforeWrite()
        Wire.write(output(track), message.copy(payload = message.json()
            .put("incarnation", incarnations[track]).toString().toByteArray(Charsets.UTF_8)))
    }

    fun output(track: Int) = when (track) {
        1 -> video.outputStream
        2 -> audio.outputStream
        else -> error("Expected media track")
    }

    override fun close() {
        videoSocket?.close()
        audioSocket?.close()
    }

    companion object {
        fun attach(server: ReceiverServer, accepted: Message): MediaSockets {
            assertEquals(Type.SESSION_ACCEPT, accepted.type)
            val token = accepted.json().getString("mediaToken")
            val tracks = accepted.json().getJSONArray("tracks")
            val enabled = (0 until tracks.length()).map { tracks.getInt(it) }
            val video = if (1 in enabled) connect(server, accepted.session, token, "video") else null
            try {
                return MediaSockets(server, accepted.session, token, video,
                    if (2 in enabled) connect(server, accepted.session, token, "audio") else null)
            } catch (error: Exception) {
                video?.close()
                throw error
            }
        }

        fun connect(server: ReceiverServer, session: Long, token: String, channel: String,
                    incarnation: Int = 1): Socket {
            val peer = Socket(InetAddress.getLoopbackAddress(), server.listeningPort).apply { soTimeout = 3000; tcpNoDelay = true }
            try {
                Wire.write(peer.outputStream, Message.json(Type.HELLO,
                    JSONObject().put("role", "media").put("channel", channel).put("token", token)
                        .put("incarnation", incarnation), session))
                val response = Wire.read(peer.inputStream)
                assertEquals(Type.HELLO, response.type)
                assertEquals(session, response.session)
                assertEquals(channel, response.json().getString("channel"))
                assertEquals(incarnation, response.json().getInt("incarnation"))
                return peer
            } catch (error: Throwable) {
                peer.close()
                throw error
            }
        }
    }
}
