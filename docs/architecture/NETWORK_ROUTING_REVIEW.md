# AetherDNS — Adversarial Network Routing Review

**Status:** Review complete — routing design requires correction before M0/M2 design freeze · **Version:** 1.0 · **Date:** 2026-12-31
**Scope:** Focused adversarial review of the v2.0 DNS-only Android VPN routing model. Documentation/platform analysis only; no application source, existing design document, repository, keystore, or implementation was modified or created in this task.
**Inputs reviewed:** all v2.0 design documents in `/data/data/com.termux/files/home/aetherdns-design/`; reference `DnsVpnService.kt` at `74d7aa1` (read-only); Android `VpnService`/VPN guide documentation; AOSP Android 13 Connectivity sources (`Vpn.java`, `DnsManager.java`, `ConnectivityService.java`, related unit tests); prior Phase 0 audit report.
**Review status of device claims:** No A22/emulator/device test was run for this review. Every item below is classified as verified platform behavior, verified design text, architectural inference, or unverified device behavior. No test result is invented.

---

## Verification basis and labels

| Label | Meaning |
|---|---|
| `[VERIFIED PLATFORM]` | Behavior stated in official Android documentation or observed in AOSP Android 13 source inspected for this review. |
| `[VERIFIED DESIGN]` | A direct statement in the current v2.0 design documents. |
| `[CONFIRMED PROBLEM]` | The design text and verified platform behavior together prove a contradiction or incorrect guarantee. |
| `[POTENTIAL]` | Plausible failure/risk requiring A22 or implementation testing; not proven in this review. |
| `[UNVERIFIED]` | Device/OEM-specific behavior not established; must be tested before reliance. |

Key platform evidence:

- `[VERIFIED PLATFORM]` `VpnService.Builder.addRoute` adds destination-prefix routes only (IPv4/IPv6), has no port or protocol matching, and states that when multiple routes match, the longest prefix wins. Official VPN guide: “Routes filter by destination addresses.” (`https://developer.android.com/develop/connectivity/vpn`; `https://developer.android.com/reference/android/net/VpnService.Builder`)
- `[VERIFIED PLATFORM]` `VpnService.protect(int)` docs: after protecting, “data sent through this socket will go directly to the underlying network, so its traffic will not be forwarded through the VPN.” This is the required mechanism for upstream resolver sockets whose destination is covered by VPN routes. (`https://developer.android.com/reference/android/net/VpnService#protect(int)`)
- `[VERIFIED PLATFORM]` `VpnService.Builder` docs for `allowFamily`: if no address, route, or DNS server of a family is added, all outgoing traffic of that family is blocked; adding any address/route/DNS server for the family, or calling `allowFamily`, allows it. Without `allowFamily`, traffic of that family is blocked rather than falling through. (`https://developer.android.com/reference/android/net/VpnService.Builder`)
- `[VERIFIED PLATFORM]` AOSP Android 13 `Vpn.java` `makeLinkProperties()` adds an `RTN_UNREACHABLE` default route for IPv4 or IPv6 when no address, route, or DNS server for that family was configured (`Android 13 Connectivity` source).
- `[VERIFIED PLATFORM]` AOSP Android 13 `Vpn.java` comments that a VPN either provides a default route or is a split tunnel that falls back to the default network for unrouted destinations (`agentConnect()` / `VpnNetworkCapabilities` setup).
- `[VERIFIED PLATFORM]` AOSP Android 13 `ConnectivityService`/`DnsManager` applies per-network Private DNS configuration to VPN networks that carry `NET_CAPABILITY_INTERNET`; the Android 13 `ConnectivityServiceTest` explicitly asserts `NetworkMonitorUtils.isPrivateDnsValidationRequired(...)` is true for its VPN test network. `DnsManager.sendDnsConfigurationForNetwork()` sends the network’s DNS servers and Private DNS `tlsName`/`tlsServers` to `netd`; strict-mode `tlsServers` are filtered by `LinkProperties.isReachable(ip)`, while opportunistic mode uses the configured DNS servers. The exact A22/One UI outcome is `[UNVERIFIED]`.
- `[VERIFIED PLATFORM]` `VpnService.Builder.establish()` returns a file descriptor in **non-blocking mode by default** unless `Builder.setBlocking(true)` is called. (`https://developer.android.com/reference/android/net/VpnService.Builder#establish()`)

---

## 1. Executive verdict

**The v2.0 routing model is not sound as written and should not be approved for M0/M2 baseline without correction.**

The central defect is that Android `VpnService` routes by **destination IP prefix only**; it cannot route “UDP/53 to these resolver IPs” while leaving other ports/protocols to the same IPs outside the VPN. Current v2.0 adds routes for the active/fallback resolver IPs and a curated resolver list (`NETWORKING.md` §1.1; `ANDROID_INTEGRATION.md` §2.3–2.4; `OWNER_DECISIONS.md` O-3), but `aetherdns-core::tun` only accepts UDP destination port 53 and drops all other protocols/ports (`NETWORKING.md` §3.1, §10; `RUST_CORE.md`). Therefore the design:

- captures **all** IPv4/IPv6 traffic to every routed resolver/curated IP, not just DNS;
- silently blackholes or times out legitimate non-DNS traffic to those IPs (for example HTTPS/TCP 443, QUIC/UDP 443, DoT/TCP 853, and LAN services when `localResolver` is used);
- contradicts its own “Non-DNS traffic → Outside VPN” guarantee (`NETWORKING.md` §1.3) and makes the UI/product claim of DNS-only routing inaccurate;
- makes resolver IP routes unnecessary for AetherDNS’s own upstream connections, because protected upstream sockets already bypass the VPN (`protect(fd)` verified platform behavior).

Two further confirmed architectural contradictions make the current baseline unsafe even apart from resolver routes:

1. `ipv6=false` omits IPv6 address/route/DNS entries without calling `allowFamily(AF_INET6)`. Android therefore blocks **all IPv6 traffic**, not merely IPv6 DNS, including non-DNS traffic and IPv6-only networks.
2. MTU 1500, “no IP fragmentation/reassembly,” and acceptance/shaping of DNS messages up to 4096 bytes cannot all hold. Maximum unfragmented UDP DNS payloads are 1472 bytes (IPv4, no options) and 1452 bytes (IPv6, no extension headers). Larger responses cannot be written as one unfragmented TUN packet; fragments arriving from clients are dropped. This also worsens the already-unsupported client TCP/53 gap.

**Recommended v1 model: Alternative A — virtual DNS routes only.** Route only synthetic virtual DNS addresses, not resolver/curated/localResolver IPs; keep upstream sockets protected and fail-closed; remove `curated-routes.json` from v1; correct `ipv6=false`, MTU/EDNS, Private DNS, and TCP/53 limitations; and change product copy from “intercepts system DNS and common resolvers” to **system DNS only**, with the remaining bypasses stated honestly. Revisit Alternative B only if a real userspace forwarding stack for non-DNS traffic is accepted as a separate project; Alternative C has no viable non-root Android 13 API.

**M0 status:** M0 cannot proceed on the current routing baseline. Existing M0 gates are already blocked by required owner approvals O-1/O-2/O-6/O-13 (and confirmations O-3/O-4/O-5/O-7/O-8); in addition, the routing decision and corrections must be resolved before M0 freezes contracts/assets/copy that encode the wrong model. See the final summary at the end.

---

## 2. Confirmed problems

### CP-1 — Resolver/curated routes capture non-DNS traffic and the TUN silently drops it

