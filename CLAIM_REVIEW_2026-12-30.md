# Claims of other reviews, checked on 2026-12-30

Reviewed against `794b1f3`: several pasted reports and four patch files
(`g2ray_718754c_patch1…`, `…patch2_native_go_hev`, `G2Ray-z14-c0128e8-profile-exit`,
`G2Ray-b311062-updater-review`). None of the patches was applied as a whole. Each claim was
checked in the source, and where possible with a test that fails without the fix.

No report contained an IP or DNS leak that is active with the settings in use.

## Right, now fixed

| Claim | What was wrong | Fix |
| --- | --- | --- |
| The updater can stop a server that is in use | It compared names case-sensitively, did not look again before it stopped, and counted a refused start as its own. Five new tests failed. | `CodespaceUpdater`: looks again before every start and stop. A confirmed start, a lost answer and a cancel count as its own (an own server left running uses up free hours); "somebody else starts it" does not |
| Encrypted lookups can leave through a bypass | With a bypass (for example `.ir`) and a "Private DNS" server that it matches, that server saw every name and the phone's own address. | `XrayConfigBuilder`: port 853 stays in the tunnel, unless a rule names the port or is about the home network |
| A paused download can stay on a dead connection | When the app's buffer is full and the connection dies silently, nothing asked the connection. In the test the app waited 19.5 s with a limit of 20 s; the limit in the app is 65 s. | Core: the silent connection is asked, and the download moves within seconds |
| The comparison of two slow connections is unfair | Both questions had the same time limit, so on a very slow line a working connection could be given up. | Core: the own question may take twice as long as the other one |
| A new interface forgets the underlying network | Android resets it whenever the VPN interface is rebuilt. No leak; it only tells other apps which network is below. | `G2RayVpnService` sets it on the builder |
| Others in the network can end a transfer | Five wrong tries from any device closed the offer for the short code. They never got data. | `DirectTransfer` counts tries from this phone only |
| A deleted standby account blocks the export | `validate()` refused the whole copy. | `AccountRepository` leaves the dangling entry out |
| Blocked names are answered with private addresses | The app tried 10.10.34.x as a gateway and lost time. | `SocketProtector` ignores such IPv4 answers. IPv6 stays unfiltered: networks without IPv4 need `64:ff9b::/96`. |

## Wrong, or handled already

- **IPv6 leaks with "IPv4 only".** Android gives an address family without address, route or DNS
  server an unreachable default route (`Vpn.makeLinkProperties`, checked in the Android 11 source).
  Only `allowFamily` would open it, and the app does not call that.
- **Later UDP packets keep the fake address.** The outbound handler swaps addresses in both
  directions. Five of five packets by name arrived and were answered.
- **`dns.disableFallback: true` closes a leak.** Xray has no fallback to the system's DNS here. The
  switch would leave only the fake DNS and break every real lookup.
- **Clients can reach the server's private network.** The pinned server core refuses private
  targets of VLESS clients by itself, and the config has a rule for it too.
- **A data race in `effectiveSystemDialer`, a leaking OCSP timer.** Nothing in the app writes the
  one or has the certificates for the other.
- **Update does not check the version, profiles need several UUIDs, the local port can clash.**
  The script gets the wanted commit and reports a different one; a Codespace accepts one UUID;
  the port is checked before the start.

## Would have made things worse

- `raceSockets` from 6 to 3: six was measured on the user's carrier, where half of the paths crawl.
- Blocking port 853 completely: breaks the phone's internet when "Private DNS" is set to a host.
- `metadataOnly: false` with fast DNS: adds a delay where the server speaks first.
- Port 8088 private by default: the app can no longer pair by itself.
- Accepting only `2000::/3` as IPv6: no connection in networks that have IPv6 only.
- The Worker giving up its second route check after 50 ms, even when the first one failed.
- `IPIfNonMatch` and DNS servers one after the other: slower, without a gain.

## Right, but left alone

Old logs are cleared by an update; the wake key is visible when a Worker is used; CI details; the
order of old measurements from another network. `check-pc-leaks.py` is out of scope (PC). Private
DNS over HTTPS cannot be told from a website, so a bypass that matches such a server still applies.

## Tests

App 1,143 of 1,143, Worker, script, update and Python suites passed, core fixtures passed in the AAR
build and the new ones also with the race detector. Two older core tests fail now and then on a
loaded computer: old and new core side by side under the same load both failed 8 of 32 and 15 of 32
times. The second one waited a fixed time; it now waits for the connection (1 of 32).
