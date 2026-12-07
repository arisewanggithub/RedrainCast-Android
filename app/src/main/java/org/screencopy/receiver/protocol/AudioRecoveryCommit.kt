package org.screencopy.receiver.protocol

import org.json.JSONObject
import java.security.SecureRandom

/** Ordered V4 audio admission; timestamps identify access units, not decoded source samples. */
object AudioRecoveryCommit {
    const val REVISION = 2
    const val MODE = "deferred-v1"
    private val random = SecureRandom()
    private val noncePattern = Regex("[0-9a-f]{32}")

    fun requireRevision(hello: JSONObject) {
        protocolRequire(hello.opt("audioRecoveryCommitRevision") is Int &&
            hello.opt("audioRecoveryCommitRevision") == REVISION,
            "V4 requires audioRecoveryCommitRevision integer 2", "VERSION")
    }

    fun nonce(): String = ByteArray(16).also(random::nextBytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    fun requireNonce(json: JSONObject): String = json.string("readyNonce", 32).also {
        protocolRequire(noncePattern.matches(it), "Invalid recovery READY nonce")
    }

    fun requireReady(json: JSONObject): String {
        protocolRequire(json.keys().asSequence().toSet() == setOf("ok", "incarnation", "readyNonce") &&
            json.opt("ok") == true, "Invalid compressed audio READY fields")
        protocolRequire(json.integer("incarnation") > 0, "Invalid recovery READY incarnation")
        return requireNonce(json)
    }

    fun deferred(config: JSONObject): Boolean {
        if (!config.has("audioRecovery")) return false
        protocolRequire(config.opt("audioRecovery") == MODE && !config.has("recoveryPtsUs") &&
            config.opt("codec") in setOf("aac", "opus"), "Invalid deferred audio configuration")
        return true
    }

    enum class Bootstrap(val wire: String) { INITIAL("initial"), MIDSTREAM("midstream") }
    data class Commit(val incarnation: Int, val readyNonce: String, val recoveryPtsUs: Long,
                      val bootstrap: Bootstrap)

    fun parse(message: Message): Commit {
        Wire.validateMessage(message)
        protocolRequire(message.type == Type.AUDIO_RECOVERY_COMMIT && message.track == 2,
            "Invalid audio recovery COMMIT header")
        val json = message.json()
        protocolRequire(json.keys().asSequence().toSet() ==
            setOf("incarnation", "readyNonce", "recoveryPtsUs", "bootstrap"), "Invalid audio recovery COMMIT fields")
        val incarnation = json.integer("incarnation")
        protocolRequire(incarnation > 0, "Invalid recovery COMMIT incarnation")
        val bootstrap = Bootstrap.entries.firstOrNull { it.wire == json.opt("bootstrap") }
            ?: throw ProtocolException("PROTOCOL", "Invalid audio recovery bootstrap")
        return Commit(incarnation, requireNonce(json), StreamRecoveryProtocol.timestamp(json, "recoveryPtsUs"), bootstrap)
    }
}