**Evidence/classification:** `[CONFIRMED PROBLEM]`

- `[VERIFIED DESIGN]` `NETWORKING.md` §1.1 adds routes for “the active/fallback resolver IPs (`primary` + `fallbacks`)” and the “curated well-known resolver list” (8.8.8.8, 1.1.1.1, 9.9.9.9, etc.), in addition to virtual DNS addresses. `ANDROID_INTEGRATION.md` §2.3 adds each as `/32` or `/128`. `OWNER_DECISIONS.md` O-3 repeats this as the approved scope.
- `[VERIFIED DESIGN]` The Rust packet path accepts only UDP destination port 53. `NETWORKING.md` §3.1 requires protocol UDP (17); §3.3 requires destination port 53; §10 says “Non-UDP” and “Non-53” are **dropped** with counters (`drop_non_udp`, `drop_non_dns`). There is no forwarding, ICMP error, or TCP RST path for those packets.
- `[VERIFIED PLATFORM]` Android routes by destination IP prefix, so a route to 1.1.1.1/32 or 8.8.8.8/32 sends every TCP/UDP/ICMP/QUIC packet to those addresses into the TUN, regardless of port. Longest-prefix routing does not add port selectivity.

**Impact:** A user/browser/app connecting to Cloudflare at `1.1.1.1:443` or DoH/DoT endpoints, Google at `8.8.8.8:443`, or any service co-hosted on a curated resolver IP gets a silent blackhole (TCP timeouts, QUIC/UDP drops, ICMP echo dropped). This is not “outside VPN”; it is a routing outage caused by the VPN for non-DNS traffic. The more resolver IPs are added (up to 64 curated entries plus primary/fallback addresses), the larger the affected address surface. The design’s claim “Non-DNS traffic | Outside VPN” is false for all routed resolver IPs.

**Required correction:** Remove all resolver/curated/localResolver routes in v1 (Alternative A), or implement real non-DNS handling before any such route is added (Alternative B, out of v1 scope).

### CP-2 — Resolver IP routes are unnecessary for AetherDNS’s own upstreams and serve only to capture hardcoded client DNS

**Evidence/classification:** `[CONFIRMED PROBLEM]`

- `[VERIFIED DESIGN]` Upstream UDP, TCP, DoT, and DoH sockets are created only through `ProtectedSocketFactory`; `protect(fd)` must succeed before `connect()`, and failure aborts/fails closed (`NETWORKING.md` §6.6; `RUST_CORE.md`; `ANDROID_INTEGRATION.md` §2.10). There is no unprotected fallback.
- `[VERIFIED PLATFORM]` Protected sockets send traffic directly over the underlying network and do not use VPN routes.

**Impact:** Once upstream sockets are protected, the resolver IP routes are not needed for AetherDNS to reach its resolver. Their only remaining function is to intercept apps that hardcode DNS queries to those IPs. Because Android cannot route by port, every such route necessarily captures all non-DNS traffic to that IP too (CP-1). The design has paid the full cost of destination routes without being able to implement the desired port-specific behavior.

**Required correction:** Route only virtual DNS addresses. Keep resolver/bootstrap/localResolver IPs exclusively as protected upstream connection addresses; do not pass them to `Builder.addRoute` or `Builder.addDnsServer`.

### CP-3 — `ipv6=false` blocks all IPv6 traffic, not only IPv6 DNS

**Evidence/classification:** `[CONFIRMED PROBLEM]`

- `[VERIFIED DESIGN]` `NETWORKING.md` §12.1 and `ANDROID_INTEGRATION.md` §2.4 say that when `ipv6=false`, the design omits `fd00::2`, all IPv6 routes, and all IPv6 DNS servers. No `allowFamily(AF_INET6)` call is specified anywhere.
- `[VERIFIED PLATFORM]` `VpnService.Builder.allowFamily` documentation and AOSP `Vpn.makeLinkProperties()` confirm that if no IPv6 address/route/DNS server is added and `allowFamily(AF_INET6)` is not called, Android installs an unreachable IPv6 default and blocks all outgoing IPv6 traffic. This is not a fallback to the underlying network.
- `[VERIFIED DESIGN]` The IPv6 toggle is described as an escape hatch while the guarantee table says non-DNS traffic is outside VPN (`NETWORKING.md` §1.3, §12.1).

**Impact:** With `ipv6=false`, every app loses IPv6 connectivity, including non-DNS TCP/UDP/QUIC/ICMP and browsers using Happy Eyeballs; on an IPv6-only network the VPN becomes effectively unusable. This may look like a failure of normal apps rather than an explicit policy. If `allowFamily(AF_INET6)` is added instead, IPv6 traffic falls through to the underlying network, including any IPv6 DNS paths, so the privacy/leak guarantee changes and must be documented and tested.

**Required correction:** Decide and document explicit semantics. Preferred recommendation: keep dual-stack virtual DNS enabled by default (`ipv6=true`). If `ipv6=false` remains a setting, either (a) call `allowFamily(AF_INET6)` and explicitly document that IPv6 DNS is not captured (v6 leak/bypass) while non-DNS IPv6 continues outside the VPN, or (b) keep blocking IPv6 but rename/document it as “block IPv6” and remove any claim that non-DNS traffic always falls outside the VPN. Test both behaviors on the A22.

### CP-4 — MTU 1500, no fragmentation, and 4096-byte DNS support are mutually inconsistent

**Evidence/classification:** `[CONFIRMED PROBLEM]`

- `[VERIFIED DESIGN]` TUN MTU is 1500 (`NETWORKING.md` §1.1; `ANDROID_INTEGRATION.md` §2.4). Incoming IPv4/IPv6 fragments are dropped and no reassembly is implemented (`NETWORKING.md` §3.1–3.2). The design nevertheless accepts client DNS payloads up to 4096 bytes, shapes/replies up to 4096 (`NETWORKING.md` §7.2, §9, §11; `RUST_CORE.md`), and says responses are never IP-fragmented.
- `[VERIFIED PLATFORM / PACKET ARITHMETIC]` An unfragmented TUN packet with MTU 1500 has at most 1472 bytes of UDP DNS payload for IPv4 (20-byte IPv4 header + 8-byte UDP header, no options) and 1452 bytes for IPv6 (40-byte fixed header + 8-byte UDP header, no extension headers). Any larger response would require IP fragmentation (forbidden by the design) or would exceed the TUN MTU. Any larger client request arriving as a single packet is impossible; fragmented requests are dropped.
- `[VERIFIED DESIGN]` `NETWORKING.md` §3.3 limits only UDP payload > 4096 and `RUST_CORE.md` / `TESTING.md` include “jumbo 4096 boundary” expectations that cannot be delivered through a 1500-byte unfragmented TUN.

**Impact:** Oversized TUN writes fail or are dropped; real DNS responses that fit a 4096-byte EDNS limit but exceed 1472/1452 bytes get mishandled or truncated unexpectedly. Large TXT/DNSSEC/HTTPS/SVCB responses can cause client truncation and TCP retries that then time out because client TCP/53 is not served (CP-5). The claimed bounds and test vectors are not achievable as specified.

**Required correction:** Keep MTU 1500 and enforce a family-specific maximum unfragmented DNS payload (`1472` for IPv4, `1452` for IPv6; conservative with optional headers if any), cap response shaping at `min(client EDNS, family max)`, truncate at RR boundary with `TC=1` when needed, and update client-input limits/tests accordingly. Do not advertise/support 4096-byte unfragmented DNS over a 1500-byte TUN. If larger unfragmented responses are required, a larger TUN MTU and matching underlying path are needed, or fragmentation/reassembly must be designed—both are outside the current DNS-only scope.

