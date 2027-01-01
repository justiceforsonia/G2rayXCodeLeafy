"""Shows whether anything on an Android emulator gets past the G2Ray VPN. See README.md."""
import base64, collections, ipaddress, json, os, re, socket, statistics, struct, subprocess, sys, threading, time, uuid

LAB = os.environ.get('LEAK_LAB') or sys.exit('Set LEAK_LAB to a folder outside the repository.')
SERIAL = os.environ.get('LEAK_LAB_DEVICE', 'emulator-5590')
SDK = os.environ.get('ANDROID_HOME') or os.path.expandvars(r'%LOCALAPPDATA%\Android\Sdk')
ADB = os.path.join(SDK, 'platform-tools', 'adb.exe' if os.name == 'nt' else 'adb')
APP, PORT, STUN = 'com.g2ray.client', 18443, 13478
PROBE = '/data/local/tmp/leakprobe'
KINDS = {'203.0.113.7': 'tcp', '203.0.113.8': 'udp', '203.0.113.9': 'quic', '203.0.113.10': 'stun', '203.0.113.11': 'dns'}
path = lambda *x: os.path.join(LAB, *x)
b64 = lambda s: base64.urlsafe_b64encode(s.encode()).decode()


def sh(command, timeout=100):
    try:
        return subprocess.run([ADB, '-s', SERIAL, 'shell', command], capture_output=True, text=True, encoding='utf8',
                              errors='replace', timeout=timeout).stdout
    except subprocess.TimeoutExpired:
        return ''


def clock():
    """Emulator minus PC clock; an emulator that was paused is behind. The quickest of five answers counts."""
    answers = []
    for _ in range(5):
        start = time.time(); guest = float(sh('date +%s.%N')); end = time.time()
        answers.append((end - start, guest - (start + end) / 2))
    return min(answers)[1]


class Marks(list):
    """What happened when, in this computer's time. The emulator's clock can jump, at a reboot above all."""
    def __init__(self): super().__init__(); self.off = clock(); print(f'emulator clock {self.off:+.2f} s')

    def add(self, name):
        self.append((time.time(), name)); print(f'{self[-1][0] - self[0][0]:7.2f} {name}', flush=True)


# --- the far end of the tunnel -------------------------------------------------------------------

def setup():
    """Makes throwaway keys and a server config in LAB. Nothing of this belongs in the repository."""
    def ssl(*x): subprocess.run(['openssl', *x], check=True, capture_output=True)
    ssl('req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes', '-days', '30', '-subj',
        '/CN=leak lab CA', '-keyout', path('ca.key'), '-out', path('ca.pem'))
    ssl('req', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes', '-subj', '/CN=leaklab.test',
        '-keyout', path('srv.key'), '-out', path('srv.csr'))
    open(path('ext.txt'), 'w').write('subjectAltName=DNS:leaklab.test\n')
    ssl('x509', '-req', '-in', path('srv.csr'), '-CA', path('ca.pem'), '-CAkey', path('ca.key'), '-CAcreateserial',
        '-days', '30', '-extfile', path('ext.txt'), '-out', path('srv.pem'))
    me = str(uuid.uuid4()); open(path('uuid.txt'), 'w').write(me)
    json.dump({'log': {'loglevel': 'warning'}, 'inbounds': [{
        'listen': '127.0.0.1', 'port': PORT, 'protocol': 'vless',
        'settings': {'clients': [{'id': me}], 'decryption': 'none'},
        'streamSettings': {'network': 'xhttp', 'security': 'tls', 'xhttpSettings': {'path': '/lab', 'mode': 'auto'},
                           'tlsSettings': {'alpn': ['h2'], 'certificates': [
                               {'certificateFile': path('srv.pem'), 'keyFile': path('srv.key')}]}},
        'sniffing': {'enabled': True, 'destOverride': ['http', 'tls'], 'routeOnly': True}}],
        'outbounds': [{'tag': 'direct', 'protocol': 'freedom'},
                      {'tag': 'echo', 'protocol': 'freedom', 'settings': {
                          'redirect': f'127.0.0.1:{STUN}',  # Xray refuses its own machine unless a rule allows it.
                          'finalRules': [{'action': 'allow', 'network': 'udp', 'port': str(STUN), 'ip': ['127.0.0.1/32']}]}}],
        'routing': {'rules': [{'type': 'field', 'network': 'udp', 'outboundTag': 'echo'}]}},
        open(path('server.json'), 'w'), indent=1)
    print('ready:', LAB)


