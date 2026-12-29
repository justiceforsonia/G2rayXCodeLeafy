# Connection stability and speed review

Reviewed baseline: `544a5cc`. Date: 22 to 25 December 2026.

Goal: fast page loads, video without stalls, and long connections that do not
drop. Every claim below says how it was checked. "Local" means real core
binaries on one PC with a simulated line or edge. "Live" means the running
Codespace with the older image. The two sections dated 24 December used a new
Codespace with this version.

## The main finding: every connection was cut after five minutes

GitHub's edge ends each response 300 seconds after it began, however busy it is.
Live, four XHTTP downloads at different speeds ended at 300.20 to 300.25 s, on
the old and the new core. A WebSocket ended at about 312 s. The same downloads
without the tunnel ran for 561 to 1,260 s. A response that carries no bytes ends
after 100 s.

One response used to be one app connection. So each large download, live stream,
chat, call signalling and notification connection broke at least every five
minutes, and apps had to reconnect.

## Fixes

1. **Resumable downloads (server and app core).** The server keeps the bytes that
   the app has not confirmed, at most 8 MB per connection. The app moves to a new
   response after at most 260 s, or continues at the exact byte after a cut.
   Uploads that got no answer are sent again, and the server ignores copies. The
   server waits five minutes for a phone without coverage. Both sides negotiate
   this. An older app or server keeps the previous behaviour.
2. **Silently dead connections (app core).** Some networks drop a connection
   without closing it. Only the HTTP/2 health check noticed, after 35 s. With a
   resumable server the app now probes after two quiet seconds and moves after
   three more. A slow website or an idle connection does not trigger it. On a weak
   signal the probe waits behind the upload, so the app also asks the kernel
   whether the other end still confirms bytes (`TCP_INFO`). While it does, the
   line is slow, not dead.
3. **Websites closed about three seconds late.** Xray's `uplinkOnly` held each
   close back on both sides. It is now 0 in the app and in every server profile.
   Existing generated configs are migrated, custom values are kept.
4. **Slow uploads with plain links.** Codespace links without an `extra` block used
   1 MB POSTs. They now get the measured settings: 0.47 instead of 0.22 MB/s live.
5. **Blocked QUIC waited for a timeout (Native mode).** It is now refused at once,
   so YouTube and similar apps switch to TCP immediately.
6. **New connections waited for a TLS handshake.** The app core keeps its three
   shared connections warm and uses the least busy one.
7. **Late reconnect after a Codespace start.** The app now continues as soon as the
   port answers instead of sleeping through it.
8. **Refused requests.** The edge's replies name a limit of 1,500 requests per
   minute and port. Live samples show several independent counters, so requests
   are spread over several gateways (inferred). Each still had over 1,440 left in
   normal use. One refusal (429) used to break the app connection. The app now
   repeats the request, also with an older server.
9. **Pages waited behind downloads and uploads.** New app connections used to share
   an edge connection with a running video or photo upload and queue behind it.
   They now go to the edge connection with the least traffic. While transfers
   occupy the three normal ones, the app opens more, six at most. A socket holds
   at most 64 KB of unsent data.
10. **Spare connections were closed after four seconds.** A proxy such as the edge
   keeps unused connections ready. The server closed them, which could hit a request
   arriving at the same moment. It now waits five minutes.
11. **Failures at the start of a connection.** A new connection during a network gap
   hung without an error. An upload packet that reached the server incomplete was
   given up. Both are now repeated.
12. **HEV mode added 200 ms to every new connection.** HEV 2.17.1 sends its first
   handshake packet with `MSG_MORE` and then waits for the answer, so the kernel
   holds the packet back for 200 ms. DNS lookups use the same handshake. The app
   now lets HEV send the whole handshake at once. Native mode was not affected.
13. **Diagnostics.** The server reports `outdated_build` when the running core lacks
   the corrections of the checkout. The log is no longer flooded with one
   `X-Forwarded-For` warning per request.
14. **CI tested the old app core.** The Android workflow applies the core patches one
   by one and did not know the new patch, so it would have passed without testing
   it. It now applies the patch and runs its tests.
15. **Single frozen downloads.** Found on the real edge on 24 December: one download
   stopped in the middle for 99 seconds while its connection and the other streams
   went on. The server had more data and had received the confirmations. The edge
   then cut the stream and it continued, but the app had waited 9 seconds after its
   buffer ran out, and 21 seconds in an earlier run. A download that stops for three
   seconds in the middle of a transfer now continues on a new request. A quiet
   connection without any keep-alive for 65 seconds does the same. This changes only
   the app core.
16. **Silent connections ended after five minutes.** Found on the phone on 24 December,
   and a mistake in item 1. GitHub's edge keeps an answer back until its first byte of
   content. When the app moved a connection on which nobody spoke, the new request
   looked unanswered, and about 80 s later the connection ended. Four of four idle
   Gmail connections ended after 324 to 326 s, while they stay open for more than 500 s
   without the VPN. The server now sends an empty frame with every answer. The app
   waits for a keep-alive, so it also survives with a server without that frame. The
   simulated edge now holds answers back too; without the fix its new test fails.