### CP-5 — Client TCP/53 is not served, but truncation/large-answer paths explicitly cause clients to retry over TCP/53

**Evidence/classification:** `[CONFIRMED PROBLEM]` (known limitation, but understated/incompletely mitigated)

- `[VERIFIED DESIGN]` `NETWORKING.md` §13 and `DECISIONS.md` ADR-016 state there is no client-side TCP/53 listener; TCP/53 to `10.0.0.2` receives no answer and times out.
- `[VERIFIED DESIGN]` `NETWORKING.md` §7.2 says oversized responses are truncated with `TC=1`, which tells capable clients to retry over TCP; the mitigation is internal upstream UDP→TCP fallback, but residual failure is admitted for clients with small EDNS sizes.
- `[VERIFIED DESIGN]` The TUN parser drops all non-UDP packets, including TCP/53 to the virtual address and TCP to any resolver/curated route; no RST or ICMP unreachable is sent (§3, §10).
- `[VERIFIED PLATFORM]` Android system resolver and common stub resolvers do retry over TCP when they see `TC=1` or need large answers.

**Impact:** With the MTU/maximum-payload correction, more responses will hit the 1472/1452 limit and set `TC=1`; clients can then retry TCP/53 to the synthetic virtual DNS server, which silently times out. The “system resolver captured” guarantee is therefore not true for all system-DNS queries. This is an acknowledged v1 limitation, but the current docs still overstate system resolver capture and the MTU contradiction increases how often it occurs. It must be explicitly tested and documented as a bounded failure, not treated as a rare edge case until measured.

**Required correction:** Keep no TCP/53 listener only if the owner accepts the limitation after device testing; update the guarantee wording, cap payloads at MTU, and include real-client truncation/TCP-retry tests before M2 approval. A minimal fail-fast response or later TCP/53 listener can be considered as separate scope.

### CP-6 — Android Private DNS is applied per network, but the design only warns; the interaction is not designed

**Evidence/classification:** `[CONFIRMED PROBLEM for platform interaction; device-specific outcome UNVERIFIED]`

- `[VERIFIED PLATFORM]` Android 13 `ConnectivityService` applies `PrivateDnsConfig` to networks requiring Private DNS validation; its VPN test asserts this requirement is true for a VPN network carrying INTERNET. `DnsManager.sendDnsConfigurationForNetwork()` passes the network’s `lp.getDnsServers()` to `netd`; in strict mode it sets `tlsName` and filters `tlsServers` by `LinkProperties.isReachable(ip)`; in opportunistic mode it uses the configured DNS servers as `tlsServers`.
- `[VERIFIED DESIGN]` The design only performs a “best-effort read” and warns for strict hostname mode (`NETWORKING.md` §15, §19; `SECURITY.md` §4.2; `ROADMAP.md` R14). It never defines behavior for Automatic/Opportunistic mode, never defines what happens if strict Private DNS redirects/validates against the VPN virtual DNS address, and does not treat a warning as a blocker.
- `[ARCHITECTURAL INFERENCE]` Under current builder rules, strict Private DNS servers are normally not routed on the VPN (unless a curated/configured route happens to include them), so `lp.isReachable(ip)` may filter `tlsServers` to empty; opportunistic mode tries DoT to the advertised virtual DNS address (`:853`), which the current TUN drops because it accepts only UDP/53. Depending on Android/OEM fallback behavior, name resolution can fail, delay/timeout, or bypass the intended resolver path.

**Impact:** A user with Private DNS set to Automatic or a strict hostname may observe broken/slow DNS, or may bypass AetherDNS’s selected upstream (if the platform/Private DNS reaches a different resolver over the underlying network). A mere warning does not make the “system resolver captured while VPN healthy” claim reliable. Exact A22/One UI behavior is `[UNVERIFIED]`.

**Required correction:** Make Private DNS a first-class M2 acceptance item. Test Off, Automatic, and strict hostname on the A22 in each network mode; record actual behavior and counters; decide whether to block/delay connection, require user guidance, or support the specific mode. Update `NETWORKING.md` §15/§16, `SECURITY.md` §4.2, `TESTING.md`, and UI copy with measured results. Do not state that warning is sufficient until tested, and never claim all system DNS is captured in strict Private DNS mode unless proven.

### CP-7 — Curated “CIDRs” and `localResolver` routes create avoidable over-capture and overlap risks

**Evidence/classification:** `[CONFIRMED PROBLEM / DOCUMENTATION INCONSISTENCY]`

- `[VERIFIED DESIGN]` The curated asset is repeatedly called “CIDRs” capped at 64 (`NETWORKING.md` §1.1, §19; `ANDROID_INTEGRATION.md` §2.4; `SECURITY.md` §6.1; `BUILD_AND_CI.md` §5; `TESTING.md`), while the builder pseudocode adds each entry as `/32` or `/128` (`ANDROID_INTEGRATION.md` §2.3) and examples are individual resolver IPs. There is no explicit validation that a CIDR is host-only, excludes `/0`, or cannot overlap virtual/LAN/private ranges.
- `[VERIFIED DESIGN]` `localResolver=true` permits RFC1918/ULA resolver addresses (`NETWORKING.md` §18; `SECURITY.md` §6.2), and current route generation adds **all** primary/fallback resolver addresses as routes. A router/LAN resolver such as `192.168.1.1` would therefore capture all traffic to the router, not only DNS.
- `[VERIFIED PLATFORM]` `addRoute` accepts prefix routes and longest-prefix matching; broad or overlapping routes would capture large non-DNS ranges, and routes take precedence over underlying-network fallback for matched destinations.

**Impact:** A mistaken broad CIDR or a private LAN resolver can blackhole LAN administration, captive portals, NAS/printer services, or entire subnets, in addition to the CP-1 public-IP issue. The inconsistent “CIDR vs `/32`/`/128`” wording makes implementation/test expectations ambiguous. Under Alternative A both the curated route asset and resolver route generation disappear; `localResolver` only affects protected upstream dialing and no longer creates a route.

**Required correction:** Under model A, remove `curated-routes.json` and all curated route validation/listing from v1 docs/tests/build. Keep `localResolver` as an upstream-address policy only, not a route source. If B is ever revisited, require host-only `/32`/`/128` entries, reject default/broad/private/overlapping prefixes, and still handle non-DNS traffic.

### CP-8 — TUN file-descriptor blocking mode is contradictory across the design

**Evidence/classification:** `[CONFIRMED PROBLEM for design clarity; implementation behavior UNVERIFIED]`

- `[VERIFIED PLATFORM]` `VpnService.Builder.establish()` returns the TUN fd in non-blocking mode by default unless `setBlocking(true)` is called. `ANDROID_INTEGRATION.md` §2.4 lists “Blocking mode | non-blocking” (apparently acknowledging the default), but `NETWORKING.md` §2 step 2 says “Blocking read of one IP packet,” and `RUST_CORE.md` says “dedicated, blocking” reader while also specifying poll + eventfd wake.
- `[ARCHITECTURAL INFERENCE]` A reader that treats the default non-blocking fd as a blocking descriptor can spin on `EAGAIN`, fail reads, or never wake correctly; a reader that clears O_NONBLOCK without poll/stop design can fail the ≤2 s deterministic stop requirement.

