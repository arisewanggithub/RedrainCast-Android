package dev.redrain.cast.diagnostics

/** Live operation still requires explicit consent and current permitted network/owner evidence. */
internal object LiveSummaryFeature {
    const val available = true
    const val unavailableReason =
        "No verified permitted live-summary network binding is available."
    const val disclosure =
        "Live summaries are incomplete but may be diagnostically useful. " +
        "An opted-in UDP probe may delay or fail legacy cast startup; a forged or unrelated-service " +
        "positive reply may cause a legacy receiver to reject the cast. Probe opt-in is not collection " +
        "consent and requires a separate explicit choice for each new cast. " +
        "Opt-in binds only that cast's control socket to your explicitly selected verified permitted " +
        "Android Network before connecting. For a discovered receiver, that network must match the " +
        "first connection candidate or the live summary is unavailable and casting uses the candidate network. " +
        "For a manual receiver, control routing can change while media keeps its ordinary routing; " +
        "control and media can follow different networks, and cross-network behavior is not " +
        "validated or equivalent. Revoking opt-in does not re-route an already connected cast. " +
        "Collector discovery on a newly assigned interface can remain silent for at least 250 ms; silence means unknown, " +
        "and there is no automatic retry. " +
        "Receiver evidence is delegated. " +
        "LAN diagnostics are plaintext and unauthenticated; tokens do not authenticate a peer. " +
        "Collection consent is process-only and immediately revocable. Destination and retention " +
        "must be disclosed before enabling collection."
}
