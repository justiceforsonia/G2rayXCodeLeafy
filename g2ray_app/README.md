# G2Ray Client

**Compatibility update, 13 November 2026:** the Codespaces tunnel's normal
start, config and recovery paths are available; the temporary blanket startup
block has been withdrawn. Existing authenticated Worker/direct-GitHub wake and
Android profiles remain compatible. This is a network hobby project, not a
full-time VPN service or free-account rotation tool. A local source edit does
not change an installed app or restore a suspended GitHub account. See the
[current compatibility status](../README.md#compatibility-status).

This is the Android Studio project under `g2ray_app/` in the
`G2rayXCodeLeafy` repository or your fork. Open this directory as the project root.

An Android full-device VPN client for personal testing with G2Ray instances running on GitHub Codespaces.

The app can wake/check your Codespace through either the shared Worker or GitHub's
Codespaces API, import local VLESS subscriptions, and start an Android `VpnService`
backed by the official XTLS `libXray` Android wrapper.

## Usage

1. Open the app and navigate to **Settings**.
2. Add the exact GitHub **Codespace name**.
3. Choose a wake method per Codespace:
   - **Auto** (recommended): use the shared Worker first, then contact GitHub
     directly if the Worker is unreachable.
   - **Worker**: use only the shared Worker URL and wake key configured in the
     shared Worker screen.
   - **GitHub**: use no Worker. Paste a GitHub token with Codespaces read and
     Codespaces lifecycle admin write permission.
4. Import your G2ray VLESS config by pasting the `vless://...` URI.
5. Keep **Settings > Connection settings > Engine** on **Auto** unless you are
   comparing engines, then return to Home.
6. Tap **Start VPN**. The app probes the selected route before waking the
   Codespace, so an already-working route does not wait on a control plane.
7. Approve Android's VPN permission prompt.

Connection options and their information buttons are under **Settings > Connection
settings**. Each config's **Share** button offers Copy link and an offline QR.
The import screen also scans individual or all-config QRs. Select an account
on Home to switch Codespaces without deleting saved profiles. Usage is a local
estimate; GitHub billing is authoritative. The G2Ray Quick Settings tile can
start or stop the selected VPN. Domain and app bypasses intentionally route
matching traffic outside the tunnel. HTTPS to the exact hosts used for
connection checks remains tunneled for covered apps so a direct reply cannot
verify a failing VPN.

Wake setup is optional for an imported profile whose server is already running.
Start VPN tries that profile directly even when no Worker or GitHub token is
configured. Automatic server wake requires a configured wake method only when
the server actually needs recovery.

### Importing multiple Codespaces

The import screen has its own Codespace destination selector. Choosing a target
there does not switch the active VPN account or move its credentials. Import
only the selected destination's configs; a mixed selection is rejected without
partial writes, and the error stays beside the import action.

Canonical `app.github.dev` SNI/Host values must identify the exact Codespace, not
merely contain its name. The hostname identifies a Codespace, not its GitHub
owner. Custom fronts with no recognizable GitHub origin require explicit
binding confirmation. That confirmation cannot override an identified,
different Codespace. After a successful import, Settings shows the destination's
profile list; Home keeps its previous active selection until you change it.

Changing an account's Codespace name does not rewrite its existing VLESS links.
Startup and automatic backup selection recheck recognized Codespace identities
against the account's current name. A conflicting selected profile remains
Blocked with a configuration error. Import or select a matching config, then
use Retry VPN. Old links remain saved for repair; explicitly bound custom
fronts without a recognized origin remain compatible, not authenticated.

### Quick connection check

With G2Ray connected, open **Settings > Connection settings > Check connection**.
This one-off check runs two requests per destination through the current Android
VPN network, including two 256 KiB test bodies. It does not inspect browsing,
change a route, start a workspace or turn on event logging. Copy timings to
compare a fast and slow run on the same route and carrier. A reused sample
requires actual connection reuse. A missing phase is shown as a dash, not zero.
Times are from the client's perspective; FakeDNS and proxy negotiation can
move real upstream work into TLS or the header wait. A partial HTTP 200 is not
a completed download. A direct routing rule may suppress the download test.

### Automatic setup

Add the Codespace name (or its URL) and a GitHub token for that account. Nothing
else is needed. The app then does the following by itself:

1. It starts the Codespace if it is stopped, and waits until it answers.
2. It pairs and downloads every config of the Codespace. The Codespace accepts
   either the owner's GitHub token, which it verifies with GitHub, or a key that
   is derived from one of its own config links. So one manually imported config
   is enough as well.
3. The scanner looks up GitHub's regional gateways and the saved addresses,
   measures them from the phone's own network, adds the good ones as new configs
   and selects the best. It runs again when the physical network changes.

Configs are listed from best to worst, Codespaces from newest to oldest. A
running VPN is never interrupted: changes to existing configs wait until it
stops. The token is sent only to GitHub and to the Codespace's own HTTPS port.

**Unpair** in Configs switches automatic pairing off for that Codespace, and
**Get configs now** switches it on again. On the server,
`bash g2ray.sh --config-sync disable` or `--config-sync forget-public` turns the
offer off permanently, and `G2RAY_AUTO_SETUP=0` stops the first start from
creating a config.

### Manual pairing with a QR

The regular all-config QR and manual import still work offline. The public TLS
port remains 443. WebSocket uses the workspace's 8443 forwarded hostname unless
the export declares a different `ws_port` (1024-65535, distinct from sync).
When using a custom WS port, set `G2RAY_WS_PORT` consistently, regenerate the
export and update both ends. Custom fronts remain manual.

A QR is only needed for a custom sync port or without a token. Use
**22 > Android pairing QR** in a private Codespace terminal, or:

1. In the workspace run `bash g2ray.sh --config-sync enable`. This creates a
   private key under data and verifies a loopback listener on port 8088.
   `--config-sync status` checks the listener. To change the port, set
   `G2RAY_SYNC_PORT` consistently for these commands and future starts.
2. No port is published by this command. For remote phone testing, the matching
   HTTPS forwarded port must reach this process without a GitHub login redirect.
   Making a port public exposes the handler to the internet. Only opt in on a
   workspace you control; check the listener and remove forwarding after testing.
3. In a private terminal run `bash g2ray.sh --config-sync pair`. The QR and URI
   grant read access to configs. Never post them, share a screenshot or put
   them in a repository. In the matching account's **Configs** (or **Pair or import
   configs**) choose **Pair with a QR instead** and scan the QR. Alternatively paste
   the code via Import and tap **Parse Configs**. Check the workspace,
   ports and counts. Disconnect before applying changes and tap **Apply sync**.