**Impact:** Startup/readiness failures, CPU busy-loop, or inability to stop the TUN reader cleanly. This is not a packet-routing logic flaw but is on the critical TUN path and should be resolved in the same M2 design correction.

**Required correction:** Specify the exact fd mode and I/O loop: either leave the fd non-blocking and use `poll(fd, eventfd)` with `EAGAIN` handling, or call `setBlocking(true)` and document how stop wakes the blocked read (e.g., close/dup/eventfd mechanism). Test in M2 that the reader does not spin idle and stop joins within the stated limit.

---

## 3. Potential problems (unverified or device-dependent)

| ID | Potential problem | Why it matters / what is unverified | Required response |
|---|---|---|---|
| PP-1 | **Virtual DNS address equals the TUN local address** (`10.0.0.2`/`fd00::2` are both `addAddress` and `addDnsServer`/route targets). | On Linux/Android, assigning an address to the TUN interface can create a local route for that address; packets to a local address may be delivered to the local stack rather than read from the TUN fd. The reference also used this pattern, but it also advertised real resolver IPs as DNS servers and Phase 0 explicitly marked runtime behavior `[RUNTIME-UNVERIFIED]`; that could have masked a broken virtual-DNS path. This review did not test A22 behavior. | Do not rely on same-address design. Use a separate synthetic virtual DNS address (e.g., local `10.0.0.2/32`, virtual DNS `10.0.0.3/32`; local `fd00::2/128`, virtual DNS `fd00::3/128`, or a less collision-prone RFC1918 block) and route only the DNS address. Test on the A22 with counters proving DNS packets reach the TUN. |
| PP-2 | **`10.0.0.2/32` and `fd00::2/128` collide with common LAN addresses or the phone’s own Wi-Fi address.** | `10.0.0.2` is a common DHCP address; `VpnService.Builder.addAddress` documentation says assignment fails if the address is already in use or cannot be assigned. A phone holding `10.0.0.2` on Wi-Fi may fail `establish()` or conflict with LAN routing. | Choose reserved constants unlikely to be assigned on LANs (e.g., an address in a less common private block) and test on Wi-Fi where the phone/router uses nearby 10.x addresses. Document constants and collision failure behavior. |
| PP-3 | **A22/One UI Private DNS behavior differs from AOSP assumptions** (Automatic, strict hostname, fallback, validation timeouts). | AOSP confirms the per-network config path, but Samsung/One UI behavior is `[UNVERIFIED]` and `Settings.Global` read may be restricted. A warning could be unreliable or absent. | Run the Private DNS test matrix in §8 on A22; record results and set explicit supported/unsupported states. Do not ship claims beyond measured behavior. |
| PP-4 | **Protected upstream socket network handover / `setUnderlyingNetworks(null)` behavior.** | Design leaves `setUnderlyingNetworks` unset and relies on `protect(fd)` plus network callbacks flush. Protected sockets may retain old-network binding across Wi-Fi↔cellular changes on some Android/OEM builds; this is `[UNVERIFIED]`. | Test Wi-Fi↔cellular/airplane transitions in §8; verify upstream queries recover and never loop through VPN. If needed, use `Network.bindSocket`/`setUnderlyingNetworks` in a later ADR; do not assume without testing. |
| PP-5 | **IPv6-only/NAT64 and `ipv6=false` behavior with virtual DNS.** | With virtual DNS only, Android system resolver has a v4 virtual DNS server; on an IPv6-only/NAT64 network, behavior depends on whether Android uses the v4 DNS via CLAT/NAT64 or requires a v6 DNS server. `ipv6=false` can block all v6 (CP-3). A22 network availability is `[UNVERIFIED]`. | Test IPv6-only/NAT64 if available; otherwise record residual risk. Keep dual-stack default; add v6 virtual DNS/route for `ipv6=true`; document `ipv6=false` semantics. |
| PP-6 | **LAN resolver (`localResolver=true`) reachability via protected socket after routes are removed.** | Alternative A requires no route to the LAN resolver; protected sockets bypass VPN and use the underlying network, which should reach LAN. Android VPN bypass/LAN routing behavior on One UI is `[UNVERIFIED]`. | Test with a router/LAN resolver configured as primary/fallback and confirm upstream queries succeed while LAN admin page/HTTPS to the same IP still works outside VPN and TUN counters do not see that IP. |
| PP-7 | **Real-client response truncation/TCP recovery.** | The design plans internal upstream TCP fallback, but no measurement exists on real Android apps/browsers for 512-byte EDNS limits and truncated answers. Combined with CP-4/CP-5 this may be more frequent than assumed. | Run large-answer/TXT/DNSSEC/SVCB tests with multiple clients in §8; record TC rate and TCP/53 failures; decide whether the limitation is acceptable. |
| PP-8 | **Local print/ICMP/QUIC traffic to virtual DNS synthetic address.** | Even model A routes all protocols to the synthetic virtual DNS IP; Rust currently drops non-UDP/src-port. A legitimate app should never use these constants, but an accidental connection to that IP/port will silently hang. | Use a dedicated synthetic unused address; document that only DNS to the virtual address is served; optionally add a minimal ICMP/TCP fail-fast responder later, or verify no legitimate service uses the chosen constant. |
| PP-9 | **No ownership/verification of raw TUN packet behavior on Samsung kernel.** | TUN packet formats, checksum handling, and non-blocking fd behavior are standard Linux/Android but only host/unit tests are planned. | Include the A22 packet-level tests in §8; do not approve M2 on host fixtures alone. |

---

## 4. Comparison of architectural alternatives

### Alternative A — Virtual DNS routes only (recommended for v1)

**Shape:** TUN has one local IPv4 address and optionally one local IPv6 address; advertise synthetic virtual DNS server(s); add routes only for the synthetic virtual DNS address(es) (`/32`, `/128`). Do not add routes for primary/fallback resolver IPs, curated resolver IPs, or `localResolver` addresses. Upstream connections use protected sockets (`protect(fd)` before connect) and fail closed if protection fails.

| Criterion | Assessment |
|---|---|
| Captures system resolver DNS | **Yes** (IPv4; IPv6 too when dual-stack enabled), subject to Private DNS and TCP/53 limitations and A22 tests. |
| Captures hardcoded public resolver DNS | **No** (except an app explicitly targeting the synthetic virtual DNS address). This is an honest, documented bypass. |
| Non-DNS traffic to public resolver IPs | **Unaffected**: examples like HTTPS to 1.1.1.1/8.8.8.8 continue outside VPN; no blackhole. |
| Non-DNS traffic generally | Outside VPN, except traffic explicitly sent to the synthetic virtual DNS constants (unexpected; document/fail-fast). |
| Resolver / `localResolver` upstream reachability | Works through protected sockets independent of VPN routes; no circular route dependency. |
| `ipv6=false` handling | Must be explicitly corrected (see CP-3); dual-stack default recommended. |
| Client TCP/53 | Still unsupported in v1; limitation remains and must be tested/documented. |
| Complexity / battery | Low; no userspace TCP/IP forwarding stack; matches original DNS-only goal. |
| Changes to existing scope | Removes resolver/curated routes, `curated-routes.json` asset, “common resolvers” capture claim. Reopens/updates O-3 and O-5 content; re-confirm before M0. |
| Honest product promise | “Intercepts Android system DNS only; hardcoded resolvers, app-embedded DoH/DoT/DoQ bypass; TCP/53 unsupported; DNS-only is not a leak-proof firewall.” |