def stun():
    """Answers every address question with 198.51.100.77, so that a call test can only learn that."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.bind(('127.0.0.1', STUN))
    ip = struct.unpack('>I', socket.inet_aton('198.51.100.77'))[0] ^ 0x2112A442
    while True:
        try: data, peer = s.recvfrom(2048)
        except OSError: continue
        if len(data) >= 20 and data[:2] == b'\0\x01':
            s.sendto(b'\1\1\0\x0c\x21\x12\xa4\x42' + data[8:20] + struct.pack('>HHBBHI', 0x20, 8, 0, 1, 4242 ^ 0x2112, ip), peer)
        else: s.sendto(b'echo', peer)


class Server:
    def __init__(self): threading.Thread(target=stun, daemon=True).start(); self.start()

    def start(self):
        self.p = subprocess.Popen([path('labserver.exe' if os.name == 'nt' else 'labserver'), 'run', '-c', path('server.json')],
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def kill(self): self.p.kill(); self.p.wait()


# --- the phone -----------------------------------------------------------------------------------

def test_args(**extra):
    link = (f'vless://{open(path("uuid.txt")).read().strip()}@10.0.2.2:{PORT}?encryption=none&security=tls&sni=leaklab.test&fp=chrome'
            '&alpn=h2&type=xhttp&host=leaklab.test&path=%2Flab&mode=packet-up#leaklab')
    args = dict(leakLab='true', labCa=b64(open(path('ca.pem')).read()), labLink=b64(link), **extra)
    return (f'am instrument -w -r -e class {APP}.vpn.LeakLabDeviceTest ' + ' '.join(f'-e {k} {v}' for k, v in args.items()) +
            f' {APP}.test/androidx.test.runner.AndroidJUnitRunner')


def tunnel():
    """The VPN interface that is up now, such as tun0. A new one gets another number."""
    found = re.search(r'\b(tun\d+)\b.*?inet ', sh('ip -4 -o addr show | grep tun')); return found.group(1) if found else ''


def pid(): return sh(f'pidof {APP}').strip()


def probe(seconds, gap=100):
    return subprocess.Popen([ADB, '-s', SERIAL, 'shell', f'{PROBE} -s {seconds} -ms {gap}'], stdout=subprocess.DEVNULL)


def website():
    """The first line of a website's answer, asked by a plain program on the phone. nc hangs up when its input ends."""
    return sh(r"(printf 'GET /generate_204 HTTP/1.0\r\nHost: cp.cloudflare.com\r\n\r\n'; sleep 5) | nc -w 5 cp.cloudflare.com 80 | head -1").strip()


def watch(marks, seconds, was=None):
    """Notes every change of the interface and of the app's process."""
    seen = was or (tunnel(), pid()); end = time.time() + seconds
    while time.time() < end:
        now = (tunnel(), pid())
        for name, a, b in (('interface', seen[0], now[0]), ('app process', seen[1], now[1])):
            if a != b: marks.add(f'{name} {a or "none"} -> {b or "none"}')
        seen = now


def button(name):
    """Opens the app and finds its own button, to tap it as a person would."""
    sh(f'am start -W -n {APP}/.MainActivity')
    for _ in range(4):
        sh('uiautomator dump /data/local/tmp/ui.xml')
        hit = re.search(rf'text="{name}"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', sh('cat /data/local/tmp/ui.xml'))
        if hit: a, b, c, d = map(int, hit.groups()); return f'input tap {(a + c) // 2} {(b + d) // 2}'
        time.sleep(1)
    sys.exit(f'The button "{name}" is not on the screen.')


