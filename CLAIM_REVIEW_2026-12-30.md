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

# Third round, against 6a6697e

Reviews of the exit address, the Meta AI check and WARP: a patch with 25 files and two sets of reports.
Checked with the source of Xray v26.10.31 (the version on the server), a release build of the app, a
separate engine on the real server, and tests that failed before each fix.

## Right, now fixed

| Claim | What was wrong | Fix |
| --- | --- | --- |
| WireGuard ignores `domainStrategy` | Worse than claimed. Asked for a **name**, WARP looked it up at an IPv6 address that the tunnel cannot reach. Tried on the server: 11 of 11 requests failed after 10 s, with the fix 15 of 15 answered in 50-90 ms (the first one in 0.5 s). Ordinary apps on the phone send addresses, so Meta AI worked; the local proxy sends names and did not. | `targetStrategy: UseIPv4` on the outbound: the server's own DNS answers |
| Release builds cannot back up or move the setup | A shortened release build renamed the constants of `ExitRoute`; Moshi looks them up by name. The installed package is not shortened and was not affected. | A keep rule for every enum of the app, and the build check now covers all saved classes, not only `model` |
| The Meta page can get past the VPN | The request filter does not see service workers, WebSockets and redirects. Android never blocks the VPN app itself. | The browser runs in its own process `:probe`, tied to the VPN's network before anything opens, as Android's own login page for public Wi-Fi does |
| A browser crash ends the VPN | True: without a handler Android ends the whole process. | Same process split, plus the handler |
| "New address" restarts a server without asking | With Cloudflare chosen under one account, another account's server without WARP was restarted at once. | The card asks whenever a restart will really happen |
| An unclear status leads to a restart | A lost answer counted as "no Cloudflare". | Only a clear "off" or a server that is too old does; the search also stops if another Codespace becomes active |
| One device deletes the answer another one waits for | Every command removed all earlier results. | Only those older than 10 minutes |
| The old registration ends too early | It was removed at Cloudflare before the engine had changed to the new one. | Removed afterwards. Whether the engine takes the new config is tested first, on a copy, so the app hears "too old" |
| A trial engine can stay behind | If the command was cut off, it kept running with the key, and held the lock of all later commands. | It ends with the command, its folder is deleted, and it no longer gets the lock |
| A missing client ID is accepted | The word `null` is valid base64 for three wrong numbers. | Refused, like impossible addresses, ports and keys |
| WARP can offer another country | Possible, it was only shown. | An address in another country than the server's own is refused and nothing changes |
| A start that GitHub drops is never repeated | An early start held back the next one for the whole recovery, not for 10 s. | It is sent again after 10 s |
| A cancel right before the start is taken for a lost answer | The app would then stop the server. | Checked directly before the request |
| A suspended account hides updates | Only the first saved token was asked for the publisher's version. | Every token is tried |
| Updates or searches can overlap after a cancel | A cancelled run still stops servers. | A new one waits until the old one has ended |
| The pairing token could go to a corrected name | The account can be edited while GitHub answers. | It goes only to the name that GitHub confirmed |
| Leak check mixes two connections | Possible if the server changes during the check. | "The connection changed during the check. Try again." An old result disappears with the server it was about |
| Keys in diagnoses | No report contains them today. | They would be blacked out now |
| The filtered lock test uses the wrong process number | True, only in the test. | Corrected |

## Wrong

- **`sockopt.domainStrategy` uses the system's DNS.** It asks Xray's own DNS (`LookupForIP`).
- **A background Bash child can enter under its parent's lock.** No background job of the script asks for
  that lock. The proposed rule ties it to one process number and would shut out foreground subshells.
- **The update service cannot start in the background.** The VPN's foreground service runs in the same process.
- **A search result can be shown for the wrong address.** The next step replaces that line at once.
- **Valid keys can lock themselves out of the config server.** They are checked before the limit.
- **"Four commits pushed" is false.** It is right from 5c65a79; six counts from an earlier one.

## Would have made things worse

- **Leak check bound to the VPN.** Rejected for the third time: it must behave like an ordinary app, or a
  routing fault stays hidden.
- **Recognising Meta's refusal by its English text.** The page follows the language of the phone. The mark
  `ECTO_GEO_REFUSAL` does not. A bare `isAllowed:false` no longer counts, that part was right.
- **Every address outside the US is a failure.** The project also serves people with other servers.
- **Never stopping a server whose start went unanswered.** It would use up free hours.

## Better ways that were considered

- Swapping WARP through Xray's API instead of a restart: saves 2-5 s, but opens a control port in the engine.
- Asking Meta from the server: Meta answers only real browsers, curl always gets a 403.
- Dropping the second process that holds the VPN interface: blocking was switched off by hand twice, and
  then only this process keeps the real address hidden after a crash.