**Why recommended:** It is the only model that matches Android’s destination-prefix routing reality without adding a full forwarding stack, and it eliminates the confirmed non-DNS blackhole while preserving the useful system-resolver interception feature. The cost is accepting—and stating—that common hardcoded resolver capture is removed. It also makes the protected-socket design coherent: upstream sockets never need routes for the app’s own DNS.

### Alternative B — Virtual DNS + resolver/curated IP routes with “safe” non-DNS handling

**Shape:** Keep virtual DNS routes and add routes for selected resolver/curated IPs, but handle non-DNS traffic to those routed IPs safely instead of dropping it.

**What “safe handling” actually requires:**

- **True preservation of non-DNS traffic:** implement a userspace forwarding path for every routed IP: UDP relay (including QUIC/443), TCP proxy/termination (tun2socks-class state machine: SYN/ACK, sequence/ack, windows, retransmission, teardown, MSS/MTU, IPv4/IPv6 checksums), and appropriate ICMP behavior, all over protected upstream sockets with flow state and limits. This is a separate project-sized capability with battery, correctness, concurrency, and testing costs; it is effectively full-tunnel forwarding for the selected IPs. It still does not intercept app DoH/DoT unless traffic stays on TCP/853/443 to those IPs and is intentionally blocked/proxied, which breaks legitimate HTTPS/DoT services on the same IPs.
- **Fail-fast-only handling (TCP RST / ICMP unreachable):** reduces silent timeouts but still disrupts legitimate services at routed IPs (e.g., Cloudflare/Google DNS IPs hosting HTTPS/DoH/DoT). That is not “non-DNS traffic stays outside VPN”; it is a deliberate blackhole with an error. It also does not capture encrypted DNS beyond the chosen IP list.
- **Operational problems:** resolver IP lists go stale; public resolver IPs host unrelated services; CIDR lists can over-capture; `localResolver` can capture LAN services; and routed IPs can overlap DoH/DoT endpoints. The only part of B that works without a forwarding stack is the same part A already provides.

| Criterion | Assessment |
|---|---|
| Captures some hardcoded resolver DNS | Yes, for routed IPs, if client uses plain UDP/53 (and assuming no local-address issue). |
| Preserves non-DNS traffic to routed IPs | Only with a full userspace TCP/UDP/ICMP forwarding stack; otherwise fails/blackholes (current defect). |
| Non-DNS traffic to routed IPs when forwarding is implemented | Forwarded, but still not captured as DNS; DoH/DoT on those IPs remains app-controlled unless blocked. |
| Complexity / battery | High if truly safe; project-scale; contradicts v1 non-goal ADR-017. |
| Honest product promise | At best “intercepts system DNS plus selected plaintext resolver IPs; may affect other traffic on those IPs unless forwarding is complete.” Hard to explain and test. |

**Verdict on B:** Not recommended for v1. If the owner requires hardcoded resolver capture, B requires a new ADR, explicit scope/budget for non-DNS forwarding or fail-fast disruption, and a full test matrix; it is not a documentation tweak. Current v2.0 is a broken B without the forwarding stack.

### Alternative C — Other architecture achieving interception without full-tunnel forwarding

**Candidates considered and disposition:**

1. **Port-selective routing via `VpnService.Builder`:** Not available. `addRoute`/`excludeRoute` operate on destination prefixes only; no port/protocol filter or per-port route API in Android 13 public API. `[VERIFIED PLATFORM]`
2. **Changing Android system DNS / Private DNS programmatically:** Not permitted for ordinary third-party apps without system/root privileges; the design itself requires never modifying system settings. `[VERIFIED PLATFORM / DESIGN]`
3. **Local loopback DNS proxy or socket binding:** Cannot capture the Android system resolver or other apps’ DNS without a VPN; cannot bind privileged loopback port 53/redirect system resolver on non-root Android; IPv6/DNS server selection is controlled by the platform.
4. **Per-app VPN / `addAllowedApplication`:** Still destination-prefix routing and captures all protocols/ports for selected apps; does not provide port-selective interception and adds UI/scope without solving the problem.
5. **HTTP proxy / `setHttpProxy`:** Only HTTP proxy configuration; does not capture arbitrary DNS or non-proxy-aware apps, and not a DNS routing solution.
6. **Full-tunnel VPN with tun2socks-like forwarding (`0.0.0.0/0`, `::/0`):** This is the general interception architecture, but it requires the userspace TCP/UDP forwarding stack the design explicitly excludes (ADR-017). It is not “without full-tunnel forwarding,” and even then app-embedded DoH/DoT cannot be transparently forced to the selected resolver without TLS interception (which must not be done).
7. **Root/system modifications or custom ROM:** Outside personal-use scope and not acceptable for a normal app on the owner’s A22.

**Verdict on C:** No viable non-root Android 13 architecture provides port-selective DNS interception without either (A) virtual-DNS-only routes or (B/full-tunnel) a forwarding stack. A is the only defensible v1 choice within existing scope and constraints.

### Comparison summary

| Property | A: virtual DNS only | B: resolver routes + safe handling | C: other |
|---|---|---|---|
| System resolver captured | Yes (subject to limitations/tests) | Yes | No viable non-root API |
| Hardcoded plaintext DNS captured | No | Some, by IP; needs list/routes | No |
| Non-DNS traffic to public resolver IPs | Unaffected | Safe only with full forwarding stack; otherwise disrupted | N/A |
| VPN-local DNS address conflicts | Must use distinct virtual DNS address; test | Same | N/A |
| Client TCP/53 | Not served in v1 | Still not served unless separately implemented | N/A |
| Complexity | Low | Project-scale if truly safe | Not viable |
| Honest scope | System DNS only; bypasses explicit | Difficult; captures adjacent non-DNS services risk | N/A |

---

## 5. Recommended routing model

### 5.1 Concrete v1 model (Alternative A)

**Core rule:** Only virtual DNS destinations enter the TUN. No real resolver IP or curated IP is ever a route.

**Recommended address layout (constants to validate on A22):**

- Local TUN address IPv4: a reserved synthetic address, e.g., `10.111.222.1/32` (or at minimum a tested address distinct from the virtual DNS address; avoid common LAN `10.0.0.2` if collision testing fails).
- Virtual DNS IPv4: distinct synthetic address, e.g., `10.111.222.3/32`; advertise it via `addDnsServer` and add only its `/32` route.
- Local TUN address IPv6 (when enabled): e.g., `fd00::2/128`; virtual DNS IPv6 `fd00::3/128`; advertise and route only `fd00::3/128`.
- Keep the exact constants configurable in one Kotlin/Rust constants location; do not spread them across docs/code. Confirm `addAddress` does not collide with LAN/phone addresses and that DNS packets reach the TUN.

**Builder invariants (v1):**

```text
setSession("AetherDNS")
setMtu(1500)
addAddress(localV4, 32)
if (ipv6) addAddress(localV6, 128)
addDnsServer(virtualDnsV4)
addRoute(virtualDnsV4, 32)          // synthetic DNS only
if (ipv6) {
    addDnsServer(virtualDnsV6)
    addRoute(virtualDnsV6, 128)     // synthetic DNS only
}
// NO addRoute for primary/fallback/localResolver/curated IPs
// NO default route (0.0.0.0/0 or ::/0)
// NO allowBypass()
// ipv6=false: explicit policy decision required (see 5.3)
```

