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

# Second round, against 12d8698

Three patches (`G2Ray-z15-794b1f3-tested`, `…-12d8698-tested`, `…-12d8698-recovery`) and an audit
with 136 findings. The audit looked at `794b1f3`, so part of it was fixed already. None of the
patches was applied; four points were taken over in a smaller form. None of the claims turned out to
be a leak.

## Right, now fixed

Each has a test that failed before.

| Claim | What was wrong | Fix |
| --- | --- | --- |
| The start of a stopped server is sent twice | GitHub shows the old state for some seconds after it accepted a start. The recovery that follows the early start then sent a second one, which GitHub can refuse with "too many starting at the same time". | `GitHubCodespaceCoordinator` remembers an accepted start for 10 s. A lost request is repeated at once, as before. The patch waited for two more status reads in that case, which is slower exactly when the line is bad. |
| Backup gateways that lose requests rank too high | The order of the backups ignored lost samples, the list that the user sees did not. | `persistedRouteScore` passes the stored counts |
| The leak check calls an address without a country good | Behind a carrier's NAT the phone does not know its public address, so only the country could tell. | `LeakCheck` says CHECK |
| A direct rule that names the private group twice counts as public | Lookups at a home DNS server went into the tunnel. | `RoutingRules` removes every mention |

## Wrong

- **Deleting an account breaks every later export.** `commitState` drops the pairing of an account
  that no longer exists.
- **The updater can overwrite newer commits when a download fails.** Tried with two repositories: the
  push is refused as a whole and the newer commit stays.
- **`core.Dial` keeps the core locked.** Without sniffing the dispatcher returns at once and dials in
  its own goroutine.
- **`dialQuickest` never ends after a cancel.** Its dials end with the context, and then it returns.
- **The transfer can be read by anybody in the network.** They get data encrypted with 160 random bits
  and never the key.
- **`onLost` makes the VPN look offline while networks change.** This callback reports a loss only when
  no other network is left.
- **Error answers of GitHub are never closed.** Retrofit reads them completely and closes them itself.
- **Automatic pairing deletes good links of another UUID.** The server accepts one UUID.
- **HEV misses length checks.** Both are there in 2.17.1; packets that are too short are dropped.
- **The cancel button of the update keeps the phone awake.** The service ends itself at once.
- **`G2RAY_AUTO_UPDATE` runs unsigned code.** It is off unless somebody sets it.
- **A stop is saved too late.** If the app dies in between, nothing restarts the VPN, because the second
  process holds no interface any more.

## Would have made things worse

- Leak check bound to the VPN: a routing fault would no longer show up. It must behave like any app.
- One common time limit for both questions when connections are compared: a crawling connection
  could stay on a slow line.
- No port change while a connection exists: a leftover connection of GitHub's forwarder could keep a
  private port private, while the script reports success.
- Not stopping a server when the answer to its start was lost: it would use up free hours.

## Right, but left alone

- **Both phone profiles can share a server, and one can stop it.** The app stops only a server that it
  started itself, about 80 s before. The other profile loses it only if it began to use it in that
  time. It then starts it again, about a minute without internet, blocked and without a leak. Never
  stopping it would cost free hours at every change.
- Tokens are readable on the pages "Edit" and "Keys". This is by design since the first version.
- The leak check has no DNS test. The way of lookups was checked with recorded packets instead.
- Very small races in the core (two requests in the same microsecond after five minutes of silence).
- The Worker, which none of the accounts uses, and `check-pc-leaks.py` (PC).

## Compared with 718754c, b311062 and 794b1f3

Searched by name in the app and the server script: no function, setting, server option, file or test
is missing, except the quick connection check, which the leak check replaced. No named default was
changed. The idle limit is 89 minutes everywhere.

## Tests of this round

App 1,150 of 1,150 and lint, server behaviour 237 of 237, static, hosting policy, exit location, app
update, update script, Python and Worker suites passed. The new start test passed 40 times in a row.
The core did not change. Nothing of this round was tried on a phone or against GitHub yet.
