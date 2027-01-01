# G2rayXCodeLeafy

Xray transport research, a server control panel, and an Android VLESS client.

## Intended Use

This is a personal network hobby project for developing and testing a
**Codespaces-based VPN/proxy tunnel** and its Android client. It is not intended
to be used as a full-time VPN, a commercial VPN service, or a public subscription
service. Codespaces remains the intended experimental environment; a VPS
migration is not the goal of this project.

Experiments should be user-initiated, tied to an actual development or testing
task, and stopped when that task finishes. Examples include reproducing an idle
connection failure, comparing XHTTP and WebSocket behavior, or verifying upload
integrity. This describes intended use, not a claim that the current code
enforces a test-session time limit or that GitHub has approved the workload.
Occasional use alone does not establish that a particular session meets
GitHub's development/testing requirements.

## Compatibility Status

**The Codespaces VPN implementation is enabled. There is no blanket Codespaces
startup block.** The temporary provider-wide refusal was withdrawn to preserve
the existing proxy-tunnel workflow.

- The normal start, generation and recovery paths are available. Existing UUIDs,
  VLESS links, XHTTP/WebSocket transports, native fixes and Android profiles are
  preserved.
- Starting an existing Codespace runs the saved tunnel's headless resume path.
  A new workspace creates its first config at the first start and offers it to
  the Android app without the panel. Existing credentials are never replaced.
- The devcontainer registers ports 443 and 8443 with their original public
  visibility. Startup/recovery can reassert those VPN ports using the existing
  authenticated GitHub CLI path. Ordinary clients need that reachable entrance;
  private-only forwarding would not preserve their old behavior. No new
  catch-all forwarding override changes the original custom-port behavior.
- The original authenticated Worker wake works with the existing
  `CODESPACE_NAME`, `GITHUB_TOKEN` and `WAKE_SECRET` bindings. No new purpose flag is
  required. Direct GitHub wake in the unchanged Android app is also preserved.
- Local recovery and the supervisor remain available while the Codespace is
  running. No artificial session-expiry timer was added that could terminate
  an upload, video or AI stream.
- Synthetic anti-idle traffic and scheduled quota revival remain retired.
  Normal transport keepalive, health checks and recovery are different and
  remain available.

## Quick Start

1. Fork this repository and create a Codespace from the fork. For a US exit pick
   a US region.
2. Install the Android app, choose **Add Codespace**, and enter the Codespace
   name and a GitHub token of that account.

The rest is automatic: the Codespace creates its configs, and the app pairs,
downloads them, scans for faster routes and selects the best one.

## Exit Country And Entry Point

Two places matter, and they are independent:

- **The exit** is where the Codespace runs. Websites see this country. It is fixed
  when the Codespace is created: `gh codespace create -R OWNER/REPO -l EastUs`
  for the USA, or the region at <https://github.com/settings/codespaces>.
  `bash ./g2ray.sh --exit-location --strict` fails unless two services see a US
  address.
- **The entry point** is the IP address inside a link. Every GitHub gateway reaches
  every Codespace, so any of them works and none changes the exit. From Iran to a
  Codespace in the USA, a request over an open connection took 0.25 to 0.28 s
  through the best American gateways and 0.39 to 0.48 s through European ones
  (26 December 2026, one mobile line). Some gateways could not be reached at all,
  and that varies. The Android app measures them by itself.
- **Other clients** open a single connection, and about half of those are slow on
  the way to America: 2 of 8 downloads finished there, 12 of 12 over Europe. Try a link
  with a European gateway in them first, such as `20.103.221.187` (Western Europe),
  `20.90.66.7` (UK) or `48.209.130.140` (Northern Europe).

### A second exit through Cloudflare

Some websites refuse the address of a Codespace although it is in the US. Meta AI, for
example, says that it "isn't available yet in your country". The address changes with
every restart of the Codespace and cannot be chosen, so a restart may help or not.
Cloudflare WARP on the server does not depend on that:

```bash
bash ./g2ray.sh --warp enable    # register this server with Cloudflare and use it for meta.ai
bash ./g2ray.sh --warp status    # does it answer, and which address do websites see
bash ./g2ray.sh --warp renew     # ask for another Cloudflare address
bash ./g2ray.sh --warp disable   # remove the registration and the exit
```

