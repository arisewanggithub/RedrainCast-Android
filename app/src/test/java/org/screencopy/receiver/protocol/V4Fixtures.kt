package org.screencopy.receiver.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

internal object V4Fixtures {
    fun hello(role: String, name: String): JSONObject = JSONObject()
        .put("role", role).put("name", name).put("versions", JSONArray().put(4))
        .put("streamRecovery", true).put("streamRecoveryVersion", StreamRecoveryProtocol.VERSION)
        .put("videoClockVersion", VideoClockProtocol.VERSION)
        .put("audioRecoveryCommitRevision", AudioRecoveryCommit.REVISION)
        .put("receiverOptions", ReceiverOptionProtocol.IMPLEMENTED.wireValue())

    fun readControl(peer: Socket): Message {
        val originalTimeout = peer.soTimeout
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
            (originalTimeout.takeIf { it > 0 } ?: 5000).toLong())
        try {
            while (true) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) throw SocketTimeoutException("Timed out waiting for V4 control reply")
                peer.soTimeout = maxOf(1, TimeUnit.NANOSECONDS.toMillis(remaining).toInt())
                val message = WireV4.read(peer.inputStream)
                if (message.type != Type.PING) return message
                WireV4.write(peer.outputStream, Message.json(Type.PONG,
                    JSONObject().put("nonce", message.json().getInt("nonce")), message.session))
            }
        } finally {
            if (!peer.isClosed) peer.soTimeout = originalTimeout
        }
    }

    fun expect(peer: Socket, type: Type): Message {
        while (true) {
            val message = readControl(peer)
            if (type != Type.STATUS && message.type == Type.STATUS &&
                message.json().optString("state") in setOf(StreamRecoveryProtocol.KEY, StreamRecoveryProtocol.COMPLETE)) {
                val proof = message.json()
                org.junit.Assert.assertTrue(proof.getInt("track") in 1..2)
                org.junit.Assert.assertTrue(proof.getInt("generation") > 0)
                org.junit.Assert.assertTrue(proof.getInt("incarnation") > 0)
                org.junit.Assert.assertTrue(StreamRecoveryProtocol.timestamp(proof,
                    if (proof.getInt("track") == 1) "keyPtsUs" else "audioPtsUs") >= 0)
                continue
            }
            org.junit.Assert.assertEquals("code=${message.json().optString("code")} " +
                "state=${message.json().optString("state")} track=${message.json().optInt("track")} " +
                "generation=${message.json().optInt("generation")} " +
                "incarnation=${message.json().optInt("incarnation")} detail=${message.json().optString("message").take(160)}",
                type, message.type)
            return message
        }
    }
}
