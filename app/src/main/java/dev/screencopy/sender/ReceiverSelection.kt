package dev.screencopy.sender

/** A user choice for a discovered receiver; Auto is intentionally keyed by stable instance ID. */
sealed class ReceiverSelection {
    abstract val instanceId: String

    data class Auto(override val instanceId: String) : ReceiverSelection()
    data class Explicit(
        override val instanceId: String,
        val endpoint: Discovery.Endpoint
    ) : ReceiverSelection()
}
