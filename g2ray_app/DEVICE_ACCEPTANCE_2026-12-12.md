# Android download and standby investigation, 2026-12-12

Physical Galaxy A52s, Android 14, mobile data. Debug builds based on
`50776f675fe9e71d5d13d724797f0c93265820e6`. The running Codespace had a clean
checkout of that commit and Xray 26.10.31 (lifecycle build). The effective
idle timeout was 89 minutes. Remote status returned local HTTP 200 in 0 ms
and edge HTTP 200 in 154 ms. These are server-side readiness results, not
phone performance measurements. No server defaults, listener, UUID or
account credentials were changed in this comparison.

## Why a successful ping is not enough

- A transfer counts only after HTTP 200 and the entire requested byte count
  through EOF. Twenty or thirty seconds of partial progress followed by a
  timeout is a failure, not a throughput sample. This does not validate a
  content digest.
- With the VPN off, the phone fetched five 8 MiB control bodies directly
  in 1.39 to 2.20 seconds across two windows. Isolated Xray SOCKS clients
  also reproduced the slow download without Android TUN, HEV, or a route
  balancer. Two alternating edge comparisons completed 4/6 on the then
  saved edge and 3/6 on a second edge.
- During a timeout the Codespace saw an inbound TCP send queue of
  3,288,896 bytes, zero peer window, 29.45 seconds receiver-window
  limited and zero retransmissions on that socket. This is consistent
  with downstream backpressure. Aggregate queue observations cannot
  identify a carrier, a specific hop or a client bug as the cause.
- On the same earlier edge, rotating the outer TLS/HTTP choices on
  independent cores produced 0/3 saved, 3/3 Go TLS H2 and 0/3 Go TLS H1,
  followed by 0/3, 0/3 and 1/3 in the repeat. Do not change fingerprints,
  HTTP defaults or timeouts on this evidence.
- The saved edge was different when the phone reconnected in the morning.
  The identity guard rejected two runs that specified the old edge before
  any measurement. They are not download or feed samples. A same-window
  A/B later completed 3/3 per edge (2.96 to 3.51 seconds end to end).
  On the current edge, cold starts completed 3/3, and starts with the
  normal SOCKS health quorum completed 3/3. No extra warmup was added.

## Matched engine comparison

App SHA-256 `3DA5AC2A3349FA19DF9CD29B4FBBA29764977746B8505B22DAFF9C9C3AA242D9`.
Morning tests pinned the same saved XHTTP edge and checked the runtime
identity. Automatic optimization and route balancing were disabled only
inside the comparison wrapper. Each run checked selection and restored
settings. These are sequential, single-device samples, not a randomized
speed comparison.

| Measurement | Native | HEV |
| --- | ---: | ---: |
| 8 MiB TUN/SOCKS control, same core | 4/4 | 4/4 |
| Additional 8 MiB downloads / 2 MiB uploads under load | 3/3 and 3/3 | 3/3 and 3/3 |
| Reused HTTPS, median / worst of 12 (ms) | 349.5 / 531 | 349.5 / 443 |
| Fresh HTTPS, median / worst of 12 (ms) | 787 / 929 | 1165 / 1458 |
| Loaded HTTPS, completed; p95 (ms) | 48/48; 490 | 48/48; 627 |
| Requests fully inside a transfer | 41 | 43 |
| Feed pulls with confirmed completion | 0/2 | 0/2 |
| Reels with motion; first motion (seconds) | 3/3; 1.62 to 1.66 | 3/3; 1.70 to 1.94 |
| YouTube first local Playing / observed Playing in 180 s | 5.84 s / 174.11 s | 5.57 s / 174.43 s |
| Reported YouTube buffering transitions | 0 | 0 |