def select(server):
    """Leaves the lab server selected in the app, for the runs that start the VPN with the app's own button."""
    out = sh(test_args(keepSelected='true', holdSeconds=1), 110); print([x for x in out.splitlines() if 'lab=' in x or 'OK (' in x or 'FAIL' in x])


def phases(server, engine, gap=150):
    """Start, steady use, network off and on, server gone and back, stop."""
    hold = 34; sh(f'svc data enable; am force-stop {APP}; appops set {APP} ACTIVATE_VPN allow')
    marks = Marks(); p = probe(hold + 60, int(gap)); time.sleep(3); marks.add('start asked')
    run = subprocess.Popen([ADB, '-s', SERIAL, 'shell', test_args(holdSeconds=hold, engine=engine)], stdout=subprocess.PIPE,
                           text=True, encoding='utf8', errors='replace')
    ready, log = threading.Event(), []

    def read():
        for line in run.stdout:
            log.append(line.strip())
            if 'lab=' in line: marks.add(line.strip().replace('INSTRUMENTATION_STATUS: stream=', ''))
            if 'lab=connected' in line: ready.set()
        ready.set()
    reader = threading.Thread(target=read, daemon=True); reader.start(); ready.wait(75)
    if not any('lab=connected' in x for x in log):
        p.terminate(); print(*log[-12:], sep='\n'); sys.exit('The VPN did not start, so this run says nothing.')
    if run.poll() is None:
        time.sleep(6); marks.add('network off'); sh('svc data disable'); time.sleep(3)
        marks.add('network on'); sh('svc data enable'); time.sleep(7)
        marks.add('server gone'); server.kill(); time.sleep(6); marks.add('server back'); server.start()
    reader.join(60); marks.add('test over'); p.terminate(); print(log[-2:]); return marks


def kill(server, background='1'):
    """The app's process dies, the given number of seconds after the app left the screen."""
    if tunnel(): sys.exit('Stop the VPN first.')
    tap = button("Start VPN"); marks = Marks(); p = probe(60 + int(background)); time.sleep(1); marks.add('start tapped'); sh(tap)
    end = time.time() + 20
    while not tunnel() and time.time() < end: pass
    if not tunnel(): sys.exit('The VPN did not start, so this run says nothing.')
    marks.add('interface ' + tunnel()); time.sleep(4); sh('input keyevent 3'); time.sleep(int(background))
    was = (tunnel(), pid()); marks.add('process killed ' + was[1]); sh(f'run-as {APP} kill -9 {was[1]}')
    watch(marks, 4, was)
    # The restored connection must carry data, and Stop must still end it.
    end = time.time() + 40; answer = ''
    while time.time() < end and not answer:
        answer = website()
    marks.add('website through the restored tunnel: ' + (answer or 'NO ANSWER'))
    tap = button('Disconnect VPN'); marks.add('stop tapped'); sh(tap); watch(marks, 5); marks.add('end'); p.terminate(); return marks


def stops(server, times=5):
    """Stop under traffic, again and again. No packet may land in the app's settings file; one did, see g2ray_guard.go."""
    marks = Marks(); p = probe(25 * int(times) + 20); bad = 0
    for n in range(1, int(times) + 1):
        for name in ('Start VPN', 'Disconnect VPN'):
            on, tap = name == 'Start VPN', button(name); start = time.time(); sh(tap)
            while bool(tunnel()) != on and time.time() < start + 40: pass
            took = time.time() - start
            if bool(tunnel()) != on: sys.exit(f'"{name}" did nothing, so this run says nothing.')
            time.sleep(5 if on else 1)
        head = sh(f'run-as {APP} head -c 5 shared_prefs/g2ray_secure_prefs.xml'); bad += head != '<?xml'
        marks.add(f'stop {n} took {took:.1f} s, settings file ' + ('whole' if head == '<?xml' else f'DAMAGED {head!r}'))
    print('damaged after', bad, 'of', times, 'stops'); p.terminate(); return marks


