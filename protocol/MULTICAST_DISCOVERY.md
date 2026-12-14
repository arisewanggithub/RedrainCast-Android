# Multicast receiver discovery

This is the agreed design and Android implementation. Android device-level
ingress attribution, shared-port delivery, source binding and streaming
interoperability still require validation; other implementations are not
claimed to support this design. Discovery is an unauthenticated hint; transport
and HELLO validate usability, not identity or authenticity.

## Transport and receiver advertisement

- Replace receiver broadcast discovery with multicast on UDP 27183 only. Use
  fixed shared application-specific groups: IPv4 `239.255.83.67` in
  administratively scoped `239.255.0.0/16`, with TTL 1, and transient IPv6
  `ff12::d343:5243` with hop limit 1. The IPv6 group is transient,
  any-source, link-local, and uses a dynamic group ID. These values are
  pragmatic, locally chosen application constants, not registered or exclusive
  allocations; another application may collide and the implementation must
  ignore packets that fail the envelope/source checks.
  Do not emit broadcast or retain broadcast-discovery compatibility, nor accept
  legacy advertisements without an address list.
- Keep the existing foreground, local-network-permission and multicast-lock
  lifetimes. Observe eligible local Wi-Fi and Ethernet networks, including
  networks without Internet and networks other than the default. Explicitly
  account for `NetworkRequest` default capabilities when requesting callbacks;
  merely observing the default network is insufficient. Isolate failures by
  network, family and source so one path does not suppress others.
- The receiver owns address eligibility. Compute one immutable typed snapshot
  of IP address, interface and Android `Network`, applying the exact current
  receiver display-address policy once. The receiver display and required
  advertisement `addresses` list must represent the same selected addresses.
  Preserve current interface and IPv4 exclusions. On interfaces identified by
  Android `NetworkCapabilities` as Wi-Fi or Ethernet, select only link-local
  IPv6 (not ULA, global or other IPv6); IPv4 is unchanged. Match transport
  metadata through `LinkProperties.interfaceName`, not interface-name guesses
  or Internet capability. Non-LAN and unidentified interfaces retain their
  existing policy: exclude IPv6 link-local, conditionally suppress temporary
  IPv6, and preserve the fallback when address metadata is incomplete.
  Keep scoped `Inet6Address` objects and interface/network identities internally
  for native sockets, but omit the device-local zone from link-local display
  and copy text and from all wire address literals. Do not introduce an ACL
  or restrict wildcard listeners as part of this change.
- Preserve `protocol:"screencopy"`, wire `version:4`, `name`, actual dynamic
  TCP `port`, `state:"available"|"busy"`, existing capabilities and the
  GUID-shaped `instanceId`. The ID remains stable for its current lifetime
  across listener restarts. Add required `addresses`: an array of IP literals,
  without ports, UI brackets or zone formatting. Compare parsed IP addresses,
  not their textual spellings. The GUID groups advertisements; it is not an
  authentication credential. Do not add a GUID to HELLO or an identity-proof
  extension.
- For each eligible address, explicitly bind the multicast source to that
  unicast address and select its outgoing interface/network. Send only on
  multicast-capable paths and only for a family covered by the TCP listener.
  Every packet still contains the full displayed address list, not just its
  source. Wi-Fi and Ethernet IPv6 offers use the selected link-local source,
  retaining its local scope for binding. Other interfaces may still use an
  allowed ULA or global IPv6 source. Never silently substitute an excluded address.
- Send immediately, then approximately every 2 seconds from **each** offered
  source in every round, with bounded jitter so a single missed packet is
  normally recovered within 5 seconds. Do not rotate one address per round;
  one source failure must not skip the others.
- Retain the existing 1024-byte maximum for the full advertisement and bound
  the address list to 16 entries and the receiver directory to 64 GUIDs with
  at most 16 endpoints per GUID. Never silently truncate the selected
  address list to fit: report an explicit error and disable automatic offers
  for an oversized snapshot. Manual connection remains available.

## Sender directory and network lifecycle

Validate the packet size, required fields, GUID, TCP port and address literals.
The parsed observed source IP must be a member of `addresses`. Only the
observed source becomes or refreshes a candidate; never connect to another
listed address unless it is separately observed. Retain the receiving Android
network and interface context with the candidate.