**Upstream path invariants:**

- All upstream UDP/TCP/DoT/DoH sockets are created through `ProtectedSocketFactory`; `protect(fd)` is called strictly before `connect()`; if it returns false, the query/engine fails closed (`PROTECT_FAILED`); never fall back to an unprotected socket.
- `localResolver` addresses may be used as protected upstream/bootstrap addresses; they are **not** added to `Builder.addRoute` or `Builder.addDnsServer`.
- Do not resolve DoH/DoT hostnames via the system resolver; use configured bootstrap IPs only (existing design strength; retain).
- If `protect` fails, the engine must not silently route upstream DNS into TUN.

**Packet-path invariants:**

- Only UDP/53 to the synthetic virtual DNS addresses is served. Other protocols/ports to those synthetic addresses are not expected; count them clearly and document the narrow exception (or add a minimal fail-fast response later). Non-DNS traffic to real resolver IPs never reaches the TUN because no route exists.
- Apply the corrected MTU/payload limits from §5.2.
- Remove `curated-routes.json` and all curated route loading/validation from v1. Remove `curatedRouteIps` from builder logic and assets/build manifests.

**Product/security claim (v1):**

- “Intercepts DNS sent through Android’s system resolver while the VPN is connected and healthy. Apps that hardcode their own resolver IP, or use app-embedded DoH/DoT/DoQ, bypass AetherDNS. Client TCP/53 is not served. DNS-only mode is not a complete firewall/leak-prevention tool; OS always-on VPN + ‘Block connections without VPN’ is required for VPN-down blocking.”
- Never say “common resolvers are captured” unless B is deliberately implemented and tested. Never say “blocks all DNS leaks.”

### 5.2 MTU and DNS payload correction

- Keep TUN MTU 1500 for v1 unless a concrete need and tested underlying-path strategy appears.
- Maximum unfragmented UDP DNS payload: **1472 bytes IPv4** (min IPv4 header 20 + UDP 8), **1452 bytes IPv6** (40 + 8). Optional IPv4 options/IPv6 extension headers reduce this further; either reject/ignore options or use a conservative constant.
- Client input: accept only unfragmented DNS payloads up to the family maximum; reject/drop larger fragments as already specified; update the 4096 input limit accordingly (or document 4096 as a parser cap that cannot be delivered on the 1500-byte TUN).
- Response shaping: cap at `min(client EDNS payload or 512, family max)`; truncate at RR boundary with `TC=1` if larger; never write a packet larger than TUN MTU; never emit IP fragments. Update `NETWORKING.md` §7.2/§9/§11, `RUST_CORE.md` shaping/limits, and tests/fixtures.
- Keep upstream EDNS 1232 and internal UDP→TCP fallback for upstream `TC=1`; do not confuse upstream fallback with client TCP/53.

### 5.3 Explicit `ipv6` policy

- Default remains `ipv6=true` with dual-stack local TUN addresses and synthetic virtual DNS v4/v6 routes, so system DNS works on IPv4 and IPv6 and IPv6-only networks are supportable.
- For `ipv6=false`, choose one documented behavior:
  - **Recommended for DNS-only continuity:** call `allowFamily(AF_INET6)` so non-DNS IPv6 falls through to the underlying network; explicitly state IPv6 DNS is not intercepted/bypasses the VPN. This avoids silently breaking apps.
  - **Alternative:** keep IPv6 blocked (no `allowFamily`), but rename/document the setting as “Block IPv6 traffic” and remove any claim that non-DNS traffic always uses the underlying network. Do not present it as a minor DNS preference.
- Either choice requires A22 tests (IPv4-only, dual-stack, IPv6-only/NAT64 where possible) and no unverified promise.

### 5.4 Private DNS policy

Before M2 approval, decide and document one of:

1. Require/guide user to set Private DNS Off (or clearly document unsupported strict mode) and block/warn prominently if detection is available; or
2. Accept and support Automatic/Opportunistic behavior after A22 testing demonstrates correct resolution through the virtual DNS address; or
3. Treat strict Private DNS as an explicit incompatible OS mode, with UI guidance and no correctness claim while enabled.

Do not rely on a best-effort `Settings.Global` warning alone. Record measured A22 behavior in `NETWORKING.md` §15/§16 and `TESTING.md`. If strict Private DNS can bypass the VPN-selected upstream, disclose it alongside hardcoded-resolver bypasses; if it blocks resolution, disclose that as a failure mode.

### 5.5 What A removes from v1 scope

- `curated-routes.json` asset, its schema/CIDR validation, CI checks, and all builder wiring.
- Resolver/fallback/localResolver route generation.
- Product claims of “common resolver” capture and the associated UI/onboarding/FAQ wording.
- Any assumption that resolver IP routes are needed for upstream connectivity.

### 5.6 What A does not solve (must remain honest limitations)

- Hardcoded DNS sent to public resolver IPs outside the virtual DNS address bypasses the VPN.
- App-embedded DoH/DoT/DoQ bypasses the VPN (cannot be intercepted without TLS interception; not planned).
- Client TCP/53 is not served in v1; large-answer/truncated replies can still fail on TCP retry.
- VPN-down DNS falls back to underlying network unless OS always-on VPN + “Block connections without VPN” is enabled; the app only guides, never enforces.
- No DNSSEC validation.

---

## 6. Required documentation corrections

The following existing v2.0 documents must be corrected **before** M0 freezes contracts/assets/copy and before M2 scope approval. This review intentionally does not edit them.