def update(server, package, wanted='on'):
    """Installs a package over the app, with the VPN on or after "Disconnect". Android ends the VPN with the old version."""
    there = '/data/local/tmp/update.apk'; subprocess.run([ADB, '-s', SERIAL, 'push', package, there], check=True, capture_output=True)
    on = wanted == 'on'; marks = Marks(); p = probe(150)
    if bool(tunnel()) != on:
        tap = button('Start VPN' if on else 'Disconnect VPN'); marks.add('button tapped'); sh(tap); end = time.time() + 40
        while bool(tunnel()) != on and time.time() < end: pass
        if bool(tunnel()) != on: sys.exit('The button did nothing, so this run says nothing.')
    time.sleep(6); sh('input keyevent 3'); time.sleep(2); was = (tunnel(), pid()); marks.add(f'update starts, interface {was[0] or "none"}')
    install = subprocess.Popen([ADB, '-s', SERIAL, 'shell', f'pm install -r {there}; rm {there}'], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    end = time.time() + 100
    while install.poll() is None and time.time() < end: watch(marks, .1, was); was = (tunnel(), pid())
    marks.add('install: ' + install.stdout.read().strip().splitlines()[-1]); watch(marks, 25, was)
    marks.add(f'25 s later, interface {tunnel() or "none"}, website: {website() or "NO ANSWER"}')
    time.sleep(5); marks.add('end'); p.terminate(); return marks


def boot(server, blocking):
    """Reboots the emulator with always-on VPN, and with blocking if the argument is 1."""
    sh(f'settings put secure always_on_vpn_app {APP}; settings put secure always_on_vpn_lockdown {int(blocking)}')
    marks = Marks(); marks.add('reboot'); sh('reboot'); time.sleep(8); end = time.time() + 240
    while time.time() < end and '1' not in sh('echo 1', 5): time.sleep(.5)
    marks.add('adb back'); marks.off = clock(); p = probe(260)
    while time.time() < end and not tunnel(): time.sleep(.2)
    marks.add('interface ' + (tunnel() or 'none')); time.sleep(12); marks.add('end'); p.terminate(); return marks


def meta(server, *modes):
    """The browser of "Check Meta AI" is no ordinary app: Android's blocking does not cover it. Needs a tunnel to the real Internet."""
    marks = Marks()
    run = subprocess.Popen([ADB, '-s', SERIAL, 'shell', test_args(holdSeconds='3', meta=','.join(modes or ('open', 'kill', 'crash', 'stop')))],
                           stdout=subprocess.PIPE, text=True, encoding='utf8', errors='replace')
    p = probe(200, 500)
    for line in run.stdout:
        if 'lab=' in line or 'Error' in line or line.startswith(('OK', 'FAILURES', 'java.', 'kotlin')): marks.add(line.strip()[:150])
    time.sleep(6); marks.add('end'); p.terminate(); return marks


def evade(server):
    """An app tries to leave through the network card. Android alone can stop that, with its blocking."""
    if not tunnel(): sys.exit('Start the VPN first.')
    marks = Marks()
    for option in ('', '-dev eth0', '-uni eth0', ''):
        marks.add('probe ' + (option or 'normal')); print(sh(f'{PROBE} -s 4 -ms 150 -v {option}'))
        time.sleep(1)
    marks.add('end'); return marks


# --- the verdict ---------------------------------------------------------------------------------

def report(marks):
    """Reads the packets on the emulator's network card. A marker address there means: past the VPN."""
    # The emulator writes the recording in blocks, so the last packets of a run take a while to get there.
    size, end = os.path.getsize(path('all.pcap')), time.time() + 30
    while os.path.getsize(path('all.pcap')) < size + 8192 and time.time() < end: time.sleep(.5)
    data = open(path('all.pcap'), 'rb').read(); at = 24; raw, times, newest = [], [], 0
    while at + 16 <= len(data):
        sec, us, size, _ = struct.unpack('<IIII', data[at:at + 16]); p = data[at + 16:at + 16 + size]; at += 16 + size
        newest = sec + us / 1e6
        if len(p) < 38: continue
        if p[12:14] == b'\x08\0' and p[26:28] == b'\x0a\0' and p[29] == 15 and p[30] < 224:
            dst, proto, q = str(ipaddress.ip_address(p[30:34])), p[23], 14 + (p[14] & 15) * 4
        elif p[12:14] == b'\x86\xdd' and p[22:24] == b'\xfe\xc0' and p[38] != 255:
            dst, proto, q = str(ipaddress.ip_address(p[38:54])), p[20], 54
        else: continue
        port = int.from_bytes(p[q + 2:q + 4], 'big') if proto in (6, 17) else 0
        # Connections from before the VPN still end outside it, and the kernel refuses their late answers.
        # Only a new TCP connection (SYN) or a sent packet counts as going past the VPN.
        old = proto == 6 and len(p) > q + 13 and not p[q + 13] & 2 or proto == 1 and p[q] == 3
        kind = 'ipv6' if dst.startswith('2001:db8:7:') else KINDS.get(dst) or (
            'name' if b'leakmarker' in p else 'meta' if any(n in p for n in (b'meta\x02ai', b'meta.ai', b'fbcdn')) else '')
        if kind == 'udp' and p[q + 8:q + 15] == b'marker ': times.append((int(p[q + 15:q + 31]) / 1e6, sec + us / 1e6))
        if port == PORT or not (old and kind): raw.append((sec + us / 1e6, {6: 'tcp', 17: 'udp'}.get(proto, str(proto)), dst, port, kind))
    # The recording has a clock of its own. Markers of this run that got out tell the difference to this
    # computer's; a run without any uses the difference that the run before it found.
    first, last = marks[0][0], marks[-1][0]
    found = [sent - marks.off - at for sent, at in times if first - 10 < sent - marks.off < last + 10]
    if found: json.dump(statistics.median(found), open(path('recording-clock.json'), 'w'))
    elif not os.path.exists(path('recording-clock.json')): sys.exit('Run a probe without the VPN first; it proves that this works.')
    off = json.load(open(path('recording-clock.json')))
    print('recording clock from', f'{len(found)} markers of this run' if found else 'an earlier run',
          f'; it ends {newest + off - last:+.1f} s after the run')
    rows = [(t + off, *r) for t, *r in raw if t + off >= first - 3]
    for (start, name), (end, _) in zip(marks, [*marks[1:], (marks[-1][0] + 2, '')]):
        hits = [r for r in rows if start <= r[0] < end and r[4]]; inside = sum(start <= r[0] < end and r[3] == PORT for r in rows)
        print(f'{start - first:7.2f} {name[:50]:50} past the VPN {len(hits):5}  tunnel {inside:5}', dict(collections.Counter(r[4] for r in hits)) or '',
              f'{hits[0][0] - first:.2f}..{hits[-1][0] - first:.2f}' if hits else '')
    rest = collections.Counter(r[1:4] for r in rows if first <= r[0] <= marks[-1][0] and not r[4] and r[3] != PORT)
    print('other packets outside the tunnel in this time:', *(f'  {" ".join(map(str, k))} x{n}' for k, n in rest.most_common(15)), sep='\n')


if __name__ == '__main__':
    what, *args = sys.argv[1:] or sys.exit(__doc__ + '\nsetup | serve | select | phases <xray_native|hev> [ms between probes] | kill [seconds] | stops [times] | update <apk> [on|off] | boot <0|1> | evade | meta [open,kill,crash,stop]')
    if what == 'setup': setup(); sys.exit()
    if what == 'serve': Server().p.wait(); sys.exit()
    server = Server()
    try:
        marks = {'select': select, 'phases': phases, 'kill': kill, 'stops': stops, 'update': update, 'boot': boot, 'evade': evade, 'meta': meta}[what](server, *args)
        if marks: time.sleep(1); report(marks)
    finally:
        server.kill()