4. **Auto-sync new configs on app open** starts checked for a new pairing. You
   can turn it off before applying or later in Configs. It checks only the
   selected paired account on app open or selection, normally at most once every 15 minutes
   within the process. On a Quick Settings launch it waits for the verified
   primary tunnel while the app is visible. An unavailable host can be checked again after one
   minute. There is no periodic job. New profiles are added at once; replacements
   and removals wait until the VPN stops. A scanned QR is always shown for review first. Use **Sync account** in Configs or **Sync all paired accounts**
   in Settings for a manual refresh. Apply or cancel an existing preview first.
   Staged results stay in memory only.
5. **Unpair** forgets the phone's pairing and leaves its routes intact.
   `bash g2ray.sh --config-sync rotate` revokes the old code (pair again).
   `bash g2ray.sh --config-sync disable` revokes access and stops the local
   listener; remove the port forwarding separately. Enabled sync resumes on
   subsequent successful headless starts.

GitHub can reset public ports to private on restart. For an explicitly
published, verified sync listener on 8088 only, use
`bash g2ray.sh --config-sync remember-public` in that Codespace to opt in
to restoring its visibility on successful headless starts. This is separate
from pairing. The listener must first pass a local key challenge. The opt-in
is ignored on other workspaces and ports. Use `--config-sync forget-public`
before making it private again. If the registration disappears, startup tries
one short-lived loopback forward to re-register 8088 and checks the result.
If GitHub refuses, check the Ports tab and the workspace policy. A failed
sync does not block the VPN or clear saved profiles.

### Moving everything to another G2Ray

**On the same phone**, for example from the main to the work profile:

1. In the G2Ray that has everything: **Settings > Send to another G2Ray >
   For me: everything**. It shows six digits, also in a notification.
2. In the other G2Ray: **Settings > Receive from another G2Ray**, type the
   digits, tap **Add everything**.

**On another phone** in the same Wi-Fi or hotspot: tap **Receive**, then
**Scan from another phone**, and scan the QR code that the sender shows.

**Anywhere else**: **Send > Save as file**, move the `.g2raybackup`, and open it
with **Receive > Open a backup file** and its code. Keep file and code apart.

An empty G2Ray becomes a copy, including settings. Otherwise new Codespaces,
configs, tokens and pairings are added to the matching accounts, and nothing
already saved there is lost; its selection and settings stay. Receiving the same
setup again changes nothing. The receiving app's VPN must be disconnected.

The data holds the actual GitHub and Worker credentials and VPN configs. It is
always encrypted (AES-256-GCM, random 160-bit key). The key travels in the QR or
file code; on the same phone the six digits request it. An offer closes after
ten minutes, after **Done**, or after five wrong codes. Device timings,
diagnostics and Android settings are not included. Android VPN permission,
Always-on and lockdown must be set on the new device. Android 17 can block
connections between profiles; use the file there.

### Sharing with somebody else

Several people can use the VPN at the same time. The best way is one pair of
Codespaces for each person: every account has its own free hours, and a restart
by one person does not interrupt the other.

1. Install the same G2Ray package on the other phone.
2. On your phone: **Settings > Send to another G2Ray > For somebody else**. Tick two
   Codespaces that you do not use yourself. The first becomes the main server there,
   the second its standby.
