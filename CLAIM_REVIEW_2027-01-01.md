# Review of an outside audit of a6b909c, 2027-01-01

Every claim was checked against the code. "Real" means it can happen, not that it was seen.

| Claim | Result |
| --- | --- |
| Switching accounts can stop the wrong server ("critical") | Real, but only if the active Codespace changes while the question is open or in the instant after the tap. The server of the question is now fixed; anything else is refused. |
| A replaced token is still used | Real, harmless (GitHub refuses it). The newest token is now used. |
| A set-up that ends after a switch reconnects the other account | Real. The set-up is kept, the other connection is left alone. |
| A failed command with "ready" counts as success | The server never answers like that. Only a clean end counts now anyway; asking again is free. |
| Meta's verdict or an old address can stay on the screen | Real, three ways (one lost lookup, a slow lookup, the VPN ending during the check). Fixed. |
| A refresh deletes the user's own routing rules | Real for rules that use the same exit or the same ports. Only the three generated rules are replaced now. Without WARP, rules that name it have to go, or the engine would not start. |
| WARP says "ready" without having seen the exit | True for one case: the page that tells the address gives no usable answer. Not changed: the app never shows the server's word, it asks for the address itself through the VPN and says what it sees, country included. |
| "OK" for IPv6 without an answer is unjustified | The verdict is right: Android hands all of IPv6 to the VPN or refuses it. The sentence now says what it is based on. |
| The reconnect after an update does not protect the seconds before it | True, and documented since a6b909c. Only Android's blocking does. |
| Help and README promise too much about Cloudflare | True. Lookups at public DNS servers and a silent Cloudflare are now named. |
| The phone has another build than the repository | True at that time: the new version had not been installed yet. |
| GitHub's terms do not allow this as a production service | True. Accounts can be suspended, and some were. |

## Found here, not by the audit: the update button went past the VPN

"Update all Codespaces" used the same connection as the requests that wake a stopped server. Those go past the VPN on
purpose, because they have to work when the tunnel is dead. For the update that meant: GitHub saw every saved account
together at the phone's own address, also with the VPN connected. Only the work inside the Codespaces went through it.

- All requests of an update now use the ordinary way, so through the VPN while it is on. If the VPN is off, the screen
  says what GitHub would see.
- The Codespace that carries the VPN was always reported as not updated. Now it is looked at, without any change, and
  counts as updated if it runs the newest version.
- The requests that wake, read or restart the one active Codespace still go past the VPN. GitHub sees the phone's
  address for that one in any case: the tunnel itself leads there.

## Found with the real button: one server was left running

On 2027-01-01 the button brought 13 of 13 Codespaces to the newest version in under ten minutes, and none of its
requests to GitHub left the phone outside the VPN. But one server that had been stopped before kept running afterwards,
which costs the account's free hours until the idle limit. GitHub mostly answers a start with the old state "Shutdown",
and the button took the start for its own only if a later answer repeated the very same time stamp.

- Every start that GitHub accepts now counts as the button's own, unless the server was already up.
- If a server that was stopped before really is left running, its line says so.

## Two more outside reviews, of 64bd1b3

One came with 24 tests, 12 of which failed here as well. The other lists 206 open points, most of them from its own
earlier rounds. Every new claim was checked; what the earlier parts of these notes already answered is not repeated.

### Right, now fixed

| Claim | What was really wrong | Now |
| --- | --- | --- |
| The update can leave the VPN | True. It began inside, but if the VPN ended halfway, the rest of it went on at the phone's own address. Android's blocking does not help: it never covers the VPN app itself. | An update that began inside the VPN ends with it, its helper program included, and asks nothing more, not even for the cleanup. |
| Every account asks about the repositories of the others | True, if a repository was behind the app: its clear "behind" was taken for no answer, and the next account asked again. GitHub could tell from that which accounts belong together. | A repository is asked about only by its own account. Only the publisher's is open to all. |
| "Newest version" although the last check failed | True for the Codespace that carries the VPN. | A failed check withdraws the earlier one. |
| "Newest version" although the restart is still due | True: files and container were compared, not whether the old server still runs. | The check inside the Codespace names a restart or rebuild that is due, and it does not count as updated. |
| A server somebody else started is stopped | Only right for a start that never left the phone (no connection). | That gives no right to stop any more. |
| "Cancelled" hides "may still be running" | True. | Both are shown. |
| A cancel in the first instant leaves the button stuck | True, hardly possible by hand. | Fixed, also for the exit address. |
| A yes for one server reconnects another | True, if the other one had Cloudflare already. | Refused, like everything else that is not about the server of the question. |
| A set-up goes out without the VPN | True, if the VPN ended while the question was open. | Refused. |
| Meta's verdict is shown for another server | True, if the VPN changed servers during the check. | "Check again". |
| The trial is in the US, the running exit is not | Never seen: both use the same registration and the same server address. But nothing looked at it. | The server compares the country of the running engine as well and otherwise goes back to the exit from before. |
| A later question does not wait for a restart | Half right: time was mostly enough, because every question takes a while itself. | Later questions wait for the end. |
| WARP repair: one bad look can be 10 minutes old; endless restarts | The first is true. The second would need a page that opens through no WARP engine at all; not seen. | A good look in between counts, and a restart needs a second engine that opens that page. |
| The leak check says "OK" without knowing the phone's country | True without a SIM card and with a clock set to UTC. | "CHECK". |
| The leak check does not notice another server | True for a change of the account: it compared a field that the VPN never sets. | It compares the account. |
| A refused start after an app update is silent | True. It needs a battery restriction. | A notification says that the VPN is off. |
| README contradicts itself about the VPN's Codespace | True. | Corrected. |

### Wrong, or worse than what it replaces

- **The "regression" in 64bd1b3: stop only with proof from the time stamp.** That is what left a server running, seen
  with the real button. GitHub mostly does not repeat the stamp. Two devices that start the same server in the same
  seconds look alike in any case.
- **`ForceIPv4` instead of `UseIPv4`.** Measured with the server's own Xray 26.10.31: unknown names and names with
  IPv6 only fail within 0.15 s either way.
- **No WARP repair while somebody is connected.** Then it would never run for the person who needs it.
- **The repair takes up to 203 s and is killed after 150 s.** That adds up limits that cannot all be reached: if WARP
  takes its whole time to answer, nothing is restarted. Killed halfway, the supervisor starts the engine a minute later.
- **A replaced token must stop the action.** The newest token of the same account is used.
- **IPv6 without an answer is not "OK".** See above: Android's own routes are looked at.
- **The app should insist on the US.** The server insists on its own country. A server in the UK must stay usable.

### Right, but left alone

- Changing the exit address while the VPN runs on the standby goes back to the main Codespace, which may have to wake
  up first: about a minute without internet, nothing gets past the VPN.
- The button knows only its own profile's VPN. Whether another profile uses a server cannot be told from inside it
  reliably: its own checks look like traffic.
- The parts about the PC, the unused Worker, a release build, splitting the package and a second program for WARP.

## Checks

- App: 1,211 of 1,211 tests (17 new since 64bd1b3), lint and package without errors.
- Server: 247 of 247 behaviour checks, static checks and ShellCheck. On a fully loaded computer one of them failed first:
  its helper process lived for 30 seconds, less than the check itself took. It now lives long enough.
- The new rule handling on a copy of a real server's config, with that server's own jq 1.6 and Xray: the config it has
  today does not change, own rules stay, and Xray accepts the result with and without WARP.
- The update script's tests and the command that the app sends for a new exit address ran on Linux, in a temporary
  folder of a real Codespace: the first question is answered at once, the next one waits for the end, and the command
  runs only once.