17. **The app ignored the selected route.** Found on 25 December with a Codespace in
   the USA. The live pool sent each connection to the route that had answered the
   last tiny check fastest, even by a few milliseconds. With a European entry point
   selected, 47 of 48 new connections went over an American one, where downloads
   fail on that line. The selected route now carries new connections while it works.
   A backup takes over when it fails its check, or is much slower twice in a row.
18. **Optimize could not see the better entry point.** A small request takes equally
   long over every entry point, because the whole way stays the same. The app now
   also measures the plain connect time to each gateway and always tests a download
   over the nearest one. Backups whose download worked come first.
19. **Optimize never ran without a token.** The automatic pass waited for a Worker, a
   GitHub token or a manual Ping within the last 15 minutes. A working VPN session
   did not count, so an entry with only imported links stayed on its first route for
   good. A session that ends with a verified route now counts, and the pass starts
   after disconnecting while the app is open, at most every 30 minutes.
20. **Smaller corrections.** Closing sockets no longer extend the wait for a dead
   connection. A finished download stops its pending handover. Bypass rules for
   domains no longer switch off the instant QUIC refusal, only a rule for UDP 443
   does. In HEV mode an upload as slow as 1 KB/s counts as active. The server also
   reports an image whose corrections were removed from the checkout, checks for a
   US exit with `--exit-location --strict`, and knows a gateway in Northern Europe.
21. **Some connections crawled for their whole life.** Found on 25 December on the
   phone's mobile line. Two connections to the same gateway, opened together, gave 10
   to 46 Mbit/s and 0.0 to 0.8 Mbit/s, and kept that until they closed. The slow ones
   needed about 100 ms more to connect, so the carrier probably sends connections over
   two paths. The app keeps three connections for up to 50 minutes, so one bad draw
   made the VPN crawl until a reconnect. The app core now starts six sockets, keeps
   the first that answers, and closes the others before any data is sent. It remembers
   the best connect time of each gateway, searches once more when only slow sockets
   answer, and replaces a kept connection that is on the slow path.
22. **Pairing, scanning and sorting without input.** One configuration, or a GitHub
   token with the Codespace name, is enough. The app fetches the other configurations,
   tests the gateways, adds the working ones and sorts them from best to worst. A
   route without a measured download no longer ranks above a measured one on a slow
   line. Codespaces are listed from newest to oldest.
23. **Faster start of a stopped Codespace.** The app asks GitHub to start it beside
   the first route test, and the server opens its port while the engine starts.
24. **A distant gateway could stay selected.** The phone was once found on a gateway
   with a connect time of 362 ms, while near ones needed 116 to 130 ms. How it was
   selected is not known. Two ways were closed: without recent results, backups were
   tried in the order they were saved, and now they follow the visible list from best
   to worst. After a switch to a backup the app compares all routes again as soon as
   the VPN is off. The Optimize button now also selects the best route.
25. **Routes were ranked by cold connections.** A delay test opens a new connection to
   the gateway, two round trips that the running VPN does not pay, because it keeps
   connections open. This favoured near gateways, and item 18 even added the distance
   as a cost. With item 21 the long way to an American gateway no longer loses
   downloads, so the ranking now subtracts those two round trips. The selection, the
   list and the backups all use the same value.
26. **A dead server went unnoticed for three minutes.** Found on 25 December by stopping
   the Codespace while the phone used it. The default engine judged by the app's total
   received bytes, and the gateway's error replies counted as life. The phone core now
   counts real answers: payload from the server and uploads that it accepted. Without
   such an answer for ten seconds the route is checked at once. A server that is being
   stopped still answers about one request in six, so only a transfer of 32 KB or more
   overrules a failed check.
27. **A stopped server is woken first.** After a route failure the app asks GitHub before
   it restarts the tunnel or tries backups, which all lead to the same server. While
   GitHub is still stopping the server it refuses a start (409, three of three), so the
   app checks every 1.5 seconds and starts it right after. It then waits for the
   selected route instead of settling on whichever backup answers first. That was
   probably how the phone once ended up on the distant gateway of item 24.
28. **A stopped standby delayed every cold start.** With a second Codespace configured
   as standby, the app asked GitHub to start the selected one only after the standby
   had failed too, about ten seconds late. It now reads the state of both servers at the
   same time and starts the selected one at once unless the standby is already running.
   A start that another request sent is also followed every 1.5 seconds. While it waits
   for the new server, one question that hangs on a bad path no longer blocks the next.