3. On the other phone: **Receive from another G2Ray**. In the same Wi-Fi or hotspot
   scan the QR code. Otherwise use **Save as file**, and send file and code on
   different ways.
4. There, turn on **Always-on VPN** and **Block connections without VPN** and run the
   leak check.

Only the chosen accounts, their configs, pairings and GitHub tokens are sent. Your
other accounts, the shared Worker and your settings (they name your apps and websites)
are not. The other phone can then start, update and repair its servers by itself. A
GitHub token allows more than the VPN, so give it only to somebody you trust. To end
it, delete the token of these accounts on GitHub, create a new one for yourself, and
replace the key of the server (`bash g2ray.sh generate --new-uuid`, then import its
configs again).

Both can also use the same Codespace. Then they share its speed, its address and its
free hours. **Share** on a config gives only the VPN connection, without a token. It
works in other VLESS/XHTTP apps as well, but cannot start a stopped server.

**Update all Codespaces** never cuts off somebody who is connected. It installs the
files, and the server runs them after its next start. **New address** does restart
the server for everybody, and says so first.

### Exit address

The card "Exit address" on the first screen shows the address websites see.

- **Codespace** is the server's own address. It changes only with a restart of the server.
- **Cloudflare** sends websites on from the server through Cloudflare WARP. Only lookups at
  public DNS servers leave the server directly, and if Cloudflare is silent, the server uses
  its own address until it is back. Neither ever uses the phone's. The first
  choice sets it up on the server (about a minute) and needs a saved GitHub token. From
  then on Meta AI always uses it, in both settings. Changing it does not need a disconnect
  and works with Always-on VPN and blocking.
- **Check Meta AI** opens meta.ai in Android's browser component and says whether Meta
  refuses the address. Everything the check stored is deleted afterwards. Android never blocks
  the VPN app itself, so the browser runs in a process of its own (`:probe`) that is tied to
  the VPN's network: once the VPN ends, nothing in it has a connection. That process ends
  with the check, and a browser crash does not touch the VPN. If the page gets stuck, a new
  browser asks once more after 20 seconds.
- **New address** restarts the server (about two minutes without Internet) or, with
  Cloudflare, asks for another Cloudflare address (about a minute). It asks first whenever
  the server has to restart, also if Cloudflare is chosen but this account's server does not
  have it yet. If the active Codespace changes or the VPN ends before that, also while the
  question is on the screen, nothing happens.
- **Find an address Meta AI accepts** repeats check and new address, at most three times,
  because restarts count as activity on the GitHub account. It asks the server first: with
  Cloudflare set up, by any device, it takes a new Cloudflare address and restarts nothing.

An address cannot be chosen freely; neither GitHub nor Cloudflare offers that.

### Local proxy for other apps

**Settings > Connection settings > Local proxy for other apps** is off by
default. When on, the connected VPN also accepts SOCKS5 and HTTP proxy
connections at `127.0.0.1`, port **27431** or the one you choose. For Telegram:
SOCKS5, server `127.0.0.1`, that port, no user name or password. It follows the
same DNS and routing rules as the VPN and also works for apps excluded from it.
If another app already uses the port, the VPN connects without the proxy and the
screen says so. Any app on the phone can use an open port.

### Blocking traffic outside the VPN

Start VPN hands connection ownership to the service immediately, without a
UI-side ping/wake preflight. Capture is installed before settings/native/wake
waits. Repairs retain the capture interface; terminal errors stop forwarding
and show **Blocked** with **Retry VPN** and **Disconnect VPN** controls. They
must not silently restore the phone's direct Internet exit.

A small second process (`:keeper`, `vpn/TunKeeper.kt`) holds another handle on
the VPN interface. If the app's main process dies, the interface therefore stays,
traffic waits in it, and the service starts again and goes on with the same
interface. Before, Android removed the interface at once and did not restart the
service, so every app used the real address until G2Ray was opened again.
OS blocking remains necessary: it alone covers an update or force stop of G2Ray,
the seconds before the VPN is up after a reboot, and apps that choose the network
card themselves. `scripts/leak-lab` shows each of these cases with packets.

Open **Settings > Connection settings > Android VPN protection**, select G2Ray in Android's VPN settings,
then enable **Always-on VPN** and **Block connections without VPN**. Both are
system-controlled settings: the app cannot silently enable them. A work profile
has its own two switches. On Android 10+, Home shows a warning with a button to
these settings while the VPN runs without blocking; older versions show
**Check Android settings**, not an unverified protection claim.

**Settings > Connection settings > Check for IP and location leaks** asks through
the VPN, like any other app, which address and country websites and calls see. It
also lists what no VPN hides: the phone's time zone and language, the country of
the SIM card and mobile network, and location that is switched on.

A successful manual Codespace wake does not start VPN or verify its data path.
While Blocked, wake updates preserve the service warning until an actual VPN retry.
Network transitions cancel obsolete prompt and periodic health requests.
A surviving core is verified before replacement; a stopped core can retry
early on a usable new network without bypassing a server Retry-After.