For a discovered IPv6 link-local source (including Windows receivers), keep the
stored host zone-free, but construct each control, media and diagnostic TCP
destination with an `Inet6Address` scoped to the sender's ingress interface
index. Bind the socket to the captured Android `Network` as before; network
binding alone does not supply the destination's `sin6_scope_id`. Never reuse a
receiver's zone number or guess another interface if the captured path is
unavailable. IPv4, other IPv6 and explicitly zoned manual targets are unchanged. This
does not change the Android receiver's advertised-address eligibility above.

For a copied, zone-free link-local address in **Manual connection**, check the
local-network permission before resolving its sender-local scope. Select
automatically only when exactly one live, non-VPN Wi-Fi/Ethernet Android
`Network` has an up interface and usable link-local IPv6 address (Internet and
multicast support are not required). Pin that Network, interface name/index
and scoped destination before capture consent; control, both media lanes,
reattachments and the diagnostic proxy reuse this selection. Existing Network
loss monitoring/binding and interface identity checks must fail closed rather
than switch interfaces after consent.

If there are no eligible interfaces, explain how to connect to the LAN or use
IPv4. If there are multiple choices, keep the manual dialog open and list
sender-local scoped address examples. Enter the desired zone in the address
field, such as `fe80::1234%wlan0` or `fe80::1234%7`; use the **sender's**
interface name/index, never a zone copied from the receiver. Retry when network
metadata is incomplete. Explicit zones retain their existing OS routing
behavior; no automatic fallback or new network callback is added for them.
Android's TCP IPv6 connect requires a link-local scope (otherwise `EINVAL`);
Android `Network.bindSocket` is not a substitute for that scope.

Group entries by normalized GUID and hide the local GUID. Serialize accepted
updates so the entry's name, state and capabilities come from the latest
accepted packet. Key each endpoint by source IP plus network/interface; keep
its current port and monotonic 5-second expiry. A port update replaces the port
for that key. Expire endpoints independently and remove the Nearby entry only
when its last endpoint expires. Network loss removes only that network's
endpoints, retires its receive worker and fences queued updates so they cannot
recreate them.

There is no sequence number or tombstone: delayed stale hints may be accepted
within this bounded discovery model. Per-network, per-interface and per-family
workers use kernel packet information to check the actual ingress interface
before admission. When multiple eligible networks share an interface, their
provenance is ambiguous: retire all affected paths, remove their endpoints and
report the unavailable paths rather than guessing a network. Discovery resumes
when the interface again belongs to one eligible network. While network
capabilities or interface identity are incomplete, all stopped paths lose their
cached endpoints. If a live interface lookup reveals that an existing worker's
interface index changed, retire that network's workers and endpoints and keep
the network unavailable until its loss callback; cached metadata cannot prove
the replacement interface belongs to that network. A later network lifetime
may establish discovery again. Shared-port delivery, source binding and
end-to-end operation still require Android device validation.

Debug builds log validated accepted packet metadata (source, advertised IP
list, receiving network/interface/family, GUID and TCP port) and successful
multicast source-send metadata (actual local socket, network/interface/group/
family, GUID and TCP port). These observations exclude raw JSON and receiver
names; they do not prove kernel ingress attribution or multi-network
shared-port correctness.

## Nearby UI

Keep stable GUID-based card ordering and focus. Equal names remain unchanged,
but their cards must be visibly and accessibly distinguishable.

- A single-endpoint card has the name at upper left, availability at upper
  right, and `IP:port` on the second row with Send at right. There is no empty
  bottom row or address selector; show the address only once.
- A multi-endpoint card has the same header and an `Address: Auto` dropdown
  with Send at right, without a repeated address summary above it. Dropdown
  options put Auto first, then observed IPv4 endpoints before IPv6 with stable
  order within each family. Use a recognizable bordered
  dropdown with a down-chevron; full endpoint labels (address, port and
  network/interface) wrap in the bounded scrolling popup without truncation
  or ellipsis. Auto is the default and
  tries candidates sequentially. An explicit selection means exactly that IP,
  port and network, with no fallback.
- Omit the local IPv6 link-local scope suffix from sender address labels,
  including the confirmed connection address. Keep the captured endpoint,
  interface and Android `Network` unchanged. Equal link-local addresses on
  different paths use the existing interface/network label to distinguish
  choices; IPv4 and non-link-local address labels are unchanged.