29. **The best route is measured, not calculated.** Item 25 only estimated the time over
   open connections, and TLS setup alone took up to 2.5 s at some gateways. The app
   now asks each working gateway several small requests over open connections and
   sorts by the best of three connections. A gateway that did not answer a connect
   no longer gets credit for a near one. A route that answers quickly but cannot
   download is rejected without using up the download test of another one. The speed of
   a single download counts only if it took over twice as long as the best one: samples
   of equally fast gateways differed by half and moved the quicker ones down the list.
30. **The list went stale after every session.** When the VPN stopped, the app did not
   notice that the phone's own network counted again. All results showed as stale and
   the automatic comparison did not run. A scan that was cut short by pressing Start
   also blocked the next one for 30 minutes. Both are fixed.
31. **Fast DNS is on by default, and it survives a core restart.** Each new site opens
   sooner because the name needs no trip through the tunnel. But the app keeps the VPN
   interface while it restarts the core, and the new core did not know the addresses
   that the old one had handed out. An app that still used one could not connect until
   its own cache expired. The addresses now stay valid while the app runs.
32. **The app could open twice.** Started from its notification or tile first and from
   its icon later, it ran two copies of its page with separate route scans.
33. **Some connections crawled although they connected quickly.** The carrier picks a
   path by the phone's local port, and on about half of them the packets of one
   connection arrive in the wrong order. The sender takes that for losses and slows
   down for good. Item 25 compared connect times, which do not show this. Now each new
   connection fetches 16 small answers at once (about 27 KB) and the core reads from
   the system how many packets came too early. A bad connection is replaced, running
   downloads continue on a good one, and later connections use neighbouring ports of
   a good one. This check never opens a connection of its own. A connection that passed is replaced later only if it is slow as well,
   because one lost packet on a fast line also lets many others come too early. After
   eight bad ones in a row the line itself is bad, so the core stops replacing for ten
   minutes. The six sockets of a new connection now also start on
   different paths. Before, a crawling connection even attracted requests, because it
   carried little traffic.

## Results

| Check | Before | After |
| --- | --- | --- |
| Local, edge limits of 300 s and 100 s, five kinds of connection for 700 s | all five lost | all five survived, all data in order |
| Local, every connection cut after 8 s | all lost | all survived, pause 0.2 to 0.5 s |
| Local, connections go silent without closing | hung about 35 s, then lost | all survived, pause 5 to 6 s, up to 9 s when it happens twice within 30 s |
| Local, edge refuses 10% of all requests, short connections | 22 of 59 failed (original cores) | 0 of 3,858 failed |
| Emulator kernel, 200 KB upload at 48 kbit/s | lost by the first version of item 2 | completed |
| Emulator kernel, one upload at 1 Mbit/s: other small requests, 90th percentile and slowest | 4.75 and 6.17 s | 0.27 and 0.44 s |
| Emulator kernel, three downloads at 8 Mbit/s: other small requests, 90th percentile | 10.1 s | 0.25 s |
| Live, one 8 MB download at 3 MB/s: other small requests, median of two runs | 0.52 and 0.27 s on the same edge connection | 0.29 and 0.29 s on another one |
| Emulator, HEV mode: new connection to first byte | 252 ms | 34 ms, the same as Native |
| Local, website close seen by the app | 3.0 s | 0.01 s |
| Local, 1,400 small and 280 replies of 6 MB | - | none damaged |
| Local, 300 ms and 50/10 Mbit/s line: page of 30 files, one download, one upload | 0.41 s, 5.40 MB/s, 1.04 MB/s | 0.41 s, 5.39 MB/s, 1.04 MB/s |
| App core tests with the race detector, repeated for five minutes under load | - | 819 passed, none failed |

The simulated edge queues up to 4 MB for one download. The live comparison shows
that GitHub's edge queues less, so expect smaller gains than in the 10 s case.
There, requests within two seconds of the start of a download can still wait.

The resumable protocol costs no speed on the simulated line. It cannot make the
physical line faster.

### GitHub's real edge, 24 December

A new Codespace with this version in the UK, and the app core on a PC behind an
Iranian mobile line, without any other tunnel:

| Check, 660 s across the 300 s limit | Result |
| --- | --- |
| WebSocket echo, one numbered message a second | survived, all in order, longest pause 3.3 s |
| Nearly silent IMAP connection, one message in 95 s | survived |
| Live event stream | survived, longest pause 1.4 s |
| Download of 105 MB over 600 s | checksum identical, one pause of 21 s, see item 15 |

| Median of six page requests | UK Codespace | US East Codespace |
| --- | --- | --- |
| Google home page, whole | 0.86 s | 1.27 s |
| X home page, whole | 0.79 s | 1.16 s |
| YouTube home page, whole | 1.38 s | 2.17 s |
| Instagram home page, whole | 1.23 s | 1.75 s |

The US Codespace still ran the older server, so not all of the difference is
distance. A stopped Codespace served again 35 s after the start request, without a visit.

### A real phone on mobile data, 24 December