- It is off until you enable it. Enabling accepts
  [Cloudflare's terms](https://www.cloudflare.com/application/terms/) and lets Cloudflare
  see which websites are opened through it.
- Only `meta.ai` uses it by default. The Android app can send everything there: it puts
  `0001` into the third group of the user ID, which Xray offers to the routing rules as
  `vlessRoute`. Other clients can use a link changed in the same way.
- If WARP stops answering, the server uses its own address again within about a minute.
  An engine keeps one port towards Cloudflare, and to about one port in five nothing ever comes back.
  The server notices that within about seven minutes and starts its engine again, which
  interrupts connections for a moment. It does so only if Cloudflare answers another
  engine at the same time, and at most every ten minutes.
- `status` says `ready` only if websites really see the Cloudflare address.
- Website names are looked up by the server itself, not at the far end of WARP. A server set
  up before 2026-12-31 takes this over at the next start of its engine.
- The new address has to be in the server's own country. If that country cannot be found out,
  nothing changes. The same holds for a new address that the engine does not start with.
- The key is kept in `data/warp.json`, which Git ignores.

## Hosting Boundary

This is intended for genuine project development and testing, not a full-time
VPN service. GitHub's [Codespaces terms](https://docs.github.com/en/site-policy/github-terms/github-terms-for-additional-products-and-features#codespaces)
restrict production-facing applications and activity unrelated to project
development/testing. Hobby intent, occasional use and a successful connection
do not by themselves establish provider approval.

Do not rotate accounts to extend free VPN hosting or work around suspension.
Resolve account restrictions through [GitHub Support](https://docs.github.com/en/site-policy/acceptable-use-policies/github-appeal-and-reinstatement).
The local code does not bypass account, quota, billing, retention or access
restrictions and cannot guarantee that an account will not be suspended.
The screenshot does not establish which activity caused the existing suspension.

Codespaces remains the intended experimental environment. No VPS migration is
part of these changes. A Cloudflare domain or tunnel does not change the origin
provider's rules. The panel is also **not a turnkey VPS deployment tool**.

## Starting A Hobby Session

### New Account And Codespace Checklist

- [ ] Confirm you are signed in to the intended GitHub account in the browser
  and CLI (`gh api user --jq .login`), and verify the repository owner.
- [ ] In [GitHub Codespaces settings](https://github.com/settings/codespaces),
  enter **89 minutes** under **Default idle timeout** and click **Save**.
  Do this once on each authorized account, before creating its first workspace.
  The setting applies only to new Codespaces; it is not a retrofit for existing
  ones. GitHub counts idle running time toward usage.
- [ ] When creating via CLI, also pass `--idle-timeout 89m` explicitly:
  `gh codespace create --repo OWNER/G2rayXCodeLeafy --branch main --idle-timeout 89m`.
  Verify the actual value with
  `gh codespace view -c CODESPACE_NAME --json idleTimeoutMinutes`. An owner
  policy can impose a shorter timeout; do not treat the request as verification.
- [ ] On first run, generate a config once. On existing workspaces, reuse the
  saved config and UUID. Check the engine and route in Diagnostics; keep links
  and bundles private. Configure authenticated on-demand wake only if needed.
- [ ] Test the selected profile on the client, then stop the workspace when
  the experiment is finished.

The panel shows this checklist at first run and under
**15) Recovery / Waker Setup > 5) Setup Checklist**. That menu reads the
workspace timeout when GitHub CLI access permits it; it does not read or change
your account default. `bash ./g2ray.sh --setup-checklist` prints the instructions
offline without starting anything.

Use only an account/workspace you are legitimately permitted to access.

1. Open the Codespace development workspace and run the panel with
   `bash ./g2ray.sh`. On a new workspace, choose `1) Generate Config & Start`.
2. For an existing config, the original `--start`, `--silent-start` and
   `--recover-now` paths remain available. An authenticated on-demand wake can
   start the Codespace and its saved tunnel without requiring a panel visit.
3. Use your existing imported links. Regeneration is not required merely
   because the temporary blanket startup guard was removed.
4. Stop the Codespace when your experiment is finished. Provider idle stopping
   and quotas still apply; synthetic anti-sleep and quota-revival Cron are off.

The panel's recovery card lets you copy these recovery commands without exposing
the saved wake secret. The original recovery and diagnostics tools are retained.

The offline `--hosting-policy` JSON reports local behavior, not GitHub approval.
Offline benchmarks and isolated test fixtures remain available. There is no
claim of a provider-approved safe duration, uninterrupted hosting, instant
media, or guaranteed reinstatement.

The checks below verify local behavior and config compatibility. Only GitHub
can confirm why an account was restricted or whether it can be reinstated.

## Local Verification

Run from the repository root, using Bash and Node.js:

```bash
bash -n ./g2ray.sh
bash -n ./scripts/post-start.sh
bash ./tests/hosting_policy_tests.sh
bash ./tests/g2ray_static_tests.sh
bash ./tests/g2ray_behavior_tests.sh
node ./tests/worker_behavior_tests.mjs
npm --prefix ./worker/codespace-waker run check
bash ./g2ray.sh bench --json
```

The explicit `bash ./g2ray.sh bench --json --mock` form runs isolated mocked performance budget checks.

For the standalone Go HTTP/2 diagnostics on Windows, use PowerShell 7 and the
already installed Go and native GCC toolchain:

```powershell
pwsh -NoProfile -File ./scripts/test-go-diagnostics.ps1
pwsh -NoProfile -File ./tests/go_diagnostics_runner_tests.ps1
```

The first command runs the real race-enabled, loopback-only Go tests. It places
the selected compiler's directory first in the test process's PATH to prevent
unrelated DLLs from breaking GCC helpers. It restores the caller's environment
and directory, disables toolchain/dependency downloads, and does not change
system PATH or DLLs. Optional `-GoPath` and `-CompilerPath` select existing native
executables. The second command tests the runner's failure and restoration
contracts with isolated mocks. Neither command builds or tests Android.

Tests use isolated fixtures and mocks, not a persistent public proxy. The full
behavior suite includes Linux process/deadline semantics; Git Bash on Windows
does not certify those Linux cases. Native source builds, CI, mocked checks,
phone tests and deployed behavior are separate kinds of evidence.

## Checking A PC For Leaks

```bash
python scripts/check-pc-leaks.py
```

The script sends a few small requests and compares what websites see over TCP, over
UDP (WebRTC) and through name lookups. It ends with 0 if it saw no leak, 1 for a leak
and 2 if it could not tell. It speaks for Python: a proxy tool can treat another
program differently, and everything with a direct rule shows the real address.

On 29 December 2026 it found a leak on a PC that uses Proxifier with the DNS server
8.8.8.8. Pages came from the server in the USA, but Windows asked for the names outside
the tunnel, and Google hands a part of the asker's address on to websites' DNS servers.
In Proxifier, open **Profile > Name Resolution**, turn off **Detect DNS settings
automatically** and turn on **Resolve hostnames through proxy**. Names in its exclusion
list are still looked up directly. Run the script again after the change. The Android
app does not use this path: it catches all lookups and sends them through the tunnel.

## Android Client

Open [`g2ray_app`](g2ray_app/README.md) in Android Studio. Its build guide records
the pinned native dependencies and required AAR. SDK-local settings, signing
keys, large build outputs and credentials are not published.

The app's original configurations and transport settings remain intact. An old
installed app may still contain direct GitHub wake credentials and automatic
account failover. Local server/Worker changes do not remotely disable those
features: do not use them to continue a suspended or quota-circumventing hosting
setup. No Android build, installation or device acceptance is implied by this
local policy revision.

For an authorized recovery test, stop the Android VPN and choose **Set as
standby** on a different Codespace in **Settings**. Both workspaces need saved
TLS configs whose SNI and HTTP host identify their own forwarded endpoint. The
primary also needs a working direct GitHub wake credential.

**Upgrade note:** a saved standby selection now also participates in proactive
handoff when both credentials and the other prerequisites are present. This is
not a read-only setting. The app can start a peer and deliberately stop and
restart the selected primary, including one started outside the app. That can
interrupt an editor session or other clients. Only use isolated development
workspaces you control. An acknowledged peer start does not prove exclusive use.
An unconfirmed start, interrupted switch or failed cleanup can leave a workspace
running and billable. Check the actual state in GitHub.

Before a planned reset, the peer must have enough confirmed idle time left
to cover the reset budget and switch. A peer near its own deadline is not
a safe bridge. The client sends at most one stop per operation and checks
for a confirmed shutdown for up to two minutes, polling less often during
slow shutdowns. If confirmation fails, it keeps the verified route instead
of assuming the other workspace stopped.

After a failed route and confirmation that the primary is shutting down or
stopped, the app tries the standby before normal recovery. An in-progress
shutdown does not authorize a GitHub start. The app verifies the full VPN path before
reporting the switch, retains the Android VPN interface and routing settings,
and leaves the selected account and saved configs unchanged. A return to the
saved primary can happen automatically. The configured idle limit is an estimate
based on GitHub activity, not a fixed runtime deadline. The Android interface
stays open during swaps, but the client replaces its packet engine. Existing
TCP connections can break even if both workspaces share an exit IP.

The [device acceptance matrix](g2ray_app/PRODUCTION_TEST_MATRIX.md) distinguishes
tested scenarios from open gates. Instant video, zero loss, indefinite uptime,
undetectability and superiority over every commercial VPN are not guaranteed.

## Cloudflare Worker Waker

The [Worker guide](worker/codespace-waker/README.md) covers authenticated
status/history and authenticated on-demand workspace starts. The
`GET /wake` page is public; its actions require authorization. No scheduled
event starts or polls a workspace, regardless of legacy Cron configuration.
Remove old Cloudflare Cron Triggers rather than relying on unused triggers.

An existing deployment must be updated separately after review. Editing this
checkout does not deploy a Worker, alter Cloudflare settings or contact a
Codespace.

Its Health dashboard remains a diagnostic, not the data-plane tunnel itself.
The Windows helper `scripts/reopen-codespace.ps1` retains its original arguments;
no new mandatory opt-in argument is needed for an explicit reopen request.
A provider's Default idle timeout should be respected, not defeated by
synthetic traffic. Recovery cannot restore a suspended GitHub account.

**Idle-timeout recovery.** In the Codespace panel, open **Recovery / Waker
Setup > Setup Checklist** to read the effective timeout and an approximate
time remaining. This is based on GitHub's last-used timestamp, not a
guarantee of when the host will stop. The panel does not poll GitHub.

Android can read the same metadata for a matching profile using Direct GitHub
wake. Within five minutes of the estimate, a failed tunnel-route check can
confirm the stopped state with GitHub without waiting for the usual failure
count. There is one early wake attempt per idle window, and a Start is sent
only if GitHub reports a stopped Codespace with no pending operation. If the
host is still running or the attempt does not restore connectivity, normal
local recovery and route fallback continue. Healthy tunnels keep their normal
probe interval. No alarm, periodic wake request, or synthetic activity is
added. Missing or unusable timing data keeps the existing recovery order.

## Updates From Android

Open **Settings > Update all Codespaces** and tap **Update all**. For every
saved Codespace the app, three at a time:

1. starts it if it is stopped;
2. puts the newest files into it and pushes them to its own GitHub repository;
3. rebuilds the container if the server program changed (about 5 minutes),
   or restarts it if only scripts changed;
4. checks that the new version, the right server program and a running VPN
   engine are really there, and only then calls it updated. If only the push was
   refused, the next update tries it again;
5. stops it again if it was stopped before, so it does not use up free hours.

Connect the VPN first. All these requests then go through it, so GitHub does not
see every account together at the phone's own address; the screen warns if the
VPN is off. The Codespace that carries the VPN is only checked, never changed:
it counts as updated if it already runs the newest version.

The newest version is the newest `main` among the repository in
`mobile-release-repo.txt` and the saved accounts' own repositories, as long as
it continues the version from which the app was built. A newer version is never
replaced by an older one, neither in a Codespace nor in a repository. Server data (UUID,
configs, pairing) stays as it is. Commits that only this account had are kept in
a `before-update-...` branch, changed files in a Git stash. A Codespace that was
made directly from somebody else's repository leaves that repository alone.

The saved token must be a classic one with the `codespace` permission. The
Codespace that carries the VPN is skipped: disconnect first. GitHub does not
start Codespaces of accounts whose free hours are used up or that it suspended;
the screen says so and the rest continues. Codespaces made before June 2026 have
no remote access and must be created anew. The APK itself is not updated here.

### Checkout updates without the app

The older, optional way pulls only files. For a different **private** account
repository, the **Mobile project update** workflow can be started in Actions.
GitHub checks both exact commits and pushes only a descendant of the existing
`main`. A changed ref, divergent history, protected runtime file, or workflow
change is refused. Local work and prior history are never overwritten. An
accepted request means queued, not applied; check Actions for the result.

### One-Time Account Setup

1. Seed the private destination repository with this reviewed workflow and a
   common history with the publisher. For an independent existing repository,
   review the merge on a computer first. Do not force-push.
2. Keep the existing Codespace profile and verify its **89-minute** idle
   timeout. While the Codespace is running, enable checkout updates:

   ```bash
   bash g2ray.sh --mobile-update enable
   bash g2ray.sh --mobile-update status
   ```

   The existing supervisor checks the enrolled origin's `main` at its normal
   minute-scale interval. It only pulls a clean `main` with a fast-forward, and
   it does not start a stopped Codespace, alter the UUID or config, restart
   Xray, or add keep-alive traffic. To turn it off, use
   `bash g2ray.sh --mobile-update disable`. A private commit comment records
   only the confirmed SHA and a hash of the Codespace identity. The receipt
   describes the checkout at that time, not a live process. Check the actual installed Xray
   version separately in server diagnostics; an image update needs a planned
   rebuild.
3. For a separate private publisher, in the destination repository's Actions secrets, configure
   `G2RAY_RELEASE_READ_TOKEN` with **Contents: read** for only the publisher.
   Same-repository updates require no additional secret. Never put a token in
   source, a VPN profile, logs, or chat.

This updates project source, not the installed APK. APK upgrades require a new
build signed with the existing app's signing key.

## Private Local Exports

This project intentionally does not publish a raw GitHub subscription URL.
Generated VLESS links and bundles contain access credentials and remain
gitignored. Keep `configs-to-copy-for-mobile.txt`, local subscription files,
`configs-meta.json`, `g2ray-codespace-bundle.json`, `data/` and `logs/`
private. The panel can save high-resolution QR PNG files under `data/qr/`.

The current `g2ray-codespace-bundle.json` uses schema 2 and preserves complete
VLESS links, including explicitly exported XHTTP `extra` settings. Select the
matching Codespace entry in the Android app before importing it. The separately
named `g2ray-codespace-bundle.legacy.json` intentionally removes `extra` for older
clients; do not use that legacy format to preserve tuning in this app. Neither
bundle supplies a GitHub token, Worker URL or wake key.

Existing links depend on retaining the same Codespace name/domain and UUID.
Stopping a workspace does not itself require new configs. If GitHub offers
**Keep codespace**, use it to preserve that workspace through a stopped period;
retention/deletion and billing remain GitHub's responsibility. Deleting and
recreating a Codespace changes its identity and does not preserve its old links.

Legacy server settings such as `G2RAY_QR_MODE`,
`G2RAY_EXTRA_FALLBACK_IPS`, `G2RAY_ROUTE_WAIT_SEC` and
`Option 49) Toggle Latency Focus Mode` do not authorize Codespaces hosting.
Exported links retain `insecure=0&allowInsecure=0`; disabling certificate
verification is not a performance or account-safety fix.

## Legacy Server Reference

These are references for preserved code and isolated fixtures, not instructions
to enable production use on Codespaces. Transport defaults are unchanged.

- `G2RAY_TCP_FAST_OPEN`: retained opt-in origin TCP Fast Open control; disabled by default after the measured origin-stall investigation.
- `19) Toggle WebSocket Fallback` persists its setting across sessions. `20) Cloudflare WS Front` manages an existing front hostname; a domain alone neither supplies origin Host/SNI routing nor changes provider terms. For each experiment, rank supported transports on the actual client network.
- `Route Candidates` retains bounded health samples, not a measurement of the phone's entire path. `G2RAY_MAX_FALLBACK_LINKS` caps exports. Default: `30`; up to 30 usable IP fallback configs plus the domain config, never a promise of 30 independent fast paths.
- `G2RAY_ROUTE_MONITOR_MAX_CANDIDATES`: Default: `40`, hard-capped at `64`. `G2RAY_DNS_CACHE_TTL_SEC` and `G2RAY_WIDE_DNS_DISCOVERY` control cached, bounded candidate discovery. `G2RAY_LAST_GOOD_ROUTE_MAX_AGE_SEC` expires stale route preferences.
- Local quota estimates are diagnostics, not permission to extend an allowance or rotate accounts. GitHub billing is authoritative; GB-month is storage quota, not traffic quota.

## Maintained Core

The maintained image builds pinned Xray 26.10.31 with the final-byte,
reader-close, per-session handshake and resumable-download corrections. The last
one stops long connections from dropping. GitHub's edge ends every response
300 seconds after it began, however busy it is, and a silent one after 100
seconds. That used to break each long download, live stream, chat and
notification connection inside. The server now keeps what the app has not
confirmed (at most 8 MB per connection), so the app moves to a new response
before the limit, or continues at the exact byte after a cut. It waits up to five
minutes for a phone without coverage. This needs both the rebuilt image and an
app built from the same source; any older side keeps working as before, with the
drops. The upstream release disables MPTCP by default on listeners. The image
keeps the checksum-verified official binary of the same version for controlled
rollback. Updating a checkout does not update a running core: rebuild the
container, then confirm that server diagnostics print `state=matches` instead of `outdated_build`.
Existing links and their UUID keep working.
Route readiness requires HTTP 200 from an XHTTP preflight. If you use the
optional Worker, update its probe before rebuilding against Xray 26.10.31;
the newer core does not treat bare OPTIONS as a preflight.

## License

[MIT](LICENSE). Provider terms and applicable laws still apply.
