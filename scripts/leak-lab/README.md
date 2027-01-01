# Leak lab

Shows with packets, not with a website, whether anything on Android gets past the G2Ray VPN.

A small probe on an emulator keeps sending to addresses that nothing else uses (documentation
ranges such as 203.0.113.0/24). The emulator records every packet on its network card. A marker
address in that recording means that the packet went past the VPN, so its receiver would have
seen the real address. The tunnel ends at a server on this computer; no Codespace is involved.

## Set up once

Choose a folder outside the repository and put its path in `LEAK_LAB`. Keys made there are for the
lab only.

1. Build the server from the Xray source of the version in `g2ray.sh`: `go build -o "$LEAK_LAB/labserver.exe" ./main`
2. `python scripts/leak-lab/leak_lab.py setup`
3. Build the probe in `scripts/leak-lab/probe`: `GOOS=linux GOARCH=amd64 CGO_ENABLED=0 go build -o "$LEAK_LAB/leakprobe" main.go`
4. Start an emulator you can throw away: `emulator -avd <name> -port 5590 -no-snapshot -tcpdump "$LEAK_LAB/all.pcap"`
5. Install the app and its test package (`assembleDebug`, `assembleDebugAndroidTest`), then
   `adb push "$LEAK_LAB/leakprobe" /data/local/tmp/` and `adb shell chmod 755 /data/local/tmp/leakprobe`
6. Turn off Wi-Fi in the emulator, so that `eth0` is the only way out.
7. Prove that the lab sees leaks: run `/data/local/tmp/leakprobe -s 5` without a VPN. Every kind must show up in the next report.

## Runs

| Command | What happens |
| --- | --- |
| `phases xray_native`, `phases hev` | start, steady use, network off and on, server gone and back, stop |
| `select` | leaves the lab server selected in the app; needed for the runs below |
| `kill 15` | the app's process dies 15 seconds after the app left the screen |
| `stops 5` | stops the VPN under traffic five times; the app's settings file must stay whole |
| `update app.apk`, `update app.apk off` | a package is installed over the app, with the VPN on or after "Disconnect" |
| `boot 0`, `boot 1` | reboot with always-on VPN, without and with Android's blocking |
| `evade` | a program asks for the network card itself |
| `meta` | the browser behind "Check Meta AI": opens the page, is killed, crashes, and the VPN stops while it loads |

Undo `boot` with `adb shell "settings delete secure always_on_vpn_app; settings put secure always_on_vpn_lockdown 0"` and a reboot.

The app rightly accepts only certificates of public authorities. The harness behind `phases` trusts the
lab certificate for its own process. With the app's own button (`kill`, `stops`, `boot`) the VPN captures traffic
but cannot connect. To see data flow there too, build a throwaway package with
`git apply scripts/leak-lab/trust-lab-certificate.patch`, then undo it with `git apply -R`. Never give
that package to anyone.

## Reading a report

- Markers before the interface is up are normal: without Android's blocking nothing holds traffic back yet.
- `evade` must show markers without Android's blocking and none with it. Android lets any app choose the
  network card, and no VPN app can change that.
- Android's own checks (`connectivitycheck.gstatic.com`, time servers, private DNS) leave outside every VPN.
- A paused emulator falls behind the computer's clock. The script measures that; do not pause it during a run.
- An emulator is not a phone. It shows routing, not the behaviour of a mobile network or of a maker's battery saver.