| Document | Required corrections |
|---|---|
| `OWNER_DECISIONS.md` | **O-3:** change scope to virtual-DNS-only routes (Alternative A), remove active/fallback/curated routes, change copy from “intercepts system DNS and common resolvers” to system DNS only with explicit bypass list; note re-confirmation required before M0/M2. **O-5:** remove curated route list content/asset responsibility; `presets.json` only. Update consequences/reversibility text accordingly. |
| `DECISIONS.md` | **ADR-005:** replace current “option B / DNS-only mode” routing decision with virtual-DNS-only model; remove resolver/curated routes and correct guarantees; record the routing review finding and why current model is rejected. Update **ADR-016** (TCP/53 limitation implications with corrected MTU/Private DNS), **ADR-017** (remain no full-tunnel; B requires new ADR), relevant open items/assumptions (Private DNS, localResolver, curated list). Add/record a new ADR or amendment for this routing change if the document’s amendment protocol requires it. |
| `NETWORKING.md` | §1.1 TUN config: only virtual DNS routes; remove resolver/curated route text; change UI copy; §1.3 guarantee table (“Non-DNS traffic outside VPN” caveat for synthetic virtual DNS address; remove curated capture row/claim); §2/§3 clarify TUN fd/poll and virtual-only packet expectations; §7.2/§9/§11 MTU-based limits (1472/1452; remove 4096 achievable claim); §10 failure matrix (non-DNS to virtual address, no resolver blackhole; update limits/counters); §12 ipv6=false explicit behavior/allowFamily; §13 TCP/53 residual limitation wording; §15 Private DNS tested policy; §16 leak matrix (remove “common/hardcoded resolver captured” rows; system resolver only; note Private DNS/MTU/TCP limitations); §18/§19 remove curated route open item, update `localResolver` as upstream-only, update Private DNS open item/tests. |
| `ANDROID_INTEGRATION.md` | §2.3 start sequence and §2.4 TUN table: add only local TUN address(es) + virtual DNS address(es)/routes; remove resolver/curated loop; address constants distinct local vs DNS; no default route/allowBypass; explicit `allowFamily` or block semantics for `ipv6=false`; §2.6 network change notes for protected sockets; §2.10 protect/ordering already correct—retain and test; §2.11 IPv6; remove `curated-routes.json` asset references; resolve blocking vs non-blocking TUN fd description; §5.4/§6 references to assets/curated routes. |
| `ARCHITECTURE.md` | §1.2/§1.3 scope/non-goals/principles: remove “routed common resolvers” claim; §3 architecture asset list remove `curated-routes.json`; §4/§5/§6 flow/routing summary; §12 limitations update system-DNS-only, Private DNS, MTU/TCP, IPv6 toggle; ensure no doc says non-DNS to resolver IPs stays outside VPN. |
| `RUST_CORE.md` | Scope/non-goals: remove curated route handling; `tun` packet validation limits (virtual DNS only; MTU-derived max; reject/handle synthetic non-DNS); `transport` protect rules unchanged; `config`/assets remove `curated-routes.json`; fixed limits update 4096 to achievable family caps; tests/fixtures update. Specify TUN fd polling/nonblocking behavior. |
| `SECURITY.md` | §4.2 leak guarantees: system resolver only; remove “routed resolver IPs” capture unless clearly marked bypass; §6.1/§6.2 remove curated route asset and router-capture claims; clarify `localResolver` is protected-upstream-only and does not add routes; add/UPDATE risks (route blackhole, IPv6 block, Private DNS, MTU, virtual address collision); invariants/SI references as needed. |
| `TESTING.md` | Remove curated-routes asset tests/references; add tests for route builder invariants, no resolver/curated/default routes, virtual DNS distinct from local address, IPv6 `allowFamily`/block behavior, MTU 1472/1452 response/input, fragment drop, non-DNS to resolver IPs outside VPN, Private DNS Off/Automatic/Strict on A22, protected upstream network handover, LAN resolver no route, TUN fd blocking/nonblocking, and client TCP/53 truncation behavior. Update M2 gate checklist and A22 manual checklist. |
| `ROADMAP.md` | M0 frozen contracts/assets: remove `curated-routes.json` placeholder/structure; M1 persistence/assets/tests: remove curated routes; M2 Vpn builder/routes and acceptance: virtual-DNS-only, distinct local/DNS addresses, corrected MTU/IPv6/Private DNS, no curated consumption; M4/M5 limitations/risks/UI copy update; re-baseline if owner chooses B. Update risks R1/R10/R13/R14 and add route-blackhole/IPv6/MTU/virtual-address risks. |
| `README.md` | Update scope paragraph, explicit non-claims, architecture summary table, config/asset tables, O-3 summary, limitations/risk list, milestone descriptions, and “what it does not claim” to system DNS only, no curated routes, corrected private DNS/MTU/TCP/IPv6 behavior, and honest bypass list. |
| `BUILD_AND_CI.md` | Remove `curated-routes.json` from source tree/asset lists, tests, release notes/limitations if referenced; keep `presets.json` validation; ensure CI checks align with new routing tests (no route-builder regression, no curated asset). |

Consistency sweep requirement: after edits, run a repository-wide grep for `curated`, `common resolvers`, `resolver IP`, `allowBypass`, `default route`, `4096`, `MTU 1500`, `ipv6=false`, `Private DNS`, and `non-DNS` across all v2.0 docs; every remaining occurrence must be intentional and consistent with the chosen model.

---

## 7. New and updated risks

| Risk ID | Risk | Severity / likelihood (v1) | Mitigation / gate |
|---|---|---|---|
| RR-1 | **Non-DNS blackhole via resolver/curated/localResolver routes** (CP-1/CP-7): apps using HTTPS/QUIC/DoT/DoH or LAN services to routed IPs hang/fail. | High / high under current design | Adopt Alternative A; remove all resolver/curated routes; automated builder assertion + A22 non-DNS tests before M2. |
| RR-2 | **IPv6 blocked when `ipv6=false`** (CP-3). | High / high if setting used | Choose explicit `allowFamily` vs block policy; dual-stack default; A22 IPv4-only/dual-stack/v6-only tests. |
| RR-3 | **MTU/EDNS/fragmentation mismatch** (CP-4): oversized writes or truncation/TCP failures. | High / high for large DNS | Enforce 1472/1452 family cap; no-fragment tests; large-answer A22 tests; update all limits/tests. |
| RR-4 | **Private DNS overrides or breaks VPN DNS** (CP-6): strict/automatic modes may fail or bypass selected upstream. | Medium–High / unknown on A22 | M2 device matrix; explicit supported/unsupported policy; update warning/instructions; no unmeasured guarantee. |
| RR-5 | **Virtual DNS address same as local TUN address / LAN collision** (PP-1/PP-2): DNS never reaches TUN or `establish()` fails. | High / medium (unverified) | Distinct synthetic local vs DNS addresses; collision-resistant constants; A22 proof counters; test LAN scenario. |
| RR-6 | **TCP/53 truncation failures** (CP-5): clients retrying over TCP time out. | Medium / medium–high | MTU-cap corrections; internal upstream TCP fallback; real-client tests; document limitation or add later TCP support. |
| RR-7 | **Curated CIDR over-capture** (CP-7): broad/overlapping prefix blackholes unrelated traffic. | High / medium if B revisited | Removed under A; if ever revisited require host-only `/32`/`128`, reject broad/private overlaps, test. |
| RR-8 | **Protected upstream sockets/handover** (PP-4): DNS fails after Wi-Fi↔cellular or protected socket binds stale network. | Medium / medium | Protect-before-connect tests; network callbacks/flush; A22 handover test; consider explicit bind/underlying networks only with new ADR. |
| RR-9 | **TUN non-blocking fd misuse** (CP-8): busy loop or stop failure. | Medium / medium | Specify poll/eventfd/nonblocking handling; unit/host test and A22 stop/join timing. |
| RR-10 | **Documentation/copy drift** (current docs promise resolver capture and non-DNS outside VPN): user expectation, security review, release notes wrong. | High / certain until corrected | Complete §6 corrections before M0 contract freeze; consistency grep; release checklist. |
| RR-11 | **Private/owner resolver (`localResolver`) route capturing LAN** (CP-7/PP-6): router admin/NAS/DHCP-side services fail. | Medium / medium | Under A no route; test protected LAN upstream and coexistence with LAN services; update validation wording. |
| RR-12 | **IPv6-only/NAT64 behavior unverified** (PP-5): no DNS/v6 connectivity. | Medium / unknown | Dual-stack virtual DNS; test if network available; record residual risk explicitly. |

Update existing roadmap risk rows accordingly (especially R1, R10, R13, R14) rather than leaving duplicate or conflicting risk statements.

---

## 8. Tests required before M2 approval

No test results are claimed here; all of these remain to be executed. Host/CI tests gate code correctness; A22 tests gate platform assumptions and M2 acceptance. M2 approval should not occur until every **must-pass** item below passes or an explicit owner decision records the limitation and updated copy.

### 8.1 Automated unit/host tests (CI, before M2 implementation sign-off)