Samsung Galaxy A52s 5G, Android 14, Iranian LTE line, UK Codespace with this
version.

| Engine, alternating blocks of 8 requests | Delay of the line | Google page | Page / delay |
| --- | --- | --- | --- |
| HEV, 5 blocks | 248 ms | 1189 ms | 5.05 |
| Auto, which uses Native, 3 blocks | 249 ms | 1200 ms | 5.01 |

Each request used a new connection and a new name lookup. Both engines are equally
fast. The delay of the line moved between 173 and 256 ms within ten minutes and
decides the page time. A tiny request takes 2.7 times the delay; the lookup, TLS
and the request itself already need about three round trips, so the tunnel adds
almost nothing.

A first comparison of the old app, the new app in HEV mode and Auto, one after
the other, looked like 25 to 35 % less time for Auto. It did not repeat in
alternating order, so it was the line. Whether the new app loads single pages
faster than the old one on this phone is therefore not shown.

Auto has one advantage that does not depend on the line: blocked QUIC is refused
after 2 ms. With HEV, in both versions, there was no answer within 4 s.

The new app then ran these checks in Auto mode:

| Check | Result |
| --- | --- |
| WebSocket echo for 400 s, one message a second, beside YouTube, Instagram and X | 399 messages in order, longest gap 1.8 s |
| Download at 60 kB/s for 400 s | no pause |
| Forced deep sleep for 28 s, then the app removed from the recent apps | the VPN stayed, longest gap 1.3 s |
| YouTube app, cold start | played after about 6 s, then 42 s without a stall |
| YouTube app, cold start at minute 5 | played after less than 6 s |
| Instagram and X apps, six scrolls each | loaded, no error messages |
| One download of 12 MB, one upload of 3 MB | 8.3 and 3.9 Mbit/s |

The speed of the line without the VPN was not measured.

These checks missed the silent connections of item 16. A separate test keeps four
Gmail connections open without a single message:

| App and server | Result |
| --- | --- |
| Both before item 16 | all four ended after 324 to 326 s |
| Old app, new server | all four open for 660 s, then answered within 175 ms |
| New app, new server | all four open for 660 s, then answered within 252 ms |

With both fixed, whole pages of Google, YouTube, Instagram and X loaded in 0.6 to
0.9 s (middle of six requests each). YouTube played again without a stall.

### A Codespace in the USA from the same mobile line, 25 December

The exit was in the USA in every case. Only the entry point changed.

| Entry point | Plain connect (middle) | Downloads of 1 to 1.5 MB finished in time |
| --- | --- | --- |
| Western Europe, UK, Northern Europe | 118 to 133 ms | 12 of 12, 0.8 to 1.6 MB/s |
| US East, US East 2 | 200 to 205 ms, some lost packets | 2 of 8, 0.7 and 0.9 MB/s |

Small requests took about 1 s over all of them. The likely reason is packet loss
on the public way to the USA, which GitHub's own network avoids.

| New connections with Western Europe selected | Selected | American backups |
| --- | --- | --- |
| Before | 1 of 48 | 47 of 48 |
| After | 28 of 28 | 0 of 28 |

The updated Codespace, 11 minutes over Western Europe: a chat with one message a
second, an almost silent mail connection and a slow 20 MB download all survived, and
the checksum was correct. A second comparison one hour after the first gave 12 of 12
European downloads and 4 of 8 American ones.

The app on Android 16 (emulator, over the same mobile line), starting on US East 2:

| Pages over the app's route, five requests each | US East 2 | After the app optimized by itself: UK entry |
| --- | --- | --- |
| Google | 1 of 5 failed | 0 of 5 failed, first byte 0.98 s |
| YouTube, Instagram, X, a tiny request | not finished within 80 s | 0 of 20 failed, first byte 1.92, 1.85, 0.86 and 0.69 s |

With the selected route silently cut, the first backup took over after 25 s.
Requests started in between waited up to 20 s and failed. New connections returned
to the selected route after it worked again.

### Slow and fast connections on the same line, 25 December

Phone on mobile data, no VPN, plain TCP connects. "Slow" is more than a quarter plus
20 ms above the best.

| Gateway | Single connection slow | First of six slow |
| --- | --- | --- |
| US, 40.84.90.94 | 19 of 40 | 0 of 40 |
| US, 20.85.77.48 and 48.211.5.156 | 17 of 24 | 1 of 24 |
| Europe, 57.153.247.10 and 20.103.221.187 | 31 of 52 | 20 of 52 |

The old and the new app core on the phone in turn, through the same US gateway and
Codespace, each round with new connections and three downloads at once:

| 11 rounds each | Old core | New core |
| --- | --- | --- |
| Downloads below 0.5 Mbit/s | 5 of 33 | 0 of 33 |
| Slowest download | 0.1 Mbit/s | 2.3 Mbit/s |
| Slowest small request | 1.08 s | 0.43 s |