Android's always-on start restores the currently selected saved profile, including
after a normal app Stop cleared the previous session cache. On Android 10+, the
app defers an always-on Stop request to the system settings rather than closing
the interface behind Android's policy. Change or disable always-on in those
settings when you intentionally want to disconnect.

Installing a new version of the app ends its VPN in every profile of the phone.
G2Ray connects again by itself, unless you had pressed Disconnect or another VPN
app took over. Until then, apps in a profile without **Block connections without
VPN** go out with the phone's real address, so close them before an update.

Full-device routing is different from being undetectable: a datacenter exit,
accounts, cookies, browser characteristics, and granted location permissions can
still identify you or suggest VPN use. See the [leak-protection review and
acceptance checklist](../IP_LEAK_PROTECTION_2026-10-16.md) for Android, Windows,
WebRTC, IPv6, and failure-case checks. These checks have not yet been accepted on
your phone with OS blocking enabled.

### Custom routing rules

With the VPN disconnected, open **Settings > Bypass routing > Import rules**.
Paste an ordered JSON array, select **Preview**, review or toggle the entries,
then select **Use rules**. Turn on **Use custom rules** and select **Save
routing** to use them on the next connection. Previewing and editing do not
activate rules. Existing apps' exclusions and simple bypasses are independent.

```json
[
  {"domain":["*.example.ir","geosite:category-ir"],"outboundTag":"direct","remarks":"Regional sites"},
  {"ip":["geoip:private","geoip:ir"],"outboundTag":"direct"},
  {"domain":["geosite:category-ads-all"],"outboundTag":"block","enabled":false},
  {"network":"udp","port":"443","outboundTag":"block"}
]
```

Actions are `direct`, `proxy`, or `block`. Rules match in array order. The
VPN's intercepted DNS and tunnel-verification requests stay on their built-in
paths. First-match rules take precedence over the simple domain bypass and
default transport rules; unrelated traffic still uses the VPN.
`*.example.ir`, `**.example.ir`, and an escaped leading wildcard normalize
to `domain:example.ir` (the apex and subdomains). `full:` matches one
hostname; `keyword:` matches a substring. Unknown fields or selectors fail
validation rather than broadening a rule. IP rules match address destinations;
the app does not add routing-time DNS lookups to turn every domain into an IP.

The available bundled lists are `geosite:private`, `geosite:category-ir`,
`geosite:category-ads-all`, `geoip:private`, and `geoip:ir`. They work offline;
see [routing data provenance](app/src/main/assets/g2ray-routing/NOTICE.txt).
Direct traffic uses the phone's network and local public IP. Protocol matching
depends on what Xray can identify; it cannot classify every encrypted flow.

### Direct GitHub wake

Direct mode uses GitHub's authenticated Codespaces REST API from the phone. Use
a classic token with only the `codespace` scope: it can wake a Codespace and
also update it (**Settings > Update all Codespaces**). A fine-grained token with
**Codespaces: read** plus **Codespaces lifecycle: write** is enough for waking,
but updating with one has not been verified. The token is stored in the
app's encrypted preferences and is never sent to the Worker.

The direct API confirms the Codespace lifecycle state, then the VPN verifies the
actual forwarded VLESS route. `Available` from GitHub alone is not treated as a
healthy tunnel; route settling, port exposure, and Xray startup can still take
time. Direct mode is a control-plane fallback, not a way to bypass GitHub quota
or Codespaces routing.

OAuth Device Flow is intentionally not required by this app. It would require a
separately registered GitHub OAuth app and client ID, which would make setup less
portable rather than simpler.

## VPN Engine

- **Auto** is the default. It tries Xray's native TUN path first to avoid the
  extra HEV userspace forwarding hop, verifies the full route, and falls back
  once to HEV if the native packet path cannot become healthy.
- **HEV** keeps the choice explicit for testing. It uses loopback SOCKS between
  HEV and Xray and exposes true VPN TUN upload/download counters. Its SOCKS
  handshake is pipelined, because HEV 2.17.1 otherwise delays every new
  connection by 200 ms.
- **Native** uses Xray's Android TUN inbound directly. It is the default Auto
  data path. When Android exposes per-UID counters, the app shows an explicitly
  approximate rate for it; those counters can include small control-plane bytes
  and are not a tunnel-only benchmark. If the counters are unavailable, the UI
  says so instead of inventing a number.

Physical-device tests found retained-connection idle stalls in Native and a
HEV screen-off case. Fresh connections still worked. Both engines now use
bounded wake/reverification, and Native also has a coarse physical-byte stall
hint; neither is a guarantee of stall-free idle resume. See the
[verification record](DEVICE_VERIFICATION_2026-10-12.md).

The bundled core carries ten changes for browsing and app responsiveness:

- It connects its three shared edge connections in the background and replaces
  them before they run out, so page loads rarely wait for a new TLS handshake.