- A US server of one's own would end the changing addresses and the 89 minutes. It costs money every month.

## Right, but left alone

- After "forget public access", a resume starts the local service again. Public access stays off (tested).
- Tiny races in the core, only after minutes of silence and no worse than upstream Xray.
- OkHttp 4.10 to 4.12: no fault of ours is fixed by it.

## Tests of this round

- App: 1,176 of 1,176 and lint. With the old code put back, exactly the 9 cases with new checks failed.
- A last look at this round's own changes found two mistakes in them, both fixed with a test that fails on the
  version before. After a lost or refused start the pause before the next one was skipped as well, and GitHub
  refuses starts that follow at once. And a config copy of an interrupted WARP command, readable only for the
  server's own user, stayed in `data`; old ones are swept now.
- Release build with R8: `Codespace` and `Cloudflare` keep their names, the wider build check passes, 44 of 44
  tests of the build logic.
- Server: behaviour 241 of 241, static 67, hosting policy 11, exit location 10, Python 71, Worker. In the last
  run of the behaviour suite one deadline test stopped its part on the overloaded PC: its helper had not
  written anything within the one second it gets. It passed 5 of 5 without that load, and so did the tests
  after it. The WARP, lock and update cases also passed on the Codespace's own Linux, in a temporary
  folder. The old server code fails the three WARP cases.
- Emulator with Android 16 and packets recorded: the real Meta page was read and its refusal recognised
  (the PC left through Australia that night). Browser process killed: "no clear answer", VPN still
  connected. Browser crashed: the same. VPN stopped while the page loaded, twice: the check ended within
  0.1 s, no packet for Meta outside the VPN, and the browser process was gone.
- Not tried: this version on a phone, and the real Meta page with "accepted" in this version (only sample
  pages in the real browser component; the line was too slow for the detour through the server).

# Fourth round, against 279deb6

One review with a patch of tests (six for the app, one for the server) and no fixes. All its tests were run.
It names nine problems "confirmed", seven of them "High". Every place it points at is real. None of them
shows the phone's address, as the review says itself. How likely each one is, is another matter.

## Right, now fixed

| Claim | What it meant in practice | Fix |
| --- | --- | --- |
| Success is reported although the restart failed | True. "restarting=yes" counted as done after 5 s. Websites were read again afterwards, so the text on the screen was right, but the server was remembered as set up. | The app asks for the result of the same command until the server confirms it. Only then is it saved |
| A failed change replaces the old identity | True, with little harm: the new one had been tried and the next start would have used it. | If the engine kept its old config, the old identity comes back and the new registration ends. If the config already has the new one, both stay together |
| Status says "ready" while the engine is down | True. It looked only for the word in the config. | Ready needs this very identity in the config and an engine that answers |
| A change of account or a disconnect during the address lookup still stops the server | True, within a window of a few seconds. The server of the question was stopped, not another one. Without a VPN nobody would have started it again. | Both are checked again right before the change |
| Up to three stops if the VPN never notices the first one | True, but only if GitHub accepts a stop and the server runs on. | The search ends there and says what is known. The wait is 150 s now, because a slow stop must not look like none |
| An exit in another country is accepted if the own country is unknown | True. It needs Cloudflare's trace page to fail directly while it works through WARP. | A second source is asked. If both fail, nothing changes. An existing exit in another country is replaced when Cloudflare is chosen again |
| A user's own rule for `vlessRoute` 1 is deleted | True. This app uses that number, so such a rule is unlikely, but it is not ours to delete. | Only the rules this script writes are replaced |
| Silence over IPv6 counts as protection | Half right. Silence is the normal and wanted result, because Android gives IPv6 to the VPN or refuses it. But that was assumed and not looked at, and an error page counted as silence. | "OK" now needs Android's own route table to show it (`::/0 unreachable` on the phone, whose mobile line does have IPv6). Any answer without an address is a "CHECK" |
| Meta's old refusal stays on the screen after a disconnect | True. | It goes with the VPN. Reasons such as "the VPN stopped" stay, and so does the result if a single lookup gets lost |

## Not adopted as proposed

- **IPv6 without an answer is always "not tested".** Then every protected phone would show an open point for
  ever, and nobody would read it any more. The proposed test asks for exactly that.
- **Always put the old identity back.** If the config already has the new one, the next start would go back
  and forth, and the registration in use would be ended.
- **Block meta.ai and the Cloudflare route while WARP is down.** The server's own address takes over then. It
  is in the same country and is not the phone's. Blocking would only cost connections.
- **A fixed "US only" setting.** The exit has to be in the country of the server, and the server is in the US.
  A second setting could only contradict the first.