Six gateways in turn, new core, connections already open, 12 requests and 4 downloads each:

| Entry point | Small request | HTTPS page: middle, slowest | Downloads |
| --- | --- | --- | --- |
| US, three gateways | 0.25 to 0.30 s | 0.53 to 0.63 s, 0.67 s | 2.4 to 3.2 Mbit/s |
| UK and Western Europe, three gateways | 0.36 to 0.45 s | 0.79 to 0.89 s, 1.53 s | 2.4 to 3.2 Mbit/s |

So the advice in the previous section, a European entry for an American server, no
longer holds with this core. Subtracting two connect times from the old cold results
predicts 0.58 and 0.84 s, close to what was measured.

### Outages, cold starts and routes, 26 December

Phone on mobile data, Codespace in the USA. Outage: the Codespace was stopped during use.

| Check | Before | After |
| --- | --- | --- |
| Outage until pages load again, server stopped and started again | 190 to 205 s (4 runs) | 71 s |
| Cold start: from the tap to the first page through a stopped server | 25.6 and 27.4 s | 15.5, 17.7 and 18.9 s; GitHub's own part 12 to 16 s |
| First visits to 9 sites, Fast DNS off and on | 1.09 s to the first byte | 0.75 s, sooner on 9 of 9 |
| The same 9 sites, IPv4-only off and on | 0.72 and 0.77 s | 0.75 s, no gain, so it stays off |

Four more cold starts without the overlapping questions took 17.3, 18.4, 19.0 and 30.8 s.

Four gateways in turn, new core, connections already open, 9 requests, 9 pages and 3 downloads each:

| Entry point | Small request | HTTPS page | Download |
| --- | --- | --- | --- |
| US, 40.84.90.94 | 0.24 s | 1.08 s | 0.1 Mbit/s |
| US, 20.120.56.11 | 0.29 s | 0.65 s | 4.0 Mbit/s |
| UK, 85.210.196.8 | 0.48 s | 0.78 s | 4.3 Mbit/s |
| Western Europe, 20.103.221.187 | 0.44 s | 0.99 s | 4.4 Mbit/s |

The same evening, two rounds with the new core: requests 0.26 and 0.28 s over US and 0.43
and 0.35 s over European gateways, pages 0.56, 0.57, 0.96 and 0.79 s, downloads all equal.

Minutes after the first table 40.84.90.94 downloaded at 3.3 Mbit/s and 20.120.56.11 at 0.1. So it
was not the gateway but the single connection, and that led to item 33.

Plain TLS connections to 40.84.90.94 with chosen local ports, no VPN, a file of 60 KB each:

| Local ports | Packets that came too early, of about 51 |
| --- | --- |
| 41008 to 41015, three rounds within three minutes | 0 to 2 |
| 41000 to 41007 and 41016 to 41023, the same rounds | 0 to 30, mostly 9 to 30 |
| 36 ports, each in another group of eight | 16 connections 0, 17 connections 10 to 28, 2 connections 2 and 4, 1 did not connect |

| 18 connections with free ports, 250 KB each | Connect time | Download |
| --- | --- | --- |
| 8 good ones, tested twice | 200 to 240 ms | 1.9 to 2.1 Mbit/s |
| 9 bad ones | 208 to 239 ms | 0.1 to 0.3 Mbit/s |

One more did not answer at all. 32 small answers at once showed the same: 0 of about 47
packets too early on the eight good ports, 10 to 26 on 14 of the 16 bad ones, and the
other two needed eight seconds.

The app core in turn, freshly started each time, one, three and one downloads:

| | Core before item 33 | Core with item 33 |
| --- | --- | --- |
| Downloads below 0.5 Mbit/s | 6 of 28 | 1 of 25, just below |
| Slowest download | 0.0 Mbit/s | 0.5 Mbit/s |
| Pages over 2 s, without the first after the start | 2, one of them failed | 0 |

Seven more starts of the new core with a trace had no download below 0.5 Mbit/s.

That the carrier uses several paths is a conclusion from these numbers. It was measured
on one phone and one carrier.

### Android, emulator with the real app

The app ran on Android 16 against the new server, behind the simulated edge with
the 300 s and 100 s limits.

| Check | Result |
| --- | --- |
| Native: ticking, echo and nearly silent connections, 12 minutes | none lost, all data in order |
| Native: one stream of 262 MB over 404 s, across the limit | checksum identical |
| Native: one stream of 419 MB over 656 s, with Wi-Fi off, Wi-Fi on and 21 s of airplane mode | checksum identical |
| Pause at a switch from Wi-Fi to mobile data | at most 2 s |
| Pause for 21 s of airplane mode | 25 s, then everything continued |
| HEV: 216 MB over 330 s with a Wi-Fi switch | checksum identical, pauses at most 2 s |
| Chrome: Google and X with warm connections | first byte 0.30 and 0.29 s, first paint 0.44 and 0.72 s |
| Chrome: adaptive video for 100 s with a Wi-Fi switch | 17 to 97 s always buffered ahead |