- New streams go to the connection with the least traffic instead of a random
  one. While downloads or uploads occupy the three, it opens more, six at most,
  so a page does not wait behind a video. A socket holds at most 64 KB of unsent
  data, so pages stay usable while a photo is being sent.
- Mobile carriers spread connections over several paths, chosen by the phone's
  port numbers, and downloads on some of them crawl for as long as the connection
  lives. Six sockets on different paths start at once and the first one wins. The
  core then tests each new connection with 16 small answers (about 27 KB). When
  the packets arrive in the wrong order, it replaces the connection, moves running
  downloads, and prefers ports next to those of a good connection from then on.
- While the server or the carrier refuses or breaks connections at once, all waiting
  requests share one attempt, at most one second apart, instead of opening six
  sockets each again and again. Disconnect also ends requests that still wait.
- With a server built from the same source, a connection that only crawls while
  several things use it is noticed as well. When a small request waits much longer
  than usual, this connection and another one get the same tiny question at the same
  moment. If this one needs more than twice as long, waiting requests are repeated and
  downloads continue on the other one. When both are slow, the line or the website is
  the cause and nothing changes. Meanwhile new requests avoid a connection that owes
  an answer.
- With a server built from the same source, XHTTP connections survive the edge.
  GitHub ends every response after 300 seconds, and a silent one after 100. The
  app moves each download before that, or continues at the exact byte after a
  cut or a network change, and resends uploads that got no answer. An empty frame
  every 40 seconds keeps quiet connections open. Older servers keep working, but
  their long connections still drop.
- With such a server it also notices a connection that died silently. After two
  quiet seconds during a transfer or an unanswered request it sends a probe, and
  after three more without any reply it continues elsewhere. That also covers a video
  that was paused while its connection died. While the kernel
  reports that the other end still confirms data, the line is only slow and the
  connection stays. A dead one is reset, so that the system does not deliver its old
  requests after the return. The HTTP/2 health check alone needs 35 seconds.
  While nothing at all arrives, as in a lift or tunnel, requests that just started also
  wait up to 45 seconds for the line instead of failing after 8.
- GitHub's edge can also freeze a single download while its connection goes on. A
  download that stops for three seconds in the middle of a transfer continues on a
  new request. That costs one small request when the website had just finished.
- GitHub's edge limits requests (1,500 per minute and port on each gateway) and
  answers 429 above that. Such a request never reached the server, so the app
  repeats it after a short pause, with any server, instead of dropping the
  connection.
- With seamless failover, the selected route carries new connections while it
  works. A backup takes over when the selected route fails its check, or when two
  checks in a row are much slower (over 1.5 times the fastest plus 200 ms). Before,
  each connection went to whichever route had answered the last tiny check a few
  milliseconds faster, so the selection hardly mattered.
- In Native mode (which Auto tries first), blocked QUIC is refused at once, so
  YouTube and similar apps switch to TCP without a timeout. This is off only while
  a custom rule asks for UDP 443 itself, and HEV mode does not have it.

It also fixes two faults of Xray itself that `scripts/leak-lab` brought up:

- After a stop, Xray still wrote late answers to the number of the closed VPN handle.
  Android gives that number to the next file, so a packet could land in the app's
  settings file. Android then reads that file as empty, and all accounts are gone. The
  core now has a handle of its own and writes nothing once it is closed.
- In HEV mode the whole app crashed when a program hung up before the answer to its
  UDP request. Without Android's blocking that also exposed the real address.

Both engines use a 1500-byte Android VPN MTU. The physical network and the
Codespaces edge still determine the final latency and throughput, so compare
them on the same phone, network, and VLESS profile before choosing one.

Three compatibility switches are available beside the engine selector and apply
to the next connection:

- **Fast DNS** is on by default. Xray answers DNS locally from a bounded FakeDNS
  pool and recovers the original hostname at both the Native and HEV ingress. The
  Codespace then resolves the name. This removes one proxied DNS exchange from
  each new hostname: 9 of 9 sites opened 0.34 s sooner on the measured mobile
  line. The addresses stay valid when the app restarts its core. Some apps may
  retain fake addresses after the VPN is stopped; turn it off if post-disconnect
  networking behaves incorrectly.
- **IPv4-only compatibility** is off by default. It removes IPv6 consistently
  from Android's VPN interface, Xray's native TUN, and HEV. Android then blocks
  IPv6 instead of letting it bypass the VPN. Use it only when a network or app
  repeatedly stalls on an unusable IPv6 path. With dual-stack capture and
  seamless failover, the client can keep one IPv6 alternate for the tunnel
  hostname if the selected physical network returns one and a runtime slot is
  free. IPv4 stays first. This does not change destination DNS or server egress.
- **DPI compatibility (experimental)** is off by default. It fragments the TLS
  startup writes and uses native Go TLS to help routes blocked by SNI/DPI. It is
  a reachability fallback, not a speed mode, and may slightly increase connection
  setup time. Leave it off whenever the normal profile works.