1. **Builder invariants (Kotlin/Robolectric or builder-recording test):** asserts builder contains only local TUN address(es), virtual DNS address(es), virtual DNS `/32`/`/128` routes; no route for primary/fallback/localResolver/curated IPs; no default route; no `allowBypass`; local and virtual DNS addresses are distinct; `ipv6=true` adds expected v4/v6 entries; `ipv6=false` behavior matches the chosen explicit policy (including `allowFamily` if selected).
2. **No curated route asset/path:** repository test/assertion that `curated-routes.json` is absent/unreferenced and no builder path consumes resolver-IP route lists; existing `presets.json` validation remains.
3. **Protected upstream ordering:** recording protector tests for UDP, TCP (future), DoT, DoH ensure `protect` called before `connect/send`; false return fails closed with no unprotected fallback. Verify resolver/fallback IPs can succeed via protected sockets even when no route exists.
4. **TUN packet codec:** IPv4/IPv6 UDP/53 virtual-DNS request/response, checksum tests, fragment drop, malformed headers, non-UDP/non-53 counter behavior, and explicit handling of non-DNS packets to the synthetic virtual DNS address (drop/fail-fast as documented; no forwarding assumed).
5. **MTU/payload boundaries:** IPv4 max 1472 / IPv6 max 1452; client EDNS 512..4096 shaping must cap at family maximum; response larger than limit truncates at RR boundary with `TC=1`; never writes > MTU; client input > family max/fragmented rejected; upstream `TC=1` internal TCP fallback still covered (M3 stub/fixture as applicable).
6. **Config/IP policy:** `localResolver=true` accepted for upstream validation but never routed; policy still rejects loopback/link-local/multicast/unspecified etc.; no route field/schema added accidentally. If `ipv6` field behavior changed, config validation/tests cover default and false.
7. **TUN reader stop/liveness:** host fixture/fake fd verifies non-blocking `poll`+eventfd or blocking-stop mechanism, no spurious CPU spin on empty reads, deterministic stop/join within design limit (≤2 s).
8. **No default/unrelated captures:** unit assertion that builder output contains no route with prefix length 0 and no resolver/curated entries; counters distinguish expected virtual-DNS drops.

### 8.2 A22 physical-device tests (must pass before M2 approval)

Run on the owner’s Galaxy A22 (Android 13/API 33, arm64) on Wi-Fi and cellular where applicable; keep logs/diagnostics and record results in the project record.

1. **System resolver capture (IPv4):** with VPN connected, ordinary app/browser resolution works; app diagnostics counters show DNS queries reaching the engine and selected upstream; verify virtual DNS address (not local address) receives the query. `[Must pass]`
2. **System resolver capture (IPv6, dual-stack):** with `ipv6=true`, A and AAAA lookups work on an IPv6-capable network; IPv6 DNS packets reach the TUN via the v6 virtual DNS route; IPv6 non-DNS TCP/HTTPS outside VPN works. `[Must pass when network available; record if unavailable]`
3. **Non-DNS preservation to resolver/curated IPs:** connect an app/browser to `https://1.1.1.1`, `https://8.8.8.8`, `https://9.9.9.9`, and test UDP/443 if practical (QUIC) and a DoT/853 attempt; all must behave as ordinary underlying-network traffic, not hang/blackhole; TUN counters must not count these IPs. `[Must pass — directly proves CP-1 fixed]`
4. **Virtual DNS address separation:** confirm `10.0.0.2`-style local address is not the same as the advertised DNS address; verify DNS packets actually arrive at the TUN and return replies (counters/instrumentation). Test a LAN where the phone or another host uses the local-address subnet to catch `addAddress`/route collision; if collision occurs, adjust constants. `[Must pass]`
5. **`ipv6=false` semantics:** toggle off; verify actual IPv6 behavior matches chosen documentation: either IPv6 non-DNS works and v6 DNS bypass is explicitly observed/documented (if `allowFamily`), or all IPv6 is blocked and the docs/UI say “IPv6 blocked.” Verify no silent contradiction with the leak matrix. `[Must pass after owner decision]`
6. **Large DNS / truncation / TCP retry:** query large TXT/DNSSEC/SVCB responses; test IPv4 and IPv6 clients/EDNS 4096; verify no TUN packet exceeds MTU; oversized responses are truncated at RR boundary with `TC=1` and no crash; observe real client TCP/53 retry timeout behavior, record occurrence/frequency and that Diagnostics/Help describes it accurately. `[Must pass]`
7. **Private DNS matrix:** with VPN connected and disconnected, test Private DNS Off, Automatic/Opportunistic, and a strict hostname; attempt IPv4 and IPv6 resolution; observe whether queries reach the engine/selected upstream, fail, delay, or leak/bypass; verify any warning is accurate; update docs with measured behavior and choose the supported-mode policy. `[Must pass before M2 approval]`
8. **Hardcoded resolver outside routes (honest bypass):** app/test tool sending DNS to an unrouted public resolver (e.g., 4.2.2.1 or another IP not in virtual routes) must bypass VPN via underlying network; verify documented behavior rather than accidental capture. Also confirm app DoH/DoT bypass is not broken by the VPN. `[Must pass for guarantee accuracy]`
9. **Local resolver as protected upstream:** configure a LAN/RFC1918 resolver with `localResolver=true`; verify DNS works through protected socket, no route is installed for that IP, and browser/HTTPS access to the same LAN device (e.g., router admin) is unaffected. `[Must pass if localResolver is supported in v1]`
10. **Protected upstream + network transitions:** start VPN, query DNS, switch Wi-Fi↔cellular, enable/disable airplane mode; verify queries recover, no upstream loop through TUN, protected sockets do not leak into VPN, and no plaintext fallback when an encrypted resolver fails closed. `[Must pass basic M2 behavior; expand lifecycle in M4]`
11. **Revoke/stop/fatal cleanup:** revoke VPN from system settings/another VPN; stop via notification; force engine failure if test hook exists; verify TUN closes, no orphaned DNS proxy, service state/error visible, and underlying DNS resumes (as documented); optionally verify OS always-on + block behavior on guidance path. `[Must pass basic M2 cleanup; always-on guidance M4]`
12. **TUN fd mode/readiness/stop:** verify engine reaches Ready only after reader/writer alive; idle VPN does not busy-spin CPU; stop completes within stated timeout; no crash on fd close/revoke. `[Must pass]`

### 8.3 Decision record required after tests

Record in `TESTING.md`/`OWNER_DECISIONS.md`/relevant ADR:

- chosen routing model (A, or an explicit new decision for B with its added scope);
- chosen `ipv6=false` behavior and test result;
- Private DNS supported/unsupported policy and measured A22 behavior;
- actual MTU/EDNS limits and TCP/53 observed limitation;
- confirmation that local vs virtual DNS addresses are distinct and collision-tested;
- confirmation that all resolver/curated routes are absent from builder and non-DNS traffic to public resolver IPs is unaffected.

---

## Final summary

**No — M0 cannot proceed without resolving the routing issue.** The current v2.0 DNS-only routing model is not sound: destination-prefix routes for resolver/curated IPs capture all non-DNS traffic to those IPs while the Rust TUN drops it, and `ipv6=false` silently blocks all IPv6; MTU/4096 and TCP/53 contradictions remain as well. M0 freezes contracts, assets (`curated-routes.json`), and scope that currently encode this model, so the routing decision and required documentation corrections must be settled first. This is in addition to the existing M0 blockers (owner approval of O-1/O-2/O-6/O-13 and confirmations of O-3/O-4/O-5/O-7/O-8); under the recommended Alternative A, O-3/O-5 scope text and all referencing docs must be updated and re-confirmed before M0 proceeds. No existing v2.0 document was changed by this review; only this `NETWORK_ROUTING_REVIEW.md` was created.