The page times include a second tunnel, because the local test server itself used
the PC's VPN. These runs used the build before items 8 to 11.

The final app core and server core were then checked again, with a Wi-Fi switch and
6 s of airplane mode in Native mode, and a Wi-Fi switch in HEV mode:

| Check | Result |
| --- | --- |
| Native: 216 MB over 330 s, with Wi-Fi off and on and 6 s of airplane mode | checksum identical |
| Native: pause at the Wi-Fi switch, and for 6 s of airplane mode | at most 2 s, and 10 s |
| HEV: 216 MB over 330 s with Wi-Fi off and on | checksum identical, pauses at most 3 s |
| Both: ticking, echo and nearly silent connections beside it, 350 s | none lost, all data in order |

The HEV stream ran before item 12, which changes only the handshake. New
connections and DNS lookups were checked in both modes after it.

YouTube playback could not be tested on the emulator. YouTube shows "Sign in to confirm you're not
a bot" to signed-out visitors from this data-centre address. The emulator's video
decoder also dropped frames, so it cannot judge smooth playback.

### Updates, route order and a new main server, 28 December

Compared with `db2504e`, the server's own files are unchanged. A second reading of
the app's changes since then, and of another review of them, led to these fixes. Each
has a test that failed before it:

- **An update never goes backwards.** If the publisher's repository was older than the
  app or had gone another way, "Update all" would still have installed it. Now the app,
  the script in the Codespace and the push to the repository each refuse that.
- **An update no longer cuts a VPN that was connected meanwhile.** The app looks again
  before it changes files and before it restarts the Codespace.
- A refused push to an account's repository is tried again with the next update. Before,
  the account counted as finished. A Codespace that was made from somebody else's
  repository leaves that one alone; it can never write to it and showed "Failed" for good.
- A stop that GitHub does not confirm is repeated twice and then reported, because a
  Codespace left running uses up free hours. A download that hangs counts as failed.
- **The list compares downloads only within one network.** A fast result over Wi-Fi made
  every measured mobile route look slow, so untried routes moved ahead of proven ones.
- A very slow connect to a gateway no longer counts in its favour, and a route that
  stops answering over open connections loses its earlier good time.
- Optimize skips configs of a Codespace that the account no longer has.
- The Home page says so while bypass rules show the real address to some apps or sites.

The new server in the eastern USA, started from a stop and measured from a PC in the
target network, one run:

| Check | Result |
| --- | --- |
| GitHub reports it available, first answer of its VPN port | 11.3 s, 13.1 s after the request |
| Small request: first one, then median and worst of 11 | 1.46 s, 0.34 s and 0.42 s |
| New HTTPS connection, median of 5 | 0.82 s |
| Download of 8 MB, upload of 3 MB | 9.4 and 5.7 Mbit/s |
| Exit country at two services, IPv6-only site | USA, not reachable (no IPv6 leaves the server) |

### Ports that stayed blocked, 29 December

One small request per second on the phone showed single connections that waited 3 to
11 s, while all others were fine. The cause was inside the phone, in the core's own
network layer (Native mode). Each point has a test that failed before the fix:

- **A port stayed blocked for a minute.** When a website closed a connection first, the
  core kept its end for 60 s and silently ignored a new connection from the same port to
  the same address. Newer Android kernels pick a new random start for ports every 10 s
  and so return to such a port now and then. On the phone 16 of 16 were ignored. The
  same happened when an app gave up a connection that the core was still busy with.
- **Name questions and calls got into each other's way.** The core told UDP apart by the
  local port only, and each name question held its port for 15 minutes. A call-type
  question from the same port got no answer. After one, a name question got none either,
  which costs an app about 5 s. On the phone 4 of 4 in both orders.
- **Name questions filled the memory.** Each one kept 39 KB for those 15 minutes; 2,000
  added 78 MB. They are now forgotten after 10 to 20 s.

HEV mode removes a finished connection at once and does not have the first problem. It
had the second one, and two of its own:

- **Lost name questions in HEV mode.** The core opened a socket on "any free port" for each
  one and also allowed ports to be shared. Linux then gives one port to two sockets, and a
  question can reach the wrong one. On the emulator 32 of 1,500 got no answer, more the more
  names were looked up in the last minute. Everything that waited for such a name hung for
  5 s. Xray has had this since May 2026, also for UDP through the local proxy.
- **No room for more than 1,024 name questions in a minute.** That is HEV's limit for open
  UDP flows, and each question keeps one for 60 s. Every further one was dropped until the
  app restarted the tunnel. HEV now closes the session that was idle for longest once 900
  are open. 6,000 questions in a row were all answered, while a download and an upload
  continued without a break.

### Dead spots and long outages, 29 December