HTTPS times are complete request durations for three small endpoints,
not page render times or ICMP. Loaded p95 uses nearest rank over the
whole loaded phase; the overlap count is a separate stricter subset.
The Instagram harness can see a changed first author or a refresh indicator,
not a guaranteed server-side reload. Unconfirmed is neither success nor
proof of a network timeout. Reels motion may include cached media. YouTube
uses the matching local media session, not frame capture or forced 4K.

The same app build also verified a US exit different from the physical
address and intercepted a matched DNS response to the reserved test
destination. An injected idle-wake HTTP 503 caused one attempted wake and
recovery in 1.769 seconds with the same TUN. No real start was sent in
that test. None of these checks establish all-app leak containment,
uninterrupted TCP across exits, or continuous 24-hour availability.

## Earlier standby review

The supplied cycling v2 patch matched its declared SHA-256. In a separate
checkout 12/13 tests passed. The positive candidate fixture omitted the
required XHTTP `alpn=h2`. Its alias rejection tests alone cannot establish
that the correct candidate is accepted. The patch also actively stops the
primary. It was not adopted.

The optional standby is for an already running, independently reachable
test origin. The initial implementation required a confirmed stopped state;
the live tests below exposed why that delayed handoff. A candidate must remain selected
as standby, enabled, present and bound to its own TLS and HTTP origin through
verification. The Android TUN and saved primary stay in place. It does not
schedule any account rotation, stop a workspace or automatically switch
back and interrupt the replacement session. See the
[test matrix](PRODUCTION_TEST_MATRIX.md) for the
reproduction gates.

## Pre-handoff debug build

The following results are for the in-place 1.2.5 (8) update, not the earlier
engine comparison. The signer and installed hashes were checked. Encrypted
preferences matched across the install. No saved profile or routing change
was required. The installed debug artifacts have SHA-256:

- App: `5C1977975EB476EA18D6F5009B852D0DC78DCE32155DC372A71C320ECFB7F950`
- Instrumentation: `CC42DC207EDDAECB987DFCC4140F867D3389193D5A1C6BC7AFE676A74FEDF5EA`

Two regressions reproduced before the last fixes: a faster ping-only
candidate could beat a proven transfer, and deletion of a standby during
verification could still result in a successful attach. Both regression
tests now pass. Selection checks are scoped to measured candidates on
the current network. They do not repair a stalled TCP connection.

### HEV and XHTTP on the same saved edge

| Pre-handoff build measurement | Result |
| --- | --- |
| Reused HTTPS | 12/12, median 350.5 ms, max 513 ms |
| Fresh HTTPS | 12/12, median 1,119 ms, max 1,481 ms |
| Loaded HTTPS | 51/51, median 352 ms, p95 428 ms, max 544 ms |
| Complete HTTPS requests fully inside a transfer | 47 |
| 8 MiB downloads | 3/3, 3.274 / 2.179 / 2.419 s |
| 2 MiB uploads | 3/3, 4.684 / 4.696 / 5.302 s |
| YouTube | First Playing 5.773 s; 174.147 s playing in 180.141 s; zero reported buffering transitions |
| Instagram first run | Neither feed change confirmed; motion on two Reels; interrupted by 128 MiB device-wide cap |
| Instagram repeat, same cap | First visible post changed in 1.236 / 1.225 s; Reel motion 2.010 / 1.714 / 1.658 s |

The comparison wrapper restored the preferences and verified selection
after each run, including the interrupted test. The repeat is not evidence
that the earlier feed checks passed. The mobile byte cap counts other apps.
The separate normal-app feed follow-up could not obtain a consistent UI
hierarchy; it supplies no additional timing or refresh evidence.

### Saved settings, no forced single route

- Fast DNS, IPv4-only and seamless failover were on, DPI compatibility off.
  In alternating order, VPN / SOCKS / SOCKS / VPN each completed 8 MiB:
  3.289 / 2.573 / 2.104 / 2.146 s. These are controls with the same core,
  not four extra independent VPN downloads.
