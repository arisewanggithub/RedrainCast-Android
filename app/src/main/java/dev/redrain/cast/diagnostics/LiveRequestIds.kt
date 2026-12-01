package dev.redrain.cast.diagnostics

/** Per-connection high-water mark, independent of the legacy v2 ID set. */
internal class LiveRequestIds {
    enum class Result { ACCEPTED, ACCEPTED_LAST, INVALID, STALE, EXHAUSTED }
    private val canonical = Regex("[1-9][0-9]{0,18}")
    private var highWater = 0L

    @Synchronized fun consume(raw: String): Result {
        if (highWater == Long.MAX_VALUE) return Result.EXHAUSTED
        if (!raw.matches(canonical)) return Result.INVALID
        val value = raw.toLongOrNull() ?: return Result.INVALID
        if (value <= highWater) return Result.STALE
        highWater = value
        return if (value == Long.MAX_VALUE) Result.ACCEPTED_LAST else Result.ACCEPTED
    }
}