A lift, a tunnel or a weak cell silences a mobile line for seconds without telling the
phone. This was repeated on the emulator, over the real mobile line and the real server,
by cutting only the line for 4 to 150 s.

- **The app answered silence with restarts.** A failed route check looked like a broken
  tunnel, so the app restarted its core, up to nine times and through every saved
  gateway. Each restart ended all open connections, and once the core was left on a
  gateway that no longer worked. Now a failed check first asks whether the phone's own
  line answers at all. If it does not, the app keeps the core and waits up to 60 s. After
  that it makes exactly one repair and then only watches the line.
- **The return was slower than necessary.** GitHub's tunnel passes only some dozens of
  requests per second. In the first three seconds after an outage the core sent about 200
  test requests for its new connections and up to 80 goodbyes for downloads the server
  had never seen, ahead of the pages that waited. Test requests now wait 5 s and are left
  out where the traffic already showed that a connection is good.
- **A restarted core forgot its server.** Until the first answer it did not know that the
  server can continue a download, and kept dialling for abandoned connections for 40 s.
  It now remembers this under the server's name, across restarts and gateways.
- **A connection attempt from the silence slept on after the return.** The system repeats
  a lost first packet only after 1, 3 and 7 s. The core now adds one fresh socket per
  second to an attempt that nobody answers. On a working line an attempt is over long
  before that, so nothing changes there.
- **Dead connections still delivered their data.** The core closed them in the normal
  way, so the system sent what waited in them once the line was back. All of it had been
  sent again elsewhere by then, and the copies held up new requests for about 2 s, once
  for 5 s. Dead connections are now reset. An upload that ran on one also moves to a
  connection of the pool, instead of opening one of its own that nobody checks.

| Measured after the return of the line | Before | Now |
| --- | --- | --- |
| App, outage of 130 to 150 s: first page | 8.4 and 25.8 s | 1.5 s (HEV 2.5 s) |
| App, same outages: last slow page | 30 s | 2.4 s (HEV 2.6 s) |
| App, same outages: pages opened after the return that failed | 40 and 43 | 0 |
| App, same outages: core restarts | 7 and 9 | 1 |
| Core, outage of 120 s with a restart in it: first answer | 6.2 s | 1.9 s |
| Core, call with 50 packets per second, gap of 4 s: no more delay after | 6.0 to 9.8 s | 2.8 to 3.3 s |

The last line compares four with three runs over the same line. For it, the lab repeated
lost packets in the rhythm of a real system and did not count confirmations of the
emulator's own router.

In the gaps of 4, 14 and 28 s no page opened after the return failed either, and the core
was never restarted. Through 14 s two WebSocket connections lost no message, with both
engines. After 28 s the test website had often hung up by itself. A silence of more than
45 s still ends open connections.

A stopped server on a working line is not taken for a gap, because the phone's own line
then answers within 0.3 s. The repair began 21 and 25 s after the first failed request,
before it was 35 s.

### Slow start on a busy phone, 29 December

The first start after an installation took 19.5 s on the Galaxy A52s and ended with the
substitute engine (HEV). The app opened the VPN interface with default settings and, about
0.1 s later, again with the saved ones. A busy Android had attached the second one only
0.3 to 0.6 s after the app's first test. Name questions sent in between hung for 5 s, most
likely because they left through the mobile network instead.

The app now reads the settings that shape the interface first and opens it once. Its first
test also waits until Android has attached the interface that is really open.

| App started from scratch on the phone | Before | Now |
| --- | --- | --- |
| Main profile, phone under heavy load | 4 of 4 hung: 8.9 to 9.2 s, substitute engine | 8 of 8 in 2.5 to 3.6 s, normal engine |
| Main profile, no extra load | 2.5 to 3.1 s | 2.2 to 2.4 s |
| Work profile (HEV), phone under heavy load | not measured | 6 of 7 in 2.9 to 3.5 s |

The seventh start in the work profile met the moment in which GitHub stopped that server
after 89 minutes. No standby was set there, so the app had to start it again (58 s).

### Connections that crawl only under load, 29 December

With 24 requests at once, one in ten took about 3 s on the phone and one in a hundred 7 to
8 s, although none failed. A trace on the PC, over the same server, showed a likely cause:
all 18 slow answers sat on one of the shared connections, none of the other 438 did. That
connection answered a single question in 0.23 s, but as soon as several things used it,
answers took up to 4.3 s. The test of item 33 did not notice it: the connection passed that
test in 0.62 s, faster than some good ones.

So the core now watches the answers themselves. It knows the usual time of a small answer at
each gateway. When one is overdue, this connection and another one get the same tiny question
at the same moment:

- If this one needs more than twice as long, it is replaced. Waiting requests are repeated
  and downloads continue on the other connection, at once.
- If both are slow, the line or the website is the cause and nothing changes. The same
  applies behind a running download or upload, in a dead spot, and when the gateway refuses
  the question.