- IPv4 differed from the physical connection and resolved to a US exit.
  The VPN DNS link and matched test UDP DNS response passed. This did not
  exercise IPv6, WebRTC or every app's DNS implementation.
- Injected near-idle HTTP 503: one attempted wake, no external start,
  TUN retained and recovery verified in 3.365 s. No real 89-minute shutdown
  or live standby handoff was run on this build.
- Reconnected the selected profile in the normal app. The foreground
  service, one VPN network and a Ready HEV/XHTTP route were observed
  again after returning from Instagram.

### Reproduction

From `g2ray_app` on a prepared Windows build machine with the pinned
native bundles, Android SDK, JDK and populated Gradle cache:

```powershell
.\gradlew.bat --offline :app:testDebugUnitTest :app:lintDebug :app:verifyBundledCore :app:verifyHevBundle :app:verifyLibXrayBuildContract :app:assembleFunctionalDebug :app:assembleDebugAndroidTest
.\gradlew.bat --offline -p buildSrc test --rerun-tasks
```

881 app tests across 60 suites and 41 build-logic tests across three
suites passed with zero skipped. Lint: zero errors, 14 warnings. The
native bundle gates, functional debug build and instrumentation build
passed. Server shell syntax and 67 static checks passed. See the
[device test matrix](PRODUCTION_TEST_MATRIX.md) for opt-in tests.
These are not signed release results, a performance guarantee, or
evidence that the intermittent downstream bottleneck has disappeared.

## Live two-origin follow-up

Primary Xray 26.10.31, standby 26.10.21, HEV/XHTTP on the same phone.
The schema-2 imports added 3 and 7 missing routes respectively. A second
pass after recovery confirmed 12/12 per origin with zero additions. Optimize
sampled and ranked all 12 primary profiles without changing routing or
selection. Both hosts were already running. The operator stopped the
primary once per authorized trial after both data paths passed preflight.

1. **Before: failed handoff.** GitHub reported the primary as
   `ShuttingDown` with no pending operation while the data path failed.
   The app retried and woke the primary. A response returned after a
   77.246 s observed gap but the account did not switch. The verifier timed
   out. Both origins now shared the same public IPv4; an IP match alone
   would have reported a false pass.
2. **Regression and repair.** A service test reproduced selection of the
   primary instead of the verified standby. An exact `ShuttingDown` reply
   with `pending_operation=false` can now authorize a try of an existing
   standby after a route failure. It still cannot authorize a start. The
   periodic monitor can advance one check to the idle estimate without
   claiming the wake or installing another alarm.
3. **Rehearsal.** With only the failure trigger and provider status
   simulated, the first verified backup response arrived after 4.784 s.
4. **After: actual handoff passed.** The primary was still shutting down
   when the phone verified the backup. Recovery state to verified connection
   took 3.803 s. The observed gap between the last primary sample and a
   fresh verified standby response was **33.504 s**, including detection,
   request time and sampling. Fourteen trace attempts failed. All three
   HTTPS checks passed (1.110 / 1.113 / 1.148 s), as did matched UDP DNS
   and a 524,288-byte body. Standby downlink increased by 542,910 bytes in
   the corresponding two-second sample. The counter includes unrelated
   traffic; the test also required the exact runtime account and profile,
   the control exit, an unchanged VPN network and open TUN, and unchanged
   saved selection, settings and profiles. The primary was restarted after
   the test. Its configuration digest and identity matched the originals.

Post-fix local debug app SHA-256:
`BDA2E5C8DA2625EEF2A8B109CE2DAA8846A2A8B2A1954A1B64B2723ABFD8C06D`.
Instrumentation SHA-256:
`8CE87416512638D02B65E3244893E47AD1058BC54F9810927B998CD5CCCD04FE`.
883 Android tests passed (zero skipped), lint had zero errors and 14
warnings. These are two controlled outages, not an 89-minute natural
idle trial, a guarantee of zero interruption, or proof of TCP continuity.
Detection latency remains significant.