Imported VLESS links may also carry PattNG/v2rayNG-compatible `fm` (FinalMask)
and `cs` (cipher-suite) query fields. The app validates and preserves them;
`cs` is accepted only with the `unsafe` native-Go TLS fingerprint because uTLS
fingerprints override cipher selection.

XHTTP links can also carry an `extra` JSON object. The app validates its syntax
and preserves it for VPN connections, delay tests, and discovered edge variants.
Different tuning objects remain separate transport templates, so seamless
failover does not silently mix tuned and untuned profiles. When a Codespace link
has no `extra`, the app applies the same measured upload settings the server
exports; links to other hosts are left alone. The server's current schema-2 Android
bundle preserves this field exactly as direct links do. Only the separately
named `.legacy.json` bundle omits it for older clients. Core-specific settings must still be
accepted by the bundled Xray version, and throughput improvements need phone-side
measurement rather than an assumption.

### DNS and delay measurements

By default the VPN captures the IPv4 and IPv6 default routes, intercepts ordinary DNS
traffic sent to port 53, and sends the built-in DNS-over-HTTPS requests through
the VLESS route. This prevents the common DNS leak where an ISP resolver sees
the domain names you look up outside the encrypted tunnel. It is strong
protection, not an absolute guarantee. Hard-coded DNS-over-HTTPS and DNS-over-TLS
destinations are still subject to full-device routing; selecting another resolver
does not by itself bypass the VPN. This app does not enable Android's bypass API.
User-configured app exclusions and direct routing rules deliberately send the
matching traffic outside the proxy, except encrypted lookups on port 853, which stay in the
tunnel unless a rule names that port. Device/OEM behavior, boot, process death, Private DNS, and
network transitions still require packet-level acceptance with OS blocking enabled.
The app does not claim DNS protection is a replacement for a security audit.

Home **Quick scan** uses one bounded real route sample per saved config and is
intentionally fast. Modern libXray builds test up to five tagged configs in one
batch and retry only failed entries against alternate 204 endpoints; older
cores fall back to the sequential path. A successful one-sample result is
marked provisional. Partial failures remain attached to the result and do not
qualify that config as a verified live standby. The
per-config real-delay action uses three samples and reports median, p95, and
jitter. These measurements are from the phone and therefore reflect the
user's actual ISP path better than Codespace-side route probes, but they are
not throughput tests.

**Auto-optimize routes** is enabled by default. It scans only while the VPN is
stopped and the selected Codespace was last known ready. The usual cooldown is
30 minutes; a newly confirmed wake can permit an earlier scan. It starts only when
the Codespace is known to run: after a confirmed wake, a successful Ping, or a VPN
session that ended with a verified route. It combines
the server-exported IPs with bounded system, Cloudflare DoH,
Google DoH, and a small curated set of Google EDNS Client Subnet views for the
exact dial hostname (TLS name for numeric endpoints). Discovery is scoped to
the hostname and port. Only answers on the matching DNS chain are used;
aliases are not saved as new dial hosts. Positive DoH results can be reused in
memory on the same network up to the shortest DNS/HTTP lifetime or five
minutes, whichever comes first. No discovery runs on VPN startup.

An automatic pass considers at most 12 generated configs and tests up to 30
total, confirming up to five finalists. Both automatic and manual Optimize
require a majority of repeated requests to pass before saving a new route.
Manual Optimize measures all valid saved profiles without switching selection.
Automatic passes run
bounded 384 KiB download and 64 KiB upload samples on the current route, the
nearest edge and the strongest other challenger when their saved samples are
stale; manual Optimize tests up to three candidates. The nearest edge is the one
with the shortest plain TCP connect from the phone: with a distant Codespace a
small request takes equally long over every edge, but downloads can fail over a
far one. The last measured route rates are visible beside each
config and contribute to selection together with median, tail latency, jitter,
failures, and hysteresis. A full-batch failure does not change saved health.
This improves route coverage and phone-side route choice; the bounded samples
are comparative signals, not a speed-test or throughput guarantee.

**Seamless route failover** is enabled by default. The live primary pool is
limited to three distinct endpoints, including the selected route when it
resolves. Only profiles with the same account and transport template compete
for those slots. Older untuned links and WebSocket alternatives cannot crowd
out tuned XHTTP backups. Recent successful measurements take priority;
eligible unmeasured endpoints can fill spare slots. Recent download failures
exclude optional routes on that network, not an explicit user selection.

With multiple primary endpoints, Xray probes them concurrently every 20
seconds using a small HTTPS request. New connections stay on the selected route
until it fails that check or is much slower twice in a row. A route that dies
silently is therefore replaced after up to 25 seconds. This does not measure sustained throughput or move a running
download between exits. Disable the switch for a single primary endpoint
without observatory probes. Separate service recovery handles total failure.

A silent route can also mean that the phone has no signal, in a lift for example.
So the app first asks up to 12 saved gateways, outside the VPN, whether any accepts a
connection. If none does, it keeps the core running, so that open connections
continue when the signal is back, and waits up to 60 seconds. After that it makes
one repair and then only watches for the return of the line.