- New requests avoid a connection that owes an answer.

Old and new core ran at the same time, each on a copy of the same simulated line, on which
some connections crawl as soon as they are used:

| Local, one connection in three crawls | Before | Now |
| --- | --- | --- |
| 24 requests at once, 90th percentile to the first byte, three lines | 3.9, 5.2 and 6.2 s | 0.6, 1.5 and 1.7 s |
| The same, requests finished in 13 s | 292, 203 and 161 | 570, 394 and 464 |
| Page with 37 files, median of two lines | 44 and 27 s | 2.4 and 2.4 s |
| Page, line on which half of the connections crawl | 22 s | 3.6 s |

On lines without such connections, and over the real line from the PC, both were equally fast
within the usual spread, and no connection was given up. A single large download on such a
connection, with nothing else beside it, is still left to the test of item 33.

### Requests that start in a dead spot, 29 December

A request that had no answer yet was given up after 8 to 16 s, even when the whole line was
silent, so a page ended with an error. While nothing at all arrives from any gateway, such a
request now waits up to 45 s like a running download. When the line works and only the server
is missing, the app is still told after 8 s.

| Local, 8 or 24 requests at once all the time | Before | Now |
| --- | --- | --- |
| Eight dead spots of 25 s | 9 requests failed | none |
| Four dead spots of 38 to 40 s | 30 requests failed | none |

## Claims from other reviews that were checked and not applied

| Proposal | Result |
| --- | --- |
| Mark an upload as received only after storing it | Damaged or stuck in 170 of 200 runs; the current code in 0 of 200 |
| Limit the upload queue by dropping packets | Answered 200 but threw away 1,904 of 6,001 packets |
| Let the Worker check with a complete CORS request | The real gateway already answers the present check |
| Release the claim lock differently | The lock is created complete and in one step; no gap exists |
| Unlock while the core dials | Dialling returns at once; unlocking would add a race with stopping |
| Detect QUIC packets by their header | UDP 443 is refused as a whole, at once; the check would drop some silently |
| Resolve names to IPv6 on the server | The Codespace has no IPv6 |
| Another FakeDNS range | The present one works; no gain was shown |
| Wake over GitHub although a Worker is configured | The Worker is the chosen way; this is documented behaviour |
| Newer Go, other MTU, segment and pool values | No defect and no measured gain |
| Cancel a request that a second gateway connection repeats | None of 1,241 requests was answered late, and it would break normal handovers |
| Race three sockets instead of six | With six, none of 40 attempts to a US gateway ended on a slow path. Half of single ones do, so three would by calculation fail one time in eight |
| Close requests whose header takes over 30 s | Would close spare connections that a proxy opens ahead of time, see item 10 |
| Refuse to connect when a location service does not report the USA | A failing third party would become an outage; the exit is fixed by the Codespace's region |
| IPv4-only by default | No gain, see the table of 26 December |
| Reuse the first wake result to avoid a second start request | Two seconds after the request GitHub already shows the start, so no second one is sent |
| Accept a connection time only from one proven socket | The time is a middle one of four requests on the best of three connections, so one reopened connection does not decide it |
| Always leave a selected route that has no download test | A route that works would be left for one that only answered one download |
| Stop only Codespaces whose start GitHub acknowledged | An unclear answer would leave one running and use up free hours |
| Hide the transfer code from the notification | The code is typed in the other app, where only the notification shows it |

## Limits

- **Item 21 depends on the carrier.** European gateways improved less than American ones.
  If every path is slow, the app can only pick the best of them.
- **Items 1 and 2 need both sides.** The Codespace must be rebuilt, because its core
  is part of the image, and the phone needs the new app. Until then connections
  keep dropping every five minutes.
- **Item 15 was not seen working live.** Its cause is inside GitHub's edge and it did
  not happen again in 16 streams for 200 s inside a Codespace and 4 streams for
  270 s on the mobile line. The recovery is proven by tests with a simulated freeze.
- **Item 16 needs the new image or the new app.** Either one is enough.
- WebSocket links cannot resume. Prefer the XHTTP links.
- An app that closes its upload side and then waits gets a reply only within about
  10 s, the limit in the app's settings. Replies after 3 s and 8 s arrived through
  the live server on 28 December. With Xray's default of 1 s they are lost.
- An idle Codespace stops after its timeout, and traffic through the VPN does not
  count as activity. The measured start took 35 s. The app can only start it with a
  GitHub token or a Worker. Code cannot remove this.
- Distance sets the delay. With a server in the USA a new request takes about 1 s from
  the measured network, and a nearer entry point does not change that. A Codespace in
  Europe is faster, but it changes the exit country.
- A selected route that dies silently is replaced after up to 25 seconds.
- GitHub can suspend accounts that use Codespaces as a proxy. Nothing here changes
  or hides that use.