- **Never stop a server whose start went unanswered.** Rejected in the third round as well: it uses up free hours.
- **End the Meta check when the VPN is only "blocked".** Its process has no other network, so it cannot leak.
  It ends by itself without a clear answer.

## Notes on the review itself

- "I reproduced three shutdown requests" happened in a test with a made-up server, not on GitHub.
- "GitHub Actions: no runs" is intended. The account stays quiet, all suites run here.
- The backup file of the last round needs the older ones, that is right. There is a complete one now.
- Its server test compares files byte by byte, which fails on Windows, because `jq` writes other line ends there.
  Compared by content, all four of its checks pass now. Its five tests of the exit address pass unchanged, the sixth asks for the IPv6 rule refused above.

## Tests of this round

- App: 1,180 of 1,180 and lint, plus the five exit tests of the review, word for word. With the old code
  exactly the 6 cases with new expectations failed.
- Server: behaviour 244 of 244, static 67. The old code fails all four new or changed WARP cases. Those and the lock
  and clean-up cases also passed on the Codespace's own Linux. Two parts of the suite had to be continued on
  the busy Windows PC in these two rounds, each time for a reason outside the project's code.

## Found on the phone afterwards, by no review

"New address" with Cloudflare ended with the server's own address, and it stayed so. The server said "ready".

- Cause: Xray keeps one UDP port towards Cloudflare as long as it runs. That one got no answer at all: 12
  handshakes in a minute, none answered, still so after 15 minutes. A second engine with the same
  identity, on another port, got through at once. "ready" was judged by that second engine.
- What it meant: nobody saw the phone's address. The server's own address in the US took over, which is the one
  Meta may refuse.
- Fix: the server asks through its running engine, the way the app does. `renew` and `enable` start the engine
  again, up to three times, until websites see Cloudflare, and otherwise say that they do not. The supervisor looks
  every five minutes. The app no longer calls the server's own address a "new address".
- Tests: 3 new ones for the server (247) and 1 for the app (1,181). On the real server the supervisor found the
  fault and repaired it by itself, 2 minutes and 27 seconds after its start.

The same button on the phone then showed that this was not enough. Measured on the server:

- About one port in five never gets an answer from Cloudflare (10 of 46 new ports at two entrances, asked four
  times each). A port that works keeps working: 90 of 90 questions in four minutes. So a new engine is a new
  draw. The entrance 162.159.193.10 never answered here and now comes last.
- Right after its start, an engine sends everything into a silent port, and the question dies there. The first fix
  took that for "nothing is known" and said "ready". Now the same question is asked without Cloudflare: if that
  gets through, Cloudflare is the silent one.
- The supervisor's repair stopped after one new engine, which has the same risk. It now goes on, up to three.
- Trying a new address on one silent port took about 45 seconds, as long as the app waits. Now it moves on after 5.

After a cold start of the server, its engine and the first new one both got a silent port. The supervisor went on to
the third, which got through, 2 minutes and 32 seconds after the start. The phone was not cut off meanwhile.

"Check Meta AI" gave no clear answer after 45 seconds in 2 of about 30 checks, where 5 seconds are normal. The line was
fine: 287 of 287 single requests answered within 1.6 seconds. Most likely one connection of the browser got stuck; it
could not be provoked again. Now a new browser with new connections asks again after 20 seconds (1 new app test, 1,182).

## Updating the app ended the VPN for good

Seen on the phone on 2026-12-31: after an installation, main and work profile were connected again at once, because Android's
always-on setting is on there. A third profile without that setting stayed without VPN, and its apps used the phone's
real address without a word.

- Cause: Android ends every process of an app that it replaces, the one that guards the VPN interface included. Only
  always-on starts the VPN again.
- Fix: the new version is told about its own installation and connects again (`AppUpdatedReceiver`), unless the user
  had disconnected, never connected, or another VPN app took over. It works from the first update onwards, because the
  wish is stored by the old version and the message goes to the new one.
- Measured with packets on an emulator (Android 16, a slow one), each time a real installation over the connected app:

| Installed over 9d2eedd or itself | VPN 25 seconds later | Went past the VPN |
| --- | --- | --- |
| 9d2eedd, the version before | none | from the installation to the end of the run |
| this version | back 8 and 17 seconds after the installation, a website answers through it | until then, nothing afterwards |
| this version, always-on and blocking | back, started by Android, the interface opened once | nothing at any time |
| this version, after "Disconnect" | none, as wished | everything, as without any VPN |

- What stays: nothing of an app runs while Android replaces it. Those seconds are covered only by **Block connections
  without VPN**. In a profile without it, close the apps before an update.
- Tests: 4 new ones (1,186).
