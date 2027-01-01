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

## Checks

- App: 1,194 of 1,194 tests (8 new), lint and package without errors.
- Server: 247 of 247 behaviour checks, static checks and ShellCheck. On a fully loaded computer one of them failed first:
  its helper process lived for 30 seconds, less than the check itself took. It now lives long enough.
- The new rule handling on a copy of a real server's config, with that server's own jq 1.6 and Xray: the config it has
  today does not change, own rules stay, and Xray accepts the result with and without WARP.
