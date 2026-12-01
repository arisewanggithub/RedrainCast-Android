package dev.redrain.cast.diagnostics

import java.security.MessageDigest
import java.security.SecureRandom

/** Scoped to one immutable admitted cast owner, not to its replaceable diagnostic lane. */
internal class LiveCaptureEpochs {
    private var highWater = 0L

    @Synchronized fun reserveSenderAttempt(): Long {
        if (highWater == Long.MAX_VALUE) throw DiagnosticError("EPOCH_EXHAUSTED")
        highWater++
        return highWater
    }

    @Synchronized fun consumeReceiverAttempt(epoch: Long, authorized: Boolean): Boolean {
        if (!authorized || epoch <= 0) throw DiagnosticError("PROTOCOL")
        if (highWater == Long.MAX_VALUE) throw DiagnosticError("EPOCH_EXHAUSTED")
        if (epoch <= highWater) throw DiagnosticError("PROTOCOL")
        highWater = epoch
        return true
    }
}

internal object LiveCredentials {
    fun freshAttachToken(random: SecureRandom = SecureRandom()): String =
        ByteArray(32).also(random::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    fun matchesOwner(expected: ByteArray, supplied: String): Boolean {
        val decoded = decode(supplied, lowercaseOnly = false) ?: return false
        return expected.size == 32 && MessageDigest.isEqual(expected, decoded)
    }

    fun matchesAttach(expected: String, supplied: String): Boolean {
        val a = decode(expected, lowercaseOnly = true) ?: return false
        val b = decode(supplied, lowercaseOnly = true) ?: return false
        return MessageDigest.isEqual(a, b)
    }

    private fun decode(value: String, lowercaseOnly: Boolean): ByteArray? {
        val pattern = if (lowercaseOnly) "[0-9a-f]{64}" else "[0-9a-fA-F]{64}"
        if (!value.matches(Regex(pattern))) return null
        return ByteArray(32) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