- If an explicit selection expires or its port changes while other endpoints
  remain, show it as unavailable and disable Send until the exact endpoint
  returns or the user chooses Auto or another endpoint. Keep the chooser even
  with only one surviving endpoint in that state, without a repeated address
  summary. Hide it for one endpoint
  only when the mode is Auto or the sole explicit choice is valid; preserve
  the mode and restore the old selection when multiple endpoints return.
  When all endpoints expire for an inactive receiver, remove its card and
  selection; rediscovery creates a fresh card defaulting to Auto. An active
  receiver's card is retained instead, preserving Stop and its selection,
  including when the activity is recreated during an active cast.
- While an outgoing request is pending or active, replace its address chooser
  with read-only text and preserve Stop. Show Connecting through consent and
  connection setup until a validated HELLO confirms the chosen endpoint; then
  show the actual remote IP and port, including the successful Auto fallback
  endpoint rather than the first candidate. Include network/interface context
  when the captured candidates or current directory make the address ambiguous.
  Manual hostnames show the resolved peer IP after confirmation. Retain this
  snapshot across discovery expiry and activity recreation, separately from
  the original Auto/exact selection. When the request ends, restore that choice
  under the normal single-address, chooser and expired-exact rules.
- Transfer focus from a control that becomes hidden, or from an expired whole
  card, to a suitable neighboring control or manual connection. Preserve an
  open chooser's highlighted address/network/interface across a port refresh;
  this does not change a committed exact selection. Format IPv6 endpoints
  with brackets, wrap long lines without pushing Send offscreen, and provide
  scrolling in the dropdown for unusually many endpoints.
- Show Busy and disable Send when busy, while preserving existing local role
  and permission guards. Manual connection remains available subject to those
  guards. Silence alone must not be reported as a multicast failure.

## Connection ownership and consent

On Send, validate and capture an immutable, bounded connection mode and
candidate list on the existing main-thread serialization path, without a new
lock. Retain the request through Android consent: discovery TTL expiry alone
does not invalidate it. Actual network loss skips that candidate in Auto and
fails an explicit selection. If a candidate network is retired before TCP
success, close its in-flight TCP attempt; Auto may continue.

Auto makes sequential TCP attempts and performs HELLO within the existing
absolute 10-second CONNECTING deadline. The existing diagnostic arm deadline
may tighten it. Bound attempt allocations from the remaining budget and leave
time for HELLO; never restart the 10-second budget per endpoint. Close each
failed attempt before the next, within one owned setup. Cancellation closes
the current attempt and prevents later attempts or HELLO. The first TCP
success gets exactly one HELLO; protocol rejection is final and never triggers
fallback after TCP success.

Pin the chosen IP and network for control, media and the diagnostic proxy,
preserving existing ownership, cancellation, role and protocol semantics. The
diagnostics checkbox applies across all candidate networks: do not introduce
per-network authorization or disable diagnostics solely because of fallback or
a network change. Existing transport correctness is distinct from user consent;
do not invent a permission or proof subsystem, and preserve the existing
optional diagnostic protocol semantics.

Discovery expiry does not stop an active cast; retain existing session
Cancel/Stop behavior. Retain the active receiver GUID so its reappearance does
not duplicate the card or lose Stop. The existing receiver IPv4 address-list
change teardown remains unchanged pending separate investigation.

Mixed old/new automatic discovery intentionally breaks. Manual connection is
possible only when the peers' wire protocols are compatible.

## Focused validation

Reuse existing tests where practical; do not add tests merely restating
constants. Cover:

- Required fields, source membership using parsed IPs, IP formatting and
  oversized full payloads; exact display policy exclusions, temporary IPv6
  suppression and incomplete-metadata fallback.
- Every eligible source's approximately 2-second offers and independent
  5-second expiry; GUID grouping and self-hiding, same-name disambiguation,
  network loss and stale-update fencing; no broadcast emission.
- IPv4-first cards and dropdowns, one/multiple endpoints, explicit selection
  expiry and port changes, open chooser and focus transitions.
- Consent delay and cancellation, shared 10-second deadline, no explicit
  fallback, one HELLO after first TCP success and diagnostics setting retained
  across all candidate networks.
- Actual-device ingress attribution, source binding, discovery **and streaming**
  on IPv4-only, allowed ULA/global IPv6-only and dual-stack paths; manual
  connection with multicast blocked and resource cleanup.

Use the shared Android SDK. On Windows ARM64, use the shared x64 Java 21 for
Robolectric tests rather than installing a toolchain into the workspace.
