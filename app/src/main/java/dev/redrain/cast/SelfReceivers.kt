package dev.redrain.cast

import dev.screencopy.sender.Discovery
import dev.screencopy.sender.ReceiverTarget

internal class SelfReceivers(private val instanceId: String) {
    private val retired = linkedSetOf<Pair<String, Int>>()

    @Synchronized fun remember(addresses: List<String>, port: Int) {
        (addresses + listOf("127.0.0.1", "::1", "localhost")).forEach { retired.add(it.lowercase() to port) }
        while (retired.size > 256) retired.remove(retired.first())
    }

    @Synchronized fun contains(target: ReceiverTarget): Boolean = target.host.lowercase() to target.port in retired

    @Synchronized fun visible(receivers: List<Discovery.ReceiverGroup>): List<Discovery.ReceiverGroup> =
        receivers.mapNotNull { receiver ->
            if (receiver.instanceId.equals(instanceId, ignoreCase = true)) return@mapNotNull null
            val endpoints = receiver.endpoints.filterNot {
                contains(ReceiverTarget(it.host, it.port, receiver.name, it.network))
            }
            receiver.copy(endpoints = endpoints).takeIf { endpoints.isNotEmpty() }
        }
}