The foreground service keeps the selected profile across failures. If the live
route stops responding, it performs bounded local recovery, then wakes and
polls the Codespace through the configured control plane before rebuilding the
tunnel. Worker and direct-GitHub control-plane sockets used by the foreground
service bypass the VPN so a dead data tunnel cannot block its own recovery. If a
direct GitHub wake only reaches `Available`, the service continues bounded route
verification while Codespaces forwarding settles. If control-plane readiness
times out, the app tests a bounded set of imported alternate profiles, reserving
capacity for an alternate transport as well as different edge addresses.
A successful backup becomes the selected profile for the next connection.
Returning to the app re-verifies a healthy route and restarts or repairs a stale
core without changing the foreground service to non-sticky mode. HEV expires a
truly idle TCP mapping after five minutes so an app reconnects instead of
reusing a stale local flow. The outer VLESS socket starts TCP keepalive after 25
idle seconds and retries every 15 seconds to help retain short-lived mobile
carrier NAT mappings. This favors idle-resume responsiveness over minimizing
radio wakeups.
Route re-verification and upstream TCP payload checks detect a dead shared
tunnel. HEV's displayed TUN counters still include packet headers and local
TCP control packets; those packets are not proof of Internet connectivity.
Only payload read from SOCKS can extend the health-check grace period, and even
that grace is finite: repeated failed health quorums eventually request recovery.
Transient recovery failures retain the user's desired-connected intent and
retry with capped backoff instead of stopping permanently. Authentication,
configuration, and quota errors need user action. Explicitly pressing Stop
clears sticky recovery state and cancels scheduled retries.

Start VPN cancels background route optimization and waits for its native probe
to finish safely. A process-wide runtime lease also prevents Android Always-on
startup from overlapping a temporary scan core. A blocking native ping can still
take its bounded timeout; cancellation does not unsafely kill the native thread.

Importing the exact same VLESS URI again reuses the existing stored profile
instead of accumulating duplicates and discarding its measured delay history.

## Production Core

Unit tests can compile without `libXray.aar` so UI, storage, Worker wake, and
config tests run on any development machine. Installable debug and release
builds require the official Android AAR and matching
`app/libs/libXray.properties`:

1. Install Go 1.26.10, Python, Android command-line tools, and Android NDK
   28.2.13676358. The build script pins `gomobile` and `gobind` to the same
   tested `x/mobile` revision, prevents upstream `@latest` replacement, and
   attests both tools again after the build. It also removes local source paths
   and nondeterministic linker build IDs so clean builds are byte-reproducible.
2. Build the AAR:

```powershell
.\scripts\build-libxray-aar.ps1
```

The default build is pinned to the libXray commit recorded in
`app/libs/libXray.properties`. Override it only after a different commit passes
the real-device production matrix:

```powershell
.\scripts\build-libxray-aar.ps1 -LibXrayRef "<tested-libxray-commit-sha>"
```

3. Confirm `app/libs/libXray.aar` and `app/libs/libXray.properties` exist. The
   build script records the exact commit, Go version, mobile-tool revisions,
   controller-, observer-, measurement-, XHTTP-concurrency-, XHTTP-close-error,
   WebSocket-integrity-, and VLESS-cancellation
   patch hashes, plus the AAR SHA-256. The XHTTP backport fixes upload buffer
   ownership and concurrent response-body ownership without changing the core
   version or transport tuning. The builder runs focused byte-integrity and
   lifecycle fixtures; CI repeats them under Go's race detector.
   The WebSocket patch preserves final-frame bytes, honors the existing handshake
   deadline and closes failed TLS sockets. The VLESS patch interrupts canceled
   retries without changing the live retry schedule for uncanceled requests.
   Functional-debug and release builds
   reject a missing, stale, mismatched, or Java-API-incompatible core, and
   release builds also verify every bundled HEV ABI against its pinned metadata.
4. Configure a real release keystore outside the repository. Release tasks
   refuse to create a publishable artifact without all four variables:

```powershell
$env:G2RAY_RELEASE_KEYSTORE = "C:\path\to\release-keystore.jks"
$env:G2RAY_RELEASE_STORE_PASSWORD = "<store-password>"
$env:G2RAY_RELEASE_KEY_ALIAS = "<key-alias>"
$env:G2RAY_RELEASE_KEY_PASSWORD = "<key-password>"
```

Keep the keystore and passwords out of Git and CI logs. The release signing
configuration is read only from the process environment and is never written
to the project.

5. Build the pinned HEV JNI libraries for every supported Android ABI:

```powershell
.\scripts\build-hev-tun.ps1
```

The HEV build is pinned to stable tag `2.17.1`, targets Android API 24 to match
the app's `minSdk`, and verifies the Android API note in every generated native
library before it replaces the bundled binaries. The app also verifies HEV's
boolean start/stop/runtime JNI contract and the five-field payload-stats patch
hash so an API-incompatible native upgrade cannot silently produce an unusable
APK. The first four stats fields retain their original meaning. On Linux,
`bash scripts/test-hev-payload.sh` builds the pinned engine in a temporary
directory and tests synthetic TCP versus actual SOCKS payload without a phone
or a privileged TUN device. It also stops and restarts the engine with half-open
and established TCP sessions, checking the patched lwIP shutdown cleanup. CI
runs this Linux fixture separately from Android source checks. Neither check
is Android device acceptance.

6. Build and test the app:

```powershell
$env:JAVA_HOME='C:\Program Files\Android\Android Studio\jbr'
$env:ANDROID_HOME="$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
.\gradlew.bat testDebugUnitTest assembleFunctionalDebug lintDebug
.\gradlew.bat connectedDebugAndroidTest
.\gradlew.bat bundleRelease
```

`assembleDebug` and the `assembleFunctionalDebug` convenience task both require
a verified `libXray.aar`, verified HEV binaries for every supported ABI, and the
pinned native-build contract. This prevents Android Studio from producing an
installable but nonfunctional VPN APK. Coreless development remains available
through unit-test tasks. Publish only the signed release AAB.
Use the release Android App Bundle for distribution so stores deliver only the
phone's ABI instead of a universal APK containing all native architectures.
Follow `PRODUCTION_TEST_MATRIX.md` before describing a build as production-ready.

## On-device Network Verification

The ordinary instrumentation suite checks packaged native loading and config
startup without contacting a real proxy server. `LiveVpnDeviceTest` is a separate,
opt-in check of the full Android VPN path, not just the local SOCKS listener.

Select a working saved profile, grant VPN permission in the app, stop VPN, and
connect one test phone. The Codespace must already be available. This test uses
the saved profile without printing its link or credentials, starts and stops
the service, and does not change the persisted engine preference. It transfers
2 MiB down and 64 KiB up, checks three HTTPS endpoints before and after background
idle with both a retained connection pool and fresh sockets, and verifies real
HEV receive counters. Each phase requires two of three endpoints to complete
within six seconds; an eventual 200 response after a long stall does not pass.
This is a regression ceiling, not a latency guarantee. It consumes mobile data.

```powershell
.\gradlew.bat :app:connectedDebugAndroidTest `
  "-Pandroid.testInstrumentationRunnerArguments.class=com.g2ray.client.vpn.LiveVpnDeviceTest#selectedProfileCarriesTrafficAndRecoversAfterBackgroundIdle" `
  "-Pandroid.testInstrumentationRunnerArguments.liveVpn=true" `
  "-Pandroid.testInstrumentationRunnerArguments.engine=hev" `
  "-Pandroid.testInstrumentationRunnerArguments.idleSeconds=300"
```

Repeat with `engine=xray_native` to check Native independently. Without
`liveVpn=true`, the test is skipped. The repository's root Android CI compiles
these tests and runs unit tests and lint; it does not claim phone, long-video,
network-handoff, or long-session coverage.
The optional `transport=ws` or `transport=xhttp` runner argument selects an
already-saved profile on the same edge and account, without changing the saved
selection. It fails if no matching profile exists. Sanitized connection IDs and
HTTP protocol names distinguish retained connections from new ones. Wake the
phone before an awake baseline; the test reports whether the device is interactive.

Use `resumeVpnActivity=false` to resume traffic without reopening the VPN UI.
For a bounded continuous-stream check, select
`LiveVpnDeviceTest#selectedProfileSustainsPublicEventStream` with `liveVpn=true`,
`livePublicEventStream=true`, and `smallProbesOnly=true`. It uses one HTTPS
connection to Wikimedia EventStreams, requires two minutes of complete events,
caps the response at 8 MiB, and records timings but not event contents. It does
not need an additional public port or an AI account. It measures stream delivery,
not model response time or completion of a chat request.

Separate opt-in checks exercise the real Start VPN action, direct wake, and
protected recovery while VPN is active; see [the test matrix](PRODUCTION_TEST_MATRIX.md).
The [13 October device follow-up](../DEVICE_RECOVERY_FOLLOWUP_2026-10-13.md)
records the verified recovery-socket fix and the still-failing retained-flow cases.

## Notes

- Generated configs and wake secrets are private. Do not publish them in a repository.
- The VPN routes full-device IPv4 and IPv6 traffic through Android `VpnService`
  unless IPv4-only compatibility is enabled.
- Xray socket protection is registered through `libXray` so the tunnel's own upstream sockets do not loop back into the VPN.
- If the selected profile or upstream network cannot handle some IPv6 destinations, Android will still send those packets into the VPN instead of leaking them outside the tunnel.

This client improves control-plane recovery and full-device lifecycle handling,
but it cannot make the underlying Codespaces/Xray data path inherently faster
than another client using the same VLESS profile and core. For real-money
trading, emergency work, or other high-stakes traffic, use a paid provider with
an uptime/latency SLA and a tested failover; Codespaces suspension, quota,
public-port routing, mobile radio changes, and ISP loss remain outside this
project's control.
